package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.posix.AF_INET
import platform.posix.sockaddr
import platform.posix.sockaddr_in

/**
 * The phone's own Wi-Fi address, for guessing the glasses' address on their hotspot
 * ([HeyCyanHotspotPlan.gatewayGuess]). iOS has no public route table; Android reads the hotspot network's gateway.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosNetworkInterfaces {
    data class Ipv4(val address: String, val netmask: String?)

    /** The IPv4 address and netmask of [interfaceName] (`en0` is the iPhone's Wi-Fi), or null when it has none. */
    fun wifiIpv4(interfaceName: String = "en0"): Ipv4? = memScoped {
        val head = alloc<CPointerVar<ifaddrs>>()
        if (getifaddrs(head.ptr) != 0) return@memScoped null
        try {
            var cursor = head.value
            while (cursor != null) {
                val entry = cursor.pointed
                val family = entry.ifa_addr?.pointed?.sa_family?.toInt()
                if (family == AF_INET && entry.ifa_name?.toKString() == interfaceName) {
                    val address = entry.ifa_addr?.ipv4() ?: return@memScoped null
                    return@memScoped Ipv4(address, entry.ifa_netmask?.ipv4())
                }
                cursor = entry.ifa_next
            }
            null
        } finally {
            freeifaddrs(head.value)
        }
    }

    /** `in_addr.s_addr` is in network byte order: its first byte in memory is the first octet. */
    private fun CPointer<sockaddr>.ipv4(): String {
        val raw = reinterpret<sockaddr_in>().pointed.sin_addr.s_addr
        return (0 until 4).joinToString(".") { index -> ((raw shr (8 * index)) and 0xFFu).toString() }
    }
}
