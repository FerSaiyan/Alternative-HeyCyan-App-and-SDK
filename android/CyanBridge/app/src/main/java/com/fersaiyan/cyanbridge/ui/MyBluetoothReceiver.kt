package com.fersaiyan.cyanbridge.ui
import android.bluetooth.BluetoothDevice
import android.util.Log
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import com.oudmon.ble.base.bluetooth.QCBluetoothCallbackCloneReceiver
import com.oudmon.ble.base.communication.Constants
import com.oudmon.ble.base.communication.LargeDataHandler
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.glasses.GlassModelControlFrameGuard
import org.greenrobot.eventbus.EventBus

/**
 * @author hzy ,
 * @date  2021/1/15
 * <p>
 * "Programs should be written for other people to read,
 * and only incidentally for machines to execute"
 **/
class MyBluetoothReceiver : QCBluetoothCallbackCloneReceiver() {
    override fun connectStatue(device: BluetoothDevice?, connected: Boolean) {
        Log.e("connectStatue","---connectStatue")
        if (DeviceProfileStore.isMetaSelected(MyApplication.getInstance())) return
        if(device !=null && connected){
            val deviceName = try {
                device.name
            } catch (_: SecurityException) {
                null
            }
            if (deviceName != null) {
                DeviceManager.getInstance().deviceName = deviceName
            }
        }else{
            com.fersaiyan.cyanbridge.glasses.HeyCyanCameraVersions.onDisconnected()
            com.fersaiyan.cyanbridge.glasses.GlassesLinkState.report(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.HEYCYAN, false)
            EventBus.getDefault().post(BluetoothEvent(false))
        }
    }

    override fun onServiceDiscovered() {
        if (DeviceProfileStore.isMetaSelected(MyApplication.getInstance())) return
        //do init
        LargeDataHandler.getInstance().initEnable()
        // Must receive a callback before other instructions can be issued
        // eg. set time, sync settings, etc.
        EventBus.getDefault().post(BluetoothEvent(true))
        com.fersaiyan.cyanbridge.glasses.GlassesLinkState.report(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.HEYCYAN, true)
        Log.e("onServiceDiscovered","---onServiceDiscovered")
        BleOperateManager.getInstance().isReady=true
        com.fersaiyan.cyanbridge.glasses.HeyCyanCameraVersions.onConnected(MyApplication.getInstance())
    }

    override fun onCharacteristicChange(address: String?, uuid: String?, data: ByteArray?) {
        if (data != null) {
            // HeyCyan offline gate: tap raw de5bf729 notifies for the auth channel (RCSP/cap/bind
            // replies) and the gated-command 0x03 NAK, BEFORE the cmd-65 guard can drop the short NAK
            // frame. onNotify ignores everything the gate flow is not waiting on.
            com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthRawChannel.onNotify(data)
            com.fersaiyan.cyanbridge.ota.HeyCyanLive.onFrame(data)
            // Drop short/truncated vendor cmd-65 (GlassModelControl) status frames before any app
            // consumer touches them. A frame too short for its declared dataType is an INCOMPLETE,
            // RETRIABLE status under flaky P2P Wi-Fi, not a valid notify; passing it on makes the
            // app's offset-indexing consumers (and the vendor parser) read off the end and throw
            // ArrayIndexOutOfBoundsException. A well-formed notify that follows proceeds normally.
            if (GlassModelControlFrameGuard.shouldDropIncompleteFrame(data)) {
                Log.w(
                    "MyBluetoothReceiver",
                    "Dropping incomplete cmd-65 status frame (len=${data.size}); treating as retriable",
                )
                return
            }
            // Feed all notifications into BleIpBridge so it can try to
            // detect any IP information broadcast over BLE.
            bleIpBridge.onCharacteristicChanged("notify:$uuid", data)
        }
    }

    override fun onCharacteristicRead(uuid: String?, data: ByteArray?) {
        if (uuid != null && data != null) {
            val version = String(data, Charsets.UTF_8)
            when(uuid){
                Constants.CHAR_FIRMWARE_REVISION.toString() -> {
                    Log.e("rom----", version)
                    // rom version
                    MyApplication.getInstance().firmwareVersion = version
                    com.fersaiyan.cyanbridge.devices.DeviceProfileStore.onHeyCyanFirmwareVersion(MyApplication.getInstance(), version)
                }
                Constants.CHAR_HW_REVISION.toString() -> {
                    // hardware version
                    Log.e("hardware----", version)
                    MyApplication.getInstance().hardwareVersion = version
                }
                else -> {
                    // Also send any other characteristic reads through BleIpBridge
                    bleIpBridge.onCharacteristicChanged("read:$uuid", data)
                }
            }
        }
    }


}
