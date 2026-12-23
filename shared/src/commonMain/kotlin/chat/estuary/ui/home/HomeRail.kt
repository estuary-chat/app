package chat.estuary.ui.home

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.dp
import chat.estuary.resources.Res
import chat.estuary.resources.ic_tab_chats
import chat.estuary.resources.ic_tab_spaces
import chat.estuary.resources.settings_title
import chat.estuary.resources.rail_auto_hide
import chat.estuary.resources.rail_keep
import chat.estuary.resources.tab_chats
import chat.estuary.resources.tab_new
import chat.estuary.resources.tab_search
import chat.estuary.resources.tab_show_all_accounts
import chat.estuary.resources.tab_spaces
import chat.estuary.ui.common.onSecondaryClick
import chat.estuary.ui.theme.LocalAppearance
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * The desktop's navigation, down the left of the window in place of the floating tab bar: New,
 * then Chats, Spaces and Search, and Settings at the bottom. Right-clicking Chats or Spaces picks
 * one account to show ([onPickAccount]), as a long press on the tab bar does; then that tab is a
 * cross that shows all accounts again ([crossed]), and a dot marks tabs showing one account
 * ([filtered]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeRail(
    selected: HomeTab,
    onSelect: (HomeTab) -> Unit,
    onNew: () -> Unit,
    onSettings: () -> Unit,
    onPickAccount: (HomeTab) -> Unit,
    modifier: Modifier = Modifier,
    crossed: HomeTab? = null,
    filtered: Set<HomeTab> = emptySet(),
    /** Whether the rail hides at the window's edge (Settings › Appearance › Hide the tab bar). */
    railHides: Boolean = false,
    onToggleRail: (() -> Unit)? = null,
) {
    NavigationRail(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        header = {
            FloatingActionButton(
                onClick = onNew,
                elevation = FloatingActionButtonDefaults.bottomAppBarFabElevation(),
                modifier = Modifier.padding(top = 12.dp),
            ) {
                Icon(Icons.Default.Add, stringResource(Res.string.tab_new))
            }
        },
        modifier = modifier.fillMaxHeight(),
    ) {
        Spacer(Modifier.height(12.dp))
        val close = rememberVectorPainter(Icons.Default.Close)
        val showAll = stringResource(Res.string.tab_show_all_accounts)
        for ((tab, icon, label) in listOf(
            Triple(HomeTab.Chats, painterResource(Res.drawable.ic_tab_chats), stringResource(Res.string.tab_chats)),
            Triple(HomeTab.Spaces, painterResource(Res.drawable.ic_tab_spaces), stringResource(Res.string.tab_spaces)),
        )) {
            val cross = crossed == tab
            RailItem(
                icon = if (cross) close else icon,
                label = label,
                description = if (cross) "$label: $showAll" else label,
                selected = selected == tab,
                marked = tab in filtered && !cross,
                onClick = { onSelect(tab) },
                modifier = Modifier.onSecondaryClick { onPickAccount(tab) },
            )
        }
        RailItem(
            icon = rememberVectorPainter(Icons.Default.Search),
            label = stringResource(Res.string.tab_search),
            selected = selected == HomeTab.Search,
            onClick = { onSelect(HomeTab.Search) },
        )
        Spacer(Modifier.weight(1f))
        if (onToggleRail != null) {
            val hideIcon = remember(railHides) { railToggleIcon(filled = !railHides) }
            val toggleLabel = stringResource(if (railHides) Res.string.rail_keep else Res.string.rail_auto_hide)
            NavigationRailItem(
                selected = false,
                onClick = onToggleRail,
                icon = {
                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                        state = rememberTooltipState(),
                        tooltip = { PlainTooltip { Text(toggleLabel) } },
                    ) {
                        Icon(rememberVectorPainter(hideIcon), contentDescription = toggleLabel)
                    }
                },
            )
        }
        RailItem(
            icon = rememberVectorPainter(Icons.Default.Settings),
            label = stringResource(Res.string.settings_title),
            selected = false,
            onClick = onSettings,
            modifier = Modifier.padding(bottom = 12.dp),
        )
    }
}

@Composable
private fun RailItem(
    icon: Painter,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String = label,
    marked: Boolean = false,
) {
    NavigationRailItem(
        selected = selected,
        onClick = onClick,
        icon = {
            BadgedBox(badge = { if (marked) Badge() }) {
                Icon(icon, contentDescription = description)
            }
        },
        // Names under the icons only with Settings › Appearance › Tab labels on, as on the tab bar.
        label = if (LocalAppearance.current.tabLabels) ({ Text(label) }) else null,
        modifier = modifier,
    )
}
