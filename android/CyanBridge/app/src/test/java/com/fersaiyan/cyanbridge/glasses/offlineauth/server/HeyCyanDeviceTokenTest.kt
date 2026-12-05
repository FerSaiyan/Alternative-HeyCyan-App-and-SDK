package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The getGlassesKey bootstrap token: a token baked in at build time (HEYCYAN_AUTH_TOKEN) wins and is
 * returned as-is; without one, a per-install 32-hex token is minted once and reused. The tests cover
 * whichever this build is, so they hold for a provisioned release and for a plain build.
 */
@RunWith(RobolectricTestRunner::class)
class HeyCyanDeviceTokenTest {

    @Before
    fun clear() = AppPrefs.DeviceProfile.serverAuthDeviceToken.set("")

    @Test
    fun deviceTokenPrefersABakedTokenOtherwiseMintsOnce() {
        val baked = BuildConfig.HEYCYAN_AUTH_TOKEN
        val first = HeyCyanServerAuthConfigProvider.deviceToken()
        if (baked.isNotBlank()) {
            // A build-time account token wins, is returned as-is, and no per-install token is written.
            assertEquals(baked, first)
            assertEquals("no mint when a token is baked in", "", AppPrefs.DeviceProfile.serverAuthDeviceToken.get())
            assertEquals(first, HeyCyanServerAuthConfigProvider.deviceToken())
        } else {
            assertEquals("32 hex chars", 32, first.length)
            assertTrue("lowercase hex", first.matches(Regex("[0-9a-f]{32}")))
            // Persisted, and a second call returns the same value (no re-mint).
            assertEquals(first, AppPrefs.DeviceProfile.serverAuthDeviceToken.get())
            assertEquals(first, HeyCyanServerAuthConfigProvider.deviceToken())
        }
    }

    @Test
    fun fromBuildConfigMatchesWhetherThisBuildWasProvisioned() {
        // A build with the HeyCyan auth values (release, or any build whose local.properties supplies them)
        // is provisioned and mints the per-install device token; a build without them stays inert and writes
        // no pref. Assert whichever the current build is, so the invariant holds in both.
        val config = HeyCyanServerAuthConfigProvider.fromBuildConfig()
        if (BuildConfig.HEYCYAN_AUTH_BASE_URL.isBlank() || BuildConfig.HEYCYAN_AUTH_APP_ID.isBlank()) {
            assertTrue("un-provisioned build stays inert", !config.isProvisioned)
            assertEquals("no pref written", "", AppPrefs.DeviceProfile.serverAuthDeviceToken.get())
        } else {
            assertTrue("provisioned build is active", config.isProvisioned)
            val baked = BuildConfig.HEYCYAN_AUTH_TOKEN
            if (baked.isNotBlank()) {
                assertEquals("baked token is the account token", baked, config.accountToken)
            } else {
                assertTrue(
                    "minted 32-hex account token",
                    config.accountToken.matches(Regex("[0-9a-f]{32}")),
                )
            }
        }
    }
}
