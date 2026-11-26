package com.fersaiyan.cyanbridge.glasses.offlineauth.server

 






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

     
    fun isValidAt(nowEpoch: Long = System.currentTimeMillis() / 1000, safetyMarginSec: Long = DEFAULT_MARGIN_SEC): Boolean =
        nowEpoch in issuedEpoch..(expiresEpoch - safetyMarginSec)

     
    fun isNearExpiry(nowEpoch: Long = System.currentTimeMillis() / 1000, refreshAheadSec: Long = DEFAULT_REFRESH_AHEAD_SEC): Boolean =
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
         
        const val DEFAULT_MARGIN_SEC = 60L

         
        const val DEFAULT_REFRESH_AHEAD_SEC = 3600L

         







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
