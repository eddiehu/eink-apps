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
    fun `isLocalOrPrivateInetAddress blocks NAT64 SIIT and 6to4 embedded private IPv4 while allowing public`() {
        // NAT64 Well-Known Prefix 64:ff9b::/96
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("64:ff9b::127.0.0.1")))
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("64:ff9b::169.254.169.254")))
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("64:ff9b::10.0.0.1")))
        assertTrue(isLocalOrPrivateHost("64:ff9b::127.0.0.1"))
        assertFalse(isLocalOrPrivateInetAddress(InetAddress.getByName("64:ff9b::93.184.216.34")))
        assertFalse(isLocalOrPrivateHost("64:ff9b::93.184.216.34"))

        // NAT64 Local-Use Prefix 64:ff9b:1::/48 is always private/local
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("64:ff9b:1::1.2.3.4")))
        assertTrue(isLocalOrPrivateHost("64:ff9b:1::93.184.216.34"))

        // SIIT IPv4-translated ::ffff:0:0:0/96
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("::ffff:0:127.0.0.1")))
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("::ffff:0:192.168.1.1")))
        assertFalse(isLocalOrPrivateInetAddress(InetAddress.getByName("::ffff:0:93.184.216.34")))

        // 6to4 2002::/16
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("2002:7f00:0001::")))
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("2002:0a00:0001::")))
        assertTrue(isLocalOrPrivateInetAddress(InetAddress.getByName("2002:a9fe:a9fe::")))
        assertFalse(isLocalOrPrivateInetAddress(InetAddress.getByName("2002:5db8:d822::")))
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
        assertEquals(
            "//example.com/feed.xml",
            redactUrlForError("//user@gmail.com:s3cr3t@example.com/feed.xml?token=1"),
        )
        assertEquals(
            "example.com/path",
            redactUrlForError("alice:p@ss@example.com/path"),
        )
        assertEquals(
            "example.com/user@domain/feed",
            redactUrlForError("example.com/user@domain/feed?q=1"),
        )
        assertEquals("", redactUrlForError("   "))
    }
}
