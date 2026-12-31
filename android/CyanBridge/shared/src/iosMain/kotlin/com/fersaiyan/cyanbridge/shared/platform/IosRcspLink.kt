package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.devices.eyevue.JieliRcsp
import com.fersaiyan.cyanbridge.shared.ota.RcspLink

/** The JieLi update service (AE00) of EyeVue and MoYoung glasses on a connection of its own ([IosFamilyOtaLink]). */
internal class IosRcspLink : RcspLink {
    private val link = IosFamilyOtaLink(JieliRcsp.SERVICE_UUID, JieliRcsp.WRITE_UUID, JieliRcsp.NOTIFY_UUID)
    private var identifier: String? = null

    override val isConnected: Boolean get() = link.isOpen
    override var authenticated = false
    override var onBytes: ((ByteArray) -> Unit)? by link::onBytes

    init {
        link.onLost = { authenticated = false }
    }

    /** Connects to the glasses with this CoreBluetooth [identifier] and finds the service. */
    suspend fun open(identifier: String): Boolean {
        this.identifier = identifier
        return link.open(identifier, OPEN_TIMEOUT_MS)
    }

    fun close() = link.close()

    override suspend fun enable(): Boolean = link.isOpen

    override suspend fun write(data: ByteArray): Boolean = link.write(data)

    override suspend fun reopen(): Boolean {
        link.close()
        return identifier?.let { link.open(it, OPEN_TIMEOUT_MS) } ?: false
    }

    private companion object {
        const val OPEN_TIMEOUT_MS = 12_000L
    }
}
