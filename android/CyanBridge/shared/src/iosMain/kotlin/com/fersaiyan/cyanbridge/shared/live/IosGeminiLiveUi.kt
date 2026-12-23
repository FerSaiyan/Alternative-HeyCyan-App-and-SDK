package com.fersaiyan.cyanbridge.shared.live

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/**
 * The Live status card over the app while a session runs, and for [ENDED_VISIBLE_MS] after it
 * ended (or until dismissed). Put it last in the app's root Box (MainViewController) so it floats
 * above every screen.
 */
@Composable
fun IosGeminiLiveOverlay(modifier: Modifier = Modifier) {
    val state by IosGeminiLive.state.collectAsState()
    val notice by IosGeminiLive.notice.collectAsState()
    var dismissedSince by remember { mutableLongStateOf(-1L) }
    // A new session shows the card again.
    LaunchedEffect(state.listeningSinceMs, state.state) {
        if (state.active) dismissedSince = -1L
    }
    LaunchedEffect(state.phase) {
        if (state.phase == LivePhase.ENDED) {
            delay(ENDED_VISIBLE_MS)
            dismissedSince = platformCurrentTimeMillis()
        }
    }
    val visible = state.phase != LivePhase.IDLE && !(state.phase == LivePhase.ENDED && dismissedSince >= 0L)
    if (!visible) return
    Box(
        modifier = modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        GeminiLiveStatusCard(
            state = state,
            onStop = IosGeminiLive::stop,
            onDismiss = { dismissedSince = platformCurrentTimeMillis() },
            modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
            notice = notice,
        )
    }
}

/** Status of one Live session: phase (listening / speaking / ended), what happens, and Stop. */
@Composable
fun GeminiLiveStatusCard(
    state: LiveUiState,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    /** Whether Live sees video, or why it takes photos. */
    notice: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val phaseColor = when (state.phase) {
        LivePhase.LISTENING -> colors.primary
        LivePhase.SPEAKING -> colors.tertiary
        LivePhase.CONNECTING -> colors.secondary
        LivePhase.ENDED -> if (state.state == GeminiLiveState.ERROR) colors.error else colors.outline
        LivePhase.IDLE -> colors.outline
    }
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerHigh),
        elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(phaseColor, CircleShape))
                Spacer(Modifier.size(8.dp))
                Text(
                    "Gemini Live",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.weight(1f))
                state.route?.let { route ->
                    Text(
                        routeLabel(route),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    phaseLabel(state),
                    style = MaterialTheme.typography.headlineSmall,
                    color = if (state.phase == LivePhase.ENDED && state.state == GeminiLiveState.ERROR) colors.error else colors.onSurface,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                Spacer(Modifier.weight(1f))
                if (state.listeningSinceMs > 0L && state.active) ElapsedText(state.listeningSinceMs)
            }
            val phase = phaseLabel(state)
            // The engine's detail may repeat the phase (in English, or already in the app language).
            if (state.detail.isNotBlank() && state.detail != phase && state.detail != englishPhaseLabel(state)) {
                Text(state.detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (state.userText.isNotBlank()) TranscriptLine(stringResource(Res.string.i18n_ios_live_you), state.userText, colors.onSurface)
            if (state.modelText.isNotBlank()) TranscriptLine("Gemini", state.modelText, colors.onSurface)
            val facts = buildList {
                if (state.vision.isNotBlank()) add(state.vision.removePrefix("Glasses vision: ").replaceFirstChar(Char::uppercase))
                if (state.imagesSent > 0) {
                    add(
                        if (state.imagesSent == 1) {
                            stringResource(Res.string.i18n_ios_live_photo_sent_one)
                        } else {
                            stringResource(Res.string.i18n_ios_live_photos_sent, state.imagesSent)
                        },
                    )
                }
            }
            if (facts.isNotEmpty()) {
                Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            if (state.audioRoute.isNotBlank()) {
                Text(
                    stringResource(Res.string.i18n_ios_live_audio_route, state.audioRoute),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            notice?.takeIf { state.active }?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Spacer(Modifier.size(4.dp))
            if (state.active) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError),
                ) { Text(stringResource(Res.string.i18n_ios_live_stop)) }
            } else {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(Res.string.action_close)) }
            }
        }
    }
}

@Composable
private fun TranscriptLine(who: String, text: String, color: Color) {
    Text(
        "$who: ${text.trim()}",
        style = MaterialTheme.typography.bodyMedium,
        color = color,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ElapsedText(sinceMs: Long) {
    var now by remember { mutableLongStateOf(platformCurrentTimeMillis()) }
    LaunchedEffect(sinceMs) {
        while (true) {
            now = platformCurrentTimeMillis()
            delay(1_000L)
        }
    }
    val seconds = ((now - sinceMs) / 1_000L).coerceAtLeast(0L)
    Text(
        "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun phaseLabel(state: LiveUiState): String = stringResource(
    when (state.phase) {
        LivePhase.IDLE -> Res.string.i18n_ios_live_phase_off
        LivePhase.CONNECTING -> if (state.state == GeminiLiveState.RECONNECTING) {
            Res.string.i18n_ios_live_phase_reconnecting
        } else {
            Res.string.i18n_ios_live_phase_connecting
        }
        LivePhase.LISTENING -> Res.string.i18n_ios_live_phase_listening
        LivePhase.SPEAKING -> Res.string.i18n_ios_live_phase_speaking
        LivePhase.ENDED -> if (state.state == GeminiLiveState.ERROR) Res.string.i18n_ios_live_phase_failed else Res.string.i18n_ios_live_phase_ended
    },
)

/** The phase as the engine words it in English, only to avoid repeating it as the detail line (never shown). */
private fun englishPhaseLabel(state: LiveUiState): String = when (state.phase) {
    LivePhase.IDLE -> "Off"
    LivePhase.CONNECTING -> if (state.state == GeminiLiveState.RECONNECTING) "Reconnecting…" else "Connecting…"
    LivePhase.LISTENING -> "Listening"
    LivePhase.SPEAKING -> "Speaking"
    LivePhase.ENDED -> if (state.state == GeminiLiveState.ERROR) "Live failed" else "Ended"
}

@Composable
private fun routeLabel(route: LiveConnectionRoute): String = stringResource(
    when (route) {
        LiveConnectionRoute.FREE -> Res.string.i18n_ios_live_route_free
        LiveConnectionRoute.ECONOMY -> Res.string.i18n_ios_live_route_economy
        LiveConnectionRoute.PRIVATE -> Res.string.i18n_ios_live_route_private
    },
)

private const val ENDED_VISIBLE_MS = 8_000L
