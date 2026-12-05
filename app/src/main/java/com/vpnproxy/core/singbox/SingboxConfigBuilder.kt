package com.vpnproxy.core.singbox

import com.vpnproxy.BuildConfig
import com.vpnproxy.subscription.SubscriptionParser.ParsedConfig
import com.vpnproxy.logging.LogCollectorHolder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Builds Sing-box outbound configs shared by VPN mode and isolated health probes. */
object SingboxConfigBuilder {
    const val PROXY_PORT = 10809

    /**
     * Tag of the concrete primary outbound when it is packed into a native `urltest`
     * group. Without durability features the primary keeps its plain `proxy` tag.
     */
    const val PROXY_PRIMARY_TAG = "proxy-primary"

    /** Rule-set tags referenced by [RoutingPreset.BYPASS_RU]. */
    const val RU_GEOIP_RULE_SET = "geoip-ru"
    const val RU_GEOSITE_RULE_SET = "geosite-ru"

    /**
     * Native Sing-box log verbosity. Debug builds keep `debug` for diagnostics; release
     * builds downgrade to `warn` because every native line is also routed through the
     * log collector, and a debug flood costs real CPU, GC and battery on-device.
     */
    private val nativeLogLevel: String = if (BuildConfig.DEBUG) "debug" else "warn"

    private fun normalizePath(path: String?): String {
        val value = path?.trim().orEmpty()
        if (value.isEmpty()) return "/"
        return if (value.startsWith("/")) value else "/$value"
    }

    private fun dnsServer(
        type: String,
        tag: String,
        server: String,
        serverPort: Int? = null,
        detour: String? = null
    ): JsonObject = buildJsonObject {
        put("type", type)
        put("tag", tag)
        put("server", server)
        if (serverPort != null) put("server_port", serverPort)
        if (detour != null) {
            require(detour != "direct") {
                "Invalid DNS detour: 'direct' is forbidden in sing-box 1.14.x; libbox rejects it with 'detour to an empty direct outbound makes no sense'."
            }
            put("detour", detour)
        }
    }

    fun build(config: ParsedConfig): String = buildJsonObject {
        put("log", buildJsonObject {
            put("level", nativeLogLevel)
            put("timestamp", true)
        })
        put("inbounds", buildJsonArray {
            add(buildJsonObject {
                put("type", "mixed")
                put("tag", "mixed-in")
                put("listen", "127.0.0.1")
                put("listen_port", PROXY_PORT)
            })
        })
        put("outbounds", buildJsonArray {
            if (!config.isWireGuard()) add(buildOutbound(config))
            add(buildJsonObject { put("type", "direct"); put("tag", "direct") })
        })
        if (config.isWireGuard()) {
            put("endpoints", buildJsonArray { add(buildWireGuardEndpoint(config)) })
        }
        // Explicit final also covers the WireGuard case, where the proxy tag belongs to
        // an endpoint and is not the first outbound in the array.
        put("route", buildJsonObject { put("final", "proxy") })
    }.toString()

    /**
     * @param foreignConfig optional second outbound for AI / selected apps (non-RU exit)
     * @param foreignPackageNames Android package names routed to foreign outbound
     * @param standbys extra ranked servers packed into a native urltest group under the
     *   `proxy` tag when [DurabilityOptions.nativeUrlTestEnabled] is set; ignored otherwise
     * @param durability opt-in transport-durability features (defaults preserve the golden path)
     */
    fun buildVpn(
        config: ParsedConfig,
        options: DiagnosticOptions = DiagnosticOptions(),
        foreignConfig: ParsedConfig? = null,
        foreignPackageNames: List<String> = emptyList(),
        routing: RoutingRules = RoutingRules(),
        standbys: List<ParsedConfig> = emptyList(),
        durability: DurabilityOptions = DurabilityOptions()
    ): String = buildJsonObject {
        put("log", buildJsonObject {
            put("level", nativeLogLevel)
            put("timestamp", true)
        })
        put("dns", buildJsonObject {
            put("servers", buildJsonArray {
                when (options.dnsMode) {
                    "proxy_dot_8888" -> add(dnsServer("tls", "proxy-dot", "8.8.8.8", 853, detour = "proxy"))
                    "direct_udp_8888" -> add(dnsServer("udp", "direct-dns", "8.8.8.8"))
                    "direct_udp_1111" -> add(dnsServer("udp", "direct-dns", "1.1.1.1"))
                    "direct_dot_1111" -> add(dnsServer("tls", "direct-dns", "1.1.1.1", 853))
                    "proxy_dot_1111" -> add(dnsServer("tls", "proxy-dot", "1.1.1.1", 853, detour = "proxy"))
                    "system_no_hijack" -> add(dnsServer("local", "direct-dns", "127.0.0.1"))
                    else -> error("Unsupported diagnostic DNS mode: ${options.dnsMode}")
                }
            })
            put("final", if (options.dnsMode == "proxy_dot_8888" || options.dnsMode == "proxy_dot_1111") "proxy-dot" else "direct-dns")
            put("strategy", "prefer_ipv4")
        })
        put("inbounds", buildJsonArray {
            add(buildJsonObject {
                put("type", "tun")
                put("tag", "tun-in")
                put("interface_name", "vpnproxy0")
                put("address", buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("172.19.0.1/30"))
                    add(kotlinx.serialization.json.JsonPrimitive("fdfe:dcba:9876::1/126"))
                })
                put("mtu", 1400)
                put("auto_route", true)
                put("strict_route", options.strictRoute)
                put("stack", options.tunStack)
            })
            add(buildJsonObject {
                put("type", "mixed")
                put("tag", "local-proxy-in")
                put("listen", "127.0.0.1")
                put("listen_port", PROXY_PORT)
            })
        })
        val packedStandbys = if (durability.nativeUrlTestEnabled) {
            standbys.take(durability.urlTestStandbyCount.coerceIn(0, DurabilityOptions.MAX_STANDBY_COUNT))
        } else emptyList()
        val primaryWireGuard = config.isWireGuard()
        val foreignWireGuard = foreignConfig?.isWireGuard() == true
        val nonWireGuardStandbys = packedStandbys.withIndex().filterNot { it.value.isWireGuard() }
        if (primaryWireGuard || foreignWireGuard || nonWireGuardStandbys.size != packedStandbys.size) {
            put("endpoints", buildJsonArray {
                if (primaryWireGuard) add(buildWireGuardEndpoint(config, "proxy"))
                packedStandbys.forEachIndexed { index, standby ->
                    if (standby.isWireGuard()) add(buildWireGuardEndpoint(standby, "proxy-standby-$index"))
                }
                if (foreignWireGuard) add(buildWireGuardEndpoint(foreignConfig!!, "proxy-foreign"))
            })
        }
        put("outbounds", buildJsonArray {
            // A WireGuard endpoint cannot join a urltest group and cannot be emitted as an
            // outbound. Standbys of other protocols still form a native group; when every
            // standby is WireGuard, durability falls back to the app-level AutoSwitcher.
            val packStandbys = nonWireGuardStandbys.isNotEmpty() && !primaryWireGuard
            if (primaryWireGuard) {
                // The `proxy` tag is provided by the endpoint above.
            } else if (packStandbys) {
                // Durability path: concrete primaries plus a native urltest group that keeps
                // the well-known `proxy` tag, so DNS detour / route.final / local-proxy-in
                // rules keep working while the core fails over between servers by itself.
                add(buildOutbound(config, PROXY_PRIMARY_TAG, durability))
                nonWireGuardStandbys.forEach { (index, standby) ->
                    add(buildOutbound(standby, "proxy-standby-$index", durability))
                }
                add(buildJsonObject {
                    put("type", "urltest")
                    put("tag", "proxy")
                    put("outbounds", buildJsonArray {
                        add(JsonPrimitive(PROXY_PRIMARY_TAG))
                        nonWireGuardStandbys.forEach { (index, _) -> add(JsonPrimitive("proxy-standby-$index")) }
                    })
                    put("url", DurabilityOptions.URL_TEST_PROBE_URL)
                    put("interval", DurabilityOptions.URL_TEST_INTERVAL)
                    put("tolerance", DurabilityOptions.URL_TEST_TOLERANCE_MS)
                    put("idle_timeout", "30m")
                    put("interrupt_exist_connections", false)
                })
            } else {
                // Golden path: the primary is the concrete `proxy` outbound.
                add(buildOutbound(config, "proxy", durability))
            }
            if (foreignConfig != null && foreignPackageNames.isNotEmpty() && !foreignWireGuard) {
                add(buildOutbound(foreignConfig, "proxy-foreign", durability))
            }
            add(buildJsonObject { put("type", "direct"); put("tag", "direct") })
            add(buildJsonObject { put("type", "block"); put("tag", "block") })
        })
        put("route", buildJsonObject {
            put("auto_detect_interface", options.autoDetectInterface)
            if (routing.bypassesRu) {
                put("rule_set", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "local")
                        put("tag", RU_GEOIP_RULE_SET)
                        put("format", "binary")
                        put("path", requireNotNull(routing.geoipRuPath))
                    })
                    add(buildJsonObject {
                        put("type", "local")
                        put("tag", RU_GEOSITE_RULE_SET)
                        put("format", "binary")
                        put("path", requireNotNull(routing.geositeRuPath))
                    })
                })
            }
            put("rules", buildJsonArray {
                add(buildJsonObject { put("action", "sniff") })
                if (options.dnsMode != "system_no_hijack") add(buildJsonObject {
                    put("protocol", "dns")
                    put("action", "hijack-dns")
                })
                // Local network (router, printer, Chromecast) must never traverse the tunnel.
                if (routing.bypassesLan) add(buildJsonObject {
                    put("ip_is_private", true)
                    put("outbound", "direct")
                })
                // Russian domains and addresses stay direct when the user picked bypass_ru.
                if (routing.bypassesRu) add(buildJsonObject {
                    put("rule_set", buildJsonArray {
                        add(JsonPrimitive(RU_GEOSITE_RULE_SET))
                        add(JsonPrimitive(RU_GEOIP_RULE_SET))
                    })
                    put("outbound", "direct")
                })
                if (foreignConfig != null && foreignPackageNames.isNotEmpty()) {
                    add(buildJsonObject {
                        put("package_name", buildJsonArray {
                            foreignPackageNames.forEach { pkg ->
                                add(kotlinx.serialization.json.JsonPrimitive(pkg))
                            }
                        })
                        put("outbound", "proxy-foreign")
                    })
                }
                add(buildJsonObject {
                    put("inbound", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("local-proxy-in")) })
                    put("outbound", "proxy")
                })
            })
            put("final", options.routeFinal)
        })
    }.toString()

    fun buildMulti(
        configs: List<ParsedConfig>,
        ports: List<Int>,
        dnsServers: List<String> = emptyList()
    ): String {
        require(configs.isNotEmpty()) { "At least one Sing-box config is required" }
        require(configs.size == ports.size) { "Every Sing-box config must have a distinct inbound port" }
        require(ports.distinct().size == ports.size) { "Every Sing-box config must have a distinct inbound port" }
        // The probe core has no tunnel yet, so server domains must resolve before the
        // outbound exists. libbox's implicit fallback is the Android system stub, which
        // answers nothing on-device. sing-box 1.14 requires an explicit default resolver
        // for outbound domains; keep a single one because only `final` is consulted.
        val resolver = dnsServers.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("fe80", ignoreCase = true) }
            .distinct()
            .sortedBy { if (':' in it) 1 else 0 }
            .firstOrNull()
            ?: "1.1.1.1"
        return buildJsonObject {
            put("log", buildJsonObject {
                put("level", nativeLogLevel)
                put("timestamp", true)
            })
            put("dns", buildJsonObject {
                put("servers", buildJsonArray {
                    add(dnsServer("udp", "probe-dns", resolver))
                })
                put("final", "probe-dns")
                put("strategy", "prefer_ipv4")
            })
            put("inbounds", buildJsonArray {
                configs.forEachIndexed { index, _ ->
                    add(buildJsonObject {
                        put("type", "mixed")
                        put("tag", "mixed-in-$index")
                        put("listen", "127.0.0.1")
                        put("listen_port", ports[index])
                    })
                }
            })
            if (configs.any { it.isWireGuard() }) {
                put("endpoints", buildJsonArray {
                    configs.forEachIndexed { index, config ->
                        if (config.isWireGuard()) add(buildWireGuardEndpoint(config, "proxy-$index"))
                    }
                })
            }
            put("outbounds", buildJsonArray {
                configs.forEachIndexed { index, config ->
                    if (!config.isWireGuard()) add(buildOutbound(config, "proxy-$index"))
                }
                add(buildJsonObject { put("type", "direct"); put("tag", "direct") })
            })
            put("route", buildJsonObject {
                put("default_domain_resolver", "probe-dns")
                put("rules", buildJsonArray {
                    configs.forEachIndexed { index, _ ->
                        add(buildJsonObject {
                            put("inbound", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("mixed-in-$index")) })
                            put("outbound", "proxy-$index")
                        })
                    }
                })
            })
        }.toString()
    }

    /**
     * Local inbound ports a built config actually binds, derived from its `inbounds[].listen_port`.
     *
     * The core lifecycle waits for these ports before starting instead of assuming the fixed
     * proxy port. A temporary multi-profile probe core binds random loopback ports, so gating it
     * on [PROXY_PORT] made every probe fail while the proxy port was held by another core.
     * Returns an empty set when the config exposes no parseable inbound ports.
     */
    fun inboundPorts(configJson: String): Set<Int> {
        val root = runCatching { Json.parseToJsonElement(configJson) }.getOrNull() as? JsonObject
            ?: return emptySet()
        val inbounds = root["inbounds"] as? JsonArray ?: return emptySet()
        return inbounds.mapNotNull { element ->
            val inbound = element as? JsonObject ?: return@mapNotNull null
            (inbound["listen_port"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..65535 }
        }.toSet()
    }

    private fun parseXhttpExtra(rawExtra: String?): JsonObject? {
        if (rawExtra.isNullOrBlank()) return null
        val element = try {
            Json.parseToJsonElement(rawExtra)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid XHTTP extra JSON: ${e.message}", e)
        }
        val obj = element as? JsonObject ?: throw IllegalArgumentException("XHTTP extra must be a JSON object")
        return obj
    }

    private fun ParsedConfig.isWireGuard(): Boolean =
        transport.equals("wireguard", ignoreCase = true) || transport.equals("wg", ignoreCase = true)

    /**
     * sing-box 1.14 serves WireGuard as an endpoint, not as a regular outbound.
     * `proxy` stays the route target: endpoints are addressable by tag just like outbounds.
     */
    fun buildWireGuardEndpoint(config: ParsedConfig, tag: String = "proxy"): JsonObject {
        require(config.isWireGuard()) { "Not a WireGuard profile: ${config.transport}" }
        val extra = config.extra?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        }
        val addresses = (extra?.get("local_address") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { value -> value.isNotBlank() } }
            .orEmpty()
        require(addresses.isNotEmpty()) { "WireGuard profile has no local address" }
        require(config.uuid.isNotBlank()) { "WireGuard profile has no private key" }
        val peerPublicKey = config.password?.takeIf { it.isNotBlank() }
        require(peerPublicKey != null) { "WireGuard profile has no peer public key" }
        require(config.address.isNotBlank() && config.port in 1..65535) {
            "WireGuard profile has no valid peer endpoint"
        }
        val allowedIps = (extra?.get("allowed_ips") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { value -> value.isNotBlank() } }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf("0.0.0.0/0", "::/0")
        val mtu = (extra?.get("mtu") as? JsonPrimitive)?.intOrNull?.takeIf { it in 576..65535 } ?: 1408
        val keepalive = (extra?.get("keepalive") as? JsonPrimitive)?.intOrNull?.takeIf { it in 0..65535 }
        val reserved = (extra?.get("reserved") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.intOrNull?.takeIf { value -> value in 0..255 } }
            ?.takeIf { it.size == 3 }
        val preSharedKey = (extra?.get("preshared_key") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }

        return buildJsonObject {
            put("type", "wireguard")
            put("tag", tag)
            put("address", buildJsonArray { addresses.forEach { add(JsonPrimitive(it)) } })
            put("private_key", config.uuid)
            put("mtu", mtu)
            put("peers", buildJsonArray {
                add(buildJsonObject {
                    put("address", config.address)
                    put("port", config.port)
                    put("public_key", peerPublicKey)
                    preSharedKey?.let { put("pre_shared_key", it) }
                    put("allowed_ips", buildJsonArray { allowedIps.forEach { add(JsonPrimitive(it)) } })
                    keepalive?.let { put("persistent_keepalive_interval", it) }
                    reserved?.let { values ->
                        put("reserved", buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
                    }
                })
            })
        }
    }

    fun buildOutbound(
        config: ParsedConfig,
        tag: String = "proxy",
        durability: DurabilityOptions = DurabilityOptions()
    ): JsonObject {
        val transportKey = config.transport.lowercase()
        require(transportKey != "wireguard" && transportKey != "wg") {
            "WireGuard profiles must be built as endpoints with buildWireGuardEndpoint()"
        }
        val isHy2 = transportKey == "hysteria2" || transportKey == "hy2"
        val isTuic = transportKey == "tuic"
        val isShadowsocks = transportKey == "shadowsocks" || transportKey == "ss"
        val isSocks = transportKey == "socks" || transportKey == "socks5"
        val isTrojan = transportKey == "trojan"
        val isVmess = transportKey == "vmess"
        val isVless = !isHy2 && !isTuic && !isShadowsocks && !isSocks && !isTrojan && !isVmess
        if (BuildConfig.IS_PLAY_STORE) {
            val encryptedTransport = when {
                isSocks -> false
                isVless -> config.security.equals("tls", ignoreCase = true) ||
                    config.security.equals("reality", ignoreCase = true)
                isShadowsocks -> config.security.isBlank() ||
                    (!config.security.equals("none", ignoreCase = true) &&
                        !config.security.equals("plain", ignoreCase = true))
                else -> true // VMess uses protocol encryption; Trojan/Hy2/TUIC require TLS.
            }
            require(encryptedTransport) {
                "This profile does not provide an encrypted transport and is disabled in the Play Store build."
            }
            val usesTls = isHy2 || isTuic || isTrojan ||
                config.security.equals("tls", ignoreCase = true) ||
                config.security.equals("reality", ignoreCase = true)
            require(!usesTls || !config.insecure) {
                "Certificate verification cannot be disabled in the Play Store build."
            }
        }
        require(isVless || isHy2 || isTuic || isShadowsocks || isSocks || isTrojan || isVmess) {
            "Unsupported Sing-box outbound: ${config.transport}"
        }
        if (isVless) {
            require(transportKey in setOf("", "tcp", "raw", "none", "vless", "ws", "grpc", "http", "httpupgrade", "quic", "xhttp")) {
                "Unsupported VLESS transport for sing-box-lx 1.14.3: ${config.transport}"
            }
        }

        return buildJsonObject {
            put(
                "type",
                when {
                    isHy2 -> "hysteria2"
                    isTuic -> "tuic"
                    isShadowsocks -> "shadowsocks"
                    isSocks -> "socks"
                    isTrojan -> "trojan"
                    isVmess -> "vmess"
                    else -> "vless"
                }
            )
            put("tag", tag)
            put("server", config.address)
            put("server_port", config.port)

            when {
                isHy2 -> {
                    LogCollectorHolder.get()?.info(
                        "SingboxConfigBuilder",
                        "Hysteria2 outbound summary: profile=${config.name} server=${config.address}:${config.port} sni=${config.sni ?: "unset"} authPresent=${!(config.password ?: config.uuid).isNullOrBlank()} obfsType=${config.obfsType ?: "none"} obfsPasswordPresent=${!config.obfsPassword.isNullOrBlank()} insecure=${config.insecure} alpn=${config.alpn} fingerprintPresent=${!config.fingerprint.isNullOrBlank()}"
                    )
                    put("password", config.password ?: config.uuid)
                    config.obfsType?.takeIf { it.isNotBlank() }?.let { obfsType ->
                        put("obfs", buildJsonObject {
                            put("type", obfsType)
                            config.obfsPassword?.takeIf { it.isNotBlank() }?.let { put("password", it) }
                        })
                    }
                }
                isTuic -> {
                    put("uuid", config.uuid)
                    put("password", config.password.orEmpty())
                    put("congestion_control", config.congestionControl.ifBlank { "bbr" })
                    put("udp_relay_mode", "native")
                }
                isShadowsocks -> {
                    put("method", config.security.ifBlank { "aes-256-gcm" })
                    put("password", config.password ?: config.uuid)
                }
                isSocks -> {
                    put("version", "5")
                    config.uuid.takeIf { it.isNotBlank() }?.let { put("username", it) }
                    config.password?.takeIf { it.isNotBlank() }?.let { put("password", it) }
                }
                isTrojan -> put("password", config.password ?: config.uuid)
                isVmess -> {
                    put("uuid", config.uuid)
                    put("security", "auto")
                    put("alter_id", 0)
                }
                else -> {
                    put("uuid", config.uuid)
                    config.flow?.takeIf { it.isNotBlank() }?.let { put("flow", it) }
                }
            }

            val streamNetwork = when {
                isVmess || isTrojan -> config.mode?.lowercase()?.takeIf { it.isNotBlank() }
                isVless -> transportKey
                else -> null
            }
            if (isVless || ((isVmess || isTrojan) && streamNetwork != null && streamNetwork !in setOf("tcp", "raw", "none", ""))) {
                when (streamNetwork ?: transportKey) {
                    "ws" -> put("transport", buildJsonObject {
                        put("type", "ws")
                        put("path", normalizePath(config.path))
                        config.host?.takeIf { it.isNotBlank() }?.let { host ->
                            put("headers", buildJsonObject { put("Host", host) })
                        }
                    })
                    "grpc" -> put("transport", buildJsonObject {
                        put("type", "grpc")
                        put("service_name", config.path.orEmpty())
                    })
                    "http" -> put("transport", buildJsonObject {
                        put("type", "http")
                        config.path?.takeIf { it.isNotBlank() }?.let { put("path", normalizePath(it)) }
                        config.host?.takeIf { it.isNotBlank() }?.let { host ->
                            put("host", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(host)) })
                        }
                    })
                    "httpupgrade" -> put("transport", buildJsonObject {
                        put("type", "httpupgrade")
                        put("path", normalizePath(config.path))
                        config.host?.takeIf { it.isNotBlank() }?.let { put("host", it) }
                    })
                    "quic" -> put("transport", buildJsonObject { put("type", "quic") })
                    "xhttp" -> put("transport", buildJsonObject {
                        val extraObject = config.extra?.takeIf { it.isNotBlank() }?.let { parseXhttpExtra(it) }
                        val allowedKeys = setOf(
                            "host", "path", "mode", "headers",
                            "x_padding_bytes", "x_padding_obfs_mode", "x_padding_key",
                            "x_padding_header", "x_padding_placement", "x_padding_method",
                            "no_grpc_header", "no_sse_header",
                            "uplink_http_method",
                            "session_placement", "session_key"
                        )
                        val includedKeys = mutableListOf<String>()
                        val omittedKeys = mutableListOf<String>()
                        extraObject?.forEach { (key, value) ->
                            if (key == "type") { omittedKeys += key; return@forEach }
                            if (value is JsonNull) { omittedKeys += key; return@forEach }
                            val singBoxKey = when (key) {
                                "sessionIDPlacement", "sessionIdPlacement", "sessionPlacement",
                                "session_id_placement" -> "session_placement"
                                "sessionIDKey", "sessionIdKey", "sessionKey",
                                "session_id_key" -> "session_key"
                                "noGRPCHeader", "noGrpcHeader" -> "no_grpc_header"
                                "noSSEHeader", "noSseHeader" -> "no_sse_header"
                                "uplinkHTTPMethod" -> "uplink_http_method"
                                "xPaddingBytes" -> "x_padding_bytes"
                                "xPaddingObfsMode" -> "x_padding_obfs_mode"
                                "xPaddingKey" -> "x_padding_key"
                                "xPaddingHeader" -> "x_padding_header"
                                "xPaddingPlacement" -> "x_padding_placement"
                                "xPaddingMethod" -> "x_padding_method"
                                else -> key.replace('-', '_').replace(Regex("([a-z0-9])([A-Z])")) { match ->
                                    "${match.groupValues[1]}_${match.groupValues[2]}"
                                }.lowercase()
                            }
                            if (value is JsonPrimitive && value.isString && value.content.isBlank()) { omittedKeys += key; return@forEach }
                            if (value is JsonPrimitive && value.booleanOrNull == false) { omittedKeys += key; return@forEach }
                            if (value is JsonPrimitive && value.intOrNull == 0) { omittedKeys += key; return@forEach }
                            if (singBoxKey in allowedKeys) {
                                if (singBoxKey == "path" && value is JsonPrimitive && value.isString) {
                                    put(singBoxKey, JsonPrimitive(normalizePath(value.content)))
                                } else {
                                    put(singBoxKey, value)
                                }
                                includedKeys += singBoxKey
                            } else omittedKeys += key
                        }
                        LogCollectorHolder.get()?.info("SingboxConfigBuilder", "XHTTP included keys=${includedKeys.distinct().sorted()}")
                        LogCollectorHolder.get()?.info("SingboxConfigBuilder", "XHTTP omitted keys=${omittedKeys.distinct().sorted()}")
                        put("type", "xhttp")
                        config.host?.takeIf { it.isNotBlank() }?.let { put("host", it) }
                        config.path?.takeIf { it.isNotBlank() }?.let { put("path", normalizePath(it)) }
                        val finalMode = config.mode?.takeIf { it.isNotBlank() } ?: "auto"
                        put("mode", finalMode)
                        LogCollectorHolder.get()?.info(
                            "SingboxConfigBuilder",
                            "XHTTP outbound summary: profile=${config.name} server=${config.address}:${config.port} inputMode=${config.mode ?: "unset"} extraMode=${extraObject?.get("mode")?.toString() ?: "unset"} finalMode=$finalMode pathPresent=${!config.path.isNullOrBlank()} hostPresent=${!config.host.isNullOrBlank()} includedKeys=${includedKeys.distinct().sorted()} omittedKeys=${omittedKeys.distinct().sorted()}"
                        )
                    })
                }
            }

            val needsTls = isHy2 || isTuic || isTrojan ||
                config.security.equals("tls", true) ||
                config.security.equals("reality", true)
            if (needsTls) {
                put("tls", buildJsonObject {
                    put("enabled", true)
                    val sni = config.sni?.takeIf { it.isNotBlank() }
                    val host = config.host?.takeIf { it.isNotBlank() && Regex("^[A-Za-z0-9.-]+$").matches(it) && it.contains(".") }
                    val serverName = sni ?: host ?: config.address
                    val source = when { sni != null -> "sni"; host != null -> "host"; else -> "address" }
                    LogCollectorHolder.get()?.info("SingboxConfigBuilder", "TLS server_name=$serverName source=$source")
                    put("server_name", serverName)
                    // Anti-DPI: split the TLS handshake so SNI / record-length fingerprinting fails.
                    if (durability.tlsFragmentEnabled) put("fragment", true)
                    if (durability.tlsRecordFragmentEnabled) put("record_fragment", true)
                    when {
                        isVless -> {
                            put("insecure", config.insecure)
                            if (config.alpn.isNotEmpty()) {
                                put("alpn", JsonArray(config.alpn.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                            }
                            put("utls", buildJsonObject {
                                put("enabled", true)
                                put("fingerprint", durability.utlsFingerprint
                                    ?: config.fingerprint?.takeIf { it.isNotBlank() }
                                    ?: "chrome")
                            })
                            if (config.security.equals("reality", true)) {
                                require(!config.publicKey.isNullOrBlank()) { "VLESS Reality public key (pbk) is missing" }
                                put("reality", buildJsonObject {
                                    put("enabled", true)
                                    put("public_key", config.publicKey)
                                    put("short_id", config.shortId.orEmpty())
                                })
                            }
                        }
                        isVmess -> {
                            put("utls", buildJsonObject {
                                put("enabled", true)
                                put("fingerprint", durability.utlsFingerprint
                                    ?: config.fingerprint?.takeIf { it.isNotBlank() }
                                    ?: "chrome")
                            })
                            put("insecure", config.insecure)
                        }
                        else -> {
                            put("insecure", config.insecure)
                            if (config.alpn.isNotEmpty()) {
                                put("alpn", JsonArray(config.alpn.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                            }
                            // Hysteria 2 Xray imports may specify a TLS client fingerprint; a
                            // durability override applies to any TLS transport.
                            val fingerprint = durability.utlsFingerprint
                                ?: config.fingerprint?.takeIf { it.isNotBlank() }
                            if (fingerprint != null && (isHy2 || durability.utlsFingerprint != null)) {
                                put("utls", buildJsonObject {
                                    put("enabled", true)
                                    put("fingerprint", fingerprint)
                                })
                            }
                            config.pinSHA256?.takeIf { it.isNotBlank() }?.let { pin ->
                                put("certificate_public_key_sha256", buildJsonArray {
                                    add(kotlinx.serialization.json.JsonPrimitive(pin))
                                })
                            }
                        }
                    }
                })
            }
        }
    }
}
