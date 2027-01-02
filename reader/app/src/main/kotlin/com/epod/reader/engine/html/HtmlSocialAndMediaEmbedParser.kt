package com.epod.reader.engine.html

import com.epod.common.HtmlEntities
import com.epod.reader.backends.common.resolveExternalHttpUrl
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.EmbedKind
import com.epod.reader.engine.model.InlineLinkSpan
import com.epod.reader.engine.model.InlineStyleSpan
import com.epod.reader.engine.model.RichText

internal class SocialEmbedCapture(
    val expectedKind: EmbedKind,
    val fallbackProviderLabel: String,
    val attrPermalinks: List<String>,
    var depth: Int = 1,
    val paragraphs: ArrayList<RichText> = ArrayList(),
    var thumbnailSrc: String? = null,
) {
    fun hasAnyPermalinkCandidate(): Boolean =
        attrPermalinks.isNotEmpty() || paragraphs.any { it.links.isNotEmpty() }
}

internal data class CapturedTweetItem(
    val text: RichText,
    val isParagraphTag: Boolean,
)

internal class SubstackTweetCapture(
    var divDepth: Int,
    val baseEmbed: DocBlock.EmbedBlock,
    val authorLabel: String?,
    val rawName: String?,
    val rawHandle: String?,
    val fullText: String?,
    val footerMeta: String?,
    var photoThumb: String?,
    var inParagraphTag: Boolean = false,
    val items: ArrayList<CapturedTweetItem> = ArrayList(),
)

/**
 * Parses social blockquote embeds, Substack tweet/YouTube wrappers, and rich-text span/link
 * normalization helpers shared by [HtmlBlockParser].
 */
internal object HtmlSocialAndMediaEmbedParser {

    const val MAX_SOCIAL_PARAGRAPHS_WITHOUT_PERMALINK = 20
    const val MAX_SOCIAL_PARAGRAPHS_HARD = 40
    const val MAX_SOCIAL_BODY_CHARS = 4_096

    private const val MAX_DATA_ATTRS_CHARS = 16_384
    private const val MAX_SOCIAL_AUTHOR_CHARS = 80
    private const val MAX_SOCIAL_FOOTER_CHARS = 64
    private const val MAX_SOCIAL_ICON_PX = 96

    private val LENIENT_JSON = Json {
        isLenient = true
        ignoreUnknownKeys = true
    }

    private val SOCIAL_AVATAR_URL_MARKERS = listOf(
        "profile_images",
        "/avatars/",
        "/avatar/",
        "avatar_",
        "_avatar",
        "abs.twimg.com",
        "/emoji",
    )

    private val SOCIAL_VIEW_BOILERPLATE = setOf(
        "view this post on instagram",
        "view on instagram",
        "view on threads",
        "view on mastodon",
        "open on mastodon",
        "view on bluesky",
        "view on x",
        "view on twitter",
        "view post on tiktok",
        "view on tiktok",
        "view on reddit",
        "view post",
        "permalink",
    )

    private val SOCIAL_AUTHOR_TRAILING_SEPARATORS = setOf('·', '•', '|', '-', '–', '—', ',', '(', ':')
    private val WHITESPACE_RUN = Regex("\\s+")
    private val DIGITS_ID_REGEX = Regex("^[0-9]{1,20}$")
    private val SUBSTACK_VIDEO_ID = Regex("\"videoId\"\\s*:\\s*\"([A-Za-z0-9_-]{11})\"")
    private val SUBSTACK_URL = Regex("\"url\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){1,2048})\"")

    private data class IndexedInlineSpan(
        val span: InlineStyleSpan,
        val orderIndex: Int,
    )

    private data class MergedOrderedSpan(
        val span: InlineStyleSpan,
        val firstOrderIndex: Int,
    )

    fun mergeAdjacentSpans(spans: List<InlineStyleSpan>): List<InlineStyleSpan> {
        if (spans.size <= 1) return spans
        val sorted = spans.mapIndexed { idx, sp -> IndexedInlineSpan(sp, idx) }.sortedWith(
            compareBy<IndexedInlineSpan> { it.span.style.ordinal }
                .thenBy { it.span.fromCss }
                .thenBy { it.span.sizeScale }
                .thenBy { it.span.start }
                .thenBy { it.span.end }
                .thenBy { it.orderIndex },
        )
        val merged = ArrayList<MergedOrderedSpan>(sorted.size)
        for (item in sorted) {
            val sp = item.span
            if (sp.end <= sp.start) continue
            val last = merged.lastOrNull()
            if (last != null &&
                last.span.style == sp.style &&
                last.span.fromCss == sp.fromCss &&
                last.span.sizeScale == sp.sizeScale &&
                sp.start <= last.span.end
            ) {
                merged[merged.lastIndex] = MergedOrderedSpan(
                    span = last.span.copy(end = maxOf(last.span.end, sp.end)),
                    firstOrderIndex = minOf(last.firstOrderIndex, item.orderIndex),
                )
            } else {
                merged.add(MergedOrderedSpan(span = sp, firstOrderIndex = item.orderIndex))
            }
        }
        return merged
            .sortedWith(
                compareBy<MergedOrderedSpan> { it.span.start }
                    .thenByDescending { it.span.end }
                    .thenBy { it.firstOrderIndex },
            )
            .map { it.span }
    }

    fun mergeAdjacentLinks(links: List<InlineLinkSpan>): List<InlineLinkSpan> {
        if (links.size <= 1) return links.filter { it.end > it.start }
        val sorted = links.sortedWith(compareBy<InlineLinkSpan> { it.start }.thenBy { it.end })
        val merged = ArrayList<InlineLinkSpan>(sorted.size)
        for (lk in sorted) {
            if (lk.end <= lk.start) continue
            val last = merged.lastOrNull()
            if (last != null && last.url == lk.url && lk.start <= last.end) {
                merged[merged.lastIndex] = last.copy(end = maxOf(last.end, lk.end))
            } else {
                merged.add(lk)
            }
        }
        return merged
    }

    fun decodeEmbedAttr(rawValue: String?): String? {
        if (rawValue.isNullOrBlank()) return null
        return HtmlEntities.decode(rawValue).trim().takeIf { it.isNotEmpty() }
    }

    fun splitClassTokens(classAttr: String?): Set<String> {
        if (classAttr.isNullOrBlank()) return emptySet()
        return classAttr.lowercase(Locale.US)
            .split(' ', '\t', '\n', '\r')
            .filterTo(HashSet()) { it.isNotEmpty() }
    }

    fun detectSocialBlockquote(attrs: Map<String, String>): SocialEmbedCapture? {
        val classes = splitClassTokens(attrs["class"])
        val classSpec: Pair<EmbedKind, String>? = when {
            "twitter-tweet" in classes || "twitter-video" in classes -> EmbedKind.TWITTER to "X"
            "bluesky-embed" in classes -> EmbedKind.SOCIAL to "Bluesky"
            "mastodon-embed" in classes -> EmbedKind.SOCIAL to "Mastodon"
            "instagram-media" in classes -> EmbedKind.SOCIAL to "Instagram"
            "text-post-media" in classes -> EmbedKind.SOCIAL to "Threads"
            "tiktok-embed" in classes -> EmbedKind.SOCIAL to "TikTok"
            "reddit-embed-bq" in classes || "reddit-card" in classes -> EmbedKind.SOCIAL to "Reddit"
            else -> null
        }

        val attrPermalinks = ArrayList<String>(4)
        decodeEmbedAttr(attrs["data-instgrm-permalink"])?.let { resolveExternalHttpUrl(it) }?.let(attrPermalinks::add)
        decodeEmbedAttr(attrs["data-text-post-permalink"])?.let { resolveExternalHttpUrl(it) }?.let(attrPermalinks::add)
        val dataEmbedUrl = decodeEmbedAttr(attrs["data-embed-url"])?.let { resolveExternalHttpUrl(it) }
        if (dataEmbedUrl != null) attrPermalinks.add(dataEmbedUrl)
        decodeEmbedAttr(attrs["cite"])?.let { resolveExternalHttpUrl(it) }?.let(attrPermalinks::add)
        val dataTweetId = decodeEmbedAttr(attrs["data-tweet-id"])?.takeIf { DIGITS_ID_REGEX.matches(it) }
        if (dataTweetId != null) attrPermalinks.add("https://x.com/i/status/$dataTweetId")

        val attrSpec: Pair<EmbedKind, String>? = when {
            dataTweetId != null -> EmbedKind.TWITTER to "X"
            !attrs["data-bluesky-uri"].isNullOrBlank() -> EmbedKind.SOCIAL to "Bluesky"
            decodeEmbedAttr(attrs["data-instgrm-permalink"])?.let { resolveExternalHttpUrl(it) } != null ->
                EmbedKind.SOCIAL to "Instagram"
            decodeEmbedAttr(attrs["data-text-post-permalink"])?.let { resolveExternalHttpUrl(it) } != null ->
                EmbedKind.SOCIAL to "Threads"
            dataEmbedUrl != null -> {
                val classified = EmbedClassifier.canonicalizeSocialPermalink(
                    rawUrl = dataEmbedUrl,
                    expectedKind = EmbedKind.SOCIAL,
                    fallbackProviderLabel = "",
                )
                if (classified != null) classified.kind to classified.providerLabel else EmbedKind.SOCIAL to "Social"
            }
            else -> null
        }

        val (expectedKind, providerLabel) = classSpec ?: attrSpec ?: return null
        return SocialEmbedCapture(
            expectedKind = expectedKind,
            fallbackProviderLabel = providerLabel,
            attrPermalinks = attrPermalinks,
        )
    }

    fun buildSocialEmbedFromCapture(capture: SocialEmbedCapture): DocBlock.EmbedBlock? {
        val remaining = ArrayList(capture.paragraphs)
        var authorLabel: String? = null
        var footerMeta: String? = null
        var attributionUrl: String? = null
        val boilerplateUrls = ArrayList<String>()

        // Case A: trailing attribution paragraph starting with a dash + link or attr permalink
        val last = remaining.lastOrNull()
        if (last != null) {
            val dashLen = leadingAttributionDashLength(last.plainText)
            if (dashLen > 0) {
                val trailingLink = last.links.lastOrNull()?.takeIf { isTrailingLink(last.plainText, it) }
                if (trailingLink != null || capture.attrPermalinks.isNotEmpty()) {
                    if (trailingLink != null) {
                        attributionUrl = trailingLink.url
                        authorLabel = cleanSocialAuthorFragment(last.plainText.substring(dashLen, trailingLink.start))
                        footerMeta = cleanSocialFooterMeta(last.plainText.substring(trailingLink.start, trailingLink.end))
                    } else {
                        authorLabel = cleanSocialAuthorFragment(last.plainText.substring(dashLen))
                    }
                    remaining.removeAt(remaining.lastIndex)
                }
            }
        }

        // Case B: platform boilerplate lines ("View on ...", "A post shared by ...")
        val bodyParagraphs = ArrayList<RichText>(remaining.size)
        for (p in remaining) {
            val trimmed = p.plainText.trim()
            val lower = trimmed.lowercase(Locale.US)
            val hasPermalinkContext = p.links.isNotEmpty() || capture.attrPermalinks.isNotEmpty() || attributionUrl != null
            if (hasPermalinkContext && lower in SOCIAL_VIEW_BOILERPLATE) {
                for (lk in p.links) boilerplateUrls.add(lk.url)
            } else if (hasPermalinkContext && lower.startsWith("a post shared by ")) {
                val shared = trimmed.substring("a post shared by ".length).trim()
                if (authorLabel == null && shared.isNotEmpty()) {
                    authorLabel = capLabel(shared, MAX_SOCIAL_AUTHOR_CHARS)
                }
                for (lk in p.links) boilerplateUrls.add(lk.url)
            } else {
                bodyParagraphs.add(p)
            }
        }

        val resolvedPermalink = resolveSocialPermalink(
            capture = capture,
            attributionUrl = attributionUrl,
            boilerplateUrls = boilerplateUrls,
            bodyParagraphs = bodyParagraphs,
        ) ?: return null

        if (authorLabel == null) {
            authorLabel = resolvedPermalink.inferredHandle?.let { capLabel(it, MAX_SOCIAL_AUTHOR_CHARS) }
        }
        val quoteBody = joinRichTextParagraphs(bodyParagraphs, MAX_SOCIAL_BODY_CHARS)
        return DocBlock.EmbedBlock(
            kind = resolvedPermalink.kind,
            url = resolvedPermalink.url,
            title = null,
            providerLabel = resolvedPermalink.providerLabel,
            displayUrl = resolvedPermalink.displayUrl,
            thumbnailSrc = capture.thumbnailSrc,
            authorLabel = authorLabel,
            quoteBody = quoteBody,
            footerMeta = footerMeta,
        )
    }

    private fun resolveSocialPermalink(
        capture: SocialEmbedCapture,
        attributionUrl: String?,
        boilerplateUrls: List<String>,
        bodyParagraphs: List<RichText>,
    ): SocialPermalink? {
        fun matchesExpectedPlatform(candidate: SocialPermalink): Boolean =
            if (capture.expectedKind == EmbedKind.TWITTER) {
                candidate.kind == EmbedKind.TWITTER
            } else {
                candidate.kind == EmbedKind.SOCIAL &&
                    (
                        capture.fallbackProviderLabel.isBlank() ||
                            capture.fallbackProviderLabel == "Social" ||
                            candidate.providerLabel == capture.fallbackProviderLabel
                        )
            }

        val primaryCandidates = buildList {
            if (attributionUrl != null) add(attributionUrl)
            addAll(boilerplateUrls)
            addAll(capture.attrPermalinks)
        }

        // 1. Exact platform match on attribution / boilerplate / attribute candidates
        for (raw in primaryCandidates) {
            val parsed = EmbedClassifier.canonicalizeSocialPermalink(raw, expectedKind = null) ?: continue
            if (matchesExpectedPlatform(parsed)) return parsed
        }
        // 2. Exact platform match on the last matching platform link inside body paragraphs
        for (p in bodyParagraphs.asReversed()) {
            for (lk in p.links.asReversed()) {
                val parsed = EmbedClassifier.canonicalizeSocialPermalink(lk.url, expectedKind = null) ?: continue
                if (matchesExpectedPlatform(parsed)) return parsed
            }
        }
        // 3. Any known social platform match on primary candidates (e.g. data-embed-url pointing to a known host)
        for (raw in primaryCandidates) {
            val parsed = EmbedClassifier.canonicalizeSocialPermalink(raw, expectedKind = null)
            if (parsed != null) return parsed
        }
        // 4. Fallback http(s) canonicalization on primary candidates using capture's expected kind/provider
        for (raw in primaryCandidates) {
            val parsed = EmbedClassifier.canonicalizeSocialPermalink(
                rawUrl = raw,
                expectedKind = capture.expectedKind,
                fallbackProviderLabel = capture.fallbackProviderLabel,
            )
            if (parsed != null) return parsed
        }
        return null
    }

    private fun leadingAttributionDashLength(text: String): Int = when {
        text.startsWith("—") || text.startsWith("–") -> 1
        text.startsWith("--") || text.startsWith("- ") -> 2
        else -> 0
    }

    private fun isTrailingLink(plainText: String, link: InlineLinkSpan): Boolean {
        if (link.end <= link.start || link.end > plainText.length) return false
        val trailing = plainText.substring(link.end)
        if (trailing.length > 2) return false
        return trailing.all { it.isWhitespace() || it == ')' || it == '.' || it == ']' }
    }

    private fun cleanSocialAuthorFragment(raw: String): String? {
        var s = raw.trim()
        while (s.isNotEmpty() && s.last() in SOCIAL_AUTHOR_TRAILING_SEPARATORS) {
            s = s.dropLast(1).trimEnd()
        }
        return s.takeIf { it.isNotEmpty() }?.let { capLabel(it, MAX_SOCIAL_AUTHOR_CHARS) }
    }

    private fun cleanSocialFooterMeta(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return null
        }
        if (trimmed.lowercase(Locale.US) in SOCIAL_VIEW_BOILERPLATE) return null
        return capLabel(trimmed, MAX_SOCIAL_FOOTER_CHARS)
    }

    private fun capLabel(raw: String, maxChars: Int): String {
        val collapsed = raw.replace(WHITESPACE_RUN, " ").trim()
        if (collapsed.length <= maxChars) return collapsed
        var cut = (maxChars - 1).coerceAtLeast(1)
        if (cut < collapsed.length &&
            Character.isHighSurrogate(collapsed[cut - 1]) &&
            Character.isLowSurrogate(collapsed[cut])
        ) {
            cut--
        }
        return collapsed.substring(0, cut).trimEnd() + "…"
    }

    fun joinRichTextParagraphs(paragraphs: List<RichText>, maxChars: Int): RichText? {
        val nonBlank = paragraphs.filter { !it.isBlank() }
        if (nonBlank.isEmpty() || maxChars <= 0) return null
        val sb = StringBuilder()
        val joinedSpans = ArrayList<InlineStyleSpan>()
        val joinedLinks = ArrayList<InlineLinkSpan>()

        for (p in nonBlank) {
            val needSep = sb.isNotEmpty()
            val sepLen = if (needSep) 2 else 0
            val availForText = maxChars - sb.length - sepLen
            if (availForText <= 0) break

            val raw = p.plainText
            var copyLen = minOf(raw.length, availForText)
            if (copyLen < raw.length &&
                copyLen > 0 &&
                Character.isHighSurrogate(raw[copyLen - 1]) &&
                Character.isLowSurrogate(raw[copyLen])
            ) {
                copyLen--
            }
            if (copyLen <= 0) break

            if (needSep) {
                sb.append("\n\n")
            }
            val offset = sb.length
            sb.append(raw, 0, copyLen)
            for (sp in p.spans) {
                val s = sp.start.coerceIn(0, copyLen)
                val e = sp.end.coerceIn(s, copyLen)
                if (e > s && joinedSpans.size < HtmlBlockParser.MAX_SPANS_PER_BLOCK) {
                    joinedSpans.add(sp.copy(start = offset + s, end = offset + e))
                }
            }
            for (lk in p.links) {
                val s = lk.start.coerceIn(0, copyLen)
                val e = lk.end.coerceIn(s, copyLen)
                if (e > s && joinedLinks.size < HtmlBlockParser.MAX_SPANS_PER_BLOCK) {
                    joinedLinks.add(InlineLinkSpan(offset + s, offset + e, lk.url))
                }
            }
            if (copyLen < raw.length) break
        }

        if (sb.isBlank()) return null
        return RichText(
            plainText = sb.toString(),
            spans = mergeAdjacentSpans(joinedSpans),
            links = mergeAdjacentLinks(joinedLinks),
        )
    }

    fun isSocialAvatarOrIconImage(
        attrs: Map<String, String>,
        src: String,
        attrW: Int,
        attrH: Int,
    ): Boolean {
        val lowerSrc = src.lowercase(Locale.US)
        if (SOCIAL_AVATAR_URL_MARKERS.any { lowerSrc.contains(it) }) return true
        val classes = splitClassTokens(attrs["class"])
        if (classes.any { it.contains("avatar") || it.contains("profile") }) return true
        if ((attrW in 1..MAX_SOCIAL_ICON_PX && attrH <= MAX_SOCIAL_ICON_PX) ||
            (attrH in 1..MAX_SOCIAL_ICON_PX && attrW <= MAX_SOCIAL_ICON_PX)
        ) {
            return true
        }
        return false
    }

    fun classifyYoutubeWrapperDiv(
        attrs: Map<String, String>,
        classes: Set<String>,
    ): DocBlock.EmbedBlock? {
        val videoId = decodeEmbedAttr(attrs["data-youtube-id"])
            ?: if ("youtube-player" in classes || "rll-youtube-player" in classes) {
                decodeEmbedAttr(attrs["data-id"])
            } else {
                null
            }
            ?: return null
        val title = (attrs["title"] ?: attrs["data-title"])?.let(HtmlEntities::decode)
            ?: attrs["aria-label"]?.let(HtmlEntities::decode)?.let(EmbedClassifier::cleanPlayLabel)
        return EmbedClassifier.classify("https://www.youtube.com/watch?v=$videoId", title, "iframe")
    }

    fun classifySubstackYoutubeWrapper(attrs: Map<String, String>): DocBlock.EmbedBlock? {
        val dataAttrs = attrs["data-attrs"]?.let(HtmlEntities::decode)?.takeIf { it.length <= MAX_DATA_ATTRS_CHARS }
            ?: return null
        return runCatching {
            val obj = parseJsonObjectOrNull(dataAttrs)
            val videoId = jsonString(obj, "videoId")
                ?: SUBSTACK_VIDEO_ID.find(dataAttrs)?.groupValues?.get(1)
                ?: return@runCatching null
            val title = jsonString(obj, "title")
                ?: extractJsonStringFallback(dataAttrs, "title")
            EmbedClassifier.classify("https://www.youtube.com/watch?v=$videoId", title, "iframe")
        }.getOrNull()
    }

    fun parseSubstackTweetWrapper(attrs: Map<String, String>): SubstackTweetCapture? {
        val dataAttrs = attrs["data-attrs"]?.let(HtmlEntities::decode)?.takeIf { it.length <= MAX_DATA_ATTRS_CHARS }
            ?: return null
        return runCatching {
            val obj = parseJsonObjectOrNull(dataAttrs)
            val directUrl = jsonString(obj, "url")
            val baseEmbed = directUrl?.let {
                EmbedClassifier.classify(it, null, "iframe")?.takeIf { e -> e.kind == EmbedKind.TWITTER }
            } ?: SUBSTACK_URL.findAll(dataAttrs).firstNotNullOfOrNull { match ->
                val raw = unescapeJsonString(match.groupValues[1])
                EmbedClassifier.classify(raw, null, "iframe")?.takeIf { it.kind == EmbedKind.TWITTER }
            } ?: return@runCatching null

            val name = (jsonString(obj, "name") ?: extractJsonStringFallback(dataAttrs, "name"))
                ?.trim()?.takeIf { it.isNotEmpty() }
            val rawScreen = (jsonString(obj, "screen_name")
                ?: jsonString(obj, "username")
                ?: jsonString(obj, "handle")
                ?: extractJsonStringFallback(dataAttrs, "screen_name"))
                ?.trim()?.removePrefix("@")?.takeIf { it.isNotEmpty() }
            val handle = rawScreen?.let { "@$it" }
            val authorLabel = when {
                name != null && handle != null -> {
                    if (name.equals(handle, ignoreCase = true)) {
                        handle
                    } else {
                        "$name ($handle)"
                    }
                }
                else -> name ?: handle
            }?.let { capLabel(it, MAX_SOCIAL_AUTHOR_CHARS) }

            val rawFullText = jsonString(obj, "full_text") ?: extractJsonStringFallback(dataAttrs, "full_text")
            val fullText = rawFullText
                ?.replace("\r\n", "\n")
                ?.replace('\r', '\n')
                ?.let(HtmlEntities::decode)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

            val footerMeta = (jsonString(obj, "date") ?: extractJsonStringFallback(dataAttrs, "date"))
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { capLabel(it, MAX_SOCIAL_FOOTER_CHARS) }

            val photoThumb = extractSubstackPhotosThumb(obj)

            SubstackTweetCapture(
                divDepth = 1,
                baseEmbed = baseEmbed,
                authorLabel = authorLabel,
                rawName = name,
                rawHandle = handle,
                fullText = fullText,
                footerMeta = footerMeta,
                photoThumb = photoThumb,
            )
        }.getOrNull()
    }

    private fun extractSubstackPhotosThumb(obj: JsonObject?): String? {
        val photos = obj?.get("photos") as? JsonArray ?: return null
        for (el in photos) {
            val candidate = when (el) {
                is JsonObject -> jsonString(el, "url") ?: jsonString(el, "src")
                is JsonPrimitive -> el.takeIf { it.isString }?.contentOrNull
                else -> null
            } ?: continue
            val resolved = resolveExternalHttpUrl(candidate) ?: continue
            if (!isSocialAvatarOrIconImage(emptyMap(), resolved, 0, 0)) {
                return resolved
            }
        }
        return null
    }

    fun buildSubstackTweetBody(capture: SubstackTweetCapture): RichText? {
        val chromeLines = HashSet<String>().apply {
            capture.authorLabel?.lowercase(Locale.US)?.let(::add)
            capture.rawName?.lowercase(Locale.US)?.let(::add)
            capture.rawHandle?.lowercase(Locale.US)?.let(::add)
            if (capture.rawName != null && capture.rawHandle != null) {
                add("${capture.rawName} ${capture.rawHandle}".lowercase(Locale.US))
                add("${capture.rawName} (${capture.rawHandle})".lowercase(Locale.US))
            }
            capture.footerMeta?.lowercase(Locale.US)?.let(::add)
        }
        val filtered = capture.items.filter { item ->
            val trimmed = item.text.plainText.trim()
            if (trimmed.isEmpty()) return@filter false
            val lower = trimmed.lowercase(Locale.US)
            lower !in chromeLines && lower !in SOCIAL_VIEW_BOILERPLATE
        }
        val paragraphItems = filtered.filter { it.isParagraphTag }.map { it.text }
        if (paragraphItems.isNotEmpty()) {
            return joinRichTextParagraphs(paragraphItems, MAX_SOCIAL_BODY_CHARS)
        }
        if (!capture.fullText.isNullOrBlank()) {
            return joinRichTextParagraphs(listOf(RichText.plain(capture.fullText)), MAX_SOCIAL_BODY_CHARS)
        }
        if (filtered.isNotEmpty()) {
            return joinRichTextParagraphs(filtered.map { it.text }, MAX_SOCIAL_BODY_CHARS)
        }
        return null
    }

    private fun parseJsonObjectOrNull(raw: String): JsonObject? =
        runCatching { LENIENT_JSON.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun jsonString(obj: JsonObject?, key: String): String? {
        val prim = obj?.get(key) as? JsonPrimitive ?: return null
        return if (prim.isString) prim.contentOrNull else null
    }

    private fun extractJsonStringFallback(json: String, key: String): String? {
        val keyRegex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val raw = keyRegex.find(json)?.groupValues?.get(1) ?: return null
        return unescapeJsonString(raw)
    }

    private fun unescapeJsonString(raw: String): String {
        if (!raw.contains('\\')) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '"' -> { out.append('"'); i += 2 }
                    '\\' -> { out.append('\\'); i += 2 }
                    '/' -> { out.append('/'); i += 2 }
                    'n' -> { out.append('\n'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'b' -> { out.append('\b'); i += 2 }
                    'f' -> { out.append('\u000C'); i += 2 }
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                out.append(code.toChar())
                                i += 6
                            } else {
                                out.append(next)
                                i += 2
                            }
                        } else {
                            out.append(next)
                            i += 2
                        }
                    }
                    else -> { out.append(next); i += 2 }
                }
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }
}
