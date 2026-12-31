package com.fersaiyan.cyanbridge.devices.metarayban

import com.fersaiyan.cyanbridge.shared.devices.meta.MetaDisplay
import com.fersaiyan.cyanbridge.shared.devices.meta.MetaDisplayView
import com.fersaiyan.cyanbridge.shared.display.DisplayInput
import com.meta.wearable.dat.display.views.ActionRole
import com.meta.wearable.dat.display.views.ButtonStyle
import com.meta.wearable.dat.display.views.ContentScope
import com.meta.wearable.dat.display.views.Direction
import com.meta.wearable.dat.display.views.FlexBoxBackground
import com.meta.wearable.dat.display.views.TextColor
import com.meta.wearable.dat.display.views.TextStyle

/** Draws the shared [view] with Meta's own elements. */
internal fun ContentScope.metaDisplayContent(view: MetaDisplayView, onInput: (DisplayInput) -> Unit) {
    flexBox(direction = Direction.COLUMN, gap = 12) {
        flexBox(
            direction = Direction.COLUMN, gap = 8, padding = 24,
            background = if (view.card) FlexBoxBackground.CARD else FlexBoxBackground.NONE,
        ) {
            if (view.heading.isNotBlank()) text(view.heading, style = TextStyle.HEADING)
            if (view.body.isNotBlank()) text(view.body, style = TextStyle.BODY)
            if (view.footnote.isNotBlank()) text(view.footnote, style = TextStyle.META, color = TextColor.SECONDARY)
        }
        if (view.buttons.isNotEmpty()) {
            buttonGroup {
                view.buttons.forEach { button ->
                    button(
                        button.label,
                        style = if (button.primary) ButtonStyle.PRIMARY else ButtonStyle.SECONDARY,
                        onClick = { MetaDisplay.inputFor(button.id)?.let(onInput) },
                        actionRole = if (button.primary) ActionRole.PRIMARY else null,
                    )
                }
            }
        }
    }
}
