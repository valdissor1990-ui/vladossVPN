package com.vpnproxy.core.singbox

import com.vpnproxy.BuildConfig
import com.vpnproxy.subscription.SubscriptionParser.ParsedConfig
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingboxConfigBuilderTest {
    private fun config(transport: String, password: String) = ParsedConfig(
        uuid = if (transport == "tuic") "11111111-1111-1111-1111-111111111111" else password,
        address = "proxy.example.org",
        port = 443,
        transport = transport,
        security = "tls",
        sni = "sni.example.org",
        path = null,
        host = null,
        mode = null,
        fingerprint = null,
        publicKey = null,
        shortId = null,
        flow = null,
        name = "test",
        password = password,
        insecure = false,
        alpn = listOf("h3"),
        obfsType = if (transport == "hysteria2") "salamander" else null,
        obfsPassword = if (transport == "hysteria2") "obfs-secret" else null,
        congestionControl = "cubic"
    )

    @Test
    fun directUdpDnsModeUsesDefaultDnsPort() {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.buildVpn(
                config("vless", "vless-secret"),
                DiagnosticOptions(dnsMode = "direct_udp_1111")
            )
        ).jsonObject
        val server = root["dns"]!!.jsonObject["servers"]!!.jsonArray.single().jsonObject
        assertEquals("udp", server["type"]!!.jsonPrimitive.content)
        assertEquals("1.1.1.1", server["server"]!!.jsonPrimitive.content)
        assertFalse(
            "UDP DNS must not pin a non-standard port",
            server.containsKey("server_port")
        )
    }

    @Test
    fun hysteria2BuildsProxyModeOutbound() {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(config("hysteria2", "hy2-secret"))
        ).jsonObject
        val inbound = root["inbounds"]!!.jsonArray.single().jsonObject
        val outbound = root["outbounds"]!!.jsonArray.first().jsonObject
        assertEquals("mixed", inbound["type"]!!.jsonPrimitive.content)
        assertEquals(10809, inbound["listen_port"]!!.jsonPrimitive.int)
        assertEquals("hysteria2", outbound["type"]!!.jsonPrimitive.content)
        assertEquals("hy2-secret", outbound["password"]!!.jsonPrimitive.content)
        assertEquals("sni.example.org", outbound["tls"]!!.jsonObject["server_name"]!!.jsonPrimitive.content)
        assertEquals("salamander", outbound["obfs"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("obfs-secret", outbound["obfs"]!!.jsonObject["password"]!!.jsonPrimitive.content)
        assertEquals("h3", outbound["tls"]!!.jsonObject["alpn"]!!.jsonArray.first().jsonPrimitive.content)
        assertFalse(outbound["tls"]!!.jsonObject["insecure"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun tuicBuildsUuidPasswordAndCongestionControl() {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(config("tuic", "tuic-secret"))
        ).jsonObject
        val outbound = root["outbounds"]!!.jsonArray.first().jsonObject
        assertEquals("tuic", outbound["type"]!!.jsonPrimitive.content)
        assertEquals("11111111-1111-1111-1111-111111111111", outbound["uuid"]!!.jsonPrimitive.content)
        assertEquals("tuic-secret", outbound["password"]!!.jsonPrimitive.content)
        assertEquals("cubic", outbound["congestion_control"]!!.jsonPrimitive.content)
        assertEquals("native", outbound["udp_relay_mode"]!!.jsonPrimitive.content)
        assertTrue(outbound["tls"]!!.jsonObject["alpn"]!!.jsonArray.isNotEmpty())
    }

    @Test
    fun multiServerConfigResolvesServerDomainsWithLinkDns() {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.buildMulti(
                listOf(config("hysteria2", "hy2-secret")),
                listOf(12001),
                listOf("192.168.1.1", "fe80::1")
            )
        ).jsonObject
        val dns = root["dns"]!!.jsonObject
        assertEquals("probe-dns", dns["final"]!!.jsonPrimitive.content)
        assertEquals(
            "probe-dns",
            root["route"]!!.jsonObject["default_domain_resolver"]!!.jsonPrimitive.content
        )
        val servers = dns["servers"]!!.jsonArray
        assertEquals(1, servers.size)
        assertEquals("192.168.1.1", servers[0].jsonObject["server"]!!.jsonPrimitive.content)
    }

    @Test
    fun multiServerConfigFallsBackToPublicDnsWhenLinkHasNone() {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.buildMulti(
                listOf(config("hysteria2", "hy2-secret")),
                listOf(12001),
                listOf("fe80::1")
            )
        ).jsonObject
        val servers = root["dns"]!!.jsonObject["servers"]!!.jsonArray
        assertEquals("1.1.1.1", servers[0].jsonObject["server"]!!.jsonPrimitive.content)
    }

    @Test
    fun multiServerConfigPinsEachInboundToItsOwnOutbound() {
        val hy2 = config("hysteria2", "hy2-secret")
        val tuic = config("tuic", "tuic-secret")
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.buildMulti(listOf(hy2, tuic), listOf(12001, 12002))
        ).jsonObject
        val inbounds = root["inbounds"]!!.jsonArray
        val outbounds = root["outbounds"]!!.jsonArray
        val rules = root["route"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals(2, inbounds.size)
        assertEquals(3, outbounds.size)
        assertEquals(12001, inbounds[0].jsonObject["listen_port"]!!.jsonPrimitive.int)
        assertEquals(12002, inbounds[1].jsonObject["listen_port"]!!.jsonPrimitive.int)
        assertEquals("proxy-0", rules[0].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertEquals("proxy-1", rules[1].jsonObject["outbound"]!!.jsonPrimitive.content)
    }

    @Test
    fun multiServerConfigRejectsDuplicateInboundPorts() {
        val configs = listOf(config("hysteria2", "one"), config("tuic", "two"))
        try {
            SingboxConfigBuilder.buildMulti(configs, listOf(12001, 12001))
            throw AssertionError("Duplicate inbound ports must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("distinct inbound port"))
        }
    }

    @Test
    fun vlessRealityMapsUriFieldsToSingBoxOutbound() {
        val config = ParsedConfig(
            uuid = "11111111-1111-1111-1111-111111111111",
            address = "reality.example.org",
            port = 443,
            transport = "tcp",
            security = "reality",
            sni = "www.example.org",
            path = null, host = null, mode = null,
            fingerprint = "chrome",
            publicKey = "public-key",
            shortId = "a1b2",
            flow = "xtls-rprx-vision",
            name = "reality"
        )
        val outbound = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(config)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject
        assertEquals("vless", outbound["type"]!!.jsonPrimitive.content)
        assertEquals(config.uuid, outbound["uuid"]!!.jsonPrimitive.content)
        assertEquals("xtls-rprx-vision", outbound["flow"]!!.jsonPrimitive.content)
        val tls = outbound["tls"]!!.jsonObject
        assertEquals("www.example.org", tls["server_name"]!!.jsonPrimitive.content)
        assertEquals("chrome", tls["utls"]!!.jsonObject["fingerprint"]!!.jsonPrimitive.content)
        assertEquals("public-key", tls["reality"]!!.jsonObject["public_key"]!!.jsonPrimitive.content)
        assertEquals("a1b2", tls["reality"]!!.jsonObject["short_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun vlessGrpcBuildsServiceNameTlsAlpnAndFirefoxFingerprint() {
        val config = ParsedConfig(
            uuid = "11111111-1111-4111-8111-111111111111",
            address = "filnex.baby",
            port = 443,
            transport = "grpc",
            security = "tls",
            sni = "filnex.baby",
            path = "lalibobi.tw.de1.Connect",
            host = null,
            mode = null,
            fingerprint = "firefox",
            publicKey = null,
            shortId = null,
            flow = "",
            name = "grpc-provider",
            insecure = false,
            alpn = listOf("h2")
        )

        val outbound = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(config)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject

        assertEquals("vless", outbound["type"]!!.jsonPrimitive.content)
        assertEquals("filnex.baby", outbound["server"]!!.jsonPrimitive.content)
        assertEquals("grpc", outbound["transport"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(
            "lalibobi.tw.de1.Connect",
            outbound["transport"]!!.jsonObject["service_name"]!!.jsonPrimitive.content
        )
        val tls = outbound["tls"]!!.jsonObject
        assertEquals("filnex.baby", tls["server_name"]!!.jsonPrimitive.content)
        assertEquals("h2", tls["alpn"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("firefox", tls["utls"]!!.jsonObject["fingerprint"]!!.jsonPrimitive.content)
        assertFalse(tls["insecure"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun xhttpRealityMapsTransportAndExtraFields() {
        val config = ParsedConfig(
            uuid = "11111111-1111-1111-1111-111111111111",
            address = "xhttp.example.org",
            port = 443,
            transport = "xhttp",
            security = "reality",
            sni = "www.example.org",
            path = "/xhttp", host = "www.example.org", mode = "stream-one",
            fingerprint = "chrome", publicKey = "public-key", shortId = "a1b2",
            flow = "", name = "xhttp",
            extra = """{"xPaddingBytes":"100-200","noGRPCHeader":true,"uplinkHTTPMethod":"POST","headers":{"X-Test":"yes"}}"""
        )
        val outbound = kotlinx.serialization.json.Json.parseToJsonElement(SingboxConfigBuilder.build(config))
            .jsonObject["outbounds"]!!.jsonArray.first().jsonObject
        val transport = outbound["transport"]!!.jsonObject
        assertEquals("xhttp", transport["type"]!!.jsonPrimitive.content)
        assertEquals("www.example.org", transport["host"]!!.jsonPrimitive.content)
        assertEquals("/xhttp", transport["path"]!!.jsonPrimitive.content)
        assertEquals("stream-one", transport["mode"]!!.jsonPrimitive.content)
        assertEquals("100-200", transport["x_padding_bytes"]!!.jsonPrimitive.content)
        assertTrue(transport["no_grpc_header"]!!.jsonPrimitive.boolean)
        assertEquals("POST", transport["uplink_http_method"]!!.jsonPrimitive.content)
        assertEquals("yes", transport["headers"]!!.jsonObject["X-Test"]!!.jsonPrimitive.content)
        assertFalse(transport.containsKey("extra"))
        assertFalse(transport.containsKey("xPaddingBytes"))
        val tls = outbound["tls"]!!.jsonObject
        assertEquals("www.example.org", tls["server_name"]!!.jsonPrimitive.content)
        assertEquals("public-key", tls["reality"]!!.jsonObject["public_key"]!!.jsonPrimitive.content)
        assertEquals("a1b2", tls["reality"]!!.jsonObject["short_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun xhttpSessionIdAliasesMapToSingBoxCanonicalNames() {
        val config = ParsedConfig(
            uuid = "11111111-1111-1111-1111-111111111111",
            address = "xhttp.example.org",
            port = 443,
            transport = "xhttp",
            security = "reality",
            sni = "www.example.org",
            path = "/xhttp",
            host = "www.example.org",
            mode = "auto",
            fingerprint = "chrome",
            publicKey = "public-key",
            shortId = "a1b2",
            flow = "",
            name = "xhttp",
            extra = """{"sessionIDPlacement":"cookie","sessionIDKey":"stream_auth"}"""
        )
        val transport = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(config)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject["transport"]!!.jsonObject

        assertEquals("cookie", transport["session_placement"]!!.jsonPrimitive.content)
        assertEquals("stream_auth", transport["session_key"]!!.jsonPrimitive.content)
        assertFalse(transport.containsKey("session_idplacement"))
        assertFalse(transport.containsKey("session_i_d_placement"))
        assertFalse(transport.containsKey("session_idkey"))
        assertFalse(transport.containsKey("session_i_d_key"))
    }

    @Test
    fun xhttpDropsUnsupportedExtraFields() {
        val config = ParsedConfig(
            uuid = "11111111-1111-1111-1111-111111111111",
            address = "xhttp.example.org",
            port = 443,
            transport = "xhttp",
            security = "reality",
            sni = "www.example.org",
            path = "/xhttp",
            host = "www.example.org",
            mode = "auto",
            fingerprint = "chrome",
            publicKey = "public-key",
            shortId = "a1b2",
            flow = "",
            name = "xhttp",
            extra = """{"sessionIDTable":{"a":1},"sessionIDLength":16,"seqPlacement":"header","xmux":true,"xPaddingBytes":"100-200"}"""
        )
        val transport = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(config)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject["transport"]!!.jsonObject

        assertEquals("100-200", transport["x_padding_bytes"]!!.jsonPrimitive.content)
        assertFalse(transport.containsKey("session_idtable"))
        assertFalse(transport.containsKey("session_i_d_table"))
        assertFalse(transport.containsKey("sessionIDTable"))
        assertFalse(transport.containsKey("session_id_length"))
        assertFalse(transport.containsKey("sessionIDLength"))
        assertFalse(transport.containsKey("seq_placement"))
        assertFalse(transport.containsKey("seqPlacement"))
        assertFalse(transport.containsKey("xmux"))
    }

    @Test
    fun tlsServerNameFallsBackToTransportHostWhenSniIsMissing() {
        val config = config("ws", "secret").copy(sni = null, host = "fitindoor.net")
        val outbound = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(config)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject

        assertEquals(
            "fitindoor.net",
            outbound["tls"]!!.jsonObject["server_name"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun connectionKeyKeepsDifferentHostVariantsDistinctOnSameEndpoint() {
        val first = config("ws", "secret").copy(sni = null, host = "fitindoor.net")
        val second = first.copy(host = "cdn.example.org")
        assertFalse(first.connectionKey() == second.connectionKey())
    }

    @Test
    fun transportPathsAreNormalizedWhenLeadingSlashIsMissing() {
        val ws = config("ws", "secret").copy(path = "ws")
        val wsTransport = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(ws)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject["transport"]!!.jsonObject
        assertEquals("/ws", wsTransport["path"]!!.jsonPrimitive.content)

        val xhttp = config("xhttp", "secret").copy(path = "xhttp")
        val xhttpTransport = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(xhttp)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject["transport"]!!.jsonObject
        assertEquals("/xhttp", xhttpTransport["path"]!!.jsonPrimitive.content)
    }

    @Test
    fun shadowsocksBuildsMethodAndPassword() {
        val cfg = ParsedConfig(
            uuid = "ss-pass",
            address = "ss.example.org",
            port = 8388,
            transport = "shadowsocks",
            security = "aes-256-gcm",
            sni = null, path = null, host = null, mode = null,
            fingerprint = null, publicKey = null, shortId = null, flow = null,
            name = "ss", password = "ss-pass"
        )
        val outbound = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(cfg)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject
        assertEquals("shadowsocks", outbound["type"]!!.jsonPrimitive.content)
        assertEquals("aes-256-gcm", outbound["method"]!!.jsonPrimitive.content)
        assertEquals("ss-pass", outbound["password"]!!.jsonPrimitive.content)
    }

    @Test
    fun vmessBuildsUuidAndType() {
        val cfg = ParsedConfig(
            uuid = "11111111-1111-1111-1111-111111111111",
            address = "vmess.example.org",
            port = 443,
            transport = "vmess",
            security = "tls",
            sni = "vmess.example.org", path = null, host = null, mode = "tcp",
            fingerprint = "chrome", publicKey = null, shortId = null, flow = null,
            name = "vmess"
        )
        val outbound = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(cfg)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject
        assertEquals("vmess", outbound["type"]!!.jsonPrimitive.content)
        assertEquals("11111111-1111-1111-1111-111111111111", outbound["uuid"]!!.jsonPrimitive.content)
        assertEquals("auto", outbound["security"]!!.jsonPrimitive.content)
        assertTrue(outbound.containsKey("tls"))
    }

    @Test
    fun trojanBuildsPasswordAndTls() {
        val cfg = ParsedConfig(
            uuid = "trojan-secret",
            address = "trojan.example.org",
            port = 443,
            transport = "trojan",
            security = "tls",
            sni = "trojan.example.org", path = null, host = null, mode = "tcp",
            fingerprint = null, publicKey = null, shortId = null, flow = null,
            name = "trojan", password = "trojan-secret"
        )
        val outbound = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(cfg)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject
        assertEquals("trojan", outbound["type"]!!.jsonPrimitive.content)
        assertEquals("trojan-secret", outbound["password"]!!.jsonPrimitive.content)
        assertTrue(outbound.containsKey("tls"))
    }

    @Test
    fun socksBuildsVersionAndOptionalAuth() {
        val cfg = ParsedConfig(
            uuid = "user",
            address = "socks.example.org",
            port = 1080,
            transport = "socks",
            security = "none",
            sni = null, path = null, host = null, mode = null,
            fingerprint = null, publicKey = null, shortId = null, flow = null,
            name = "socks", password = "pass"
        )
        if (BuildConfig.IS_PLAY_STORE) {
            try {
                SingboxConfigBuilder.build(cfg)
                throw AssertionError("Unencrypted SOCKS must be rejected in the Play Store build")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message?.contains("encrypted transport") == true)
            }
            return
        }
        val outbound = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.build(cfg)
        ).jsonObject["outbounds"]!!.jsonArray.first().jsonObject
        assertEquals("socks", outbound["type"]!!.jsonPrimitive.content)
        assertEquals("5", outbound["version"]!!.jsonPrimitive.content)
        assertEquals("user", outbound["username"]!!.jsonPrimitive.content)
        assertEquals("pass", outbound["password"]!!.jsonPrimitive.content)
    }

    @Test
    fun dualPathRoutesAndroidPackagesToForeignOutbound() {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(
            SingboxConfigBuilder.buildVpn(
                config("ws", "primary-secret"),
                foreignConfig = config("ws", "foreign-secret"),
                foreignPackageNames = listOf("com.openai.chatgpt", "com.anthropic.claude")
            )
        ).jsonObject

        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        assertTrue(outbounds.any { it["tag"]?.jsonPrimitive?.content == "proxy-foreign" })

        val rules = root["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val appRule = rules.first { it.containsKey("package_name") }
        assertEquals(
            listOf("com.openai.chatgpt", "com.anthropic.claude"),
            appRule["package_name"]!!.jsonArray.map { it.jsonPrimitive.content }
        )
        assertEquals("proxy-foreign", appRule["outbound"]!!.jsonPrimitive.content)
        assertFalse(appRule.containsKey("process_name"))
    }

    @Test
    fun inboundPortsReadsEveryListenPortFromBuiltConfig() {
        val json = SingboxConfigBuilder.buildMulti(
            listOf(config("hysteria2", "one"), config("tuic", "two")),
            listOf(12001, 12002)
        )
        assertEquals(setOf(12001, 12002), SingboxConfigBuilder.inboundPorts(json))
    }

    @Test
    fun inboundPortsSkipsInboundsWithoutListenPort() {
        val json = """{"inbounds":[{"type":"tun","tag":"tun-in"},{"type":"mixed","listen_port":34567}]}"""
        assertEquals(setOf(34567), SingboxConfigBuilder.inboundPorts(json))
    }

    @Test
    fun inboundPortsIsEmptyForMalformedOrPortlessConfig() {
        assertTrue(SingboxConfigBuilder.inboundPorts("not json").isEmpty())
        assertTrue(SingboxConfigBuilder.inboundPorts("""{"outbounds":[]}""").isEmpty())
    }

    @Test
    fun probeConfigPortsExcludeTheFixedProxyPort() {
        // Regression: a temporary probe core binds random loopback ports, so the core lifecycle
        // must not gate its start on the fixed proxy port (10809). Waiting on 10809 while it was
        // held by another core made every profile probe fail with "Sing-box failed to start".
        val probeConfig = SingboxConfigBuilder.buildMulti(
            listOf(config("hy2", "secret")),
            listOf(12050)
        )
        val ports = SingboxConfigBuilder.inboundPorts(probeConfig)
        assertEquals(setOf(12050), ports)
        assertFalse(
            "Probe config ports must not include the fixed proxy port",
            ports.contains(SingboxConfigBuilder.PROXY_PORT)
        )
    }

    @Test
    fun vpnConfigPortsStillIncludeTheFixedProxyPort() {
        val ports = SingboxConfigBuilder.inboundPorts(
            SingboxConfigBuilder.buildVpn(config("ws", "secret"))
        )
        assertTrue(
            "The VPN config keeps binding the fixed proxy port",
            ports.contains(SingboxConfigBuilder.PROXY_PORT)
        )
    }

}
