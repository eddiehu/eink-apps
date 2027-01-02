package com.epod.reader.data

import com.epod.eink.storage.SafeKey
import com.epod.reader.backends.model.ProviderType
import com.epod.reader.backends.model.TabSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.epod.reader.data.db.DocumentKinds
import com.epod.reader.data.db.DocumentLocations
import com.epod.reader.data.db.ReaderDocumentEntity
import com.epod.reader.data.favicon.FaviconKeyResolver

class FaviconKeyResolverTest {

    private fun doc(
        id: String = "doc_1",
        tabSlot: TabSlot = TabSlot.FEED,
        providerId: String = ProviderType.FEEDBIN.id,
        accountId: String = "acc_1",
        kind: String = DocumentKinds.ARTICLE,
        location: String = DocumentLocations.FEED,
        sourceName: String = "",
        sourceUrl: String? = null,
        feedHomeUrl: String? = null,
        sourceIconUrl: String? = null,
    ) = ReaderDocumentEntity(
        id = id,
        tabSlot = tabSlot.name,
        providerId = providerId,
        accountId = accountId,
        kind = kind,
        location = location,
        title = "Title",
        sourceName = sourceName,
        sourceUrl = sourceUrl,
        feedHomeUrl = feedHomeUrl,
        sourceIconUrl = sourceIconUrl,
    )

    @Test
    fun booksAreExcludedAndArticleLocationsSupported() {
        val book = doc(
            tabSlot = TabSlot.BOOKS,
            kind = DocumentKinds.BOOK,
            location = DocumentLocations.LATER,
            sourceName = "O'Reilly",
            sourceUrl = "https://example.com/book.epub",
            feedHomeUrl = "https://example.com",
            sourceIconUrl = "https://example.com/icon.png",
        )
        val bookSpec = FaviconKeyResolver.resolve(book)
        assertNull(bookSpec.tier1)
        assertNull(bookSpec.tier2)
        assertNull(bookSpec.monogram.letter)
        assertTrue(bookSpec.orderedCacheKeys.isEmpty())
        assertTrue(FaviconKeyResolver.extractAllActiveSafeStems(listOf(book)).isEmpty())

        for ((tab, loc) in listOf(
            TabSlot.FEED to DocumentLocations.FEED,
            TabSlot.LATER to DocumentLocations.LATER,
            TabSlot.LATER to DocumentLocations.ARCHIVE,
        )) {
            val art = doc(
                id = "art_$loc",
                tabSlot = tab,
                location = loc,
                sourceUrl = "https://stratechery.com/2026/post",
                sourceIconUrl = "https://stratechery.com/favicon.png",
            )
            val spec = FaviconKeyResolver.resolve(art)
            assertNotNull(spec.tier1)
            assertNotNull(spec.tier2)
            assertEquals('S', spec.monogram.letter)
        }
    }

    @Test
    fun tier1_sanitizesSchemesUserinfoFragmentsAndEnforcesSsrfAndGReaderAuthRules() {
        // Rejects unsafe schemes & userinfo
        for (badUrl in listOf(
            "file:///etc/passwd",
            "data:image/png;base64,AAAA",
            "javascript:alert(1)",
            "content://media/external/images/1",
            "https://user:pass@cdn.example.com/icon.png",
            "https://user@cdn.example.com/icon.png",
            "http://cdn.example.com/public-cleartext.png",
            "https://127.0.0.1/icon.png",
            "https://192.168.1.10/icon.png",
            "https://10.0.0.5/icon.png",
            "https://[::1]/icon.png",
            "https://localhost/icon.png",
            "https://nas.local/icon.png",
        )) {
            val resolved = FaviconKeyResolver.resolve(
                doc(
                    providerId = ProviderType.FEEDBIN.id,
                    sourceIconUrl = badUrl,
                ),
            )
            assertNull("Expected Tier 1 rejection for $badUrl", resolved.tier1)
        }

        // Strips #fragment, keeps ?query, shares url: key for non-GReader
        val feedbinDoc = FaviconKeyResolver.resolve(
            doc(
                providerId = ProviderType.FEEDBIN.id,
                sourceIconUrl = "  https://cdn.example.com/icon.png?v=42#frag  ",
            ),
        )
        assertNotNull(feedbinDoc.tier1)
        assertEquals("https://cdn.example.com/icon.png?v=42", feedbinDoc.tier1!!.url)
        assertEquals("url:https://cdn.example.com/icon.png?v=42", feedbinDoc.tier1!!.cacheKey)
        assertFalse(feedbinDoc.tier1!!.includeAccountAuthIfSameOrigin)
        assertFalse(feedbinDoc.tier1!!.isLocalOrPrivateOrigin)

        // GReader public HTTPS gets account-scoped greader: key and auth flag
        val greaderPublic = FaviconKeyResolver.resolve(
            doc(
                providerId = ProviderType.GREADER.id,
                accountId = "gr_1",
                sourceIconUrl = "https://rss.example.com/i/sub.png#icon",
            ),
        )
        assertNotNull(greaderPublic.tier1)
        assertEquals("greader:gr_1:https://rss.example.com/i/sub.png", greaderPublic.tier1!!.cacheKey)
        assertTrue(greaderPublic.tier1!!.includeAccountAuthIfSameOrigin)
        assertFalse(greaderPublic.tier1!!.isLocalOrPrivateOrigin)

        // GReader allows private/local HTTP + HTTPS with isLocalOrPrivateOrigin = true, but blocks public HTTP
        val greaderLocalHttp = FaviconKeyResolver.resolve(
            doc(
                providerId = ProviderType.GREADER.id,
                accountId = "gr_lan",
                sourceIconUrl = "http://192.168.1.50:8080/i/feed.png",
            ),
        )
        assertNotNull(greaderLocalHttp.tier1)
        assertTrue(greaderLocalHttp.tier1!!.isLocalOrPrivateOrigin)
        assertTrue(greaderLocalHttp.tier1!!.includeAccountAuthIfSameOrigin)

        val greaderPublicHttp = FaviconKeyResolver.resolve(
            doc(
                providerId = ProviderType.GREADER.id,
                accountId = "gr_1",
                sourceIconUrl = "http://rss.example.com/i/feed.png",
            ),
        )
        assertNull(greaderPublicHttp.tier1)
    }

    @Test
    fun tier2_normalizesPublicFallbackHostsRejectsPrivateReservedReadwiseAndEnforcesDnsSyntax() {
        // feedHomeUrl invalid/private/local/Readwise-internal falls back cleanly to public sourceUrl
        val privateHomePublicSource = FaviconKeyResolver.resolve(
            doc(
                providerId = ProviderType.GREADER.id,
                feedHomeUrl = "http://freshrss.local/feed",
                sourceUrl = "https://lwn.net/Articles/1000/",
            ),
        )
        assertEquals("gfav:lwn.net", privateHomePublicSource.tier2?.cacheKey)
        assertEquals(
            "https://www.google.com/s2/favicons?domain=lwn.net&sz=64",
            privateHomePublicSource.tier2?.buildUrl(),
        )
        assertEquals(
            "https://mock.local/s2/favicons?domain=lwn.net&sz=64",
            privateHomePublicSource.tier2?.buildUrl("https://mock.local/"),
        )

        val readwiseInternalHome = FaviconKeyResolver.resolve(
            doc(
                providerId = ProviderType.READWISE.id,
                feedHomeUrl = "https://read.readwise.io/feed/123",
                sourceUrl = "https://arstechnica.com/story",
            ),
        )
        assertEquals("gfav:arstechnica.com", readwiseInternalHome.tier2?.cacheKey)

        // Readwise internal hosts rejected on Readwise docs, allowed on Feedbin docs
        assertNull(
            FaviconKeyResolver.resolve(
                doc(
                    providerId = ProviderType.READWISE.id,
                    sourceUrl = "https://readwise.io/post",
                ),
            ).tier2,
        )
        assertNull(
            FaviconKeyResolver.resolve(
                doc(
                    providerId = ProviderType.READWISE.id,
                    sourceUrl = "https://api.readwise.io/v3/doc",
                ),
            ).tier2,
        )
        assertEquals(
            "gfav:readwise.io",
            FaviconKeyResolver.resolve(
                doc(
                    providerId = ProviderType.FEEDBIN.id,
                    sourceUrl = "https://readwise.io/blog",
                ),
            ).tier2?.cacheKey,
        )

        // IDN conversion + punycode TLD support
        val idnDoc = FaviconKeyResolver.resolve(
            doc(
                sourceUrl = "https://münchen.de/artikel",
            ),
        )
        assertEquals("xn--mnchen-3ya.de", idnDoc.tier2?.asciiHost)
        assertEquals("gfav:xn--mnchen-3ya.de", idnDoc.tier2?.cacheKey)
        assertEquals(
            "xn--mnchen-3ya.de",
            FaviconKeyResolver.normalizePublicFallbackHost("https://münchen.de/artikel", ProviderType.FEEDBIN.id),
        )

        val punyTldDoc = FaviconKeyResolver.resolve(
            doc(
                sourceUrl = "https://example.xn--p1ai/post",
            ),
        )
        assertEquals("example.xn--p1ai", punyTldDoc.tier2?.asciiHost)

        // Public example.com is allowed, whereas .example TLD and reserved suffixes/IPs/single-label are rejected
        assertEquals(
            "example.com",
            FaviconKeyResolver.resolve(doc(sourceUrl = "https://example.com./post")).tier2?.asciiHost,
        )

        for (badHostUrl in listOf(
            "https://1.2.3.4/post",
            "https://127.0.0.1/post",
            "https://10.20.30.40/post",
            "https://100.64.0.1/post",
            "https://[::1]/post",
            "https://[2001:db8::1]/post",
            "https://intranet/post",
            "https://localhost/post",
            "https://printer.local/post",
            "https://nas.lan/post",
            "https://router.home/post",
            "https://svc.internal/post",
            "https://sub.localhost/post",
            "https://home.arpa/post",
            "https://site.test/post",
            "https://nxdomain.invalid/post",
            "https://host.localdomain/post",
            "https://secret.onion/post",
            "https://foo.example/post",
            "https://bad_underscore.com/post",
            "https://-leading-dash.com/post",
        )) {
            assertNull(
                "Expected Tier 2 rejection for $badHostUrl",
                FaviconKeyResolver.resolve(doc(sourceUrl = badHostUrl)).tier2,
            )
        }
    }

    @Test
    fun tier3_monogramNormalizesAccentsSkipsGenericNamesAndAvoidsPunycodeX() {
        // NFD accent stripping
        assertEquals('E', FaviconKeyResolver.resolveMonogram(doc(sourceName = "Échos")).letter)
        assertEquals('U', FaviconKeyResolver.resolveMonogram(doc(sourceName = "Über Gizmo")).letter)

        // Skips generic placeholder names when host is present
        for (generic in listOf("Article", "article", "Feed", "Feedbin", "Feedbin Pages")) {
            val m = FaviconKeyResolver.resolveMonogram(
                doc(
                    sourceName = generic,
                    feedHomeUrl = "https://www.stratechery.com",
                ),
            )
            assertEquals("Expected 'S' when sourceName='$generic'", 'S', m.letter)
        }

        // Falls back to generic sourceName only when no host exists
        assertEquals('A', FaviconKeyResolver.resolveMonogram(doc(sourceName = "Article")).letter)
        assertEquals('F', FaviconKeyResolver.resolveMonogram(doc(sourceName = "Feed")).letter)

        // Human-readable IDN host gets 'M' from münchen.de rather than 'X' from xn--
        assertEquals(
            'M',
            FaviconKeyResolver.resolveMonogram(
                doc(
                    sourceName = "Feed",
                    sourceUrl = "https://www.münchen.de/news",
                ),
            ).letter,
        )

        // Non-Latin human host with no ASCII alnum yields null (fallback Canvas glyph), NOT 'X' from xn--
        assertNull(
            FaviconKeyResolver.resolveMonogram(
                doc(
                    sourceName = "Feed",
                    sourceUrl = "https://пример.рф/post",
                ),
            ).letter,
        )
        assertNull(
            FaviconKeyResolver.resolveMonogram(
                doc(
                    sourceName = "العربية",
                    sourceUrl = null,
                ),
            ).letter,
        )

        // Literal punycode input host still yields 'X'
        assertEquals(
            'X',
            FaviconKeyResolver.resolveMonogram(
                doc(
                    sourceName = "Feed",
                    sourceUrl = "https://xn--bcher-kva.ch/post",
                ),
            ).letter,
        )
    }

    @Test
    fun extractAllActiveSafeStems_includesBothTier1AndTier2AcrossAllArticleTabs() {
        val a1 = doc(
            id = "a1",
            tabSlot = TabSlot.FEED,
            providerId = ProviderType.GREADER.id,
            accountId = "gr_1",
            sourceIconUrl = "https://rss.example.com/i/1.png",
            sourceUrl = "https://example.org/story",
        )
        val a2 = doc(
            id = "a2",
            tabSlot = TabSlot.LATER,
            location = DocumentLocations.ARCHIVE,
            sourceUrl = "https://lwn.net/Articles/1",
        )
        val b1 = doc(
            id = "b1",
            tabSlot = TabSlot.BOOKS,
            kind = DocumentKinds.BOOK,
            sourceUrl = "https://books.example.com/1.epub",
        )
        val stems = FaviconKeyResolver.extractAllActiveSafeStems(listOf(a1, a2, b1))
        assertEquals(
            setOf(
                SafeKey.toSafeFileStem("greader:gr_1:https://rss.example.com/i/1.png"),
                SafeKey.toSafeFileStem("gfav:example.org"),
                SafeKey.toSafeFileStem("gfav:lwn.net"),
            ),
            stems,
        )
    }
}
