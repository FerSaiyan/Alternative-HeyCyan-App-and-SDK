package com.fersaiyan.cyanbridge.shared.ui.components

import com.fersaiyan.cyanbridge.shared.accessibility.AccessibleMode
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material3.Icon
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.a11y_nav_home
import org.jetbrains.compose.resources.stringResource
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.ShortNavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.ui.localizedDestinationLabel

/**
 * The app's bottom navigation: the Material 3 Expressive short navigation bar. Every tab screen
 * (and the shared navigation shell used by the glasses screen and by iOS) draws this one bar, so
 * its colors no longer change between tabs. Items keep the tab role and the visible label, which
 * TalkBack and VoiceOver read; icons are decorative.
 */
@Composable
fun CyanBridgeBottomBar(
    selected: AppDestination,
    onSelect: (AppDestination) -> Unit,
    modifier: Modifier = Modifier,
    // Tabs the host does not offer (iOS hides Plugins).
    hiddenDestinations: Set<AppDestination> = emptySet(),
    // Accessible mode: three tabs, and the Glasses tab is the app's Home.
    accessibleMode: Boolean = AccessibleMode.isOn,
) {
    val colors = ShortNavigationBarItemDefaults.colors(
        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
        selectedTextColorTopIconPosition = MaterialTheme.colorScheme.onSurface,
        selectedIndicatorColor = MaterialTheme.colorScheme.primaryContainer,
        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    ShortNavigationBar(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        // Accessible mode keeps Home, Chats and Settings on every screen that draws the bar (Android).
        val hidden = if (accessibleMode) hiddenDestinations + AppDestination.MEDIA + AppDestination.PLUGINS else hiddenDestinations
        AppDestination.entries.filterNot { it in hidden }.forEach { destination ->
            val isSelected = destination == selected
            ShortNavigationBarItem(
                selected = isSelected,
                onClick = { onSelect(destination) },
                icon = {
                    if (accessibleMode && destination == AppDestination.GLASSES) {
                        Icon(imageVector = Icons.Outlined.Home, contentDescription = null)
                    } else {
                        // The same vectors as before, moving once when the tab becomes selected.
                        AnimatedNavIcon(destination = destination, selected = isSelected)
                    }
                },
                label = {
                    Text(
                        text = if (accessibleMode && destination == AppDestination.GLASSES) stringResource(Res.string.a11y_nav_home)
                        else localizedDestinationLabel(destination),
                        style = if (isSelected) {
                            MaterialTheme.typography.labelMediumEmphasized
                        } else {
                            MaterialTheme.typography.labelMedium
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors = colors,
            )
        }
    }
}
