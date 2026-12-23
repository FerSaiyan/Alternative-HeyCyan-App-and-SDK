package com.android.mltcode.paycertification.call

/** Part of the stand-in for the licence library, see PayCertificationApi. */
interface VerificationListener {
    fun onSuccess()
    fun onError(code: Int)
    fun onUnknown(code: Int)
}
