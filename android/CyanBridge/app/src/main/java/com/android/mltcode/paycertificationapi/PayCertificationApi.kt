package com.android.mltcode.paycertificationapi

import android.content.Context
import android.util.Log
import com.android.mltcode.paycertification.call.VerificationListener

/**
 * Not the vendor's licence library: CyanBridge does not contain it. MoYoung glasses without a speech licence ask for one
 * whenever their clock is set, and the MoYoung SDK then calls this class by name on the Bluetooth thread; when it was
 * missing the app crashed right after connecting. This stand-in answers nothing, so the glasses stay without the licence,
 * which only their own speech recognition needs.
 */
@Suppress("unused", "UNUSED_PARAMETER")
object PayCertificationApi {
    private const val TAG = "MoyoungW620"

    @JvmStatic
    fun init(context: Context?, deviceName: String?, write: IWrite?) {
        Log.i(TAG, "The glasses ask for a speech licence; CyanBridge does not provide one")
    }

    @JvmStatic
    fun distributionData(data: ByteArray?, listener: VerificationListener?) = Unit
}

/** The SDK implements this to send licence data to the glasses. */
interface IWrite {
    fun onWrite(data: ByteArray?): Boolean
}
