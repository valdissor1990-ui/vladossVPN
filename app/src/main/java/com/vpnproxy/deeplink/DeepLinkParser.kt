package com.vpnproxy.deeplink

import com.vpnproxy.subscription.SubscriptionParser
import java.net.URI
import java.net.URLDecoder

/**
 * Turns an inbound VIEW intent into the URL the subscription importer understands.
 *
 * Supported forms:
 * - `vless://`, `vmess://`, `trojan://`, `ss://`, `socks://`, `hysteria2://`, `tuic://`
 * - `vpnproxy://add?url=https%3A%2F%2Fexample.com%2Fsub`
 *
 * Plain HTTPS links are deliberately not claimed: the app must not become the handler
 * for every web link on the device.
 */
object DeepLinkParser {

    fun importUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null

        if (scheme == "vpnproxy") {
            if (uri.host !in setOf("add", "subscribe")) return null
            val value = queryParameter(uri.rawQuery, "url") ?: return null
            return value.takeIf { it.isNotBlank() }
        }

        return trimmed.takeIf { scheme in SubscriptionParser.SUPPORTED_URI_SCHEMES }
    }

    private fun queryParameter(rawQuery: String?, name: String): String? {
        if (rawQuery.isNullOrBlank()) return null
        return rawQuery.split('&').firstNotNullOfOrNull { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) return@firstNotNullOfOrNull null
            val key = runCatching { URLDecoder.decode(part.substring(0, separator), "UTF-8") }.getOrNull()
            if (key != name) return@firstNotNullOfOrNull null
            runCatching { URLDecoder.decode(part.substring(separator + 1), "UTF-8") }.getOrNull()
        }
    }
}
