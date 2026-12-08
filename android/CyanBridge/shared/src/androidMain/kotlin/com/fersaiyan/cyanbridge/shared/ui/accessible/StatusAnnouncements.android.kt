package com.fersaiyan.cyanbridge.shared.ui.accessible

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics

@Composable
actual fun Modifier.announceChanges(text: String): Modifier = semantics { liveRegion = LiveRegionMode.Polite }
