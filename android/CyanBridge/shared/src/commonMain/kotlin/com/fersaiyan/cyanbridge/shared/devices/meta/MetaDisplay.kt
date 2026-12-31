package com.fersaiyan.cyanbridge.shared.devices.meta

import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayHandling
import com.fersaiyan.cyanbridge.shared.display.DisplayInput
import com.fersaiyan.cyanbridge.shared.display.DisplayProfile
import com.fersaiyan.cyanbridge.shared.display.DisplayRenderer
import com.fersaiyan.cyanbridge.shared.display.DisplayScreen
import com.fersaiyan.cyanbridge.shared.display.DisplayScreens
import com.fersaiyan.cyanbridge.shared.display.DisplayText
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.action_back
import com.fersaiyan.cyanbridge.shared.generated.resources.action_close
import com.fersaiyan.cyanbridge.shared.generated.resources.onboarding_next
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.compose.resources.getString

/** One screen of Ray-Ban Display, built from the text styles and buttons Meta's toolkit has. Blank parts are left out. */
@Serializable
data class MetaDisplayView(
    val heading: String = "",
    val body: String = "",
    /** Small and dimmed, below [body]. */
    val footnote: String = "",
    /** A frame around the text; running text goes without. */
    val card: Boolean = true,
    val buttons: List<MetaDisplayButton> = emptyList(),
)

@Serializable
data class MetaDisplayButton(
    /** Given back to [MetaDisplay.inputFor] when the wearer presses it. */
    val id: String,
    val label: String,
    /** The one the wristband starts on. */
    val primary: Boolean = false,
)

/** The words on the buttons. */
data class MetaDisplayLabels(val next: String, val back: String, val close: String) {
    companion object {
        suspend fun load() = MetaDisplayLabels(
            next = getString(Res.string.onboarding_next), back = getString(Res.string.action_back), close = getString(Res.string.action_close),
        )
    }
}

/**
 * Ray-Ban Display through Meta's Device Access Toolkit: every screen replaces the whole display, and the wearer presses
 * its buttons with the wristband. Its back gesture cannot be caught (it ends the session), so long texts bring their
 * own buttons. Both phones only draw the [MetaDisplayView].
 */
class MetaDisplay(
    private val labels: suspend () -> MetaDisplayLabels = { MetaDisplayLabels.load() },
    private val clearGlasses: suspend () -> Unit,
    private val draw: suspend (MetaDisplayView) -> Unit,
) : DisplayRenderer {
    // 600 x 600 pixels. Meta tells no numbers for its text styles; longer text scrolls.
    override val profile = DisplayProfile(columns = 30, lines = 8, maxBytes = 2_000, buttons = true, wrapsText = true, minUpdateMs = 1_000L)

    override fun handling(content: DisplayContent): DisplayHandling = when (content) {
        is DisplayContent.Notification, is DisplayContent.Card, is DisplayContent.Navigation, is DisplayContent.Choice,
        is DisplayContent.Translation,
        -> DisplayHandling.NATIVE
        else -> DisplayHandling.PAGES
    }

    override suspend fun show(screen: DisplayScreen) = draw(view(screen, labels()))

    override suspend fun clear() = clearGlasses()

    fun view(screen: DisplayScreen, labels: MetaDisplayLabels): MetaDisplayView {
        val close = MetaDisplayButton(CLOSE, labels.close, primary = true)
        return when (val content = screen.content) {
            is DisplayContent.Answer -> MetaDisplayView(
                body = screen.text,
                footnote = if (screen.pageCount > 1) "${screen.page + 1} / ${screen.pageCount}" else "",
                buttons = listOfNotNull(
                    if (screen.hasNext) MetaDisplayButton(NEXT, labels.next, primary = true) else close,
                    MetaDisplayButton(BACK, labels.back).takeIf { screen.page > 0 },
                ),
            )
            is DisplayContent.Notification ->
                MetaDisplayView(content.title, cut(content.body), content.appName.takeIf { it != content.title }.orEmpty(), buttons = listOf(close))
            is DisplayContent.Card -> MetaDisplayView(content.title, cut(content.body), buttons = listOf(close))
            is DisplayContent.Translation -> MetaDisplayView(
                body = DisplayText.tail(DisplayScreens.text(content), profile), footnote = DisplayText.tail(content.source, SOURCE), card = false,
            )
            is DisplayContent.Navigation -> MetaDisplayView(
                heading = "${content.turn.arrow} ${content.distance}".trim(), body = content.instruction, footnote = content.remaining,
            )
            is DisplayContent.Choice -> MetaDisplayView(
                body = content.prompt,
                buttons = content.options.mapIndexed { index, option -> MetaDisplayButton(CHOOSE + option.id, option.label, primary = index == 0) },
            )
            is DisplayContent.Script -> MetaDisplayView(
                body = screen.text, card = false,
                buttons = listOf(MetaDisplayButton(NEXT, labels.next, primary = true), MetaDisplayButton(BACK, labels.back)),
            )
            is DisplayContent.Caption, is DisplayContent.Layout, is DisplayContent.Status -> MetaDisplayView(body = screen.text, card = false)
        }
    }

    private fun cut(text: String) = DisplayText.cutToBytes(text, profile.maxBytes)

    companion object {
        const val ADAPTER_ID = "meta_rayban"
        private const val NEXT = "next"
        private const val BACK = "back"
        private const val CLOSE = "close"
        private const val CHOOSE = "choose:"
        private val SOURCE = DisplayProfile(columns = 40, lines = 2, maxBytes = 400, wrapsText = true)

        // Swift reads every field, so the defaults are written too.
        private val wire = Json { encodeDefaults = true }

        /** [view] for the iPhone's Swift side. */
        fun json(view: MetaDisplayView): String = wire.encodeToString(view)

        /** What a press on the button with [id] means. */
        fun inputFor(id: String): DisplayInput? = when {
            id == NEXT -> DisplayInput.Next
            id == BACK -> DisplayInput.Back
            id == CLOSE -> DisplayInput.Dismiss
            id.startsWith(CHOOSE) -> DisplayInput.Choose(id.removePrefix(CHOOSE))
            else -> null
        }
    }
}
