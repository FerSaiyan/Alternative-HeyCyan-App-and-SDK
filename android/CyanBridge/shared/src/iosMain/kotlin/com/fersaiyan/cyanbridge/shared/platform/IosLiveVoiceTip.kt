package com.fersaiyan.cyanbridge.shared.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.shared.ai.AgentProviderAvailability
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.localmodels.NoLocalModelNotice
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.ui.live.LiveVoiceTip
import com.fersaiyan.cyanbridge.shared.ui.live.LiveVoiceTipDialog
import com.fersaiyan.cyanbridge.shared.ui.live.NoLocalModelDialog
import com.fersaiyan.cyanbridge.shared.ui.onboarding.isOnboardingCompleted
import kotlin.math.roundToInt

/**
 * Android 2.6.0 LiveVoiceTipController on iOS: the app's one-time dialogs after setup, with the custom AI provider.
 * - Local Models selected with no model downloaded: [NoLocalModelDialog] (download the recommended model, start Gemini
 *   Live, or later; once per occurrence, [NoLocalModelNotice]);
 * - otherwise the tip on starting Gemini Live by voice ([LiveVoiceTip]), which waits until a model is installed.
 *
 * Older iOS builds recorded setup as `welcome_done`, so setup counts through [isOnboardingCompleted].
 */
internal object IosLiveVoiceTip {
    private const val TAG = "LiveVoiceTip"

    private var visible by mutableStateOf(false)
    private var modelOffer by mutableStateOf<LocalModelCatalogEntry?>(null)

    /** One of its dialogs is up (another dialog waits for it). */
    val isShowing: Boolean get() = visible || modelOffer != null

    /** The app came to the front with setup done (Android: the glasses screen became visible). */
    fun maybeShow() {
        if (visible || modelOffer != null) return
        val store = AppPrefs.Main.store()
        if (!isOnboardingCompleted(store, AppPrefs.IosOnboarding.store())) return
        val mode = GlassesAssistantMode.entries.firstOrNull { it.name == AgentPrefs.LocalAgent.glassesAssistantMode.get() }
            ?: GlassesAssistantMode.CUSTOM_AI_PROVIDER
        val provider = AgentProviderAvailability.effective(
            AgentProviderType.entries.firstOrNull { it.name == AppPrefs.SharedSettings.providerType.get() } ?: AgentProviderType.LOCAL_AGENT,
        )
        val noModel = mode == GlassesAssistantMode.CUSTOM_AI_PROVIDER &&
            NoLocalModelNotice.applies(provider, IosLocalModelReadiness.current())
        val dialogDue = noModel && !store[AppPrefs.Main.noLocalModelDialogShown] && mode == GlassesAssistantMode.CUSTOM_AI_PROVIDER
        if (dialogDue) {
            // The starter setup recommends for this iPhone's RAM; none fits: Later is implied.
            modelOffer = LocalModelCatalogRepository.recommendedStarterForRam(IosDeviceCapability.ramGb)
                ?: return NoLocalModelNotice.markDialogShown(store)
            PlatformLogger.i(TAG, "No local model: offering ${modelOffer?.id}")
            return
        }
        visible = !noModel && !store[AppPrefs.Main.liveVoiceTipShown] && mode == GlassesAssistantMode.CUSTOM_AI_PROVIDER
    }

    /** Shown over the app; never over another dialog ([otherDialogShown]). */
    @Composable
    fun Dialog(otherDialogShown: Boolean, startGeminiLive: () -> Unit) {
        if (otherDialogShown) return
        val offer = modelOffer
        if (offer != null) {
            val close = {
                modelOffer = null
                NoLocalModelNotice.markDialogShown(AppPrefs.Main.store())
            }
            NoLocalModelDialog(
                sizeGb = ((offer.sizeBytes / 100_000_000.0).roundToInt() / 10.0).toString(),
                onDownload = {
                    close()
                    PlatformLogger.i(TAG, "No-local-model dialog: downloading ${offer.id}")
                    // Android StarterModelDownload.start: questions use Local Models, then the download starts.
                    AppPrefs.SharedSettings.providerType.set(AgentProviderType.LOCAL_AGENT.name)
                    IosLocalModels.downloadStarter(offer.id)
                },
                onStartLive = {
                    close()
                    PlatformLogger.i(TAG, "No-local-model dialog: starting Gemini Live")
                    startGeminiLive()
                },
                onLater = {
                    close()
                    PlatformLogger.i(TAG, "No-local-model dialog: later")
                },
            )
            return
        }
        if (!visible) return
        LiveVoiceTipDialog(
            onDismiss = {
                visible = false
                LiveVoiceTip.markShown(AppPrefs.Main.store())
            },
            downloadNote = LiveVoiceTip.showsDownloadNote(IosLocalModelReadiness.current(), freeCloudActive = IosFreeCloud.isActive),
        )
    }
}

/**
 * Android 2.6.0 LocalFirstMigration, once: before 2.6.0 a saved Pro choice without an active plan meant free answers
 * from the relay; now questions answer on the phone and Gemini Live starts only when asked for. Such a choice becomes
 * Local Models; Pro users keep Pro. iOS has no preparation markers (IosLocalModelReadiness), so that step is not needed.
 */
internal object IosLocalFirstMigration {
    private const val TAG = "LocalFirstMigration"

    fun runOnce() {
        if (AppPrefs.Main.localFirstMigrationDone.get()) return
        runCatching {
            val stored = AppPrefs.SharedSettings.providerType.get().trim().uppercase()
            val savedPro = stored == AgentProviderType.PRO_SUBSCRIPTION.name || stored == "API_MODELS"
            if (savedPro && !IosProAccountPlatform.isSignedInAndActive) {
                AppPrefs.SharedSettings.providerType.set(AgentProviderType.LOCAL_AGENT.name)
                PlatformLogger.i(TAG, "Saved provider $stored without an active Pro plan -> LOCAL_AGENT")
            }
        }.onFailure { PlatformLogger.w(TAG, "Provider migration failed: ${it.message}") }
        AppPrefs.Main.localFirstMigrationDone.set(true)
    }
}
