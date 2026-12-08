package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile

/**
 * "Answer only my voice" for Gemini Live: whether a session gates its microphone
 * ([com.fersaiyan.cyanbridge.ai.speaker.LiveSpeakerGate]) and the speaker check it runs.
 */
interface GeminiLiveSpeakerFilter {
    /** Read once per session start, off the main thread. */
    fun active(): Boolean

    /** Loads the speaker model and template, so the first check only embeds. */
    suspend fun prewarm()

    /** False only for a confident other voice; every other outcome lets the audio through. */
    suspend fun check(pcm: ShortArray): Boolean
}

/** The production filter: [VoiceProfile], logged as `SPEAKER_GATE flow=live`. */
internal class VoiceProfileLiveSpeakerFilter(private val context: Context) : GeminiLiveSpeakerFilter {
    override fun active(): Boolean = VoiceProfile.filterActive(context)

    override suspend fun prewarm() = VoiceProfile.prewarm(context)

    override suspend fun check(pcm: ShortArray): Boolean = VoiceProfile.check(context, pcm, FLOW).answer

    companion object {
        const val FLOW = "live"
    }
}
