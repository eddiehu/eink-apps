package com.epod.reader.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbedClassifierTest {

    @Test
    fun classify_youtubeVariantsCanonicalizeToWatchUrlWithThumbnailAndRejectBadIds() {
        val id = "dQw4w9WgXcQ"
        val variants = listOf(
            "https://www.youtube.com/embed/$id?rel=0",
            "https://www.youtube-nocookie.com/embed/$id",
            "https://youtube.com/shorts/$id",
            "https://www.youtube.com/live/$id",
            "https://m.youtube.com/watch?feature=share&v=$id",
            "https://youtu.be/$id",
            "https://www.youtu.be/$id",
            "//www.youtube.com/embed/$id",
        )
        for (src in variants) {
            val card = EmbedClassifier.classify(src, "Never Gonna Give You Up", "iframe")
            requireNotNull(card) { "Expected YouTube card for $src" }
            assertEquals(EmbedKind.YOUTUBE, card.kind)
            assertEquals("https://www.youtube.com/watch?v=$id", card.url)
            assertEquals("https://i.ytimg.com/vi/$id/hqdefault.jpg", card.thumbnailSrc)
            assertEquals("YouTube", card.providerLabel)
            assertEquals("Never Gonna Give You Up", card.title)
            assertEquals("youtube.com/watch?v=$id", card.displayUrl)
        }
        assertNull(EmbedClassifier.classify("https://www.youtube.com/embed/dQw4w9WgXc", null, "iframe"))
        assertNull(EmbedClassifier.classify("https://www.youtube.com/embed/dQw4w9WgX\$Q", null, "iframe"))
        assertNull(EmbedClassifier.classify("https://www.youtube.com/watch?v=", null, "iframe"))
    }

    @Test
    fun classify_twitterVimeoSpotifyAndGenericHostLabels() {
        val tweet = EmbedClassifier.classify(
            "https://platform.twitter.com/embed/Tweet.html?dnt=true&id=1234567890123",
            "X Post",
            "iframe",
        )!!
        assertEquals(EmbedKind.TWITTER, tweet.kind)
        assertEquals("https://x.com/i/status/1234567890123", tweet.url)
        assertEquals("X", tweet.providerLabel)
        assertNull("Boilerplate title must be nulled", tweet.title)
        assertNull(tweet.thumbnailSrc)
        val statusUrl = EmbedClassifier.classify("https://twitter.com/jack/status/20", null, "iframe")!!
        assertEquals("https://x.com/i/status/20", statusUrl.url)
        val xStatusUrl = EmbedClassifier.classify("https://x.com/jack/status/42", null, "iframe")!!
        assertEquals(EmbedKind.TWITTER, xStatusUrl.kind)
        assertEquals("https://x.com/i/status/42", xStatusUrl.url)

        val vimeo = EmbedClassifier.classify("https://player.vimeo.com/video/76979871?h=abc", null, "iframe")!!
        assertEquals(EmbedKind.VIMEO, vimeo.kind)
        assertEquals("https://vimeo.com/76979871", vimeo.url)
        assertEquals("Vimeo", vimeo.providerLabel)
        assertNull(vimeo.thumbnailSrc)
        val vimeoDirect = EmbedClassifier.classify("https://vimeo.com/76979871", null, "iframe")!!
        assertEquals("https://vimeo.com/76979871", vimeoDirect.url)

        val spotify = EmbedClassifier.classify(
            "https://open.spotify.com/embed/episode/4rOoJ6Egrf8K2IrywzwOMk?utm_source=generator",
            "Spotify Embed: Episode",
            "iframe",
        )!!
        assertEquals(EmbedKind.SPOTIFY, spotify.kind)
        assertEquals("https://open.spotify.com/episode/4rOoJ6Egrf8K2IrywzwOMk", spotify.url)
        assertEquals("Spotify", spotify.providerLabel)
        assertEquals("Spotify Embed: Episode", spotify.title)

        val generic = EmbedClassifier.classify("https://www.datawrapper.de/_/AbC12/", "Chart", "iframe")!!
        assertEquals(EmbedKind.GENERIC, generic.kind)
        assertEquals("datawrapper.de", generic.providerLabel)
        assertEquals("datawrapper.de/_/AbC12", generic.displayUrl)
        assertEquals("https://www.datawrapper.de/_/AbC12/", generic.url)

        val video = EmbedClassifier.classify("https://cdn.example.com/clip.mp4", null, "video")!!
        assertEquals(EmbedKind.VIDEO, video.kind)
        assertEquals("Video", video.providerLabel)
        val audio = EmbedClassifier.classify("http://cdn.example.com/ep.mp3", null, "audio")!!
        assertEquals(EmbedKind.AUDIO, audio.kind)
        assertEquals("Audio", audio.providerLabel)
    }

    @Test
    fun classify_rejectsUnsafeSchemesRelativeBlankAndTrackingFrames() {
        val rejected = listOf(
            "javascript:alert(1)",
            "JavaScript:alert(1)",
            "data:text/html;base64,PHNjcmlwdD4=",
            "file:///etc/passwd",
            "about:blank",
            "intent://scan/#Intent;scheme=zxing;end",
            "/relative/embed",
            "embed/frame.html",
            "",
            "   ",
            "https://",
            "https://googleads.g.doubleclick.net/pagead/ads",
            "https://www.googletagmanager.com/ns.html?id=GTM-1",
            "https://www.facebook.com/tr?id=1&ev=PageView",
            "https://example.com/" + "a".repeat(EmbedClassifier.MAX_URL_LENGTH),
        )
        for (src in rejected) {
            assertNull("Expected rejection for '$src'", EmbedClassifier.classify(src, null, "iframe"))
        }
        assertNull(EmbedClassifier.classify("https://track.example.com/p", null, "iframe", widthAttr = "1", heightAttr = "1"))
        assertNull(EmbedClassifier.classify("https://track.example.com/p", null, "iframe", widthAttr = "0", heightAttr = "400"))
        // Percent dimensions are not tracking pixels
        assertTrue(EmbedClassifier.classify("https://ok.example.com/p", null, "iframe", widthAttr = "100%", heightAttr = "1%") != null)
    }

    @Test
    fun classify_capsLongTitlesNullsBoilerplateAndEllipsizesDisplayUrl() {
        val longTitle = "  Word ".repeat(60)
        val card = EmbedClassifier.classify(
            "https://embed.example.org/some/really/long/path/segment/that/keeps/going/forever",
            longTitle,
            "iframe",
        )!!
        val title = card.title!!
        assertEquals(EmbedClassifier.MAX_TITLE_LENGTH, title.length)
        assertTrue(title.endsWith("…"))
        assertTrue(card.displayUrl.length <= EmbedClassifier.MAX_DISPLAY_URL_LENGTH)
        assertTrue(card.displayUrl.endsWith("…"))
        assertTrue(card.displayUrl.startsWith("embed.example.org/some/really"))

        for (boiler in listOf("YouTube video player", "Embedded content", "iframe", "Twitter Tweet", "  ")) {
            assertNull(EmbedClassifier.cleanTitle(boiler))
        }
        assertEquals("Real title", EmbedClassifier.cleanTitle("  Real\n  title "))
    }
}
