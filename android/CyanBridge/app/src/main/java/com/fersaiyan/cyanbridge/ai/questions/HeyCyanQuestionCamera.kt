package com.fersaiyan.cyanbridge.ai.questions

import android.content.Context
import com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanLinkTuning
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler

/** The vendor SDK calls of a HeyCyan question photo. */
internal interface HeyCyanQuestionCamera {
    val isConnected: Boolean

    suspend fun beforePhoto(context: Context)

    fun control(command: ByteArray, onResponse: (dataType: Int, error: Int) -> Unit)
}

internal object HeyCyanSdkQuestionCamera : HeyCyanQuestionCamera {
    override val isConnected: Boolean get() = BleOperateManager.getInstance().isConnected

    override suspend fun beforePhoto(context: Context) = HeyCyanLinkTuning.beforePhoto(context)

    override fun control(command: ByteArray, onResponse: (dataType: Int, error: Int) -> Unit) {
        LargeDataHandler.getInstance().glassesControl(command) { _, response ->
            onResponse(response.dataType, response.errorCode)
        }
    }
}
