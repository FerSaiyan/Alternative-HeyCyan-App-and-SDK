package com.fersaiyan.cyanbridge.shared.uitest

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import com.fersaiyan.cyanbridge.shared.ui.theme.CyanBridgeMaterialTheme
import com.fersaiyan.cyanbridge.shared.ui.theme.LocalReducedMotion
import platform.Foundation.NSUserDefaults

/*
 * Compose UI tests ported from android/CyanBridge/app/src/androidTest. They run on the iOS simulator
 * through :shared:iosSimulatorArm64Test (docs/IOS_SIMULATOR_TESTS.md).
 *
 * Porting rules:
 * - createComposeRule() + setContent  ->  runComposeUiTest { setContent { ... } }
 * - java.lang.reflect.Proxy test doubles  ->  small Kotlin fakes (no reflection on Kotlin/Native)
 * - JUnit asserts  ->  kotlin.test
 * - The Android app's CyanBridgeTheme  ->  CyanBridgeMaterialTheme, the theme the iOS host uses.
 * - The tests assert English UI text, as the Android emulator runs in en-US. A simulator created on a
 *   Mac in another language starts in that language, so IosUiTestTheme pins the app language first.
 */
@Composable
fun IosUiTestTheme(content: @Composable () -> Unit) {
    useEnglishUi()
    CyanBridgeMaterialTheme {
        // Reduced motion, as on test devices with animations off: the 2.6.0 ASCII scenes (status card, warning
        // dialogs) loop forever otherwise and the screen never goes idle.
        CompositionLocalProvider(LocalReducedMotion provides true, content = content)
    }
}

/** Compose resources and Locale.current read AppleLanguages; set it before the first string is resolved. */
fun useEnglishUi() {
    val defaults = NSUserDefaults.standardUserDefaults
    defaults.setObject(listOf("en-US"), forKey = "AppleLanguages")
    defaults.setObject("en_US", forKey = "AppleLocale")
}
