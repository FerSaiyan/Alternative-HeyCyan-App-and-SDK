package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.update.AppUpdateOffer
import com.fersaiyan.cyanbridge.shared.update.RatingRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSBundle
import platform.Foundation.NSLocale
import platform.Foundation.countryCode
import platform.Foundation.currentLocale
import platform.StoreKit.SKStoreReviewController
import platform.UIKit.UIApplication
import platform.UIKit.UIWindowScene

/**
 * "Update available" (Android VersionUpdateChecker). Android asks the website, which knows Google Play and GitHub; the
 * iPhone asks Apple which version the App Store sells, so an update is only offered once it can be installed. Never
 * forced: "Later" keeps quiet until the next version.
 */
internal object IosAppUpdate {
    private const val TAG = "IosAppUpdate"
    private const val APP_STORE_ID = "6828121274"
    private const val CHECK_INTERVAL_MS = 24 * 60 * 60_000L
    private const val TIMEOUT_MS = 10_000L
    private const val RATING_DELAY_MS = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var checking = false

    /** The app came to the front. [busy]: another one-time dialog shows; the check waits for the next time. */
    fun onForeground(busy: Boolean) {
        if (busy || checking) return
        askForRating()
        val now = platformCurrentTimeMillis()
        val last = AppPrefs.VersionCheck.lastCheckTime.get()
        if (last in 1..now && now - last < CHECK_INTERVAL_MS) return
        checking = true
        AppPrefs.VersionCheck.lastCheckTime.set(now)
        scope.launch {
            try {
                check()
            } catch (failure: Exception) {
                // Not critical: asked again tomorrow.
                PlatformLogger.i(TAG, "Version check failed: ${failure.message}")
            } finally {
                checking = false
            }
        }
    }

    /**
     * Android asks for a rating when the user takes an update, before the store opens ([RatingRule]). Apple allows only its
     * own card, without a question before it, and the App Store would cover it here: it comes once, when the updated app is
     * open.
     */
    private fun rememberForRating(updateVersion: String) {
        val due = RatingRule.shouldAsk(
            installedFromStore = isFromAppStore,
            reviewed = AppPrefs.VersionCheck.ratePromptReviewed.get(),
            snoozedAt = AppPrefs.VersionCheck.ratePromptSnoozedAt.get(),
            snoozedVersion = AppPrefs.VersionCheck.ratePromptSnoozedVersion.get(),
            updateVersion = updateVersion,
            now = platformCurrentTimeMillis(),
        )
        if (due) AppPrefs.VersionCheck.rateAfterUpdateTo.set(updateVersion)
    }

    private fun askForRating() {
        val version = AppPrefs.VersionCheck.rateAfterUpdateTo.get()
        if (version.isEmpty() || version != IosDiagnosticsHeader.bundleValue("CFBundleShortVersionString")) return
        scope.launch {
            delay(RATING_DELAY_MS)
            if (IosBackgroundExecution.isInBackground || AppDialogs.isShowing) return@launch
            val scene = UIApplication.sharedApplication.connectedScenes.filterIsInstance<UIWindowScene>().firstOrNull() ?: return@launch
            AppPrefs.VersionCheck.rateAfterUpdateTo.set("")
            AppPrefs.VersionCheck.ratePromptReviewed.set(true)
            SKStoreReviewController.requestReviewInScene(scene)
            PlatformLogger.i(TAG, "Asked iOS for its rating card")
        }
    }

    /** TestFlight and development builds carry a sandbox receipt; the card does nothing there. */
    private val isFromAppStore: Boolean
        get() = NSBundle.mainBundle.appStoreReceiptURL?.lastPathComponent == "receipt"

    private suspend fun check() {
        val country = NSLocale.currentLocale.countryCode?.lowercase()?.takeIf { it.length == 2 } ?: "us"
        val response = withTimeoutOrNull(TIMEOUT_MS) {
            PlatformHttpClient().get("https://itunes.apple.com/lookup?id=$APP_STORE_ID&country=$country")
        } ?: return
        val release = AppUpdateOffer.parseAppStoreLookup(response.body) ?: return
        val current = IosDiagnosticsHeader.bundleValue("CFBundleShortVersionString")
        if (!AppUpdateOffer.shouldOffer(release.version, current, AppPrefs.VersionCheck.remindedVersion.get())) return
        if (IosBackgroundExecution.isInBackground || AppDialogs.isShowing) return
        AppDialogs.alert(
            title = getString(Res.string.ios_shell_update_title),
            message = getString(Res.string.ios_shell_update_message, release.version, current),
            confirm = AppDialogAction(getString(Res.string.ios_shell_update_open)) {
                rememberForRating(release.version)
                IosOnboardingPermissions.openUrl(release.url)
            },
            dismiss = AppDialogAction(getString(Res.string.ios_shell_update_later)) {
                AppPrefs.VersionCheck.remindedVersion.set(release.version)
            },
        )
    }
}
