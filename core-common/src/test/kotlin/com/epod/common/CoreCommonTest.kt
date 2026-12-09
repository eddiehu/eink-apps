package com.epod.common

import java.io.ByteArrayInputStream
import java.net.InetAddress
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreCommonTest {
    @Test
    fun `isLocalOrPrivateHost handles blank policy and ipv6 zone ids`() {
        assertFalse(isLocalOrPrivateHost("", failClosedOnBlank = false))
        assertTrue(isLocalOrPrivateHost("", failClosedOnBlank = true))
        assertTrue(isLocalOrPrivateHost("fe80::1%eth0"))
        assertFalse(isLocalOrPrivateHost("fe80::1%bad/zone"))
        assertTrue(isLocalOrPrivateHost("0177.0.0.1"))
        assertTrue(isLocalOrPrivateHost("127.1"))
        assertFalse(isLocalOrPrivateHost("example.com"))
        assertTrue(isAllowedLocalCleartextHost("192.168.1.5"))
        assertFalse(isAllowedLocalCleartextHost("0.0.0.0"))
        assertTrue(isLoopbackHost("127.0.0.1"))
        assertTrue(isLoopbackHost("::1"))
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("10.0.0.1")))
    }

    @Test
    fun `bounded response reader and stream enforce byte limits`() {
        val body = "hello".toResponseBody("text/plain".toMediaType())
        assertEquals("hello", BoundedResponseReader.readUtf8(body, maxBytes = 10))
        assertNull(BoundedResponseReader.readBytesOrNull("abcdef".toResponseBody(), maxBytes = 4))
        assertEquals("abc", BoundedResponseReader.readTruncatedUtf8("abcdef".toResponseBody(), maxBytes = 3))

        val okStream = BoundedInputStream(ByteArrayInputStream("1234".toByteArray()), maxBytes = 4)
        assertArrayEquals("1234".toByteArray(), okStream.readBytes())

        var threw = false
        try {
            BoundedInputStream(ByteArrayInputStream("12345".toByteArray()), maxBytes = 4).readBytes()
        } catch (_: ResponseTooLargeException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun `html entities decodes named numeric c1 and nbsp policy`() {
        assertEquals("a & b \u00A0 — €", HtmlEntities.decode("a &amp; b &nbsp; &mdash; &#x80;"))
        assertEquals("a   b", HtmlEntities.decode("a &nbsp; b", nbspAsSpace = true))
        assertEquals("&lt;tag&gt; &amp; &#39;q&#39;", HtmlEntities.escape("<tag> & 'q'"))
    }

    @Test
    fun `redactUrlForError strips credentials query and fragment`() {
        assertEquals(
            "https://example.com/path",
            redactUrlForError("https://user:secret@example.com/path?token=123#frag"),
        )
        assertEquals(
            "http://example.com/foo",
            redactUrlForError("http://user:pass@example.com/foo?x=1"),
        )
        assertEquals("", redactUrlForError("   "))
    }
}
