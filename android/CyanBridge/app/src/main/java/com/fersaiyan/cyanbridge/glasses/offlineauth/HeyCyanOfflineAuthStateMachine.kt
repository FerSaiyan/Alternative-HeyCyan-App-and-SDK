package com.fersaiyan.cyanbridge.glasses.offlineauth

 
enum class OfflineUnlockResult {
     
    SUCCESS,

     
    NOT_REQUIRED,

     
    ALREADY_UNLOCKED,

     
    AUTH_FAILED,

     
    BIND_REJECTED,

     
    BOUND_TO_OTHER,

     
    NOT_CONNECTED,

     
    TRANSPORT_ERROR,

     
    DISABLED,

     
    IN_PROGRESS,

     



    ACTIVATION_UNAVAILABLE,
}

 












class HeyCyanOfflineAuthStateMachine(
    private val transport: GlassesAuthTransport,
    private val symmetricAuth: HeyCyanSymmetricAuth = HeyCyanSymmetricAuth(),
     
    private val bindPressWindowMs: Long = HeyCyanAuthProtocol.BIND_BUTTON_WINDOW_MS,
     
    private val bindPollIntervalMs: Long = 1_000L,
     





    private val serverDeviceAuth: (suspend () -> OfflineUnlockResult)? = null,
     




    private val legacyDeviceAuthAllowed: Boolean = false,
) {
     
    val steps: List<String> get() = _steps
    private val _steps = mutableListOf<String>()

     
    var lastCapabilityByte: Int? = null
        private set
    var deviceAuthOk: Boolean? = null
        private set
    var bindOk: Boolean? = null
        private set

    private fun log(step: String) {
        _steps += step
    }

    suspend fun unlock(): OfflineUnlockResult {
        _steps.clear()
        lastCapabilityByte = null
        deviceAuthOk = null
        bindOk = null
        if (!transport.isConnected()) {
            log("not-connected")
            return OfflineUnlockResult.NOT_CONNECTED
        }
        return try {
            runUnlock()
        } catch (t: Throwable) {
            log("transport-error:${t.message}")
            OfflineUnlockResult.TRANSPORT_ERROR
        }
    }

    private suspend fun runUnlock(): OfflineUnlockResult {
         
        val capResp = transport.send(HeyCyanAuthProtocol.capabilityQueryFrame())
        val capByte = HeyCyanAuthProtocol.capabilityByteOf(capResp.payload)
            ?: capResp.payload.firstOrNull()?.toInt()?.and(0xFF)
            ?: run {
                log("capability-empty")
                return OfflineUnlockResult.TRANSPORT_ERROR
            }
        lastCapabilityByte = capByte
        val requirement = HeyCyanAuthProtocol.parseCapability(capByte)
        log("capability=0x%02X authReq=%b bindReq=%b".format(capByte, requirement.deviceAuthRequired, requirement.bindRequired))
        if (!requirement.anyRequired) {
            return OfflineUnlockResult.NOT_REQUIRED
        }
        if (requirement.deviceAuthRequired && serverDeviceAuth == null && !legacyDeviceAuthAllowed) {
            log("activation-unavailable")
            deviceAuthOk = false
            return OfflineUnlockResult.ACTIVATION_UNAVAILABLE
        }

        if (serverDeviceAuth != null) {
             
             
             
             
            if (requirement.deviceAuthRequired) {
                log("server-device-auth")
                when (val r = serverDeviceAuth.invoke()) {
                    OfflineUnlockResult.SUCCESS -> Unit
                    else -> {
                        deviceAuthOk = false
                        return r
                    }
                }
                deviceAuthOk = true
            }
            if (requirement.bindRequired) {
                when (val r = runServerUnitBind()) {
                    OfflineUnlockResult.SUCCESS, OfflineUnlockResult.ALREADY_UNLOCKED -> Unit
                    else -> return r
                }
            }
        } else {
             
            if (requirement.deviceAuthRequired) {
                when (val r = runDeviceAuth()) {
                    OfflineUnlockResult.SUCCESS -> Unit  
                    else -> return r
                }
            }
            if (requirement.bindRequired) {
                when (val r = runBind()) {
                    OfflineUnlockResult.SUCCESS, OfflineUnlockResult.ALREADY_UNLOCKED -> Unit
                    else -> return r
                }
            }
        }

        log("unlock-complete")
        return OfflineUnlockResult.SUCCESS
    }

     
    private suspend fun runDeviceAuth(): OfflineUnlockResult {
         
        val challengeResp = transport.send(HeyCyanAuthProtocol.authResetFrame())
        val challenge = normalizeChallenge(challengeResp.payload)
        if (challenge == null) {
            log("challenge-bad-len:${challengeResp.payload.size}")
            return OfflineUnlockResult.AUTH_FAILED
        }
        val response = symmetricAuth.respondTo(challenge)
        val authResp = transport.send(HeyCyanAuthProtocol.authResponseFrame(response))
        val ok = authResp.payload.firstOrNull()?.toInt()?.and(0xFF) == HeyCyanAuthProtocol.RCSP_AUTH_OK
        deviceAuthOk = ok
        log("device-auth=${if (ok) "ok" else "fail"}")
        return if (ok) OfflineUnlockResult.SUCCESS else OfflineUnlockResult.AUTH_FAILED
    }

     
    private fun normalizeChallenge(payload: ByteArray): ByteArray? = when {
        payload.size == HeyCyanAuthProtocol.CHALLENGE_LEN -> payload
        payload.size == HeyCyanAuthProtocol.CHALLENGE_LEN + 1 &&
            payload[0].toInt() and 0xFF == HeyCyanAuthProtocol.RCSP_TYPE_CHALLENGE ->
            payload.copyOfRange(1, payload.size)
        else -> null
    }

     




    private suspend fun runServerUnitBind(): OfflineUnlockResult {
        val statusResp = transport.send(HeyCyanAuthProtocol.bindStatusFrame())
        when (val status = HeyCyanAuthProtocol.bindStatusOf(statusResp.payload)) {
            HeyCyanAuthProtocol.SERVER_BIND_LINKED -> {
                log("bind-status=linked")
                bindOk = true
                return OfflineUnlockResult.ALREADY_UNLOCKED
            }
            HeyCyanAuthProtocol.SERVER_BIND_OTHER_CONTROLLER -> {
                log("bind-status=other-controller")
                return OfflineUnlockResult.BOUND_TO_OTHER
            }
            HeyCyanAuthProtocol.SERVER_BIND_UNREGISTERED -> log("bind-status=unregistered")
            else -> {
                log("bind-status=unexpected:${status ?: "none"}")
                return OfflineUnlockResult.TRANSPORT_ERROR
            }
        }
        transport.onPromptFrontButton()
        log("bind-prompt-front-button")
        val pressResp = transport.send(HeyCyanAuthProtocol.bindRequestFrame())
        return if (HeyCyanAuthProtocol.serverBindPressed(pressResp.payload)) {
            log("bind=ok")
            bindOk = true
            OfflineUnlockResult.SUCCESS
        } else {
            log("bind=rejected")
            bindOk = false
            OfflineUnlockResult.BIND_REJECTED
        }
    }

    private suspend fun runBind(): OfflineUnlockResult {
         
        val statusResp = transport.send(HeyCyanAuthProtocol.bindStatusFrame())
        when (HeyCyanAuthProtocol.bindStatusOf(statusResp.payload)) {
            HeyCyanAuthProtocol.BIND_STATUS_BOUND_SELF -> {
                log("bind-status=bound-self")
                bindOk = true
                return OfflineUnlockResult.ALREADY_UNLOCKED
            }
            HeyCyanAuthProtocol.BIND_STATUS_BOUND_OTHER -> {
                log("bind-status=bound-other")
                return OfflineUnlockResult.BOUND_TO_OTHER
            }
            HeyCyanAuthProtocol.BIND_STATUS_UNBOUND -> log("bind-status=unbound")
            else -> log("bind-status=unknown")
        }

         
        transport.onPromptFrontButton()
        log("bind-prompt-front-button")
        val armResp = transport.send(HeyCyanAuthProtocol.bindRequestFrame())
         
        if (HeyCyanAuthProtocol.bindStatusOf(armResp.payload) == HeyCyanAuthProtocol.BIND_RESULT_OK) {
            log("bind=ok")
            bindOk = true
            return OfflineUnlockResult.SUCCESS
        }
         
        val deadline = bindPressWindowMs
        var waited = 0L
        while (waited < deadline) {
            kotlinx.coroutines.delay(bindPollIntervalMs)
            waited += bindPollIntervalMs
            val poll = transport.send(HeyCyanAuthProtocol.bindStatusFrame())
            when (HeyCyanAuthProtocol.bindStatusOf(poll.payload)) {
                HeyCyanAuthProtocol.BIND_STATUS_BOUND_SELF -> {
                    log("bind=ok")
                    bindOk = true
                    return OfflineUnlockResult.SUCCESS
                }
                HeyCyanAuthProtocol.BIND_STATUS_BOUND_OTHER -> {
                    log("bind-status=bound-other")
                    return OfflineUnlockResult.BOUND_TO_OTHER
                }
                else -> Unit  
            }
        }
        log("bind=rejected")
        bindOk = false
        return OfflineUnlockResult.BIND_REJECTED
    }
}
