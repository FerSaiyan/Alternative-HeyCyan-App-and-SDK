package com.fersaiyan.cyanbridge.ai.questions

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.ai.speaker.ApprovalVoicePolicy
import com.fersaiyan.cyanbridge.ai.speaker.VoiceProfile
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionDefaults
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Spoken yes/no replies to Local Agent and Studio Bridge approvals with "Answer only my voice" on: the reply is
 * recorded on the question microphone, checked against the voice profile and transcribed on the phone
 * ([GlassesQuestions.recordApprovalReply]). Another voice neither approves nor denies: the not-your-voice cue is
 * spoken and the approval keeps listening. With the filter off, or nothing on the phone that can transcribe a
 * recording, callers keep Android's speech recognizer ([ApprovalVoicePolicy.Capture.RECOGNIZER]). Logs numbers only.
 */
internal object SpokenApprovalReplies {
    private const val TAG = "SpokenApproval"

    /** How this approval's reply is captured; reads disk and may take ~3 s (on-device recognizer support check). */
    suspend fun capture(context: Context, owner: String): ApprovalVoicePolicy.Capture {
        val app = context.applicationContext
        val filterActive = withContext(Dispatchers.IO) { VoiceProfile.filterActive(app) }
        if (!filterActive) return ApprovalVoicePolicy.Capture.RECOGNIZER
        val transcriber = runCatching { GlassesQuestions.get(app).canTranscribeRepliesOnDevice() }.getOrDefault(false)
        val capture = ApprovalVoicePolicy.capture(filterActive, transcriber)
        if (capture == ApprovalVoicePolicy.Capture.RECOGNIZER) {
            // No on-device transcription for this language: the reply is not checked (Android's recognizer, as before).
            Log.i(TAG, "SPEAKER_GATE flow=approval owner=$owner unfiltered=true reason=no_on_device_transcriber")
        }
        return capture
    }

    /**
     * Listens until the wearer replies (returns the transcript), nobody replies or nothing could be transcribed
     * (null), or [timeoutMs] passes (null). After each other voice [speak] says the not-your-voice cue and the
     * approval keeps waiting.
     */
    suspend fun listen(context: Context, timeoutMs: Long, owner: String, speak: suspend (String) -> Unit): String? {
        val app = context.applicationContext
        val questions = GlassesQuestions.get(app)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var blocked = 0
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) {
                Log.i(TAG, "Approval reply timed out owner=$owner blocked=$blocked")
                return null
            }
            val reply = questions.recordApprovalReply(remaining)
            when (ApprovalVoicePolicy.step(reply.text, reply.blockedByVoiceFilter)) {
                ApprovalVoicePolicy.Step.ACCEPT -> {
                    Log.i(TAG, "Approval reply accepted owner=$owner chars=${reply.text?.length} blocked=$blocked")
                    return reply.text
                }
                ApprovalVoicePolicy.Step.NO_REPLY -> {
                    Log.i(TAG, "Approval reply empty owner=$owner error=${reply.error != null} blocked=$blocked")
                    return null
                }
                ApprovalVoicePolicy.Step.NOT_WEARER_KEEP_WAITING -> {
                    blocked++
                    Log.i(TAG, "Approval reply from another voice owner=$owner blocked=$blocked; still waiting")
                    speak(ImageQuestionDefaults.notWearerCueForLanguage(ImageQuestionPreferences.get(app).appLanguageTag))
                }
            }
        }
    }
}
