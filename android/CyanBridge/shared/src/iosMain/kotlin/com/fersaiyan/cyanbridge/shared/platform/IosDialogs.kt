package com.fersaiyan.cyanbridge.shared.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.ui.components.ExpressiveAlert
import com.fersaiyan.cyanbridge.shared.ui.components.ExpressiveAlertAction
import com.fersaiyan.cyanbridge.shared.ui.components.ExpressiveAlertList
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.compose.resources.getString
import platform.UIKit.UIPasteboard
import kotlin.coroutines.resume

/**
 * The iOS popups as the app's Material 3 Expressive dialogs (Android: ui/dialog/ExpressiveDialogs), drawn by [Host]
 * over the shared screens instead of UIKit alerts. One dialog at a time; later requests wait their turn. System
 * permission prompts stay native.
 */
internal object IosDialogs {
    /** Closes a shown (or queued) dialog; no-op once closed. */
    class Handle internal constructor(private val close: () -> Unit) {
        fun dismiss() = close()
    }

    private class Request(val content: @Composable (close: () -> Unit) -> Unit) {
        var onClosed: () -> Unit = {}
        var closed = false
    }

    private val queue = mutableStateListOf<Request>()

    /** True while a dialog is shown or waiting. */
    val isShowing: Boolean get() = queue.isNotEmpty()

    /** Low level: [content] draws the dialog and receives the function that closes it. */
    fun show(onClosed: () -> Unit = {}, content: @Composable (close: () -> Unit) -> Unit): Handle {
        val request = Request(content)
        request.onClosed = onClosed
        queue += request
        return Handle { close(request) }
    }

    private fun close(request: Request) {
        if (request.closed) return
        request.closed = true
        queue.remove(request)
        request.onClosed()
    }

    /** Title, message and up to three buttons (Android ExpressiveDialogs.alert). */
    fun alert(
        title: String?,
        message: String?,
        confirm: ExpressiveAlertAction? = null,
        dismiss: ExpressiveAlertAction? = null,
        neutral: ExpressiveAlertAction? = null,
        cancelable: Boolean = true,
        onClosed: () -> Unit = {},
    ): Handle = show(onClosed) { close ->
        ExpressiveAlert(
            title = title,
            message = message,
            confirm = confirm,
            dismiss = dismiss,
            neutral = neutral,
            cancelable = cancelable,
            close = close,
        )
    }

    /** True when [confirmTitle] is chosen; false for [cancelTitle], outside taps and dismissals. */
    suspend fun confirm(title: String, message: String?, confirmTitle: String, cancelTitle: String): Boolean =
        choose(title, message, listOf(confirmTitle), cancelTitle) == 0

    /**
     * Three-way choice (Android: confirm, neutral "Keep …" and Cancel): 0 for [confirmTitle], 1 for [neutralTitle],
     * null for [cancelTitle] or a dismissal.
     */
    suspend fun choose3(title: String, message: String?, confirmTitle: String, neutralTitle: String, cancelTitle: String): Int? =
        choose(title, message, listOf(confirmTitle, neutralTitle), cancelTitle)

    /** [choices]: the main action, then an optional other way out; the answer is set before the dialog closes. */
    private suspend fun choose(title: String, message: String?, choices: List<String>, cancelTitle: String): Int? =
        suspendCancellableCoroutine { continuation ->
            var chosen: Int? = null
            val handle = show(onClosed = { if (continuation.isActive) continuation.resume(chosen) }) { close ->
                fun action(index: Int) = choices.getOrNull(index)?.let { label ->
                    ExpressiveAlertAction(label, dismissOnClick = false) {
                        chosen = index
                        close()
                    }
                }
                ExpressiveAlert(
                    title = title,
                    message = message,
                    confirm = action(0),
                    neutral = action(1),
                    dismiss = ExpressiveAlertAction(cancelTitle),
                    close = close,
                )
            }
            continuation.invokeOnCancellation { handle.dismiss() }
        }

    /** A message with one closing button; returns once it is closed. */
    suspend fun message(title: String, message: String?, okTitle: String? = null) {
        val ok = okTitle ?: getString(Res.string.i18n_ios_app_ok)
        suspendCancellableCoroutine { continuation ->
            val handle = alert(
                title = title,
                message = message,
                dismiss = ExpressiveAlertAction(ok),
                onClosed = { if (continuation.isActive) continuation.resume(Unit) },
            )
            continuation.invokeOnCancellation { handle.dismiss() }
        }
    }

    /** A message with OK and a button that copies [copyValue] (a link, a hotspot password). */
    suspend fun copyMessage(title: String, message: String, copyTitle: String, copyValue: String) {
        val ok = getString(Res.string.i18n_ios_media_ok)
        alert(
            title = title,
            message = message,
            confirm = ExpressiveAlertAction(copyTitle) { UIPasteboard.generalPasteboard.string = copyValue },
            dismiss = ExpressiveAlertAction(ok),
        )
    }

    /** Tap one entry to choose it (Android ExpressiveDialogs.list); null when cancelled. */
    suspend fun list(title: String?, items: List<String>, cancelTitle: String): Int? =
        suspendCancellableCoroutine { continuation ->
            var chosen: Int? = null
            val handle = show(onClosed = { if (continuation.isActive) continuation.resume(chosen) }) { close ->
                ExpressiveAlert(
                    title = title,
                    message = null,
                    confirm = null,
                    dismiss = ExpressiveAlertAction(cancelTitle),
                    close = close,
                    body = {
                        ExpressiveAlertList(items) { index ->
                            chosen = index
                            close()
                        }
                    },
                )
            }
            continuation.invokeOnCancellation { handle.dismiss() }
        }

    /** One text field (Android ExpressiveDialogs.textInput); the trimmed text, or null when cancelled or empty. */
    suspend fun textInput(
        title: String,
        message: String?,
        label: String,
        secure: Boolean,
        confirmTitle: String,
        cancelTitle: String,
    ): String? = suspendCancellableCoroutine { continuation ->
        var result: String? = null
        val handle = show(onClosed = { if (continuation.isActive) continuation.resume(result) }) { close ->
            var text by remember { mutableStateOf("") }
            ExpressiveAlert(
                title = title,
                message = null,
                // The answer is set before the dialog closes (closing resumes the caller).
                confirm = ExpressiveAlertAction(confirmTitle, dismissOnClick = false) {
                    result = text.trim().takeIf { it.isNotEmpty() }
                    close()
                },
                dismiss = ExpressiveAlertAction(cancelTitle),
                close = close,
                body = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        message?.let { Text(it) }
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it },
                            label = { Text(label) },
                            singleLine = true,
                            visualTransformation = if (secure) PasswordVisualTransformation() else VisualTransformation.None,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
            )
        }
        continuation.invokeOnCancellation { handle.dismiss() }
    }

    /** Draws the first waiting dialog; placed once over the app (MainViewController). */
    @Composable
    fun Host() {
        val request = queue.firstOrNull() ?: return
        key(request) { request.content { close(request) } }
    }
}
