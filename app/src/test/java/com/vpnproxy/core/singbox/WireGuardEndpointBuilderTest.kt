package com.vpnproxy.core.singbox

import com.vpnproxy.subscription.WireGuardConfigParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardEndpointBuilderTest {

    private val conf = """
        [Interface]
        PrivateKey = YNXtAzepDqRv9H52osJVDQnznT5AM11eCK3ESpwSt04=
        Address = 172.16.0.2/32
        MTU = 1280

        [Peer]
        PublicKey = Z1XXLsKYkYxuiYjJIkRvtIKFepCYHTgON+GwPq7SOV4=
        AllowedIPs = 0.0.0.0/0, ::/0
        Endpoint = 162.159.192.1:2408
        PersistentKeepalive = 25
    """.trimIndent()

    private fun profile() = requireNotNull(WireGuardConfigParser.parse(conf, "WARP"))

    @Test
    fun `vpn config renders wireguard as an endpoint and keeps proxy as route target`() {
        val root = Json.parseToJsonElement(SingboxConfigBuilder.buildVpn(profile())).jsonObject
        val endpoint = root["endpoints"]!!.jsonArray.single().jsonObject
        assertEquals("wireguard", endpoint["type"]!!.jsonPrimitive.content)
        assertEquals("proxy", endpoint["tag"]!!.jsonPrimitive.content)
        assertEquals("1280", endpoint["mtu"]!!.jsonPrimitive.content)
        assertEquals(
            "172.16.0.2/32",
            endpoint["address"]!!.jsonArray.single().jsonPrimitive.content
        )
        val peer = endpoint["peers"]!!.jsonArray.single().jsonObject
        assertEquals("162.159.192.1", peer["address"]!!.jsonPrimitive.content)
        assertEquals("2408", peer["port"]!!.jsonPrimitive.content)
        assertEquals(25, peer["persistent_keepalive_interval"]!!.jsonPrimitive.content.toInt())

        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        assertTrue(outbounds.none { it["type"]?.jsonPrimitive?.content == "wireguard" })
        assertEquals("proxy", root["route"]!!.jsonObject["final"]!!.jsonPrimitive.content)
    }

    @Test
    fun `mixed probe config keeps one endpoint per wireguard profile`() {
        val normal = com.vpnproxy.subscription.SubscriptionParser.ParsedConfig(
            uuid = "11111111-1111-1111-1111-111111111111",
            address = "proxy.example.org",
            port = 443,
            transport = "vless",
            security = "tls",
            sni = "example.org",
            path = null,
            host = null,
            mode = null,
            fingerprint = null,
            publicKey = null,
            shortId = null,
            flow = null,
            name = "vless"
        )
        val root = Json.parseToJsonElement(
            SingboxConfigBuilder.buildMulti(listOf(profile(), normal), listOf(10810, 10811))
        ).jsonObject
        val endpoint = root["endpoints"]!!.jsonArray.single().jsonObject
        assertEquals("proxy-0", endpoint["tag"]!!.jsonPrimitive.content)
        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, outbounds.count { it["type"]?.jsonPrimitive?.content == "vless" })
        assertTrue(outbounds.none { it["type"]?.jsonPrimitive?.content == "wireguard" })
    }

    @Test
    fun `mixed standbys keep native urltest for non-wireguard servers`() {
        val primary = vlessConfig("primary")
        val root = Json.parseToJsonElement(
            SingboxConfigBuilder.buildVpn(
                config = primary,
                standbys = listOf(profile(), vlessConfig("backup")),
                durability = DurabilityOptions(nativeUrlTestEnabled = true, urlTestStandbyCount = 2)
            )
        ).jsonObject

        val endpointTag = root["endpoints"]!!.jsonArray.single().jsonObject["tag"]!!.jsonPrimitive.content
        assertEquals("proxy-standby-0", endpointTag)

        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        val urlTest = outbounds.single { it["type"]?.jsonPrimitive?.content == "urltest" }
        val group = urlTest["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("proxy-primary", "proxy-standby-1"), group)
    }

    @Test
    fun `single proxy config routes through the wireguard endpoint`() {
        val root = Json.parseToJsonElement(SingboxConfigBuilder.build(profile())).jsonObject
        assertEquals("proxy", root["route"]!!.jsonObject["final"]!!.jsonPrimitive.content)
        assertEquals("wireguard", root["endpoints"]!!.jsonArray.single().jsonObject["type"]!!.jsonPrimitive.content)
    }

    private fun vlessConfig(name: String) = com.vpnproxy.subscription.SubscriptionParser.ParsedConfig(
        uuid = "11111111-1111-1111-1111-111111111111",
        address = "proxy.example.org",
        port = 443,
        transport = "vless",
        security = "tls",
        sni = "example.org",
        path = null,
        host = null,
        mode = null,
        fingerprint = null,
        publicKey = null,
        shortId = null,
        flow = null,
        name = name
    )
}
