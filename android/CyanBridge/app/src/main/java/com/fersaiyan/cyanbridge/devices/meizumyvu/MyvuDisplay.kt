package com.fersaiyan.cyanbridge.devices.meizumyvu

import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayHandling
import com.fersaiyan.cyanbridge.shared.display.DisplayProfile
import com.fersaiyan.cyanbridge.shared.display.DisplayRenderer
import com.fersaiyan.cyanbridge.shared.display.DisplayScreen
import com.myvu.client.app.AppLayer
import com.myvu.client.app.feature.AiProtocol
import com.myvu.client.app.feature.Notifications
import com.myvu.client.app.feature.Teleprompter
import java.util.UUID

/**
 * MYVU's display: phone notifications as its own notifications, answers on its assistant page, and everything else on
 * its teleprompter, the one app of the glasses that shows any text. The order of the assistant's messages is part of
 * its protocol ([AiProtocol]); an assistant page the phone opens itself takes the same ones (`AiConversation.askText`).
 */
internal class MyvuDisplay(
    /** Sends an action; throws when the glasses are not connected. */
    private val send: (json: String, targetPackage: String, sourcePackage: String) -> Unit,
    /** Opens the teleprompter with a text. */
    private val openPrompter: (text: String, title: String) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : DisplayRenderer {
    private enum class Page { NONE, PROMPTER, ANSWER }

    // Each screen travels over Bluetooth and opens the teleprompter anew: no more than one a second.
    override val profile = DisplayProfile(columns = 36, lines = 6, maxBytes = 2_000, wrapsText = true, minUpdateMs = 1_000L)

    private var page = Page.NONE
    private var notificationId = 0

    /** The assistant page the wearer opened with the button, which waits for an answer. */
    private var waitingSession: String? = null

    override fun handling(content: DisplayContent): DisplayHandling = when (content) {
        is DisplayContent.Notification -> DisplayHandling.OVERLAY
        // The wearer scrolls a long text on the teleprompter.
        is DisplayContent.Answer, is DisplayContent.Card, is DisplayContent.Script -> DisplayHandling.NATIVE
        else -> DisplayHandling.PAGES
    }

    override suspend fun show(screen: DisplayScreen) = synchronized(this) {
        when (val content = screen.content) {
            is DisplayContent.Notification -> notify(content)
            is DisplayContent.Answer -> answer(content)
            else -> prompt(screen)
        }
    }

    override suspend fun clear() = synchronized(this) {
        when (page) {
            Page.ANSWER -> closeAnswer()
            // The glasses have no command that closes the teleprompter.
            Page.PROMPTER, Page.NONE -> openPrompter("", TITLE)
        }
        page = Page.NONE
    }

    /** The wearer pressed the assistant button: without an answer right now the glasses show "service error". */
    fun openAssistant() = synchronized(this) {
        val session = UUID.randomUUID().toString()
        waitingSession = session
        page = Page.NONE
        ai(AiProtocol.sessionAck(session))
        // CyanBridge records the question itself; this keeps the page open for longer than its 8 s of listening.
        ai(AiProtocol.vadStart(session))
    }

    /** The wearer closed the assistant page. */
    fun onAssistantClosed() = synchronized(this) { waitingSession = null }

    /** No answer came to the question of the button: closes the page it left open. */
    fun giveUpWaiting() = synchronized(this) {
        if (waitingSession == null) return@synchronized
        waitingSession = null
        ai(AiProtocol.endTurn())
        ai(AiProtocol.vrState(AiProtocol.VR_CLOSE))
    }

    private fun answer(content: DisplayContent.Answer) {
        val waiting = waitingSession
        val session = waiting ?: UUID.randomUUID().toString()
        waitingSession = null
        if (waiting == null) ai(AiProtocol.sessionAck(session)) else ai(AiProtocol.vadEnd(session))
        content.question?.takeIf { it.isNotBlank() }?.let { ai(AiProtocol.asrResult(session, it, true)) }
        ai(AiProtocol.vrState(AiProtocol.VR_PROCESSION))
        ai(AiProtocol.answerCard(content.text.take(MAX_TEXT)))
        ai(AiProtocol.playState(AiProtocol.PLAY_STATE_START))
        page = Page.ANSWER
    }

    private fun closeAnswer() {
        // The wearer already asked the next question on this page.
        if (waitingSession != null) return
        ai(AiProtocol.playState(AiProtocol.PLAY_STATE_END))
        ai(AiProtocol.endTurn())
        ai(AiProtocol.vrState(AiProtocol.VR_CLOSE))
    }

    private fun prompt(screen: DisplayScreen) {
        if (page == Page.ANSWER) closeAnswer()
        val text = screen.text.take(MAX_TEXT)
        val growing = when (val content = screen.content) {
            is DisplayContent.Caption -> !content.final
            is DisplayContent.Translation -> !content.final
            else -> false
        }
        // Only the text changes while a sentence is being heard; opening the teleprompter each time would flicker.
        if (page == Page.PROMPTER && growing) send(Teleprompter.buildContent(text, TITLE), AppLayer.PKG_LAUNCHER, AppLayer.PKG_TICI)
        else openPrompter(text, TITLE)
        page = Page.PROMPTER
    }

    private fun notify(content: DisplayContent.Notification) {
        // The glasses reboot on an id of any other form; see [Notifications.notificationId].
        notificationId = (notificationId + 1) and 0xFFFF
        val packageName = content.packageName.takeIf { it.matches(PACKAGE_NAME) } ?: AppLayer.PKG_SELF
        val id = ((nowMs() / 1_000).toInt() and 0x7FFF) * 0x10000 + notificationId
        val entry = Notifications.entry(packageName, id, content.title, content.body, content.appName, nowMs(), false)
        send(Notifications.buildShow(entry), AppLayer.PKG_LAUNCHER, AppLayer.PKG_LAUNCHER)
    }

    private fun ai(json: String) = send(json, AiProtocol.PKG, AiProtocol.PKG)

    private companion object {
        const val TITLE = "CyanBridge"
        const val MAX_TEXT = 8_000
        val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
    }
}
