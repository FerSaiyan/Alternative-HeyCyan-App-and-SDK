package com.fersaiyan.cyanbridge.devices

import android.os.ParcelUuid
import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.oudmon.ble.base.scan.ScanRecord

/**
 * Scan-row family guess for Android. The rules live in the shared [BleDeviceClassifier] (also used by iOS), so both
 * platforms classify the same advert the same way.
 */
object DeviceClassifier {
    /**
     * The services an advert lists, and the ones that name a family although only their data is sent. Those are read
     * from the raw bytes: this scan library does not understand the usual 16-bit service data.
     */
    fun advertisedServices(record: ScanRecord?): List<ParcelUuid> {
        val families = BleDeviceClassifier.familyServicesFromServiceData(BleDeviceClassifier.serviceDataUuids(record?.bytes ?: ByteArray(0)))
        return record?.serviceUuids.orEmpty() + families.map { ParcelUuid.fromString(BleDeviceClassifier.normalizeUuid(it)) }
    }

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
