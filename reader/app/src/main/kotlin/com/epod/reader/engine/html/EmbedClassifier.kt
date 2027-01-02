package com.epod.reader.engine.html

import com.epod.reader.backends.common.resolveExternalHttpUrl
import java.net.URI
import java.util.Locale
import com.epod.reader.engine.model.DocBlock
import com.epod.reader.engine.model.EmbedKind

data class SocialPermalink(
    val kind: EmbedKind,
    val url: String,
    val providerLabel: String,
    val displayUrl: String,
    val inferredHandle: String? = null,
)

/**
 * Pure classifier turning `<iframe>` / `<video>` / `<audio>` / social embed sources into
 * [DocBlock.EmbedBlock] cards and canonical [SocialPermalink]s.
 *
 * Security: only absolute `http`/`https` URLs with a non-empty host survive (protocol-relative `//host`
 * is upgraded to `https:`); `javascript:`, `data:`, `file:`, `about:`, `intent:`, relative and blank
 * sources are rejected. Callers must pass entity-decoded attribute values.
 */
object EmbedClassifier {
    const val MAX_URL_LENGTH = 2048
    const val MAX_TITLE_LENGTH = 160
    const val MAX_DISPLAY_URL_LENGTH = 48

    private val YOUTUBE_HOSTS = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com",
        "youtube-nocookie.com", "www.youtube-nocookie.com",
    )
    private val TWITTER_HOSTS = setOf(
        "twitter.com", "www.twitter.com", "mobile.twitter.com", "x.com", "www.x.com",
    )
    private val TWITTER_NON_USER_PATH_SEGMENTS = setOf("i", "intent", "share")
    private val BLUESKY_HOSTS = setOf("bsky.app", "www.bsky.app", "embed.bsky.app")
    private val INSTAGRAM_HOSTS = setOf("instagram.com", "www.instagram.com", "m.instagram.com")
    private val INSTAGRAM_POST_SEGMENTS = setOf("p", "reel", "reels", "tv")
    private val THREADS_HOSTS = setOf("threads.net", "www.threads.net", "threads.com", "www.threads.com")
    private val TIKTOK_HOSTS = setOf("tiktok.com", "www.tiktok.com", "m.tiktok.com", "vm.tiktok.com")
    private val REDDIT_HOSTS = setOf(
        "reddit.com", "www.reddit.com", "old.reddit.com", "np.reddit.com", "new.reddit.com", "embed.reddit.com",
    )
    private val VIMEO_HOSTS = setOf("vimeo.com", "www.vimeo.com")
    private val SPOTIFY_TYPES = setOf("track", "album", "playlist", "episode", "show", "artist")
    private val TRACKING_HOST_FRAGMENTS = listOf("doubleclick", "googletagmanager", "googlesyndication")
    private val DEFAULT_TRACKING_QUERY_PARAMS = setOf(
        "ref_src", "igsh", "igshid", "ig_rid", "fbclid", "gclid", "mc_cid", "mc_eid",
    )
    private val THREADS_STRIP_PARAMS = setOf("xmt", "slof")
    private val TIKTOK_STRIP_PARAMS = setOf("is_from_webapp", "sender_device", "refer", "_r", "_t")
    private val REDDIT_STRIP_PARAMS = setOf("share_id", "rdt", "ref")
    private val BOILERPLATE_TITLES = setOf(
        "youtube video player", "youtube player", "embedded content", "iframe", "spotify embed",
        "spotify embed player", "x post", "twitter tweet", "vimeo player", "video player", "audio player",
    )

    private val YOUTUBE_ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val DIGITS_ID = Regex("^[0-9]{1,20}$")
    private val MASTODON_ID = Regex("^[0-9]{1,24}$")
    private val TWITTER_HANDLE = Regex("^[A-Za-z0-9_]{1,30}$")
    private val SPOTIFY_ID = Regex("^[A-Za-z0-9]{1,64}$")
    private val WHITESPACE_RUN = Regex("\\s+")
    private val PLAY_LABEL_PREFIX = Regex("^play(?::\\s*|\\s+)", RegexOption.IGNORE_CASE)

    fun classify(
        rawSrc: String,
        titleAttr: String?,
        tag: String,
        widthAttr: String? = null,
        heightAttr: String? = null,
    ): DocBlock.EmbedBlock? {
        if (isTrackingPixelSize(widthAttr) || isTrackingPixelSize(heightAttr)) return null
        val uri = normalizeUri(rawSrc) ?: return null
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return null
        val path = uri.rawPath.orEmpty()
        if (isBlockedTrackingTarget(host, path)) return null
        val title = cleanTitle(titleAttr)
        val segments = path.split('/').filter { it.isNotEmpty() }

        // YouTube
        if (host in YOUTUBE_HOSTS || host == "youtu.be" || host == "www.youtu.be") {
            val id = extractYoutubeId(host.removePrefix("www."), segments, uri.rawQuery)
                ?.takeIf { YOUTUBE_ID.matches(it) }
                ?: return null
            val url = "https://www.youtube.com/watch?v=$id"
            return DocBlock.EmbedBlock(
                kind = EmbedKind.YOUTUBE,
                url = url,
                title = title,
                providerLabel = "YouTube",
                displayUrl = ellipsizeDisplay("youtube.com/watch?v=$id"),
                thumbnailSrc = "https://i.ytimg.com/vi/$id/hqdefault.jpg",
            )
        }

        // X / Twitter
        val tweetId = when {
            (host == "platform.twitter.com" || host == "platform.x.com") && segments.contains("embed") -> {
                queryParam(uri.rawQuery, "id")
            }
            host in TWITTER_HOSTS -> {
                val statusIdx = segments.indexOfFirst { it == "status" || it == "statuses" }
                if (statusIdx >= 1) segments.getOrNull(statusIdx + 1) else null
            }
            else -> null
        }?.takeIf { DIGITS_ID.matches(it) }
        if (tweetId != null) {
            return DocBlock.EmbedBlock(
                kind = EmbedKind.TWITTER,
                url = "https://x.com/i/status/$tweetId",
                title = title,
                providerLabel = "X",
                displayUrl = ellipsizeDisplay("x.com/i/status/$tweetId"),
            )
        }

        // Vimeo
        val vimeoId = when {
            host == "player.vimeo.com" && segments.firstOrNull() == "video" -> segments.getOrNull(1)
            host in VIMEO_HOSTS -> segments.firstOrNull()
            else -> null
        }?.takeIf { DIGITS_ID.matches(it) }
        if (vimeoId != null) {
            return DocBlock.EmbedBlock(
                kind = EmbedKind.VIMEO,
                url = "https://vimeo.com/$vimeoId",
                title = title,
                providerLabel = "Vimeo",
                displayUrl = ellipsizeDisplay("vimeo.com/$vimeoId"),
            )
        }

        // Spotify
        if (host == "open.spotify.com") {
            val rest = if (segments.firstOrNull() == "embed") segments.drop(1) else segments
            val type = rest.getOrNull(0)
            val id = rest.getOrNull(1)
            if (type != null && type in SPOTIFY_TYPES && id != null && SPOTIFY_ID.matches(id)) {
                return DocBlock.EmbedBlock(
                    kind = EmbedKind.SPOTIFY,
                    url = "https://open.spotify.com/$type/$id",
                    title = title,
                    providerLabel = "Spotify",
                    displayUrl = ellipsizeDisplay("open.spotify.com/$type/$id"),
                )
            }
        }

        val bareHost = host.removePrefix("www.")
        val (kind, label) = when (tag.lowercase(Locale.US)) {
            "video" -> EmbedKind.VIDEO to "Video"
            "audio" -> EmbedKind.AUDIO to "Audio"
            else -> EmbedKind.GENERIC to bareHost
        }
        val displayPath = path.trimEnd('/')
        return DocBlock.EmbedBlock(
            kind = kind,
            url = uri.toASCIIString(),
            title = title,
            providerLabel = label,
            displayUrl = ellipsizeDisplay(bareHost + displayPath),
        )
    }

    /**
     * Validates and canonicalizes a social-post permalink URL for offline social embed cards.
     * Returns null when [rawUrl] fails strict http(s)/authority/port validation, hits a tracking
     * host, or does not match a known social platform while [expectedKind] is null.
     */
    fun canonicalizeSocialPermalink(
        rawUrl: String?,
        expectedKind: EmbedKind?,
        fallbackProviderLabel: String = "",
    ): SocialPermalink? {
        val resolved = resolveExternalHttpUrl(rawUrl) ?: return null
        val uri = normalizeUri(resolved) ?: return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        val path = uri.rawPath.orEmpty()
        if (isBlockedTrackingTarget(host, path)) return null

        val segments = path.split('/').filter { it.isNotEmpty() }
        val bareHost = host.removePrefix("www.")

        // X / Twitter
        if (host in TWITTER_HOSTS) {
            val statusIdx = segments.indexOfFirst { it == "status" || it == "statuses" }
            val id = if (statusIdx >= 1) segments.getOrNull(statusIdx + 1)?.takeIf { DIGITS_ID.matches(it) } else null
            if (id != null) {
                val rawHandle = segments[statusIdx - 1]
                val lowerHandle = rawHandle.lowercase(Locale.US)
                val keepHandle = lowerHandle !in TWITTER_NON_USER_PATH_SEGMENTS && TWITTER_HANDLE.matches(rawHandle)
                val canonicalPath = if (keepHandle) "/$rawHandle/status/$id" else "/i/status/$id"
                return SocialPermalink(
                    kind = EmbedKind.TWITTER,
                    url = "https://x.com$canonicalPath",
                    providerLabel = "X",
                    displayUrl = ellipsizeDisplay("x.com$canonicalPath"),
                    inferredHandle = if (keepHandle) "@$rawHandle" else null,
                )
            }
        } else if ((host == "platform.twitter.com" || host == "platform.x.com") && segments.contains("embed")) {
            val id = queryParam(uri.rawQuery, "id")?.takeIf { DIGITS_ID.matches(it) }
            if (id != null) {
                return SocialPermalink(
                    kind = EmbedKind.TWITTER,
                    url = "https://x.com/i/status/$id",
                    providerLabel = "X",
                    displayUrl = ellipsizeDisplay("x.com/i/status/$id"),
                    inferredHandle = null,
                )
            }
        }

        // Bluesky
        if (host in BLUESKY_HOSTS) {
            val isPost = segments.size >= 4 &&
                segments[0] == "profile" &&
                segments[1].isNotEmpty() &&
                segments[2] == "post" &&
                segments[3].isNotEmpty()
            val cleanPath = if (isPost) "/profile/${segments[1]}/post/${segments[3]}" else path.trimEnd('/')
            val cleanQuery = stripTrackingQueryParams(uri.rawQuery)
            val cleanUrl = buildCleanHttpUrl(scheme, uri.rawUserInfo, "bsky.app", uri.port, cleanPath, cleanQuery)
                ?: return null
            val handle = if (isPost && !segments[1].startsWith("did:", ignoreCase = true)) {
                "@${segments[1].removePrefix("@")}"
            } else {
                null
            }
            return SocialPermalink(
                kind = EmbedKind.SOCIAL,
                url = cleanUrl,
                providerLabel = "Bluesky",
                displayUrl = ellipsizeDisplay("bsky.app$cleanPath"),
                inferredHandle = handle,
            )
        }

        // Instagram
        if (host in INSTAGRAM_HOSTS) {
            val (cleanPath, handle) = when {
                segments.size >= 2 && segments[0] in INSTAGRAM_POST_SEGMENTS && segments[1].isNotEmpty() -> {
                    "/${segments[0]}/${segments[1]}" to null
                }
                segments.size >= 3 && segments[1] in INSTAGRAM_POST_SEGMENTS && segments[2].isNotEmpty() -> {
                    "/${segments[0]}/${segments[1]}/${segments[2]}" to "@${segments[0].removePrefix("@")}"
                }
                else -> path.trimEnd('/') to null
            }
            val cleanQuery = stripTrackingQueryParams(uri.rawQuery)
            val cleanUrl = buildCleanHttpUrl(scheme, uri.rawUserInfo, host, uri.port, cleanPath, cleanQuery)
                ?: return null
            return SocialPermalink(
                kind = EmbedKind.SOCIAL,
                url = cleanUrl,
                providerLabel = "Instagram",
                displayUrl = ellipsizeDisplay(bareHost + cleanPath),
                inferredHandle = handle,
            )
        }

        // Threads
        if (host in THREADS_HOSTS) {
            val isPost = segments.size >= 3 &&
                segments[0].startsWith("@") &&
                segments[0].length > 1 &&
                segments[1] == "post" &&
                segments[2].isNotEmpty()
            val cleanPath = if (isPost) "/${segments[0]}/post/${segments[2]}" else path.trimEnd('/')
            val cleanQuery = stripTrackingQueryParams(uri.rawQuery, THREADS_STRIP_PARAMS)
            val cleanUrl = buildCleanHttpUrl(scheme, uri.rawUserInfo, host, uri.port, cleanPath, cleanQuery)
                ?: return null
            return SocialPermalink(
                kind = EmbedKind.SOCIAL,
                url = cleanUrl,
                providerLabel = "Threads",
                displayUrl = ellipsizeDisplay(bareHost + cleanPath),
                inferredHandle = if (isPost) segments[0] else null,
            )
        }

        // TikTok
        if (host in TIKTOK_HOSTS) {
            val isPost = segments.size >= 3 &&
                segments[0].startsWith("@") &&
                segments[0].length > 1 &&
                (segments[1] == "video" || segments[1] == "photo") &&
                segments[2].isNotEmpty()
            val cleanPath = if (isPost) "/${segments[0]}/${segments[1]}/${segments[2]}" else path.trimEnd('/')
            val cleanQuery = stripTrackingQueryParams(uri.rawQuery, TIKTOK_STRIP_PARAMS)
            val cleanUrl = buildCleanHttpUrl(scheme, uri.rawUserInfo, host, uri.port, cleanPath, cleanQuery)
                ?: return null
            return SocialPermalink(
                kind = EmbedKind.SOCIAL,
                url = cleanUrl,
                providerLabel = "TikTok",
                displayUrl = ellipsizeDisplay(bareHost + cleanPath),
                inferredHandle = if (isPost) segments[0] else null,
            )
        }

        // Reddit
        if (host in REDDIT_HOSTS) {
            val cleanSegs = if (segments.lastOrNull() == "embed" && segments.size >= 2) {
                segments.dropLast(1)
            } else {
                segments
            }
            val cleanPath = if (cleanSegs.isEmpty()) "" else "/" + cleanSegs.joinToString("/")
            val cleanQuery = stripTrackingQueryParams(uri.rawQuery, REDDIT_STRIP_PARAMS)
            val cleanHost = if (host == "embed.reddit.com") "www.reddit.com" else host
            val cleanBare = cleanHost.removePrefix("www.")
            val cleanUrl = buildCleanHttpUrl(scheme, uri.rawUserInfo, cleanHost, uri.port, cleanPath, cleanQuery)
                ?: return null
            val inferred = if (cleanSegs.size >= 2 && cleanSegs[0] == "r") "r/${cleanSegs[1]}" else null
            return SocialPermalink(
                kind = EmbedKind.SOCIAL,
                url = cleanUrl,
                providerLabel = "Reddit",
                displayUrl = ellipsizeDisplay(cleanBare + cleanPath),
                inferredHandle = inferred,
            )
        }

        // Mastodon / ActivityPub federated status URLs
        val isAtStatus = (segments.size == 2 || (segments.size == 3 && segments[2] == "embed")) &&
            segments[0].startsWith("@") &&
            segments[0].length > 1 &&
            MASTODON_ID.matches(segments[1])
        val isUsersStatus = (segments.size == 4 || (segments.size == 5 && segments[4] == "embed")) &&
            segments[0] == "users" &&
            segments[1].isNotEmpty() &&
            segments[2] == "statuses" &&
            MASTODON_ID.matches(segments[3])
        if (isAtStatus || isUsersStatus) {
            val (cleanPath, handle) = if (isAtStatus) {
                "/${segments[0]}/${segments[1]}" to segments[0]
            } else {
                "/users/${segments[1]}/statuses/${segments[3]}" to "@${segments[1].removePrefix("@")}"
            }
            val cleanQuery = stripTrackingQueryParams(uri.rawQuery)
            val cleanUrl = buildCleanHttpUrl(scheme, uri.rawUserInfo, host, uri.port, cleanPath, cleanQuery)
                ?: return null
            return SocialPermalink(
                kind = EmbedKind.SOCIAL,
                url = cleanUrl,
                providerLabel = "Mastodon",
                displayUrl = ellipsizeDisplay(bareHost + cleanPath),
                inferredHandle = handle,
            )
        }

        if (expectedKind != null) {
            val cleanSegs = if (fallbackProviderLabel == "Mastodon" &&
                segments.lastOrNull() == "embed" &&
                segments.size >= 2
            ) {
                segments.dropLast(1)
            } else {
                segments
            }
            val cleanPath = if (cleanSegs.isEmpty()) "" else "/" + cleanSegs.joinToString("/")
            val cleanQuery = stripTrackingQueryParams(uri.rawQuery)
            val cleanUrl = buildCleanHttpUrl(scheme, uri.rawUserInfo, host, uri.port, cleanPath, cleanQuery)
                ?: return null
            val label = fallbackProviderLabel.trim().ifEmpty { bareHost }
            return SocialPermalink(
                kind = expectedKind,
                url = cleanUrl,
                providerLabel = label,
                displayUrl = ellipsizeDisplay(bareHost + cleanPath),
                inferredHandle = null,
            )
        }

        return null
    }

    /** Cleans `<lite-youtube>` / `<lite-vimeo>` `playlabel` attributes into card titles. */
    fun cleanPlayLabel(rawLabel: String?): String? {
        val collapsed = rawLabel?.replace(WHITESPACE_RUN, " ")?.trim().orEmpty()
        if (collapsed.isEmpty() ||
            collapsed.equals("play", ignoreCase = true) ||
            collapsed.equals("play:", ignoreCase = true) ||
            collapsed.equals("play video", ignoreCase = true)
        ) {
            return null
        }
        val stripped = collapsed.replaceFirst(PLAY_LABEL_PREFIX, "").trim()
        if (stripped.isEmpty() ||
            stripped.equals("play", ignoreCase = true) ||
            stripped.equals("play video", ignoreCase = true) ||
            stripped.equals("video", ignoreCase = true)
        ) {
            return null
        }
        return cleanTitle(stripped)
    }

    /** Returns a validated absolute http(s) [URI] with non-empty host, or null. */
    fun normalizeUri(rawSrc: String?): URI? {
        val trimmed = rawSrc?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        val absolute = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
        val schemeEnd = absolute.indexOf(':')
        if (schemeEnd <= 0) return null
        val scheme = absolute.substring(0, schemeEnd).lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return null
        val sanitized = absolute.replace(" ", "%20").replace("|", "%7C")
        val uri = runCatching { URI(sanitized) }.getOrNull() ?: return null
        if (uri.isOpaque) return null
        val uriScheme = uri.scheme?.lowercase(Locale.US)
        if (uriScheme != "http" && uriScheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        return uri
    }

    fun cleanTitle(titleAttr: String?): String? {
        val collapsed = titleAttr?.replace(WHITESPACE_RUN, " ")?.trim().orEmpty()
        if (collapsed.isEmpty() || collapsed.lowercase(Locale.US) in BOILERPLATE_TITLES) return null
        return if (collapsed.length > MAX_TITLE_LENGTH) {
            collapsed.take(MAX_TITLE_LENGTH - 1).trimEnd() + "…"
        } else {
            collapsed
        }
    }

    fun ellipsizeDisplay(raw: String): String =
        if (raw.length > MAX_DISPLAY_URL_LENGTH) raw.take(MAX_DISPLAY_URL_LENGTH - 1) + "…" else raw

    private fun isBlockedTrackingTarget(host: String, path: String): Boolean {
        if (TRACKING_HOST_FRAGMENTS.any { host.contains(it) }) return true
        return (host == "facebook.com" || host.endsWith(".facebook.com")) &&
            (path == "/tr" || path.startsWith("/tr/"))
    }

    private fun stripTrackingQueryParams(
        rawQuery: String?,
        extraStripKeys: Set<String> = emptySet(),
    ): String? {
        if (rawQuery.isNullOrEmpty()) return null
        val kept = ArrayList<String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = (if (eq >= 0) pair.substring(0, eq) else pair).lowercase(Locale.US)
            if (key.isEmpty()) continue
            if (key.startsWith("utm_") ||
                key in DEFAULT_TRACKING_QUERY_PARAMS ||
                key in extraStripKeys
            ) {
                continue
            }
            kept.add(pair)
        }
        return if (kept.isEmpty()) null else kept.joinToString("&")
    }

    private fun buildCleanHttpUrl(
        scheme: String,
        rawUserInfo: String?,
        host: String,
        port: Int,
        cleanPath: String,
        cleanQuery: String?,
    ): String? {
        val userPrefix = rawUserInfo?.takeIf { it.isNotEmpty() }?.let { "$it@" }.orEmpty()
        val hostPart = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        val portPart = if (port != -1) ":$port" else ""
        val queryPart = cleanQuery?.let { "?$it" }.orEmpty()
        val candidate = "$scheme://$userPrefix$hostPart$portPart$cleanPath$queryPart"
        if (candidate.length > MAX_URL_LENGTH) return null
        return candidate.takeIf { normalizeUri(it) != null }
    }

    private fun isTrackingPixelSize(attr: String?): Boolean {
        if (attr.isNullOrBlank() || attr.contains('%')) return false
        val digits = attr.trim().takeWhile { it.isDigit() }
        val px = digits.toIntOrNull() ?: return false
        return px <= 2
    }

    private fun extractYoutubeId(host: String, segments: List<String>, rawQuery: String?): String? {
        if (host == "youtu.be") return segments.firstOrNull()
        val first = segments.firstOrNull() ?: return null
        return when (first) {
            "embed", "shorts", "v", "live" -> segments.getOrNull(1)
            "watch" -> queryParam(rawQuery, "v")
            else -> null
        }
    }

    private fun queryParam(rawQuery: String?, key: String): String? {
        if (rawQuery.isNullOrEmpty()) return null
        for (pair in rawQuery.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == key) return pair.substring(eq + 1)
        }
        return null
    }
}
