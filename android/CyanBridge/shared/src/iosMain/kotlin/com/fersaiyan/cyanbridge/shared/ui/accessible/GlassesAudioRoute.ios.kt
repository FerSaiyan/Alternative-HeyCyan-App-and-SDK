package com.fersaiyan.cyanbridge.shared.ui.accessible

import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.availableInputs
import platform.AVFAudio.currentRoute

private val BLUETOOTH_PORTS = setOf(AVAudioSessionPortBluetoothHFP, AVAudioSessionPortBluetoothA2DP, AVAudioSessionPortBluetoothLE)

/** A Bluetooth output in the current route, or a Bluetooth HFP microphone among the inputs. */
actual fun glassesAudioConnected(): Boolean? {
    val session = AVAudioSession.sharedInstance()
    val outputs = session.currentRoute.outputs.filterIsInstance<AVAudioSessionPortDescription>()
    val inputs = session.availableInputs.orEmpty().filterIsInstance<AVAudioSessionPortDescription>()
    return (outputs + inputs).any { it.portType in BLUETOOTH_PORTS }
}
