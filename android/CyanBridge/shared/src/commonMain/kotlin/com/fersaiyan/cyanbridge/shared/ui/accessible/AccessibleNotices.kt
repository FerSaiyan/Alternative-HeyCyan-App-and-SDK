package com.fersaiyan.cyanbridge.shared.ui.accessible

import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.a11y_notice_answer_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.a11y_notice_glasses_busy
import com.fersaiyan.cyanbridge.shared.generated.resources.a11y_notice_no_photo
import com.fersaiyan.cyanbridge.shared.generated.resources.a11y_notice_no_question
import com.fersaiyan.cyanbridge.shared.generated.resources.a11y_notice_sign_in
import org.jetbrains.compose.resources.StringResource

/**
 * A turn that ended without an answer, read from the assistant's status line (GlassesAssistant
 * writes these in English). Accessible mode shows it in a few words and says it aloud: otherwise a
 * blind user only hears silence.
 */
enum class AssistantNotice(val message: StringResource) {
    SIGN_IN(Res.string.a11y_notice_sign_in),
    NO_QUESTION(Res.string.a11y_notice_no_question),
    GLASSES_BUSY(Res.string.a11y_notice_glasses_busy),
    NO_PHOTO(Res.string.a11y_notice_no_photo),
    ANSWER_FAILED(Res.string.a11y_notice_answer_failed),
}

fun assistantNotice(status: String): AssistantNotice? {
    val text = status.trim()
    return when {
        text.contains("authentication_required") || text.contains("Autenticação necessária") -> AssistantNotice.SIGN_IN
        text.startsWith("No question heard") -> AssistantNotice.NO_QUESTION
        text.startsWith("Image question was rejected") -> AssistantNotice.GLASSES_BUSY
        text == "No photo from the glasses" -> AssistantNotice.NO_PHOTO
        text.startsWith("AI request failed") -> AssistantNotice.ANSWER_FAILED
        else -> null
    }
}
