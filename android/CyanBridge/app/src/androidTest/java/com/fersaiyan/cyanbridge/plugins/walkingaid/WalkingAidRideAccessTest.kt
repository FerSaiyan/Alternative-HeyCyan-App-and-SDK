package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.ComponentName
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.bridge.notifications.NotificationForwarderService
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Ride help without notification access: turning it on asks for access (popup), and the row shows the state. */
@RunWith(AndroidJUnit4::class)
class WalkingAidRideAccessTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val listener = ComponentName(context, NotificationForwarderService::class.java).flattenToString()
    private var wasAllowed = false

    @Before
    fun setUp() {
        wasAllowed = NotificationForwarderService.isListenerBound(context)
        shell("cmd notification disallow_listener $listener")
    }

    @After
    fun tearDown() {
        if (wasAllowed) shell("cmd notification allow_listener $listener")
    }

    @Test
    fun turningRideHelpOnWithoutAccessAsksForItAndShowsTheState() {
        var enabled by mutableStateOf(false)
        compose.setContent { MaterialTheme { WalkingAidRideAccessRow(enabled) } }
        compose.onNodeWithText(context.getString(R.string.walking_aid_ride_access_title)).assertDoesNotExist()
        enabled = true
        compose.onNodeWithText(context.getString(R.string.walking_aid_ride_access_title)).assertExists()
        compose.onNodeWithText(context.getString(R.string.walking_aid_ride_access_later)).performClick()
        compose.onNodeWithText(context.getString(R.string.walking_aid_ride_access_title)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.walking_aid_ride_access_off)).assertExists()
        compose.onNodeWithText(context.getString(R.string.walking_aid_ride_access_allow)).assertExists()
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }
}
