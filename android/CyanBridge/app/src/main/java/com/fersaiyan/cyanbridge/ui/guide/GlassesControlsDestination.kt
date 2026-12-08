package com.fersaiyan.cyanbridge.ui.guide

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.audio.TtsSpeaker
import com.fersaiyan.cyanbridge.glasses.guide.CachedGlassesGuide
import com.fersaiyan.cyanbridge.glasses.guide.GlassesControlsGuideService
import com.fersaiyan.cyanbridge.glasses.guide.GlassesGuideRepository
import com.fersaiyan.cyanbridge.shared.glasses.guide.GlassesControlsGuide
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideAssetVariant
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideEssentials
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideGesture
import com.fersaiyan.cyanbridge.shared.glasses.guide.GuideMode
import com.fersaiyan.cyanbridge.shared.ui.theme.LocalReducedMotion
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import com.fersaiyan.cyanbridge.ui.nav.NavScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * What each button and touch gesture does on the connected (or last) glasses: a short tour of the
 * daily gestures (photo, AI, volume, play/pause) when opened from the walkthrough offer, then every
 * control by situation. Each row is one sentence for screen readers; "Read aloud" speaks it with the
 * app's text-to-speech. Works offline from the cached guide.
 *
 * TODO(practice mode): let the person try touch gestures and hear which one the glasses reported.
 * Not built yet: the guide does not map the reported gesture ids for any glasses so far, and on some
 * firmware the buttons stop doing their normal action while reporting is on, so it needs a tested
 * enable/disable path (off on close, in the background and on disconnect) first.
 */
class GlassesControlsDestination : NavScreen() {
    private var cached by mutableStateOf<CachedGlassesGuide?>(null)
    private var loading by mutableStateOf(true)
    private var inTour by mutableStateOf(false)
    private var tourIndex by mutableIntStateOf(0)
    private var speakingId by mutableStateOf<String?>(null)
    private var speaker: TtsSpeaker? = null
    private var speakerLocale: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inTour = savedInstanceState?.getBoolean(KEY_IN_TOUR) ?: intent.getBooleanExtra(EXTRA_TOUR, false)
        tourIndex = savedInstanceState?.getInt(KEY_TOUR_INDEX) ?: 0
        val mac = GlassesControlsGuideService.currentMac(this)
        lifecycleScope.launch {
            if (mac != null) {
                cached = withContext(Dispatchers.IO) { GlassesGuideRepository(this@GlassesControlsDestination).load(mac) }
                if (GlassesControlsGuideService.isConnected()) {
                    val fresh = withContext(Dispatchers.IO) {
                        GlassesControlsGuideService.refreshConnected(this@GlassesControlsDestination, mac)
                    }
                    if (fresh != null) cached = fresh
                }
            }
            loading = false
        }
        setContent {
            val current = cached
            val essentials = remember(current) { current?.guide?.let(GuideEssentials::pick).orEmpty() }
            val showTour = inTour && current != null && current.guide.isWalkthroughReady && essentials.isNotEmpty()
            if (showTour) {
                TourScreen(
                    cached = current,
                    cards = essentials,
                    index = tourIndex.coerceIn(0, essentials.lastIndex),
                    speakingId = speakingId,
                    onIndex = { tourIndex = it },
                    onRead = { gesture -> toggleSpeech(current.guide, gesture.id, gesture.accessibilityText) },
                    onSeeAll = {
                        stopSpeech()
                        inTour = false
                    },
                    onClose = ::finish,
                )
            } else {
                ControlsScreen(
                    cached = current,
                    loading = loading,
                    speakingId = speakingId,
                    onRead = { id, text -> current?.let { toggleSpeech(it.guide, id, text) } },
                    onBack = ::finish,
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_IN_TOUR, inTour)
        outState.putInt(KEY_TOUR_INDEX, tourIndex)
    }

    override fun onPause() {
        stopSpeech()
    }

    override fun onDestroy() {
        speaker?.shutdown()
        speaker = null
    }

    private fun toggleSpeech(guide: GlassesControlsGuide, id: String, text: String) {
        if (speakingId == id) {
            stopSpeech()
            return
        }
        val tts = speaker ?: TtsSpeaker(this, TAG).also { speaker = it }
        speakingId = id
        tts.whenReady { ready ->
            val locale = guide.locale.ifBlank { "en" }
            if (speakerLocale != locale) {
                ready.setLanguage(Locale.forLanguageTag(locale))
                speakerLocale = locale
            }
            ready.speak(text, utteranceId = "guide-$id") {
                runOnUiThread { if (speakingId == id) speakingId = null }
            }
        }
    }

    private fun stopSpeech() {
        speakingId = null
        speaker?.stop()
    }

    companion object {
        private const val TAG = "GlassesGuide"
        private const val EXTRA_TOUR = "com.fersaiyan.cyanbridge.guide.TOUR"
        private const val KEY_IN_TOUR = "in_tour"
        private const val KEY_TOUR_INDEX = "tour_index"
        internal const val READ_ALL_ID = "__all__"

        /** Opens the short tour of the daily gestures, then the full list. */
        fun tourIntent(context: Context): Intent = AppRoute.GLASSES_CONTROLS.intent(context).putExtra(EXTRA_TOUR, true)
    }
}

/** True with Android's "Remove animations" on: loops show their still picture instead. */
@Composable
private fun reduceMotion(): Boolean {
    val context = LocalContext.current
    val system = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    return system || LocalReducedMotion.current
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ControlsScreen(
    cached: CachedGlassesGuide?,
    loading: Boolean,
    speakingId: String?,
    onRead: (id: String, text: String) -> Unit,
    onBack: () -> Unit,
) {
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.controls_guide_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.controls_guide_back))
                    }
                },
            )
        },
    ) { padding ->
        val guide = cached?.guide
        val listState = rememberLazyListState()
        val reduced = reduceMotion()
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
                guide == null -> item { NoteCard(stringResource(R.string.controls_guide_none)) }
                guide.isUnknownGlasses -> {
                    item { NoteCard(stringResource(R.string.controls_guide_unknown)) }
                    items(guide.orderedGestures(), key = { "basics:${it.id}" }) { gesture ->
                        GestureRow(cached, gesture, play = false, reduced = reduced, speaking = speakingId == gesture.id, onRead = onRead)
                    }
                }
                else -> {
                    item {
                        val all = guide.orderedGestures().joinToString(" ") { it.accessibilityText }
                        ReadButton(
                            speaking = speakingId == GlassesControlsDestination.READ_ALL_ID,
                            label = stringResource(R.string.controls_guide_read_all),
                            onClick = { onRead(GlassesControlsDestination.READ_ALL_ID, all) },
                        )
                    }
                    if (guide.mayDiffer) item { NoteCard(stringResource(R.string.controls_guide_may_differ)) }
                    guide.modes.forEach { mode ->
                        item(key = "mode:${mode.id}") { ModeHeader(mode) }
                        items(mode.gestureIds.mapNotNull { guide.gestures[it] }, key = { rowKey(mode, it) }) { gesture ->
                            GestureRow(
                                cached = cached,
                                gesture = gesture,
                                play = activeKey == rowKey(mode, gesture),
                                reduced = reduced,
                                speaking = speakingId == gesture.id,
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
    cached: CachedGlassesGuide,
    gesture: GuideGesture,
    play: Boolean,
    reduced: Boolean,
    speaking: Boolean,
    onRead: (id: String, text: String) -> Unit,
) {
    val readLabel = stringResource(if (speaking) R.string.controls_guide_stop_reading else R.string.controls_guide_read_aloud)
    val video = cached.videos[gesture.id]
    val still = cached.stills[gesture.id]
    val hasMedia = video != null || still != null
    val drawCaption = needsNativeCaption(cached.guide, gesture, hasMedia)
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
            },
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasMedia) {
                GuideLoop(
                    video = video,
                    still = still,
                    play = play,
                    reduced = reduced,
                    modifier = Modifier.width(128.dp),
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (drawCaption && gesture.caption.isNotBlank()) {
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

/**
 * Captioned loops carry the caption in the picture; the app draws it for text-free loops, and whenever
 * there is no picture to show or the loop's captions are in another language.
 */
private fun needsNativeCaption(guide: GlassesControlsGuide, gesture: GuideGesture, hasMedia: Boolean): Boolean =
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
    ) {
        Icon(if (speaking) Icons.Outlined.Stop else Icons.AutoMirrored.Outlined.VolumeUp, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(if (speaking) stringResource(R.string.controls_guide_stop_reading) else label)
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
        Text(stringResource(R.string.controls_guide_loading))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TourScreen(
    cached: CachedGlassesGuide,
    cards: List<GuideGesture>,
    index: Int,
    speakingId: String?,
    onIndex: (Int) -> Unit,
    onRead: (GuideGesture) -> Unit,
    onSeeAll: () -> Unit,
    onClose: () -> Unit,
) {
    val gesture = cards[index]
    val last = index == cards.lastIndex
    val video = cached.videos[gesture.id]
    val still = cached.stills[gesture.id]
    val hasMedia = video != null || still != null
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.controls_guide_tour_title)) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.controls_guide_back))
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
                text = stringResource(R.string.controls_guide_tour_step, index + 1, cards.size),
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
                if (hasMedia) {
                    GuideLoop(video = video, still = still, play = true, reduced = reduceMotion(), modifier = Modifier.fillMaxWidth())
                }
                if (needsNativeCaption(cached.guide, gesture, hasMedia) && gesture.caption.isNotBlank()) {
                    Text(gesture.caption, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                }
                if (gesture.gestureLabel.isNotBlank()) {
                    Text(gesture.gestureLabel, style = MaterialTheme.typography.titleMedium)
                }
            }
            ReadButton(
                speaking = speakingId == gesture.id,
                label = stringResource(R.string.controls_guide_read_aloud),
                onClick = { onRead(gesture) },
            )
            if (cached.guide.mayDiffer) NoteCard(stringResource(R.string.controls_guide_may_differ))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                if (index > 0) {
                    OutlinedButton(
                        onClick = { onIndex(index - 1) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) { Text(stringResource(R.string.controls_guide_previous)) }
                }
                Button(
                    onClick = { if (last) onSeeAll() else onIndex(index + 1) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("controls_tour_next"),
                ) { Text(stringResource(if (last) R.string.controls_guide_see_all else R.string.controls_guide_next)) }
            }
            if (!last) {
                TextButton(
                    onClick = onSeeAll,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.controls_guide_see_all)) }
            }
        }
    }
}
