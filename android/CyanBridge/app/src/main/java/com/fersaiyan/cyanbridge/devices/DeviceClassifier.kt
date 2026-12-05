package com.fersaiyan.cyanbridge.devices

import android.os.ParcelUuid
import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass

/**
 * Scan-row family guess for Android. The rules live in the shared [BleDeviceClassifier] (also used by iOS), so both
 * platforms classify the same advert the same way.
 */
object DeviceClassifier {
    fun guessDeviceClass(
        advertisedName: String?,
        serviceUuids: List<ParcelUuid> = emptyList(),
        manufacturerCompanyIds: Set<Int> = emptySet(),
        macAddress: String? = null,
        manufacturerData: Map<Int, ByteArray> = emptyMap(),
    ): DeviceClass = BleDeviceClassifier.guessDeviceClass(
        advertisedName = advertisedName,
        serviceUuids = serviceUuids.map { it.uuid.toString() },
        manufacturerCompanyIds = manufacturerCompanyIds,
        address = macAddress,
        manufacturerData = manufacturerData,
    )
}
