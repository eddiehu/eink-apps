package com.epod.reader.data.favicon

import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.common.PlainTextSanitizer
import com.epod.common.isLocalOrPrivateHost
import com.epod.reader.backends.model.ProviderType
import java.net.IDN
import java.text.Normalizer
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.FeedSubscriptionEntity
import com.epod.reader.data.db.ReaderDocumentEntity

sealed interface FaviconSource {
    val cacheKey: String

    data class RemoteUrl(
        val url: String,
        override val cacheKey: String,
        val accountId: String? = null,
        val includeAccountAuthIfSameOrigin: Boolean = false,
        val isLocalOrPrivateOrigin: Boolean = false,
    ) : FaviconSource

    data class GoogleFaviconHost(
        val asciiHost: String,
        override val cacheKey: String,
    ) : FaviconSource {
        fun buildUrl(googleBaseUrl: String = FaviconKeyResolver.DEFAULT_GOOGLE_FAVICON_BASE_URL): String =
            "${googleBaseUrl.trimEnd('/')}/s2/favicons?domain=$asciiHost&sz=${FaviconImageTranscoder.FAVICON_TARGET_SIZE_PX}"
    }
}

data class FaviconMonogram(
    val letter: Char?,
)

data class FaviconSpec(
    val tier1: FaviconSource.RemoteUrl?,
    val tier2: FaviconSource.GoogleFaviconHost?,
    val monogram: FaviconMonogram,
) {
    /** Every disk/RAM cache key that may hold cached pixels or a .fail marker for this document. */
    val orderedCacheKeys: List<String> = buildList(2) {
        if (tier1 != null) add(tier1.cacheKey)
        if (tier2 != null) add(tier2.cacheKey)
    }

    /** Deterministic lookup key for page-batch state memoization. */
    val stableBatchKey: String = buildString {
        append(tier1?.cacheKey ?: "_")
        append('|')
        append(tier2?.cacheKey ?: "_")
    }
}

/**
 * Pure-Kotlin 3-tier favicon resolver (`sourceIconUrl` -> Google `s2/favicons` -> monogram)
 * with strict URL sanitization, userinfo blocking, SSRF/local-origin guards, and IDN normalization.
 */
object FaviconKeyResolver {
    const val DEFAULT_GOOGLE_FAVICON_BASE_URL = "https://www.google.com"

    private val GENERIC_SOURCE_NAMES = setOf(
        "article",
        "feed",
        "feedbin",
        "feedbin pages",
    )

    private val RESERVED_HOST_SUFFIXES = setOf(
        "local",
        "lan",
        "home",
        "internal",
        "localhost",
        "arpa",
        "test",
        "invalid",
        "localdomain",
        "onion",
        "example",
    )

    private val DNS_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val DNS_TLD_REGEX = Regex("^(?:[a-z]{2,63}|xn--[a-z0-9-]{1,59})$")

    fun resolve(doc: ReaderDocumentEntity): FaviconSpec {
        if (doc.kind != DocumentKinds.ARTICLE) {
            return FaviconSpec(
                tier1 = null,
                tier2 = null,
                monogram = FaviconMonogram(letter = null),
            )
        }
        return FaviconSpec(
            tier1 = resolveTier1(doc),
            tier2 = resolveTier2(doc),
            monogram = resolveMonogram(doc),
        )
    }

    fun resolveForSubscription(
        subscription: FeedSubscriptionEntity,
        providerId: String,
    ): FaviconSpec = resolve(subscription.toSyntheticFaviconDoc(providerId))

    fun FeedSubscriptionEntity.toSyntheticFaviconDoc(providerId: String): ReaderDocumentEntity =
        ReaderDocumentEntity(
            id = "sub:$accountId:$feedId",
            tabSlot = com.epod.reader.backends.model.TabSlot.FEED.name,
            providerId = providerId,
            accountId = accountId,
            remoteId = feedId,
            kind = DocumentKinds.ARTICLE,
            location = DocumentLocations.FEED,
            title = title,
            sourceName = title,
            sourceUrl = siteUrl ?: feedUrl,
            feedId = feedId,
            feedHomeUrl = siteUrl ?: feedUrl,
            sourceIconUrl = iconUrl,
        )

    fun resolveMonogram(doc: ReaderDocumentEntity): FaviconMonogram {
        if (doc.kind != DocumentKinds.ARTICLE) return FaviconMonogram(letter = null)
        val sourceTrimmed = doc.sourceName.trim()
        val isGenericSource = sourceTrimmed.isEmpty() ||
            sourceTrimmed.lowercase(Locale.US) in GENERIC_SOURCE_NAMES
        val rawHost = (extractRawHost(doc.feedHomeUrl) ?: extractRawHost(doc.sourceUrl))
            ?.let(::stripLeadingWww)
            ?.takeIf { it.isNotEmpty() }

        val letter: Char? = if (!isGenericSource) {
            extractFirstAsciiAlnum(sourceTrimmed)
                ?: rawHost?.let(::extractFirstAsciiAlnum)
        } else if (rawHost != null) {
            extractFirstAsciiAlnum(rawHost)
        } else {
            sourceTrimmed.takeIf { it.isNotEmpty() }?.let(::extractFirstAsciiAlnum)
        }
        return FaviconMonogram(letter = letter)
    }

    fun extractAllActiveSafeStems(
        docs: Iterable<ReaderDocumentEntity>,
        subscriptions: Iterable<FeedSubscriptionEntity> = emptyList(),
        providerIdByAccountId: Map<String, String> = emptyMap(),
    ): Set<String> {
        val stems = HashSet<String>()
        for (doc in docs) {
            if (doc.kind != DocumentKinds.ARTICLE) continue
            val spec = resolve(doc)
            for (cacheKey in spec.orderedCacheKeys) {
                stems.add(SafeKey.toSafeFileStem(cacheKey))
            }
        }
        for (sub in subscriptions) {
            val providerId = providerIdByAccountId[sub.accountId].orEmpty()
            val spec = resolveForSubscription(sub, providerId)
            for (cacheKey in spec.orderedCacheKeys) {
                stems.add(SafeKey.toSafeFileStem(cacheKey))
            }
        }
        return stems
    }

    internal fun resolveTier1(doc: ReaderDocumentEntity): FaviconSource.RemoteUrl? {
        val sanitized = PlainTextSanitizer.sanitizeHttpUrl(doc.sourceIconUrl) ?: return null
        val parsed = sanitized.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        if (parsed.host.isBlank()) return null
        if (parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty() ||
            parsed.encodedUsername.isNotEmpty() ||
            parsed.encodedPassword.isNotEmpty()
        ) {
            return null
        }

        val isLocal = isLocalOrPrivateHost(parsed.host)
        val isGReader = doc.providerId == ProviderType.GREADER.id
        if (parsed.scheme == "http" && !(isGReader && isLocal)) return null
        if (isLocal && !isGReader) return null

        val canonicalUrl = parsed.newBuilder().fragment(null).build().toString()
        val cacheKey = if (isGReader) {
            "greader:${doc.accountId}:$canonicalUrl"
        } else {
            "url:$canonicalUrl"
        }
        return FaviconSource.RemoteUrl(
            url = canonicalUrl,
            cacheKey = cacheKey,
            accountId = doc.accountId.takeIf { it.isNotBlank() },
            includeAccountAuthIfSameOrigin = isGReader,
            isLocalOrPrivateOrigin = isLocal,
        )
    }

    internal fun resolveTier2(doc: ReaderDocumentEntity): FaviconSource.GoogleFaviconHost? {
        val asciiHost = normalizePublicFallbackHost(doc.feedHomeUrl, doc.providerId)
            ?: normalizePublicFallbackHost(doc.sourceUrl, doc.providerId)
            ?: return null
        return FaviconSource.GoogleFaviconHost(
            asciiHost = asciiHost,
            cacheKey = "gfav:$asciiHost",
        )
    }

    internal fun normalizePublicFallbackHost(rawUrl: String?, providerId: String): String? {
        val rawHost = PlainTextSanitizer.sanitizeHttpUrl(rawUrl)
            ?.toHttpUrlOrNull()
            ?.host
            ?: return null

        val cleaned = rawHost.trim()
            .trimStart('[')
            .trimEnd(']')
            .trimEnd('.')
            .lowercase(Locale.US)
        if (cleaned.isEmpty()) return null
        for (ch in cleaned) {
            if (ch.isWhitespace() ||
                Character.isISOControl(ch) ||
                ch == ':' ||
                ch == '/' ||
                ch == '?' ||
                ch == '#' ||
                ch == '@' ||
                ch == '%'
            ) {
                return null
            }
        }

        val asciiHost = runCatching {
            IDN.toASCII(cleaned, IDN.USE_STD3_ASCII_RULES)
        }.getOrNull()
            ?.trimEnd('.')
            ?.lowercase(Locale.US)
            ?: return null

        if (asciiHost.length !in 1..253) return null
        if ('.' !in asciiHost) return null
        if (isLocalOrPrivateHost(asciiHost)) return null
        if (RESERVED_HOST_SUFFIXES.any { suffix ->
                asciiHost == suffix || asciiHost.endsWith(".$suffix")
            }
        ) {
            return null
        }
        if (providerId == ProviderType.READWISE.id &&
            (asciiHost == "readwise.io" || asciiHost.endsWith(".readwise.io"))
        ) {
            return null
        }

        val labels = asciiHost.split('.')
        if (labels.size < 2) return null
        for (label in labels) {
            if (label.length !in 1..63 || !DNS_LABEL_REGEX.matches(label)) {
                return null
            }
        }
        if (!DNS_TLD_REGEX.matches(labels.last())) {
            return null
        }
        return asciiHost
    }

    internal fun extractRawHost(rawUrl: String?): String? {
        val sanitized = PlainTextSanitizer.sanitizeHttpUrl(rawUrl) ?: return null
        if (sanitized.toHttpUrlOrNull() == null) return null
        val schemeEnd = sanitized.indexOf("://")
        if (schemeEnd < 0) return null
        val authStart = schemeEnd + 3
        var authEnd = sanitized.length
        for (i in authStart until sanitized.length) {
            val ch = sanitized[i]
            if (ch == '/' || ch == '?' || ch == '#') {
                authEnd = i
                break
            }
        }
        if (authEnd <= authStart) return null
        val authority = sanitized.substring(authStart, authEnd)
        val atIdx = authority.lastIndexOf('@')
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
        if (hostPort.isEmpty()) return null
        val rawHost = if (hostPort.startsWith('[')) {
            val closeBracket = hostPort.indexOf(']')
            if (closeBracket <= 1) return null
            hostPort.substring(1, closeBracket)
        } else {
            val colonIdx = hostPort.indexOf(':')
            if (colonIdx >= 0) hostPort.substring(0, colonIdx) else hostPort
        }
        return rawHost.trim().trimEnd('.').takeIf { it.isNotEmpty() }
    }

    private fun stripLeadingWww(host: String): String =
        if (host.startsWith("www.", ignoreCase = true) && host.length > 4) {
            host.substring(4)
        } else {
            host
        }

    private fun extractFirstAsciiAlnum(candidate: String): Char? {
        val normalized = Normalizer.normalize(candidate, Normalizer.Form.NFD)
        for (ch in normalized) {
            if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) {
                continue
            }
            if (ch in 'A'..'Z' || ch in '0'..'9') {
                return ch
            }
            if (ch in 'a'..'z') {
                return (ch.code - 32).toChar()
            }
        }
        return null
    }
}
