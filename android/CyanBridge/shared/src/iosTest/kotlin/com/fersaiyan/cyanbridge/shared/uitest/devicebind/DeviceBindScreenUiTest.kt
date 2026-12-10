package com.fersaiyan.cyanbridge.shared.uitest.devicebind

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.ScannedDevice
import com.fersaiyan.cyanbridge.shared.ui.DeviceBindScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Port of app/src/androidTest/.../ui/DeviceBindScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class DeviceBindScreenUiTest {
    @Test
    fun scanRowHidesMacAddress() = runComposeUiTest {
        val mac = "AA:BB:CC:DD:EE:FF"
        setContent {
            IosUiTestTheme {
                DeviceBindScreen(
                    devices = listOf(
                        ScannedDevice(
                            macAddress = mac,
                            advertisedName = "Smart Glasses",
                            rssi = -54,
                            detectedClass = DeviceClass.HEY_CYAN,
                            selectedClass = null,
                            userOverridden = false,
                        ),
                    ),
                    isScanning = false,
                    connectingDevice = null,
                    selectedClass = DeviceClass.HEY_CYAN,
                    onScan = {},
                    onPairMetaGlasses = {},
                    onSelectDevice = {},
                    onSelectedClassChange = {},
                    onConfirmConnection = {},
                    onDismissConnection = {},
                    onBack = {},
                )
            }
        }

        onNodeWithText("Smart Glasses").assertExists()
        onNodeWithText("Signal: -54 dBm").assertExists()
        onAllNodesWithText(mac).assertCountEquals(0)
        onNodeWithText("Pair Meta Glasses").assertExists()
    }

    @Test
    fun pairMetaButtonLaunchesDedicatedFlow() = runComposeUiTest {
        var clicked = false
        setContent {
            IosUiTestTheme {
                DeviceBindScreen(
                    devices = emptyList(),
                    isScanning = false,
                    connectingDevice = null,
                    selectedClass = DeviceClass.HEY_CYAN,
                    onScan = {},
                    onPairMetaGlasses = { clicked = true },
                    onSelectDevice = {},
                    onSelectedClassChange = {},
                    onConfirmConnection = {},
                    onDismissConnection = {},
                    onBack = {},
                )
            }
        }

        onNodeWithText("Pair Meta Glasses").performClick()
        runOnIdle { assertTrue(clicked) }
    }

    @Test
    fun typePickerUsesUnifiedConsumerGlassesChoiceAndKeepsMeta() = runComposeUiTest {
        var selected: DeviceClass? = null
        var confirmed = false
        val device = ScannedDevice(
            macAddress = "AA:BB:CC:DD:EE:FF",
            advertisedName = "Smart Glasses",
            rssi = -50,
            detectedClass = DeviceClass.UNKNOWN,
            selectedClass = null,
            userOverridden = false,
        )
        // The screen shows what the caller passes back, as DeviceBindViewModel does.
        var selectedState by mutableStateOf(DeviceClass.HEY_CYAN)
        setContent {
            IosUiTestTheme {
                DeviceBindScreen(
                    devices = listOf(device),
                    isScanning = false,
                    connectingDevice = device,
                    selectedClass = selectedState,
                    onScan = {},
                    onPairMetaGlasses = {},
                    onSelectDevice = {},
                    onSelectedClassChange = { selected = it; selectedState = it },
                    onConfirmConnection = { confirmed = true },
                    onDismissConnection = {},
                    onBack = {},
                )
            }
        }

        // 2.6.0 added AQC (HeyCyan protocol with hotspot sync) to the consumer glasses choice.
        onNodeWithText("HeyCyan / AQC / EyeVue / TuneBuds / MoYoung").assertExists()
        onNodeWithText("Choose the protocol manually on the next screen").assertExists()
        onNodeWithText("Meta Ray-Ban").performClick()
        runOnIdle { assertEquals(DeviceClass.META_RAYBAN, selected) }

        // The device row has its own "Connect"; press the confirmation dialog's button.
        onNode(hasText("Connect") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertTrue(confirmed) }
    }

    /** Hosts without Meta support (the iOS build, metaGlassesEnabled = false) offer no Meta chip in the type picker. */
    @Test
    fun typePickerHidesMetaWithoutMetaSupport() = runComposeUiTest {
        val device = ScannedDevice(
            macAddress = "AA:BB:CC:DD:EE:FF",
            advertisedName = "Smart Glasses",
            rssi = -50,
            detectedClass = DeviceClass.UNKNOWN,
            selectedClass = null,
            userOverridden = false,
        )
        setContent {
            IosUiTestTheme {
                DeviceBindScreen(
                    devices = listOf(device),
                    isScanning = false,
                    connectingDevice = device,
                    selectedClass = DeviceClass.HEY_CYAN,
                    onScan = {},
                    onPairMetaGlasses = null,
                    onSelectDevice = {},
                    onSelectedClassChange = {},
                    onConfirmConnection = {},
                    onDismissConnection = {},
                    onBack = {},
                )
            }
        }

        onNodeWithText("HeyCyan / AQC / EyeVue / TuneBuds / MoYoung").assertExists()
        onAllNodesWithText("Meta Ray-Ban").assertCountEquals(0)
        onAllNodesWithText("Pair Meta Glasses").assertCountEquals(0)
    }
}
