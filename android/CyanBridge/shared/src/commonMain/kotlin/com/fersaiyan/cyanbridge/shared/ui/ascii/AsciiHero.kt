package com.fersaiyan.cyanbridge.shared.ui.ascii

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * The onboarding hero slot: a surfaceContainer panel with 28 dp corners (shapes.largeIncreased)
 * holding an ASCII scene, so the art reads as an M3 surface rather than floating on the page.
 */
@Composable
fun AsciiHeroPanel(scene: AsciiScene, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.widthIn(max = 420.dp).fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Box(Modifier.padding(horizontal = 10.dp, vertical = 14.dp), contentAlignment = Alignment.Center) {
            AsciiAnimation(scene, Modifier.fillMaxWidth(), ground = AsciiGround.SurfaceContainer)
        }
    }
}
