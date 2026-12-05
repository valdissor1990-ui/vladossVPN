package com.vpnproxy.subscription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubscriptionHeadersTest {

    @Test
    fun `blank input means no headers`() {
        assertEquals(emptyMap<String, String>(), SubscriptionHeaders.parse("  "))
    }

    @Test
    fun `string headers are parsed in order`() {
        assertEquals(
            linkedMapOf("X-Token" to "abc", "User-Agent" to "v2rayNG/1.8.5"),
            SubscriptionHeaders.parse("""{"X-Token":"abc","User-Agent":"v2rayNG/1.8.5"}""")
        )
    }

    @Test
    fun `invalid json and non-string values are rejected`() {
        assertNull(SubscriptionHeaders.parse("not json"))
        assertNull(SubscriptionHeaders.parse("""{"X-Token":123}"""))
        assertNull(SubscriptionHeaders.parse("""{"X-Token":true}"""))
        assertNull(SubscriptionHeaders.parse("""{"":"empty"}"""))
        assertNull(SubscriptionHeaders.parse("""{"X-Token":"  "}"""))
    }

    @Test
    fun `crlf and invalid header names are rejected before okhttp sees them`() {
        assertNull(SubscriptionHeaders.parse("""{"X-Token":"abc\r\nInjected: 1"}"""))
        assertNull(SubscriptionHeaders.parse("""{"X-Token":"abc\ndef"}"""))
        assertNull(SubscriptionHeaders.parse("""{"Bad Header":"x"}"""))
        assertNull(SubscriptionHeaders.parse("""{"X-Token:":"x"}"""))
        assertNull(SubscriptionHeaders.parse("""{"X-Token":"кириллица"}"""))
    }
}
