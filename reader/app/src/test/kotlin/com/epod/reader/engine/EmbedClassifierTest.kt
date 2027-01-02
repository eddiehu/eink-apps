package com.epod.reader.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.engine.html.EmbedClassifier
import com.epod.reader.engine.model.EmbedKind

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

    @Test
    fun canonicalizeSocialPermalink_supportsAllPlatformsStripsTrackingAndRejectsInvalidUrls() {
        // X / Twitter preserves valid handles and falls back to /i/ for reserved paths
        val xJack = EmbedClassifier.canonicalizeSocialPermalink(
            "https://twitter.com/jack/status/20?ref_src=twsrc%5Etfw&s=20",
            expectedKind = EmbedKind.TWITTER,
            fallbackProviderLabel = "X",
        )!!
        assertEquals(EmbedKind.TWITTER, xJack.kind)
        assertEquals("https://x.com/jack/status/20", xJack.url)
        assertEquals("X", xJack.providerLabel)
        assertEquals("x.com/jack/status/20", xJack.displayUrl)
        assertEquals("@jack", xJack.inferredHandle)

        val xI = EmbedClassifier.canonicalizeSocialPermalink("https://x.com/i/status/42?s=20", null)!!
        assertEquals("https://x.com/i/status/42", xI.url)
        assertNull(xI.inferredHandle)

        val xIntent = EmbedClassifier.canonicalizeSocialPermalink("https://twitter.com/intent/status/99", null)!!
        assertEquals("https://x.com/i/status/99", xIntent.url)
        assertNull(xIntent.inferredHandle)

        // Bluesky
        val bsky = EmbedClassifier.canonicalizeSocialPermalink(
            "https://bsky.app/profile/alice.bsky.social/post/3k2abc?ref_src=embed",
            null,
        )!!
        assertEquals(EmbedKind.SOCIAL, bsky.kind)
        assertEquals("https://bsky.app/profile/alice.bsky.social/post/3k2abc", bsky.url)
        assertEquals("Bluesky", bsky.providerLabel)
        assertEquals("bsky.app/profile/alice.bsky.social/post/3k2abc", bsky.displayUrl)
        assertEquals("@alice.bsky.social", bsky.inferredHandle)

        val bskyDid = EmbedClassifier.canonicalizeSocialPermalink(
            "https://bsky.app/profile/did:plc:abc123/post/3k2abc",
            null,
        )!!
        assertNull(bskyDid.inferredHandle)

        // Mastodon /@user/id and /users/user/statuses/id stripping /embed
        val mastoAt = EmbedClassifier.canonicalizeSocialPermalink(
            "https://hachyderm.io/@alice/112345678901234567/embed?utm_source=web",
            null,
        )!!
        assertEquals(EmbedKind.SOCIAL, mastoAt.kind)
        assertEquals("https://hachyderm.io/@alice/112345678901234567", mastoAt.url)
        assertEquals("Mastodon", mastoAt.providerLabel)
        assertEquals("hachyderm.io/@alice/112345678901234567", mastoAt.displayUrl)
        assertEquals("@alice", mastoAt.inferredHandle)

        val mastoUsers = EmbedClassifier.canonicalizeSocialPermalink(
            "https://fosstodon.org/users/bob/statuses/9876543210/embed",
            null,
        )!!
        assertEquals(EmbedKind.SOCIAL, mastoUsers.kind)
        assertEquals("https://fosstodon.org/users/bob/statuses/9876543210", mastoUsers.url)
        assertEquals("Mastodon", mastoUsers.providerLabel)
        assertEquals("@bob", mastoUsers.inferredHandle)

        // Instagram
        val insta = EmbedClassifier.canonicalizeSocialPermalink(
            "https://www.instagram.com/reel/C9abc123/?utm_source=ig_embed&igsh=xyz&ig_rid=1",
            null,
        )!!
        assertEquals(EmbedKind.SOCIAL, insta.kind)
        assertEquals("https://www.instagram.com/reel/C9abc123", insta.url)
        assertEquals("Instagram", insta.providerLabel)
        assertEquals("instagram.com/reel/C9abc123", insta.displayUrl)

        // Threads (.net and .com)
        val threads = EmbedClassifier.canonicalizeSocialPermalink(
            "https://www.threads.net/@zuck/post/Cu12345?xmt=AQF&utm_medium=share",
            null,
        )!!
        assertEquals(EmbedKind.SOCIAL, threads.kind)
        assertEquals("https://www.threads.net/@zuck/post/Cu12345", threads.url)
        assertEquals("Threads", threads.providerLabel)
        assertEquals("@zuck", threads.inferredHandle)

        val threadsCom = EmbedClassifier.canonicalizeSocialPermalink(
            "https://threads.com/@alice/post/Abc987",
            null,
        )!!
        assertEquals("Threads", threadsCom.providerLabel)
        assertEquals("@alice", threadsCom.inferredHandle)

        // TikTok
        val tiktok = EmbedClassifier.canonicalizeSocialPermalink(
            "https://www.tiktok.com/@scout2015/video/6718335390845095173?is_from_webapp=1&sender_device=pc",
            null,
        )!!
        assertEquals(EmbedKind.SOCIAL, tiktok.kind)
        assertEquals("https://www.tiktok.com/@scout2015/video/6718335390845095173", tiktok.url)
        assertEquals("TikTok", tiktok.providerLabel)
        assertEquals("@scout2015", tiktok.inferredHandle)

        // Reddit preserves non-tracking query params while stripping utm_*/rdt/share_id
        val reddit = EmbedClassifier.canonicalizeSocialPermalink(
            "https://www.reddit.com/r/Kotlin/comments/1abc23/title/?utm_source=share&context=3&rdt=123",
            null,
        )!!
        assertEquals(EmbedKind.SOCIAL, reddit.kind)
        assertEquals("https://www.reddit.com/r/Kotlin/comments/1abc23/title?context=3", reddit.url)
        assertEquals("Reddit", reddit.providerLabel)
        assertEquals("reddit.com/r/Kotlin/comments/1abc23/title", reddit.displayUrl)

        // Fallback when expectedKind != null vs null for unknown hosts
        assertNull(EmbedClassifier.canonicalizeSocialPermalink("https://example.com/notes/1", null))
        val fallback = EmbedClassifier.canonicalizeSocialPermalink(
            "https://notes.example.org/posts/42/?utm_source=rss&tab=all",
            expectedKind = EmbedKind.SOCIAL,
            fallbackProviderLabel = "Micro.blog",
        )!!
        assertEquals(EmbedKind.SOCIAL, fallback.kind)
        assertEquals("https://notes.example.org/posts/42?tab=all", fallback.url)
        assertEquals("Micro.blog", fallback.providerLabel)
        assertEquals("notes.example.org/posts/42", fallback.displayUrl)

        // Strict rejections
        listOf(
            null,
            "",
            "javascript:alert(1)",
            "///no-host/status/1",
            "https://x.com:99999/jack/status/20",
            "https://doubleclick.net/status/1",
            "https://www.facebook.com/tr?id=123",
            "https://x.com/jack/status/" + "1".repeat(EmbedClassifier.MAX_URL_LENGTH),
        ).forEach { bad ->
            assertNull("Expected rejection for '$bad'", EmbedClassifier.canonicalizeSocialPermalink(bad, EmbedKind.SOCIAL, "X"))
        }
    }

    @Test
    fun cleanPlayLabel_stripsPlayPrefixAndRejectsBoilerplate() {
        assertEquals("Deep Dive Talk", EmbedClassifier.cleanPlayLabel("Play: Deep Dive Talk"))
        assertEquals("Deep Dive Talk", EmbedClassifier.cleanPlayLabel("play   Deep Dive Talk"))
        assertEquals("Playbook for Teams", EmbedClassifier.cleanPlayLabel("Playbook for Teams"))
        assertEquals("Replay: Finals", EmbedClassifier.cleanPlayLabel("Replay: Finals"))
        assertNull(EmbedClassifier.cleanPlayLabel("Play"))
        assertNull(EmbedClassifier.cleanPlayLabel("  play video "))
        assertNull(EmbedClassifier.cleanPlayLabel("Play: YouTube Video Player"))
        assertNull(EmbedClassifier.cleanPlayLabel("  "))
        assertNull(EmbedClassifier.cleanPlayLabel(null))
    }

    @Test
    fun buildEmbedHeaderText_omitsDuplicateXForTwitterCardsOnly() {
        assertEquals(
            "\u00B7 Devin Olsen (@DevinOlsenn)",
            com.epod.reader.ui.components.buildEmbedHeaderText(
                kind = EmbedKind.TWITTER,
                providerLabel = "X",
                authorLabel = "Devin Olsen (@DevinOlsenn)",
            ),
        )
        assertEquals(
            "",
            com.epod.reader.ui.components.buildEmbedHeaderText(
                kind = EmbedKind.TWITTER,
                providerLabel = "X",
                authorLabel = null,
            ),
        )
        assertEquals(
            "BLUESKY \u00B7 @alice.bsky.social",
            com.epod.reader.ui.components.buildEmbedHeaderText(
                kind = EmbedKind.SOCIAL,
                providerLabel = "Bluesky",
                authorLabel = "@alice.bsky.social",
            ),
        )
        assertEquals(
            "YOUTUBE",
            com.epod.reader.ui.components.buildEmbedHeaderText(
                kind = EmbedKind.YOUTUBE,
                providerLabel = "YouTube",
                authorLabel = null,
            ),
        )
    }
}
