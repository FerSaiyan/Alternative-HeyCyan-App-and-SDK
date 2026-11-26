package com.fersaiyan.cyanbridge.glasses.offlineauth.server

 









class HeyCyanTicketCache(private val store: Store) {

     
    interface Store {
        fun read(mac: String): String?
        fun write(mac: String, value: String)
        fun remove(mac: String)
    }

     
    fun getValid(mac: String, nowEpoch: Long = System.currentTimeMillis() / 1000): ServerSignedTicket? {
        val key = normalize(mac)
        val raw = store.read(key) ?: return null
        val ticket = runCatching { deserialize(raw) }.getOrNull()
        if (ticket == null) {
            store.remove(key)
            return null
        }
        return ticket.takeIf { it.isValidAt(nowEpoch) }
    }

     
    fun peek(mac: String): ServerSignedTicket? =
        store.read(normalize(mac))?.let { runCatching { deserialize(it) }.getOrNull() }

    fun put(ticket: ServerSignedTicket) {
        store.write(normalize(ticket.mac), serialize(ticket))
    }

    fun clear(mac: String) {
        store.remove(normalize(mac))
    }

    companion object {
         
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
