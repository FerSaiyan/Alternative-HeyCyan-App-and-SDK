package com.fersaiyan.cyanbridge.shared.display

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether phone notifications also go to the display of the glasses, whichever they are. */
object GlassesNotifications {
    /** The phone's permission to read notifications. */
    interface Access {
        fun granted(): Boolean

        /** Leads the user to where the phone gives it. */
        fun ask()
    }

    /** Null on iPhone: iOS keeps other apps' notifications to itself. */
    var access: Access? = null

    private val _forwarding by lazy { MutableStateFlow(DisplaySettings.forwardNotifications.get()) }
    val forwarding: StateFlow<Boolean> get() = _forwarding.asStateFlow()

    /** Returns false while the phone's permission is missing. */
    fun setForwarding(on: Boolean): Boolean {
        if (on && access?.granted() != true) return false
        DisplaySettings.forwardNotifications.set(on)
        _forwarding.value = on
        return true
    }
}
