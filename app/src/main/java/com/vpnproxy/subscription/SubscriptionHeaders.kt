package com.vpnproxy.subscription

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Optional per-subscription HTTP headers, entered as a flat JSON object.
 *
 * Only string values are accepted: a number or boolean is far more likely to be a
 * typo than an intended header value, and silently stringifying it hides the mistake.
 */
object SubscriptionHeaders {

    fun parse(raw: String): Map<String, String>? {
        if (raw.isBlank()) return emptyMap()
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val result = linkedMapOf<String, String>()
        for ((key, value) in obj) {
            if (key.isBlank() || !isHeaderName(key)) return null
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
            // OkHttp rejects CR/LF and non-ASCII at request time; fail at input instead.
            if (text.isBlank() || text.any { it.code !in 0x20..0x7e && it != '\t' }) return null
            result[key] = text
        }
        return result
    }

    /** RFC 7230 token: header names are ASCII and cannot contain separators or spaces. */
    private fun isHeaderName(name: String): Boolean =
        name.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'*+-.^_`|~"
        }
}
