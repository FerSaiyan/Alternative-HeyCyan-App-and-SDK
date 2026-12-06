package com.fersaiyan.cyanbridge.shared.billing

/**
 * Client-side checks on website checkout links, ported from Android's SubscriptionCheckoutPolicy
 * (which keeps its own copy) for hosts without android.net.Uri: HTTPS only, the checkout session
 * page on the configured checkout host, and the verified HTTPS return link the relay expects.
 */
object ProCheckoutUrlPolicy {
    const val CALLBACK_RESULT_PARAMETER = "result"

    private const val CALLBACK_HOST = "cyanbridgelabs.com"
    private const val CALLBACK_PATH = "/web-subscribe/callback"
    private const val CHECKOUT_SESSIONS_PATH = "/api/billing/checkout-sessions"

    /** The checkout page for a relay: `<relay>/web-subscribe`; blank for a relay URL that is not http(s). */
    fun webCheckoutUrl(relayBaseUrl: String): String {
        val base = relayBaseUrl.trim().trimEnd('/')
        if (!base.startsWith("http://") && !base.startsWith("https://")) return ""
        return "$base/web-subscribe"
    }

    fun isHttps(url: String): Boolean {
        val parsed = ParsedUrl.parse(url) ?: return false
        return parsed.scheme.equals("https", ignoreCase = true) && parsed.host.isNotBlank()
    }

    /** POST target that creates a checkout session: the checkout page's origin plus the sessions path. */
    fun checkoutSessionEndpoint(checkoutPageUrl: String): String {
        val page = ParsedUrl.parse(checkoutPageUrl)
        require(page != null && page.host.isNotBlank()) { "Website checkout URL is invalid" }
        return buildString {
            append(page.scheme).append("://")
            page.userInfo?.let { append(it).append('@') }
            append(page.host)
            if (page.port >= 0) append(':').append(page.port)
            append(CHECKOUT_SESSIONS_PATH)
        }
    }

    /**
     * The session link must be the checkout page itself (same scheme, host, port and path) with a
     * `checkout_session`, and must never carry credentials (`api_token`, user info) or a fragment.
     */
    fun isExpectedCheckoutSessionUrl(checkoutPageUrl: String, checkoutUrl: String): Boolean {
        val page = ParsedUrl.parse(checkoutPageUrl) ?: return false
        val checkout = ParsedUrl.parse(checkoutUrl) ?: return false
        return checkout.scheme.equals(page.scheme, ignoreCase = true) &&
            checkout.host.equals(page.host, ignoreCase = true) &&
            checkout.port == page.port &&
            checkout.path == page.path &&
            checkout.userInfo == null &&
            checkout.fragment == null &&
            checkout.queryParameter("api_token") == null &&
            !checkout.queryParameter("checkout_session").isNullOrBlank()
    }

    /** The verified HTTPS return link Android registers as an app link; [result] is an opaque one-time value. */
    fun createVerifiedCallbackUrl(result: String): String {
        require(result.isNotBlank()) { "Checkout callback result is required" }
        return "https://$CALLBACK_HOST$CALLBACK_PATH?$CALLBACK_RESULT_PARAMETER=${percentEncode(result)}"
    }

    /** The opaque result of a trusted return link, or null for any other link. */
    fun callbackResultFrom(url: String?): String? {
        val parsed = url?.let(ParsedUrl::parse) ?: return null
        val trusted = parsed.scheme.equals("https", ignoreCase = true) &&
            parsed.host.equals(CALLBACK_HOST, ignoreCase = true) &&
            parsed.path == CALLBACK_PATH &&
            parsed.port == -1 &&
            parsed.userInfo == null
        if (!trusted) return null
        return parsed.queryParameter(CALLBACK_RESULT_PARAMETER)?.trim()?.ifBlank { null }
    }

    internal fun percentEncode(value: String): String = buildString {
        value.encodeToByteArray().forEach { byte ->
            val c = byte.toInt().toChar()
            if (byte >= 0 && (c.isLetterOrDigit() || c in "-._~")) {
                append(c)
            } else {
                append('%')
                append(HEX[(byte.toInt() shr 4) and 0xF])
                append(HEX[byte.toInt() and 0xF])
            }
        }
    }

    private const val HEX = "0123456789ABCDEF"
}

/** The parts of an absolute URL that the checkout checks compare; [port] is -1 when absent. */
internal data class ParsedUrl(
    val scheme: String,
    val userInfo: String?,
    val host: String,
    val port: Int,
    val path: String,
    val query: String?,
    val fragment: String?,
) {
    /** First decoded value of [name] in the query (`+` reads as a space, as android.net.Uri does). */
    fun queryParameter(name: String): String? {
        val raw = query ?: return null
        raw.split('&').forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val key = percentDecode(pair.substringBefore('='))
            if (key == name) return percentDecode(pair.substringAfter('=', ""))
        }
        return null
    }

    companion object {
        fun parse(url: String): ParsedUrl? {
            val text = url.trim()
            val schemeEnd = text.indexOf("://")
            if (schemeEnd <= 0) return null
            val scheme = text.substring(0, schemeEnd)
            if (!scheme.all { it.isLetterOrDigit() || it in "+-." }) return null
            var rest = text.substring(schemeEnd + 3)

            val hashAt = rest.indexOf('#')
            val fragment = if (hashAt >= 0) rest.substring(hashAt + 1) else null
            if (hashAt >= 0) rest = rest.substring(0, hashAt)
            val queryAt = rest.indexOf('?')
            val query = if (queryAt >= 0) rest.substring(queryAt + 1) else null
            if (queryAt >= 0) rest = rest.substring(0, queryAt)

            val slashAt = rest.indexOf('/')
            val authority = if (slashAt >= 0) rest.substring(0, slashAt) else rest
            val path = if (slashAt >= 0) rest.substring(slashAt) else ""

            val atAt = authority.lastIndexOf('@')
            val userInfo = if (atAt >= 0) authority.substring(0, atAt) else null
            val hostPort = if (atAt >= 0) authority.substring(atAt + 1) else authority
            val colonAt = hostPort.lastIndexOf(':')
            val host: String
            val port: Int
            if (colonAt >= 0 && !hostPort.endsWith(']')) {
                host = hostPort.substring(0, colonAt)
                val portText = hostPort.substring(colonAt + 1)
                port = if (portText.isEmpty()) -1 else portText.toIntOrNull()?.takeIf { it in 0..65535 } ?: return null
            } else {
                host = hostPort
                port = -1
            }
            if (host.isEmpty()) return null
            return ParsedUrl(scheme, userInfo, host, port, path, query, fragment)
        }

        private fun percentDecode(value: String): String {
            val bytes = ArrayList<Byte>(value.length)
            var i = 0
            while (i < value.length) {
                val c = value[i]
                when {
                    c == '+' -> { bytes += ' '.code.toByte(); i++ }
                    c == '%' && i + 2 < value.length -> {
                        val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
                        if (hex == null) {
                            bytes += c.code.toByte()
                            i++
                        } else {
                            bytes += hex.toByte()
                            i += 3
                        }
                    }
                    else -> {
                        c.toString().encodeToByteArray().forEach { bytes += it }
                        i++
                    }
                }
            }
            return bytes.toByteArray().decodeToString()
        }
    }
}
