package com.fersaiyan.cyanbridge.shared.devices.moyoung

import com.fersaiyan.cyanbridge.bridge.core.BridgeError
import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayHandling
import com.fersaiyan.cyanbridge.shared.display.DisplayProfile
import com.fersaiyan.cyanbridge.shared.display.DisplayRenderer
import com.fersaiyan.cyanbridge.shared.display.DisplayScreen
import com.fersaiyan.cyanbridge.shared.display.DisplayText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The command channel of connected MoYoung glasses. What they send goes to [MoyoungDisplay.onPacket]. */
interface MoyoungDisplayPort {
    /** Sends [packet] after the ones before it; true once the glasses took it, false when they refuse it or say nothing. */
    suspend fun send(packet: MoyoungPacket): Boolean
}

/** The numbers MoYoung glasses know phone apps by. */
internal object MoyoungNotificationType {
    const val OTHER = 128
    private val types = mapOf(
        "com.google.android.apps.messaging" to 1, "com.samsung.android.messaging" to 1, "com.android.mms" to 1,
        "com.tencent.mm" to 2, "com.tencent.mobileqq" to 3, "com.facebook.katana" to 4, "com.twitter.android" to 5,
        "com.instagram.android" to 6, "com.skype.raider" to 7, "com.whatsapp" to 8, "jp.naver.line.android" to 9,
        "com.kakao.talk" to 10, "com.facebook.orca" to 12, "com.zing.zalo" to 13, "org.telegram.messenger" to 14,
        "com.viber.voip" to 15, "com.google.android.gm" to 17, "com.google.android.calendar" to 18,
        "com.microsoft.office.outlook" to 20, "com.snapchat.android" to 31, "com.google.android.youtube" to 33,
        "com.linkedin.android" to 34, "com.google.android.apps.dynamite" to 40, "com.whatsapp.w4b" to 46,
        "com.zhiliaoapp.musically" to 48, "com.google.android.apps.maps" to 51, "com.Slack" to 52,
        "com.microsoft.teams" to 53, "com.reddit.frontpage" to 55, "com.discord" to 56,
    )

    fun of(packageName: String): Int = types[packageName] ?: OTHER
}

/**
 * The display some MoYoung glasses have (their camera-only siblings share the name and the protocol, so the glasses are
 * asked): answers and all other text on their assistant page, notifications, translations and directions on their own
 * screens. Commands of group 6, found in MoYoung's own app for glasses with a display.
 */
class MoyoungDisplay(private val port: MoyoungDisplayPort) : DisplayRenderer {
    private enum class Page { NONE, DIALOGUE, TRANSLATION, NAVIGATION }

    private val _available = MutableStateFlow(false)

    /** Whether the connected glasses said that they have a display. */
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private var maxDialogueBytes = DEFAULT_DIALOGUE_BYTES
    private var titleBytes = DEFAULT_TITLE_BYTES
    private var contentBytes = DEFAULT_CONTENT_BYTES
    private var notificationTypes = emptySet<Int>()
    private var page = Page.NONE
    private var dialogueId = 0
    private var languages: Pair<String, String>? = null

    override val profile: DisplayProfile?
        get() = if (_available.value) DisplayProfile(columns = 28, lines = 5, maxBytes = maxDialogueBytes, wrapsText = true, minUpdateMs = 500L) else null

    /** Asks the glasses what they have. An answer arrives in [onPacket]; without one they count as having no display. */
    suspend fun onConnected() {
        page = Page.NONE
        port.send(MoyoungPacket(GROUP_DEVICE, OPTICAL_FUNCTION))
        if (!_available.value) return
        port.send(MoyoungPacket(GROUP, DIALOGUE_CONFIG))
        port.send(MoyoungPacket(GROUP, NOTIFICATION_CONFIG))
    }

    fun onDisconnected() {
        _available.value = false
        page = Page.NONE
    }

    /** Takes what the glasses tell about their display; any thread. */
    fun onPacket(packet: MoyoungPacket) {
        if (packet.group == GROUP_DEVICE && packet.command == OPTICAL_FUNCTION) {
            _available.value = ProtoReader(packet.payload).bool(1)
            return
        }
        if (packet.group != GROUP) return
        val fields = ProtoReader(packet.payload)
        when (packet.command) {
            DIALOGUE_CONFIG -> fields.int(1).takeIf { it > MIN_TEXT_BYTES }?.let { maxDialogueBytes = it }
            NOTIFICATION_CONFIG -> {
                notificationTypes = fields.bytes(1).map { it.toInt() and 0xFF }.toSet()
                fields.int(6).takeIf { it > 0 }?.let { titleBytes = it }
                fields.int(7).takeIf { it > 0 }?.let { contentBytes = it }
            }
        }
    }

    override fun handling(content: DisplayContent): DisplayHandling = when (content) {
        is DisplayContent.Notification -> DisplayHandling.OVERLAY
        // Without the languages the glasses do not open their translation screen.
        is DisplayContent.Translation -> if (content.targetLanguage.isBlank()) DisplayHandling.PAGES else DisplayHandling.NATIVE
        is DisplayContent.Answer, is DisplayContent.Card, is DisplayContent.Status, is DisplayContent.Navigation -> DisplayHandling.NATIVE
        else -> DisplayHandling.PAGES
    }

    override suspend fun show(screen: DisplayScreen) {
        val content = screen.content
        when {
            content is DisplayContent.Notification -> notify(content)
            content is DisplayContent.Navigation -> navigate(content)
            content is DisplayContent.Translation && handling(content) == DisplayHandling.NATIVE -> translate(content)
            content is DisplayContent.Answer -> {
                turnTo(Page.NONE)
                dialogueId++
                content.question?.takeIf { it.isNotBlank() }?.let { dialogue(it, question = true, finished = true) }
                dialogue(content.text, finished = true)
                page = Page.DIALOGUE
            }
            else -> {
                if (page != Page.DIALOGUE) {
                    turnTo(Page.NONE)
                    dialogueId++
                }
                // The glasses replace the text of a dialogue that goes on.
                dialogue(screen.text, finished = false)
                page = Page.DIALOGUE
            }
        }
    }

    override suspend fun clear() = turnTo(Page.NONE)

    /** Leaves the page the glasses are on for [next]. */
    private suspend fun turnTo(next: Page) {
        val left = page
        if (left == next) return
        page = Page.NONE
        when (left) {
            // They have no command that closes the assistant page; an ended dialogue leaves the screen after a while.
            Page.DIALOGUE -> if (next == Page.NONE) port.send(dialoguePacket(" ", question = false, finished = true))
            Page.TRANSLATION -> port.send(MoyoungPacket(GROUP, TRANSLATE_STATUS))
            Page.NAVIGATION -> port.send(MoyoungPacket(GROUP, NAVIGATION_CONTROL, ProtoWriter().uint(1, NAVIGATION_STOP).build()))
            Page.NONE -> Unit
        }
    }

    private suspend fun dialogue(text: String, question: Boolean = false, finished: Boolean) =
        deliver(dialoguePacket(text, question, finished))

    private fun dialoguePacket(text: String, question: Boolean, finished: Boolean) = MoyoungPacket(
        GROUP, DIALOGUE,
        ProtoWriter().uint(1, dialogueId).uint(2, EVENT_CHAT).uint(3, if (question) 0 else 1).bool(4, finished)
            .text(5, DisplayText.cutToBytes(text, maxDialogueBytes)).build(),
    )

    private suspend fun translate(content: DisplayContent.Translation) {
        val wanted = code(content.sourceLanguage) to code(content.targetLanguage)
        if (page != Page.TRANSLATION || languages != wanted) {
            turnTo(Page.TRANSLATION)
            deliver(
                MoyoungPacket(GROUP, TRANSLATE_STATUS, ProtoWriter().uint(1, TRANSLATE_START).text(2, wanted.first).text(3, wanted.second).build()),
            )
            languages = wanted
            page = Page.TRANSLATION
        }
        deliver(
            MoyoungPacket(
                GROUP, TRANSLATE_TEXT,
                ProtoWriter().uint(1, content.sentence + 1).uint(2, 1).uint(3, LANGUAGE_NOT_GIVEN)
                    .text(4, DisplayText.cutToBytes(content.current, maxDialogueBytes)).build(),
            ),
        )
    }

    private suspend fun navigate(content: DisplayContent.Navigation) {
        if (page != Page.NAVIGATION) {
            turnTo(Page.NAVIGATION)
            deliver(MoyoungPacket(GROUP, NAVIGATION_CONTROL))
            page = Page.NAVIGATION
        }
        deliver(
            MoyoungPacket(
                GROUP, NAVIGATION_GUIDANCE,
                ProtoWriter().uint(2, turnType(content.turn)).text(3, content.instruction).uint(4, content.distanceMeters)
                    .uint(5, content.remainingMeters).uint(6, content.remainingSeconds)
                    .uint(7, content.progressPercent.coerceIn(0, 100)).build(),
            ),
        )
    }

    private suspend fun notify(content: DisplayContent.Notification) {
        val known = MoyoungNotificationType.of(content.packageName)
        val type = if (notificationTypes.isEmpty() || known in notificationTypes) known else MoyoungNotificationType.OTHER
        // Their screen names the app only for the types they know.
        val title = if (type == MoyoungNotificationType.OTHER && content.appName.isNotBlank() && content.appName != content.title) {
            listOf(content.appName, content.title).filter { it.isNotBlank() }.joinToString(": ")
        } else {
            content.title
        }
        deliver(
            MoyoungPacket(
                GROUP, NOTIFICATION,
                ProtoWriter().uint(1, type).text(2, DisplayText.cutToBytes(title, titleBytes))
                    .text(3, DisplayText.cutToBytes(content.body, contentBytes)).build(),
            ),
        )
    }

    private suspend fun deliver(packet: MoyoungPacket) {
        if (!port.send(packet)) throw BridgeError.ProtocolError("The glasses did not take command ${packet.group}/${packet.command}")
    }

    private fun code(language: String) = language.substringBefore('-').substringBefore('_').uppercase()

    private fun turnType(turn: DisplayContent.Navigation.Turn): Int = when (turn) {
        DisplayContent.Navigation.Turn.ARRIVED -> 0
        DisplayContent.Navigation.Turn.LEFT -> 17
        DisplayContent.Navigation.Turn.SLIGHT_LEFT -> 19
        DisplayContent.Navigation.Turn.U_TURN -> 20
        DisplayContent.Navigation.Turn.RIGHT -> 27
        DisplayContent.Navigation.Turn.SLIGHT_RIGHT -> 29
        DisplayContent.Navigation.Turn.STRAIGHT -> 37
    }

    private companion object {
        const val GROUP_DEVICE = 1
        const val OPTICAL_FUNCTION = 11
        const val GROUP = 6
        const val DIALOGUE_CONFIG = 7
        const val DIALOGUE = 8
        const val NOTIFICATION_CONFIG = 11
        const val NOTIFICATION = 12
        const val TRANSLATE_STATUS = 15
        const val TRANSLATE_TEXT = 16
        const val NAVIGATION_CONTROL = 24
        const val NAVIGATION_GUIDANCE = 27

        const val EVENT_CHAT = 1
        const val TRANSLATE_START = 1
        const val NAVIGATION_STOP = 1

        /** What MoYoung's app sends while it has no number for the language. */
        const val LANGUAGE_NOT_GIVEN = -1

        const val MIN_TEXT_BYTES = 32
        const val DEFAULT_DIALOGUE_BYTES = 2_048
        const val DEFAULT_TITLE_BYTES = 60
        const val DEFAULT_CONTENT_BYTES = 240
    }
}
