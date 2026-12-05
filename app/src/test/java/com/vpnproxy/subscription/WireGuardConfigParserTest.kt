package com.vpnproxy.subscription

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardConfigParserTest {

    private val privateKey = "YNXtAzepDqRv9H52osJVDQnznT5AM11eCK3ESpwSt04="
    private val publicKey = "Z1XXLsKYkYxuiYjJIkRvtIKFepCYHTgON+GwPq7SOV4="

    private fun sampleConf(
        privateKey: String = this.privateKey,
        publicKey: String = this.publicKey,
        endpoint: String = "162.159.192.1:2408"
    ) = """
        [Interface]
        PrivateKey = $privateKey
        Address = 172.16.0.2/32, 2606:4700:110:8a36::2/128
        DNS = 1.1.1.1
        MTU = 1280

        [Peer]
        PublicKey = $publicKey
        AllowedIPs = 0.0.0.0/0, ::/0
        Endpoint = $endpoint
        PersistentKeepalive = 25
    """.trimIndent()

    @Test
    fun `standard warp config is parsed into a sing-box profile`() {
        val profile = WireGuardConfigParser.parse(sampleConf(), "WARP", "test")
        assertNotNull(profile)
        profile!!
        assertEquals("wireguard", profile.transport)
        assertEquals("wireguard", profile.security)
        assertEquals(this.privateKey, profile.uuid)
        assertEquals(publicKey, profile.password)
        assertEquals("162.159.192.1", profile.address)
        assertEquals(2408, profile.port)
        assertEquals("WARP", profile.name)
        assertEquals("test", profile.providerTag)
        assertTrue(profile.isValid())
    }

    @Test
    fun `extra json contains address mtu allowed ips and keepalive`() {
        val extra = Json.parseToJsonElement(
            WireGuardConfigParser.parse(sampleConf(), "WARP")!!.extra!!
        ).jsonObject
        assertEquals(
            listOf("172.16.0.2/32", "2606:4700:110:8a36::2/128"),
            extra["local_address"]!!.let { element ->
                (element as kotlinx.serialization.json.JsonArray).map { it.jsonPrimitive.content }
            }
        )
        assertEquals("1280", extra["mtu"]!!.jsonPrimitive.content)
        assertEquals("25", extra["keepalive"]!!.jsonPrimitive.content)
    }

    @Test
    fun `ipv6 endpoint with brackets is supported`() {
        val profile = WireGuardConfigParser.parse(
            sampleConf(endpoint = "[2606:4700:d0::a29f:c001]:2408"),
            "WARP v6"
        )
        assertEquals("2606:4700:d0::a29f:c001", profile!!.address)
        assertEquals(2408, profile.port)
    }

    @Test
    fun `url-safe unpadded keys are normalised to sing-box form`() {
        val urlSafe = publicKey.replace('+', '-').replace('/', '_').trimEnd('=')
        val profile = WireGuardConfigParser.parse(sampleConf(publicKey = urlSafe), "WARP")
        assertEquals(publicKey, profile!!.password)
    }

    @Test
    fun `missing or invalid keys are rejected`() {
        assertNull(WireGuardConfigParser.parse(sampleConf(privateKey = "not-a-key"), "bad"))
        assertNull(WireGuardConfigParser.parse(sampleConf(publicKey = ""), "bad"))
        assertNull(WireGuardConfigParser.parse("PrivateKey = $privateKey", "bad"))
    }

    @Test
    fun `missing address or endpoint is rejected`() {
        val noAddress = sampleConf().replace("Address = 172.16.0.2/32, 2606:4700:110:8a36::2/128", "")
        assertNull(WireGuardConfigParser.parse(noAddress, "bad"))
        assertNull(WireGuardConfigParser.parse(sampleConf(endpoint = "162.159.192.1"), "bad"))
        assertNull(WireGuardConfigParser.parse(sampleConf(endpoint = "162.159.192.1:70000"), "bad"))
    }

    @Test
    fun `wireguard detection does not claim other payloads`() {
        assertTrue(WireGuardConfigParser.looksLike(sampleConf()))
        assertNull(WireGuardConfigParser.parse("vless://uuid@example.org:443", "not-wg"))
        assertNull(WireGuardConfigParser.parse("proxies:\n  - name: a", "not-wg"))
    }
}
