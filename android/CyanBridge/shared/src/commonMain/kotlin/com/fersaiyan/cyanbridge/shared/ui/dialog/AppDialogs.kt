package com.fersaiyan.cyanbridge.shared.ui.dialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.fersaiyan.cyanbridge.shared.ui.UiMessage
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionRole
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionSpec
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActions
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * A dialog button (Android: ExpressiveDialogs.Action). [onClick] runs when it is tapped; the dialog closes first
 * unless [dismissOnClick] is false (for validation: the action then closes the dialog itself).
 */
data class AppDialogAction(
    val label: String,
    val dismissOnClick: Boolean = true,
    val onClick: () -> Unit = {},
)

/**
 * The Material 3 alert of the shared hosts, identical to Android's ExpressiveAlert: title, message and/or [body],
 * and one button area (a row when two short actions fit, else a stack).
 */
@Composable
fun AppAlert(
    title: String?,
    message: String?,
    confirm: AppDialogAction?,
    dismiss: AppDialogAction?,
    neutral: AppDialogAction? = null,
    cancelable: Boolean = true,
    close: () -> Unit,
    body: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = { if (cancelable) close() },
        properties = DialogProperties(dismissOnBackPress = cancelable, dismissOnClickOutside = cancelable),
        title = title?.let { { Text(it) } },
        text = if (message == null && body == null) null else {
            {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    message?.let { Text(it) }
                    body?.invoke()
                }
            }
        },
        confirmButton = {
            DialogActions(
                listOfNotNull(
                    confirm?.toSpec(DialogActionRole.PRIMARY, close),
                    neutral?.toSpec(DialogActionRole.SECONDARY, close),
                    dismiss?.toSpec(DialogActionRole.DISMISS, close),
                ),
            )
        },
    )
}

private fun AppDialogAction.toSpec(role: DialogActionRole, close: () -> Unit) = DialogActionSpec(label, role) {
    if (dismissOnClick) close()
    onClick()
}

/** Radio list (Android: SingleChoiceList), for choices inside a dialog. */
@Composable
fun AppSingleChoiceList(items: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Column {
        items.forEachIndexed { index, item ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .selectable(selected = index == selected, role = Role.RadioButton) { onSelect(index) },
            ) {
                RadioButton(selected = index == selected, onClick = null)
                Text(item, modifier = Modifier.padding(start = 12.dp))
            }
        }
    }
}

/**
 * Material 3 popups and short notices asked for by code that is not composable (the iOS host and the shared
 * Settings / Chats actions), drawn by [AppDialogHost]. Android Activities use ExpressiveDialogs and Toasts instead;
 * these are the same dialogs, so both platforms show identical popups.
 */
object AppDialogs {
    private class Entry(
        val id: Long,
        val onDismiss: (() -> Unit)?,
        val content: @Composable (close: () -> Unit) -> Unit,
    )

    private val entries = mutableStateListOf<Entry>()
    private var nextId = 0L
    private val noticeChannel = Channel<UiMessage>(Channel.BUFFERED)

    /** Notices waiting for [AppDialogHost] (a toast on Android). */
    internal val notices = noticeChannel.receiveAsFlow()

    /** True while at least one dialog is open. */
    val isShowing: Boolean get() = entries.isNotEmpty()

    /** Low level: [content] draws the dialog and receives the function that closes it; returns that function. */
    fun show(onDismiss: (() -> Unit)? = null, content: @Composable (close: () -> Unit) -> Unit): () -> Unit {
        val entry = Entry(nextId++, onDismiss, content)
        entries += entry
        return { if (entries.remove(entry)) entry.onDismiss?.invoke() }
    }

    /** Title and message (or a custom [body]) with up to three buttons. */
    fun alert(
        title: String?,
        message: String? = null,
        confirm: AppDialogAction? = null,
        dismiss: AppDialogAction? = null,
        neutral: AppDialogAction? = null,
        cancelable: Boolean = true,
        onDismiss: (() -> Unit)? = null,
        body: (@Composable () -> Unit)? = null,
    ): () -> Unit = show(onDismiss) { close ->
        AppAlert(title, message, confirm, dismiss, neutral, cancelable, close, body)
    }

    /** Asks a yes/no question; true when [confirmLabel] was tapped. */
    suspend fun confirm(title: String, message: String?, confirmLabel: String, cancelLabel: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            var answered = false
            fun answer(value: Boolean) {
                if (answered) return
                answered = true
                if (continuation.isActive) continuation.resume(value)
            }
            // The buttons answer before they close: closing alone (outside tap, back) means "no".
            val close = show(onDismiss = { answer(false) }) { close ->
                AppAlert(
                    title = title,
                    message = message,
                    confirm = AppDialogAction(confirmLabel, dismissOnClick = false) {
                        answer(true)
                        close()
                    },
                    dismiss = AppDialogAction(cancelLabel, dismissOnClick = false) {
                        answer(false)
                        close()
                    },
                    close = close,
                )
            }
            continuation.invokeOnCancellation { close() }
        }

    /**
     * Three ways out (Android: the main action, a neutral "Keep …" and Cancel): 0 for [confirmLabel], 1 for
     * [neutralLabel], null for [cancelLabel] or a dismissal.
     */
    suspend fun choose3(title: String, message: String?, confirmLabel: String, neutralLabel: String, cancelLabel: String): Int? =
        suspendCancellableCoroutine { continuation ->
            var answered = false
            fun answer(value: Int?) {
                if (answered) return
                answered = true
                if (continuation.isActive) continuation.resume(value)
            }
            // The buttons answer before they close: closing alone (outside tap, back) means Cancel.
            val close = show(onDismiss = { answer(null) }) { close ->
                fun action(label: String, value: Int?) = AppDialogAction(label, dismissOnClick = false) {
                    answer(value)
                    close()
                }
                AppAlert(
                    title = title,
                    message = message,
                    confirm = action(confirmLabel, 0),
                    neutral = action(neutralLabel, 1),
                    dismiss = action(cancelLabel, null),
                    close = close,
                )
            }
            continuation.invokeOnCancellation { close() }
        }

    /**
     * Radio choice; tapping an entry chooses it and closes the dialog (Android ExpressiveDialogs.singleChoice
     * without a confirm button). Null when dismissed.
     */
    suspend fun singleChoice(title: String?, items: List<String>, initialIndex: Int, dismissLabel: String? = null): Int? =
        suspendCancellableCoroutine { continuation ->
            var answered = false
            fun answer(value: Int?) {
                if (answered) return
                answered = true
                if (continuation.isActive) continuation.resume(value)
            }
            val close = show(onDismiss = { answer(null) }) { close ->
                var selected by remember { mutableIntStateOf(initialIndex) }
                AppAlert(
                    title = title,
                    message = null,
                    confirm = null,
                    dismiss = dismissLabel?.let { AppDialogAction(it) { answer(null) } },
                    close = close,
                    body = {
                        AppSingleChoiceList(items, selected) { index ->
                            selected = index
                            answer(index)
                            close()
                        }
                    },
                )
            }
            continuation.invokeOnCancellation { close() }
        }

    /** One-tap list (Android ExpressiveDialogs.list); null when dismissed. */
    suspend fun list(title: String?, items: List<String>, dismissLabel: String?): Int? =
        suspendCancellableCoroutine { continuation ->
            var answered = false
            fun answer(value: Int?) {
                if (answered) return
                answered = true
                if (continuation.isActive) continuation.resume(value)
            }
            val close = show(onDismiss = { answer(null) }) { close ->
                AppAlert(
                    title = title,
                    message = null,
                    confirm = null,
                    dismiss = dismissLabel?.let { AppDialogAction(it) { answer(null) } },
                    close = close,
                    body = { AppTapList(items) { index -> answer(index); close() } },
                )
            }
            continuation.invokeOnCancellation { close() }
        }

    /**
     * One text field with Cancel/OK. [secure] hides the text (passphrases). Returns the text as typed (possibly
     * empty) or null when cancelled.
     */
    suspend fun textInput(
        title: String?,
        placeholder: String,
        confirmLabel: String,
        cancelLabel: String,
        secure: Boolean = false,
        message: String? = null,
    ): String? = suspendCancellableCoroutine { continuation ->
        var answered = false
        fun answer(value: String?) {
            if (answered) return
            answered = true
            if (continuation.isActive) continuation.resume(value)
        }
        val close = show(onDismiss = { answer(null) }) { close ->
            var input by remember { mutableStateOf("") }
            AppAlert(
                title = title,
                message = message,
                confirm = AppDialogAction(confirmLabel, dismissOnClick = false) {
                    answer(input)
                    close()
                },
                dismiss = AppDialogAction(cancelLabel, dismissOnClick = false) {
                    answer(null)
                    close()
                },
                close = close,
                body = {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = { Text(placeholder) },
                        singleLine = true,
                        visualTransformation = if (secure) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(keyboardType = if (secure) KeyboardType.Password else KeyboardType.Text),
                        modifier = Modifier.fillMaxWidth().testTag("app_dialog_text_input"),
                    )
                },
            )
        }
        continuation.invokeOnCancellation { close() }
    }

    /** The open dialogs in order (the last one on top). */
    @Composable
    internal fun Render() {
        entries.toList().forEach { entry ->
            key(entry.id) {
                entry.content {
                    if (entries.remove(entry)) entry.onDismiss?.invoke()
                }
            }
        }
    }

    /** Closes every dialog and drops notices not shown yet (a fresh host, e.g. between UI tests). */
    internal fun reset() {
        entries.clear()
        while (noticeChannel.tryReceive().isSuccess) Unit
    }

    /** A short notice (a toast on Android). */
    fun toast(text: String, long: Boolean = false) {
        noticeChannel.trySend(UiMessage(text, long))
    }
}

/** Entries that each choose and close on tap (Android ExpressiveDialogs.list rows). */
@Composable
fun AppTapList(items: List<String>, onSelect: (Int) -> Unit) {
    Column {
        items.forEachIndexed { index, item ->
            Text(
                text = item,
                style = androidx.compose.material3.MaterialTheme.typography.bodyLarge,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .selectable(selected = false, role = Role.Button) { onSelect(index) }
                    .padding(vertical = 12.dp),
            )
        }
    }
}

/** Draws the dialogs and notices of [AppDialogs]; place it last, over the app content, inside the app theme. */
@Composable
fun AppDialogHost(modifier: Modifier = Modifier) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        AppDialogs.notices.collect { message ->
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(message.text, duration = if (message.long) SnackbarDuration.Long else SnackbarDuration.Short)
        }
    }
    AppDialogs.Render()
    Box(modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        SnackbarHost(
            snackbar,
            modifier = Modifier.align(Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = 88.dp),
        )
    }
}
