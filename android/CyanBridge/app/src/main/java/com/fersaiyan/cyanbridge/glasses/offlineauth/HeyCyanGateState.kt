package com.fersaiyan.cyanbridge.glasses.offlineauth

 





object HeyCyanGateState {

    @Volatile var capabilityByte: Int? = null
        private set

    @Volatile var deviceAuthOk: Boolean? = null
        private set

    @Volatile var bindOk: Boolean? = null
        private set

    @Volatile var lastNakCommand: Int? = null
        private set

    @Volatile var lastUnlockResult: OfflineUnlockResult? = null
        private set

    fun recordRun(capabilityByte: Int?, deviceAuthOk: Boolean?, bindOk: Boolean?, result: OfflineUnlockResult) {
        capabilityByte?.let { this.capabilityByte = it }
        this.deviceAuthOk = deviceAuthOk
        this.bindOk = bindOk
        this.lastUnlockResult = result
    }

    fun recordNak(cmdId: Int) {
        lastNakCommand = cmdId
    }

    fun clear() {
        capabilityByte = null
        deviceAuthOk = null
        bindOk = null
        lastNakCommand = null
        lastUnlockResult = null
    }

     
    fun diagnostics(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        capabilityByte?.let { out["gate_capability_byte"] = "0x%02X".format(it) }
        deviceAuthOk?.let { out["gate_device_auth"] = if (it) "ok" else "fail" }
        bindOk?.let { out["gate_bind"] = if (it) "ok" else "fail" }
        lastNakCommand?.let { out["gate_last_nak_cmd"] = "0x%02X".format(it) }
        lastUnlockResult?.let { out["gate_last_unlock_result"] = it.name }
        return out
    }
}
