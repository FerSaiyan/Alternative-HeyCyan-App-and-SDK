package com.fersaiyan.cyanbridge.shared.ui.glasses

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.guide.GlassesControlsGuide
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideAssetVariant
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideEssentials
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideGesture
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideMode
import com.fersaiyan.cyanbridge.shared.ui.theme.LocalReducedMotion
import org.jetbrains.compose.resources.stringResource

/** The cached guide of the glasses with the local files of its loops (missing entries: not downloaded). */
data class GlassesGuideMedia(
    val guide: GlassesControlsGuide,
    /** Gesture id → local MP4 path. */
    val videos: Map<String, String> = emptyMap(),
    /** Gesture id → local PNG path. */
    val stills: Map<String, String> = emptyMap(),
)

/** Draws one loop: the muted looping [video] while [play], else the [still]; decorative for screen readers. */
typealias GuideLoopContent = @Composable (video: String?, still: String?, play: Boolean, modifier: Modifier) -> Unit

/** The "Read all aloud" id (Android GlassesControlsDestination.READ_ALL_ID). */
const val GUIDE_READ_ALL_ID = "__all__"

/** The loops are 4:3 (720 × 540 video, 1200 × 900 stills). */
private const val LOOP_ASPECT = 4f / 3f

/**
 * Settings ▸ Glasses controls and the dashboard's "Tutorial: glasses features" (Android GlassesControlsDestination):
 * the short tour of the daily gestures when [inTour] (opened from the walkthrough offer), otherwise every control by
 * situation. Each row is one sentence for screen readers; "Read aloud" speaks it.
 */
@Composable
fun GlassesControlsGuideScreen(
    media: GlassesGuideMedia?,
    loading: Boolean,
    inTour: Boolean,
    tourIndex: Int,
    speakingId: String?,
    onTourIndex: (Int) -> Unit,
    onRead: (id: String, text: String) -> Unit,
    onSeeAll: () -> Unit,
    onBack: () -> Unit,
    /** The platform's "reduce motion" setting; loops then show their still. */
    systemReducedMotion: Boolean = false,
    loop: GuideLoopContent = { _, _, _, _ -> },
) {
    val reduced = systemReducedMotion || LocalReducedMotion.current
    val essentials = remember(media) { media?.guide?.let(GuideEssentials::pick).orEmpty() }
    if (inTour && media != null && media.guide.isWalkthroughReady && essentials.isNotEmpty()) {
        val index = tourIndex.coerceIn(0, essentials.lastIndex)
        TourScreen(
            media = media,
            cards = essentials,
            index = index,
            speakingId = speakingId,
            reduced = reduced,
            loop = loop,
            onIndex = onTourIndex,
            onRead = { gesture -> onRead(gesture.id, gesture.accessibilityText) },
            onSeeAll = onSeeAll,
            onClose = onBack,
        )
    } else {
        ControlsScreen(media, loading, speakingId, reduced, loop, onRead, onBack)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ControlsScreen(
    media: GlassesGuideMedia?,
    loading: Boolean,
    speakingId: String?,
    reduced: Boolean,
    loop: GuideLoopContent,
    onRead: (id: String, text: String) -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.controls_guide_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(Res.string.controls_guide_back))
                    }
                },
            )
        },
    ) { padding ->
        val guide = media?.guide
        val listState = rememberLazyListState()
        val activeKey = activeLoopKey(listState)
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .testTag("glasses_controls"),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                guide == null && loading -> item { LoadingCard() }
                guide == null -> item { NoteCard(stringResource(Res.string.controls_guide_none)) }
                guide.isUnknownGlasses -> {
                    item { NoteCard(stringResource(Res.string.controls_guide_unknown)) }
                    items(guide.orderedGestures(), key = { "basics:${it.id}" }) { gesture ->
                        GestureRow(media, gesture, play = false, reduced = reduced, speaking = speakingId == gesture.id, loop, onRead)
                    }
                }
                else -> {
                    item {
                        val all = guide.orderedGestures().joinToString(" ") { it.accessibilityText }
                        ReadButton(
                            speaking = speakingId == GUIDE_READ_ALL_ID,
                            label = stringResource(Res.string.controls_guide_read_all),
                            onClick = { onRead(GUIDE_READ_ALL_ID, all) },
                        )
                    }
                    if (guide.mayDiffer) item { NoteCard(stringResource(Res.string.controls_guide_may_differ)) }
                    guide.modes.forEach { mode ->
                        item(key = "mode:${mode.id}") { ModeHeader(mode) }
                        items(mode.gestureIds.mapNotNull { guide.gestures[it] }, key = { rowKey(mode, it) }) { gesture ->
                            GestureRow(
                                media = media,
                                gesture = gesture,
                                play = activeKey == rowKey(mode, gesture),
                                reduced = reduced,
                                speaking = speakingId == gesture.id,
                                loop = loop,
                                onRead = onRead,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun rowKey(mode: GuideMode, gesture: GuideGesture) = "row:${mode.id}:${gesture.id}"

/** The one row whose loop plays: the first gesture row fully on screen (else the first one visible). */
@Composable
private fun activeLoopKey(state: LazyListState): String? {
    val key by remember(state) {
        derivedStateOf {
            val info = state.layoutInfo
            val rows = info.visibleItemsInfo.filter { (it.key as? String)?.startsWith("row:") == true }
            val full = rows.firstOrNull { it.offset >= info.viewportStartOffset && it.offset + it.size <= info.viewportEndOffset }
            (full ?: rows.firstOrNull())?.key as? String
        }
    }
    return key
}

@Composable
private fun ModeHeader(mode: GuideMode) {
    Text(
        text = mode.label.ifBlank { mode.id },
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .padding(top = 8.dp)
            .semantics { heading() },
    )
}

@Composable
private fun GestureRow(
    media: GlassesGuideMedia,
    gesture: GuideGesture,
    play: Boolean,
    reduced: Boolean,
    speaking: Boolean,
    loop: GuideLoopContent,
    onRead: (id: String, text: String) -> Unit,
) {
    val readLabel = stringResource(if (speaking) Res.string.controls_guide_stop_reading else Res.string.controls_guide_read_aloud)
    val video = media.videos[gesture.id]
    val still = media.stills[gesture.id]
    val hasMedia = video != null || still != null
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = readLabel) { onRead(gesture.id, gesture.accessibilityText) }
            // One complete sentence per row for screen readers.
            .clearAndSetSemantics {
                contentDescription = gesture.accessibilityText
                onClick(label = readLabel) {
                    onRead(gesture.id, gesture.accessibilityText)
                    true
                }
            }
            .testTag("controls_row_${gesture.id}"),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasMedia) {
                LoopFrame(video, still, play, reduced, loop, Modifier.width(128.dp))
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (needsNativeCaption(media.guide, gesture, hasMedia) && gesture.caption.isNotBlank()) {
                    Text(gesture.caption, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
                if (gesture.gestureLabel.isNotBlank()) {
                    Text(gesture.gestureLabel, style = MaterialTheme.typography.bodyLarge)
                }
                // A text-only card (no gesture line) shows its full sentence.
                if (gesture.gestureLabel.isBlank() && gesture.spoken.isNotBlank() && gesture.spoken != gesture.caption) {
                    Text(gesture.spoken, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (speaking) {
                Icon(Icons.AutoMirrored.Outlined.VolumeUp, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

/** The 4:3 frame around a loop; the loop itself is drawn by the platform ([GuideLoopContent]). */
@Composable
private fun LoopFrame(video: String?, still: String?, play: Boolean, reduced: Boolean, loop: GuideLoopContent, modifier: Modifier) {
    Box(
        modifier = modifier
            .aspectRatio(LOOP_ASPECT)
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clearAndSetSemantics {},
    ) {
        // Android GuideLoop: the video plays while active and motion is allowed, or when there is no still.
        val animate = video != null && !reduced && (play || still == null)
        loop(video, still, animate, Modifier.fillMaxSize())
    }
}

/**
 * Captioned loops carry the caption in the picture; the app draws it for text-free loops, and whenever there is no
 * picture to show or the loops' captions are in another language.
 */
internal fun needsNativeCaption(guide: GlassesControlsGuide, gesture: GuideGesture, hasMedia: Boolean): Boolean =
    !hasMedia || guide.variantOf(gesture) == GuideAssetVariant.TEXT_FREE || ASSET_LOCALE_FALLBACK in guide.warnings

private const val ASSET_LOCALE_FALLBACK = "asset_locale_fallback"

@Composable
private fun ReadButton(speaking: Boolean, label: String, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("controls_read_aloud"),
        shapes = ButtonDefaults.shapes(),
    ) {
        Icon(if (speaking) Icons.Outlined.Stop else Icons.AutoMirrored.Outlined.VolumeUp, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(if (speaking) stringResource(Res.string.controls_guide_stop_reading) else label)
    }
}

@Composable
private fun NoteCard(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Info, contentDescription = null)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun LoadingCard() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(24.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator()
        Text(stringResource(Res.string.controls_guide_loading))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TourScreen(
    media: GlassesGuideMedia,
    cards: List<GuideGesture>,
    index: Int,
    speakingId: String?,
    reduced: Boolean,
    loop: GuideLoopContent,
    onIndex: (Int) -> Unit,
    onRead: (GuideGesture) -> Unit,
    onSeeAll: () -> Unit,
    onClose: () -> Unit,
) {
    val gesture = cards[index]
    val last = index == cards.lastIndex
    val video = media.videos[gesture.id]
    val still = media.stills[gesture.id]
    val hasMedia = video != null || still != null
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.controls_guide_tour_title)) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(Res.string.controls_guide_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("glasses_controls_tour"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(Res.string.controls_guide_tour_step, index + 1, cards.size),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // The card is one sentence for screen readers and is announced when the step changes.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clearAndSetSemantics {
                        contentDescription = gesture.accessibilityText
                        liveRegion = LiveRegionMode.Polite
                    },
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (hasMedia) LoopFrame(video, still, play = true, reduced = reduced, loop = loop, modifier = Modifier.fillMaxWidth())
                if (needsNativeCaption(media.guide, gesture, hasMedia) && gesture.caption.isNotBlank()) {
                    Text(gesture.caption, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                }
                if (gesture.gestureLabel.isNotBlank()) {
                    Text(gesture.gestureLabel, style = MaterialTheme.typography.titleMedium)
                }
            }
            ReadButton(
                speaking = speakingId == gesture.id,
                label = stringResource(Res.string.controls_guide_read_aloud),
                onClick = { onRead(gesture) },
            )
            if (media.guide.mayDiffer) NoteCard(stringResource(Res.string.controls_guide_may_differ))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                if (index > 0) {
                    OutlinedButton(
                        onClick = { onIndex(index - 1) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) { Text(stringResource(Res.string.controls_guide_previous)) }
                }
                Button(
                    onClick = { if (last) onSeeAll() else onIndex(index + 1) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("controls_tour_next"),
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(if (last) Res.string.controls_guide_see_all else Res.string.controls_guide_next)) }
            }
            if (!last) {
                TextButton(
                    onClick = onSeeAll,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(Res.string.controls_guide_see_all)) }
            }
        }
    }
}
