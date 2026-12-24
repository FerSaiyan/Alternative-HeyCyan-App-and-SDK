package com.fersaiyan.cyanbridge.ota

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** A glasses update keeps its notification and goes on when the screen that started it is closed. */
@RunWith(AndroidJUnit4::class)
class FirmwareUpdateServiceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val notifications = context.getSystemService(NotificationManager::class.java)

    private fun shown(title: Int): Notification? =
        notifications.activeNotifications.map { it.notification }
            .firstOrNull { it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == context.getString(title) }

    private fun <T> await(what: () -> T?): T? {
        val until = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < until) {
            what()?.let { return it }
            SystemClock.sleep(100)
        }
        return null
    }

    @Test
    fun theUpdateOutlivesItsScreen() {
        val sent = CompletableDeferred<Unit>()
        var finished = false
        var report: (Int?) -> Unit = {}
        val screen = CoroutineScope(Dispatchers.Default)
        val activity = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
        screen.launch {
            FirmwareUpdateService.run(context) { progress ->
                report = progress
                progress(10)
                sent.await()
                finished = true
            }
        }
        val first = await { shown(R.string.fw_update_running_title)?.takeIf { it.extras.getInt(Notification.EXTRA_PROGRESS) == 10 } }
        assertNotNull("progress notification", first)
        assertEquals(Notification.FLAG_ONGOING_EVENT, first!!.flags and Notification.FLAG_ONGOING_EVENT)

        activity.close()
        screen.cancel()
        report(60)
        assertNotNull("still running", await { shown(R.string.fw_update_running_title)?.takeIf { it.extras.getInt(Notification.EXTRA_PROGRESS) == 60 } })

        sent.complete(Unit)
        assertNotNull("result notification", await { shown(R.string.fw_offer_done_title) })
        assertEquals(true, finished)
        assertNull("the ongoing one is gone", shown(R.string.fw_update_running_title))
        notifications.cancelAll()
    }
}
