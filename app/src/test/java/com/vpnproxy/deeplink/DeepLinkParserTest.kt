package com.vpnproxy.deeplink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeepLinkParserTest {

    @Test
    fun `proxy schemes are returned unchanged`() {
        assertEquals(
            "vless://uuid@example.org:443?security=reality#name",
            DeepLinkParser.importUrl("vless://uuid@example.org:443?security=reality#name")
        )
        assertEquals("hy2://example.org:443", DeepLinkParser.importUrl("hy2://example.org:443"))
        assertEquals("tuic://example.org:443", DeepLinkParser.importUrl("tuic://example.org:443"))
    }

    @Test
    fun `https links are not claimed`() {
        assertNull(DeepLinkParser.importUrl("https://example.org/subscription"))
    }

    @Test
    fun `subscription wrapper decodes its url`() {
        assertEquals(
            "https://example.org/sub?token=a%2Fb",
            DeepLinkParser.importUrl("vpnproxy://add?url=https%3A%2F%2Fexample.org%2Fsub%3Ftoken%3Da%252Fb")
        )
        assertEquals(
            "https://example.org/sub",
            DeepLinkParser.importUrl("vpnproxy://subscribe?url=https%3A%2F%2Fexample.org%2Fsub")
        )
    }

    @Test
    fun `wrapper without url or with unknown host is ignored`() {
        assertNull(DeepLinkParser.importUrl("vpnproxy://add"))
        assertNull(DeepLinkParser.importUrl("vpnproxy://other?url=https%3A%2F%2Fexample.org%2Fsub"))
    }

    @Test
    fun `unknown schemes and blank input are ignored`() {
        assertNull(DeepLinkParser.importUrl(""))
        assertNull(DeepLinkParser.importUrl("ftp://example.org/file"))
        assertNull(DeepLinkParser.importUrl("not a link"))
    }
}
