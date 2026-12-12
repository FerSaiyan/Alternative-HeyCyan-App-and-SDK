package com.fersaiyan.cyanbridge.prefs

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.SecurePreferences
import com.fersaiyan.cyanbridge.shared.prefs.sharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.GeneralSecurityException
import javax.crypto.AEADBadTagException

/** 2.6.0 ANR: every secure read built a MasterKey and EncryptedSharedPreferences again. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class SecurePreferencesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val file = AgentPrefs.LocalAgentSecrets
    private var opens = 0

    @After fun tearDown() = SecurePreferences.clearForTest()

    @Test fun aSecureFileOpensOncePerProcess() {
        SecurePreferences.clearForTest()
        SecurePreferences.opener = { ctx, name -> opens++; ctx.getSharedPreferences("plain_$name", Context.MODE_PRIVATE) }
        val first = file.sharedPreferences(context)
        val threads = List(4) { Thread { file.sharedPreferences(context) } }.onEach(Thread::start)
        threads.forEach(Thread::join)
        assertSame(first, file.sharedPreferences(context))
        assertEquals(1, opens)
    }

    @Test fun anUndecryptableFileIsStartedOverOnce() {
        SecurePreferences.clearForTest()
        context.getSharedPreferences(file.name, Context.MODE_PRIVATE).edit().putString("stale", "x").commit()
        SecurePreferences.opener = { ctx, name ->
            if (opens++ == 0) throw GeneralSecurityException("keyset", AEADBadTagException("tag mismatch"))
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
        }
        val prefs = file.sharedPreferences(context)
        assertEquals(2, opens)
        assertFalse(prefs.contains("stale"))
    }
}
