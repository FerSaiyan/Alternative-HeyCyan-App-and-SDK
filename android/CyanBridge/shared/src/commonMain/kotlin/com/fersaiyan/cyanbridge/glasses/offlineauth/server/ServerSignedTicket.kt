package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis

/**
 * A server-signed device-auth ticket: the validity window plus the RSA signature the glasses verify.
 *
 * `mac` is the 12-hex-char, upper-case, separator-free device address the server signed for.
 * `issuedEpoch`/`expiresEpoch` are epoch seconds; the glasses accept the token only while
 * `issuedEpoch <= device_clock <= expiresEpoch`. `signature` is the raw 256-byte RSA-2048 signature.
 */
data class ServerSignedTicket(
    val mac: String,
    val issuedEpoch: Long,
    val expiresEpoch: Long,
    val signature: ByteArray,
) {
    init {
        require(signature.size == HeyCyanServerAuthFrames.SIGNATURE_LEN) {
            "signature must be ${HeyCyanServerAuthFrames.SIGNATURE_LEN} bytes"
        }
    }

    /** True while the ticket window currently covers [nowEpoch] (default now), minus [safetyMarginSec]. */
    fun isValidAt(nowEpoch: Long = platformCurrentTimeMillis() / 1000, safetyMarginSec: Long = DEFAULT_MARGIN_SEC): Boolean =
        nowEpoch in issuedEpoch..(expiresEpoch - safetyMarginSec)

    /** True when the ticket is within [refreshAheadSec] of expiry and worth prefetching a replacement. */
    fun isNearExpiry(nowEpoch: Long = platformCurrentTimeMillis() / 1000, refreshAheadSec: Long = DEFAULT_REFRESH_AHEAD_SEC): Boolean =
        nowEpoch >= expiresEpoch - refreshAheadSec

    override fun equals(other: Any?): Boolean =
        this === other || (other is ServerSignedTicket &&
            mac == other.mac && issuedEpoch == other.issuedEpoch &&
            expiresEpoch == other.expiresEpoch && signature.contentEquals(other.signature))

    override fun hashCode(): Int {
        var r = mac.hashCode()
        r = 31 * r + issuedEpoch.hashCode()
        r = 31 * r + expiresEpoch.hashCode()
        r = 31 * r + signature.contentHashCode()
        return r
    }

    companion object {
        /** Don't present a ticket inside the last minute of its window: clock skew could fail the check. */
        const val DEFAULT_MARGIN_SEC = 60L

        /** Prefetch a fresh ticket when within an hour of expiry, so a sync is never blocked on the network. */
        const val DEFAULT_REFRESH_AHEAD_SEC = 3600L

        /**
         * Builds a ticket from the server's response fields. The server returns `issued`/`expires` in
         * **device-epoch** seconds (`ticketIssued ≈ unix − 946656000`), so we
         * convert them to Unix here — the single invariant everywhere else is that a [ServerSignedTicket]
         * holds Unix seconds (the cache compares to the system clock; the frame builder re-applies the
         * device-epoch offset when encoding the wire window). Converting here, and only here, avoids the
         * double-subtraction that would push the on-wire window negative and fail the firmware's check.
         */
        fun fromServerDeviceEpoch(
            mac: String,
            issuedDeviceEpoch: Long,
            expiresDeviceEpoch: Long,
            signature: ByteArray,
        ): ServerSignedTicket = ServerSignedTicket(
            mac = mac,
            issuedEpoch = HeyCyanServerAuthFrames.fromDeviceEpoch(issuedDeviceEpoch),
            expiresEpoch = HeyCyanServerAuthFrames.fromDeviceEpoch(expiresDeviceEpoch),
            signature = signature,
        )
    }
}
