package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/** Why a glasses question ended without an answer; spoken through the glasses and shown on the phone. */
enum class QuestionProblem(private val resource: StringResource) {
    GLASSES_BUSY(Res.string.handoff_glasses_busy),
    GLASSES_NOT_CONNECTED(Res.string.handoff_glasses_not_connected),
    NO_PHOTO(Res.string.handoff_no_photo),
    PHOTO_TRANSFER(Res.string.handoff_photo_transfer),

    // The phone's assistant; the first argument of most is its name.
    ASSISTANT_VOICE_REFUSED(Res.string.handoff_assistant_voice_refused),
    ASSISTANT_NEEDS_HEADSET(Res.string.handoff_assistant_needs_headset),
    ASSISTANT_DID_NOT_OPEN(Res.string.handoff_assistant_did_not_open),
    ASSISTANT_BLOCKED_IN_BACKGROUND(Res.string.handoff_assistant_blocked_in_background),
    NO_ASSISTANT(Res.string.handoff_no_assistant),
    TASKER_SILENT(Res.string.handoff_tasker_silent),
    PHOTO_NOT_SHARED(Res.string.handoff_photo_not_shared),
    PHOTO_IN_LENS(Res.string.handoff_photo_in_lens),
    PHOTO_QUESTION_NOT_SENT(Res.string.handoff_photo_question_not_sent),
    ;

    suspend fun text(vararg args: Any): String = getString(resource, *args)
}
