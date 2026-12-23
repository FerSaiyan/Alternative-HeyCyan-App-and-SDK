package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis

/**
 * Per-device cache of the server-signed ticket (a cached offline ticket, per device).
 * While a cached ticket's window is still valid the glasses can be unlocked with no network call, so
 * the signing server is contacted at most about once per ticket lifetime (nominally 48 h) per device.
 *
 * Storage is behind [Store] so the cache is pure and JVM-unit-testable; the production binding writes
 * to the app's encrypted preferences. Tickets are serialized to a compact, dependency-free line
 * (`mac|issued|expires|hexSignature`) rather than JSON, so neither the cache nor its tests need
 * org.json (which is not available in plain JVM unit tests).
 */
class HeyCyanTicketCache(private val store: Store) {

    /** Minimal key/value seam: values are opaque strings keyed by normalized MAC. */
    interface Store {
        fun read(mac: String): String?
        fun write(mac: String, value: String)
        fun remove(mac: String)
    }

    /** Returns the cached ticket for [mac] if present and still valid now, else null. */
    fun getValid(mac: String, nowEpoch: Long = platformCurrentTimeMillis() / 1000): ServerSignedTicket? {
        val key = normalize(mac)
        val raw = store.read(key) ?: return null
        val ticket = runCatching { deserialize(raw) }.getOrNull()
        if (ticket == null) {
            store.remove(key)
            return null
        }
        return ticket.takeIf { it.isValidAt(nowEpoch) }
    }

    /** Returns any cached ticket for [mac] regardless of validity (for near-expiry prefetch checks). */
    fun peek(mac: String): ServerSignedTicket? =
        store.read(normalize(mac))?.let { runCatching { deserialize(it) }.getOrNull() }

    fun put(ticket: ServerSignedTicket) {
        store.write(normalize(ticket.mac), serialize(ticket))
    }

    fun clear(mac: String) {
        store.remove(normalize(mac))
    }

    companion object {
        /** 12 hex chars, upper-case, no separators — the form the server signs and the firmware uses. */
        fun normalize(mac: String): String =
            mac.filter { it.isLetterOrDigit() }.uppercase()

        fun serialize(t: ServerSignedTicket): String =
            listOf(
                normalize(t.mac),
                t.issuedEpoch.toString(),
                t.expiresEpoch.toString(),
                HeyCyanSignatureCodec.encodeHex(t.signature),
            ).joinToString("|")

        fun deserialize(raw: String): ServerSignedTicket {
            val parts = raw.split("|")
            require(parts.size == 4) { "malformed cached ticket" }
            return ServerSignedTicket(
                mac = parts[0],
                issuedEpoch = parts[1].toLong(),
                expiresEpoch = parts[2].toLong(),
                signature = HeyCyanSignatureCodec.decodeHex(parts[3]),
            )
        }
    }
}
