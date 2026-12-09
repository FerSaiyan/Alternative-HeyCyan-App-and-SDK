package com.fersaiyan.cyanbridge.shared.uitest.glasses

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.glasses.guide.parseGlassesControlsGuide
import com.fersaiyan.cyanbridge.shared.ui.glasses.GUIDE_READ_ALL_ID
import com.fersaiyan.cyanbridge.shared.ui.glasses.GlassesControlsGuideScreen
import com.fersaiyan.cyanbridge.shared.ui.glasses.GlassesGuideMedia
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The shared controls guide (Android GlassesControlsDestination) as the iOS host shows it. */
@OptIn(ExperimentalTestApi::class)
class GlassesControlsGuideScreenUiTest {
    private val guide = assertNotNull(
        parseGlassesControlsGuide(
            """
            {"ok":true,"locale":"en","resolved":{"match":"exact","confidence":"verified","layout":"0x09"},
             "modes":[{"id":"normal","label":"Normal use","gestures":["photo","ai","volume"]}],
             "gestures":{
               "photo":{"action":"take_photo","caption":"Take a photo","gesture_label":"Front button: press once",
                        "spoken":"Press the front button once to take a photo."},
               "ai":{"action":"talk_to_ai","caption":"Talk to AI","gesture_label":"Front button: hold",
                     "spoken":"Hold the front button to talk to the AI."},
               "volume":{"action":"volume_up","caption":"Volume up","gesture_label":"Swipe forward",
                         "spoken":"Swipe forward on the touch area to turn the volume up."}
             }}
            """.trimIndent(),
        ),
    )

    @Test
    fun listReadsEveryControlAloud() = runComposeUiTest {
        var read: Pair<String, String>? = null
        setContent {
            IosUiTestTheme {
                GlassesControlsGuideScreen(
                    media = GlassesGuideMedia(guide),
                    loading = false,
                    inTour = false,
                    tourIndex = 0,
                    speakingId = null,
                    onTourIndex = {},
                    onRead = { id, text -> read = id to text },
                    onSeeAll = {},
                    onBack = {},
                )
            }
        }

        onNodeWithText("Glasses controls").assertExists()
        onNodeWithText("Normal use").assertExists()
        // Each row is one sentence for screen readers (no loops downloaded: the app draws the captions itself).
        onNodeWithContentDescription("Press the front button once to take a photo.").assertExists()
        onNodeWithText("Take a photo", useUnmergedTree = true).assertExists()
        onNodeWithTag("controls_read_aloud").performClick()
        runOnIdle {
            assertEquals(GUIDE_READ_ALL_ID, read?.first)
            assertTrue(read?.second.orEmpty().startsWith("Press the front button once"))
        }
    }

    @Test
    fun withoutAGuideItAsksToConnectTheGlasses() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                GlassesControlsGuideScreen(
                    media = null,
                    loading = false,
                    inTour = false,
                    tourIndex = 0,
                    speakingId = null,
                    onTourIndex = {},
                    onRead = { _, _ -> },
                    onSeeAll = {},
                    onBack = {},
                )
            }
        }
        onNodeWithText("Connect your glasses to see what their buttons do.").assertExists()
    }

    @Test
    fun tourStepsThroughTheDailyGesturesThenShowsAll() = runComposeUiTest {
        var index by mutableIntStateOf(0)
        var inTour by mutableStateOf(true)
        setContent {
            IosUiTestTheme {
                GlassesControlsGuideScreen(
                    media = GlassesGuideMedia(guide),
                    loading = false,
                    inTour = inTour,
                    tourIndex = index,
                    speakingId = null,
                    onTourIndex = { index = it },
                    onRead = { _, _ -> },
                    onSeeAll = { inTour = false },
                    onBack = {},
                )
            }
        }

        onNodeWithText("Everyday controls").assertExists()
        onNodeWithText("1 of 3").assertExists()
        onNodeWithTag("controls_tour_next").performClick()
        onNodeWithText("2 of 3").assertExists()
        onNodeWithTag("controls_tour_next").performClick()
        onNodeWithText("3 of 3").assertExists()
        // The last step's button opens the full list.
        onNodeWithTag("controls_tour_next").performClick()
        onNodeWithTag("glasses_controls").assertExists()
    }
}
