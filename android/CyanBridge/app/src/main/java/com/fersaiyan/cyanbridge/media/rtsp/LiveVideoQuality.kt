package com.fersaiyan.cyanbridge.media.rtsp

import android.content.Context
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.glasses.HeyCyanCameraVersions
import com.fersaiyan.cyanbridge.shared.glasses.LiveQualitySupport
import com.fersaiyan.cyanbridge.shared.glasses.LiveQualityUiState
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoRule
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** What the relay asks the glasses about their video before it opens the stream, and what it learns. */
internal interface GlassesVideoControl {
    /** False once the glasses turned out not to have the control: later connections of this session skip the question. */
    val asks: Boolean get() = true

    /** The profile to ask for when the glasses stream [current]; null leaves them alone. */
    fun wanted(current: LiveVideoProfile): LiveVideoProfile?

    fun onUnsupported()

    /** The glasses did not answer the question; the stream opens as it is. */
    fun onNoAnswer() = Unit

    /** [refused]: the glasses kept [profile] instead of what was asked. */
    fun onStreaming(profile: LiveVideoProfile, refused: Boolean)

    fun onMeasured(kbps: Int)

    /** The stream shows pictures. */
    fun onPicture() = Unit

    /** No picture came: true when that may be due to the profile, so the glasses' own video is worth a try. */
    fun fallBack(): Boolean = false
}

/**
 * The video of every HeyCyan stream, decided here for whoever opens one ([newSession], [LiveVideoRule]). Also holds the
 * quality chosen on the glasses screen, a debug build control for the live preview and Gemini Live.
 */
internal object LiveVideoQuality {
    private var loaded = false
    /** Profiles that gave no picture; not asked for again until the app restarts. */
    private val withoutPicture = mutableSetOf<LiveVideoProfile>()
    private val state = MutableStateFlow(LiveQualityUiState())

    /** The choice and what the glasses do with it; null in release builds, which hides the controls. */
    fun uiState(context: Context): StateFlow<LiveQualityUiState?> {
        load(context)
        return if (BuildConfig.DEBUG) state else MutableStateFlow(null)
    }

    /** Null keeps the glasses' own quality. */
    fun select(context: Context, profile: LiveVideoProfile?) {
        load(context)
        AppPrefs.Main.heyCyanLiveQuality[context] = profile?.encode()
        state.update { it.copy(selected = profile, refused = false) }
    }

    /**
     * The control for one livestream session (glasses in live mode); null opens the stream without asking the glasses
     * anything. [cameraVersion] is the remembered one, so this never waits.
     */
    fun newSession(
        context: Context,
        user: LiveVideoUser,
        cameraVersion: String? = HeyCyanCameraVersions.known(context),
        debugBuild: Boolean = BuildConfig.DEBUG,
    ): GlassesVideoControl? {
        if (!LiveVideoRule.asksGlasses(user, cameraVersion, debugBuild)) return null
        load(context)
        state.update { LiveQualityUiState(selected = it.selected) }
        val profile = LiveVideoRule.profileFor(user)?.takeIf { synchronized(withoutPicture) { it !in withoutPicture } }
        return Session(profile, followsCard = debugBuild && user != LiveVideoUser.WALKING_AID)
    }

    fun endSession() = state.update { it.copy(active = null, measuredKbps = null) }

    @Synchronized
    private fun load(context: Context) {
        if (loaded) return
        loaded = true
        state.update { it.copy(selected = LiveVideoProfile.decode(AppPrefs.Main.heyCyanLiveQuality[context])) }
    }

    private class Session(private val profile: LiveVideoProfile?, private val followsCard: Boolean) : GlassesVideoControl {
        @Volatile override var asks = true
            private set

        /** The glasses' own profile: they keep the last one set until live mode restarts, so "default" sends it back. */
        private var glassesDefault: LiveVideoProfile? = null
        private var asked: LiveVideoProfile? = null
        private var worked = false
        private var fellBack = false

        override fun wanted(current: LiveVideoProfile): LiveVideoProfile? {
            val default = glassesDefault ?: current.also { glassesDefault = it }
            val chosen = if (fellBack) null else state.value.selected.takeIf { followsCard } ?: profile
            asked = chosen
            return (chosen ?: default).takeUnless { it.sameStreamAs(current) }
        }

        override fun onPicture() {
            worked = true
        }

        override fun fallBack(): Boolean {
            val without = asked?.takeUnless { worked || it.sameStreamAs(glassesDefault) } ?: return false
            fellBack = true
            if (without == profile) synchronized(withoutPicture) { withoutPicture += without }
            return true
        }

        override fun onNoAnswer() {
            asks = false
        }

        override fun onUnsupported() {
            asks = false
            state.update { it.copy(support = LiveQualitySupport.UNSUPPORTED, active = null, refused = false) }
        }

        override fun onStreaming(profile: LiveVideoProfile, refused: Boolean) =
            state.update { it.copy(support = LiveQualitySupport.SUPPORTED, active = profile, measuredKbps = null, refused = refused) }

        override fun onMeasured(kbps: Int) = state.update { it.copy(measuredKbps = kbps) }
    }
}
