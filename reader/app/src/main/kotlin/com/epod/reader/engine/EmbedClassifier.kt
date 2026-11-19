package com.epod.reader.engine

import java.net.URI

/**
 * Pure classifier turning `<iframe>` / `<video>` / `<audio>` sources into [DocBlock.EmbedBlock] cards.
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
    private val VIMEO_HOSTS = setOf("vimeo.com", "www.vimeo.com")
    private val SPOTIFY_TYPES = setOf("track", "album", "playlist", "episode", "show", "artist")
    private val TRACKING_HOST_FRAGMENTS = listOf("doubleclick", "googletagmanager", "googlesyndication")
    private val BOILERPLATE_TITLES = setOf(
        "youtube video player", "youtube player", "embedded content", "iframe", "spotify embed",
        "spotify embed player", "x post", "twitter tweet", "vimeo player", "video player", "audio player",
    )

    private val YOUTUBE_ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val DIGITS_ID = Regex("^[0-9]{1,20}$")
    private val SPOTIFY_ID = Regex("^[A-Za-z0-9]{1,64}$")
    private val WHITESPACE_RUN = Regex("\\s+")

    fun classify(
        rawSrc: String,
        titleAttr: String?,
        tag: String,
        widthAttr: String? = null,
        heightAttr: String? = null,
    ): DocBlock.EmbedBlock? {
        if (isTrackingPixelSize(widthAttr) || isTrackingPixelSize(heightAttr)) return null
        val uri = normalizeUri(rawSrc) ?: return null
        val host = uri.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return null
        val path = uri.rawPath.orEmpty()
        if (TRACKING_HOST_FRAGMENTS.any { host.contains(it) }) return null
        if ((host == "facebook.com" || host.endsWith(".facebook.com")) && (path == "/tr" || path.startsWith("/tr/"))) {
            return null
        }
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
        val (kind, label) = when (tag.lowercase()) {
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

    /** Returns a validated absolute http(s) [URI] with non-empty host, or null. */
    fun normalizeUri(rawSrc: String?): URI? {
        val trimmed = rawSrc?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
        val absolute = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
        val schemeEnd = absolute.indexOf(':')
        if (schemeEnd <= 0) return null
        val scheme = absolute.substring(0, schemeEnd).lowercase()
        if (scheme != "http" && scheme != "https") return null
        val sanitized = absolute.replace(" ", "%20").replace("|", "%7C")
        val uri = runCatching { URI(sanitized) }.getOrNull() ?: return null
        if (uri.isOpaque) return null
        val uriScheme = uri.scheme?.lowercase()
        if (uriScheme != "http" && uriScheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }

    fun cleanTitle(titleAttr: String?): String? {
        val collapsed = titleAttr?.replace(WHITESPACE_RUN, " ")?.trim().orEmpty()
        if (collapsed.isEmpty() || collapsed.lowercase() in BOILERPLATE_TITLES) return null
        return if (collapsed.length > MAX_TITLE_LENGTH) {
            collapsed.take(MAX_TITLE_LENGTH - 1).trimEnd() + "…"
        } else {
            collapsed
        }
    }

    fun ellipsizeDisplay(raw: String): String =
        if (raw.length > MAX_DISPLAY_URL_LENGTH) raw.take(MAX_DISPLAY_URL_LENGTH - 1) + "…" else raw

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
