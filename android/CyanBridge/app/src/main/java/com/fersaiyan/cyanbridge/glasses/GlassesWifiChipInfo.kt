package com.fersaiyan.cyanbridge.glasses

 




object GlassesWifiChipInfo {
    @Volatile var hardwareVersion: String? = null
        private set
    @Volatile var firmwareVersion: String? = null
        private set

    fun record(hardware: String?, firmware: String?) {
        hardware?.trim()?.takeIf { it.isNotEmpty() }?.let { hardwareVersion = it }
        firmware?.trim()?.takeIf { it.isNotEmpty() }?.let { firmwareVersion = it }
    }

    fun clear() {
        hardwareVersion = null
        firmwareVersion = null
    }
}
