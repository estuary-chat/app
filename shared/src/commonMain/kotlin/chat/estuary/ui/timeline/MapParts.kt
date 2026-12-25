package chat.estuary.ui.timeline

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.estuary.app.LocalApp
import chat.estuary.core.NetworkKind
import chat.estuary.platform.Platform
import chat.estuary.platform.toast
import chat.estuary.resources.*
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.formatTime
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

// The parts of the location viewer and picker that are the same on every platform: the place
// card, the markers placed over the map, its round buttons. The maps themselves are the
// platform's (MapViews).

/** The chosen place: who or what it is, and what to do with it. */
@Composable
fun PlaceCard(
    selected: MapPlace,
    places: List<MapPlace>,
    accountId: String,
    network: NetworkKind,
    onSelect: (MapPlace) -> Unit,
) {
    val platform = LocalApp.current.platform
    Surface(
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shadowElevation = 8.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.navigationBarsPadding().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 16.dp)) {
            // The sheet's handle.
            Box(
                Modifier
                    .align(Alignment.CenterHorizontally)
                    .size(width = 32.dp, height = 4.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(2.dp)),
            )
            Spacer(Modifier.height(14.dp))
            AnimatedContent(targetState = selected, contentKey = { it.key }, label = "place") { place ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val sender = place.sender
                    if (place.liveUntilMs != null && sender != null) {
                        InitialsAvatar(sender.name, sender.id, size = 48.dp, network = network, avatarUrl = sender.avatarUrl, accountId = accountId)
                    } else {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.size(48.dp)) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(painterResource(Res.drawable.ic_location), null, tint = MaterialTheme.colorScheme.onErrorContainer)
                            }
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(place.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val until = place.liveUntilMs
                        val status = when {
                            until == null -> place.detail
                            until == 0uL -> stringResource(Res.string.location_live_phone)
                            place.isLive -> stringResource(Res.string.location_live_until, formatTime(until))
                            else -> stringResource(Res.string.location_live_ended)
                        }
                        status?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (place.isLive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            coordinatesOf(place),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { copyCoordinates(platform, place) }) {
                        Icon(painterResource(Res.drawable.ic_copy), stringResource(Res.string.map_copy))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                FilledTonalButton(onClick = { platform.openMap(selected.latitude, selected.longitude, selected.sender?.name ?: selected.title) }, modifier = Modifier.weight(1f)) {
                    Icon(painterResource(Res.drawable.ic_directions), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(Res.string.map_open_in_app), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(onClick = { sharePlace(platform, selected) }) {
                    Icon(Icons.Default.Share, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(Res.string.map_share))
                }
            }
            // Everyone else on the map, to go to them.
            if (places.size > 1) {
                Spacer(Modifier.height(14.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(places, key = { it.key }) { place ->
                        FilterChip(
                            selected = place.key == selected.key,
                            onClick = { onSelect(place) },
                            label = { Text(place.sender?.name ?: place.title, maxLines = 1) },
                            leadingIcon = {
                                val sender = place.sender
                                if (sender != null) {
                                    InitialsAvatar(sender.name, sender.id, size = 22.dp, avatarUrl = sender.avatarUrl, accountId = accountId)
                                } else {
                                    Icon(painterResource(Res.drawable.ic_location), null, Modifier.size(18.dp))
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Someone's live location: their picture in a bubble pointing at the place. */
@Composable
fun LiveMarker(
    place: MapPlace,
    chosen: Boolean,
    accountId: String,
    network: NetworkKind,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val ring = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface
    val sender = place.sender ?: return
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = modifier.scale(if (chosen) 1.1f else 1f)) {
        Surface(shape = CircleShape, color = ring, shadowElevation = 6.dp, onClick = onClick) {
            Box(Modifier.padding(3.dp)) {
                InitialsAvatar(sender.name, sender.id, size = 42.dp, network = network, avatarUrl = sender.avatarUrl, accountId = accountId)
            }
        }
        Canvas(Modifier.size(width = 14.dp, height = 8.dp)) {
            drawPath(
                Path().apply {
                    moveTo(0f, 0f)
                    lineTo(size.width, 0f)
                    lineTo(size.width / 2, size.height)
                    close()
                },
                ring,
            )
        }
    }
}

/** The exact spot of a live location, pulsing. */
@Composable
fun LiveDot(modifier: Modifier) {
    val pulse = rememberInfiniteTransition(label = "pulse")
    val progress by pulse.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart),
        label = "pulse",
    )
    val color = MaterialTheme.colorScheme.primary
    val border = MaterialTheme.colorScheme.surface
    Canvas(modifier.size(44.dp)) {
        val center = Offset(size.width / 2, size.height / 2)
        drawCircle(color.copy(alpha = 0.35f * (1 - progress)), radius = size.minDimension / 2 * progress, center = center)
        drawCircle(border, radius = 7.dp.toPx(), center = center)
        drawCircle(color, radius = 5.dp.toPx(), center = center)
    }
}

/** A shared place: a pin. */
@Composable
fun PlaceMarker(chosen: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Surface(shape = CircleShape, color = Color.Transparent, onClick = onClick, modifier = modifier) {
        Icon(
            painterResource(Res.drawable.ic_location),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(if (chosen) 52.dp else 44.dp),
        )
    }
}

/** A round map button, as on maps apps. */
@Composable
fun MapButton(icon: DrawableResource, label: String, active: Boolean = false, onClick: () -> Unit) {
    SmallFloatingActionButton(
        onClick = onClick,
        containerColor = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        contentColor = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.size(48.dp),
    ) {
        Icon(painterResource(icon), label)
    }
}

/**
 * Places the content so that its point at [anchorY] (0 top, 1 bottom; horizontally its middle)
 * is on [point] (in the parent's pixels), [lift] pixels higher. Read while placing, so moving the
 * map only moves the markers.
 */
fun Modifier.anchoredAt(anchorY: Float, lift: Float = 0f, point: () -> Offset?): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
    layout(placeable.width, placeable.height) {
        val at = point() ?: return@layout
        placeable.place(
            (at.x - placeable.width / 2f).roundToInt(),
            (at.y - placeable.height * anchorY - lift).roundToInt(),
        )
    }
}

private fun coordinatesOf(place: MapPlace) = coordinates(place.latitude, place.longitude)

private fun copyCoordinates(platform: Platform, place: MapPlace) {
    platform.copyText(coordinatesOf(place), "coordinates")
    platform.toast(Res.string.map_copied)
}

private fun sharePlace(platform: Platform, place: MapPlace) {
    val text = listOfNotNull(place.title.takeIf { place.sender == null }, place.detail?.takeIf { place.sender == null }, osmLink(place))
        .joinToString("\n")
    platform.shareText(text)
}

private fun osmLink(place: MapPlace) = osmLink(place.latitude, place.longitude)

/** Where the tip of the pin icon is, from its top (the icon's path ends at 22 of 24). */
const val PIN_TIP = 22f / 24f

/** How close the map comes to a place picked on it. */
const val MAP_FOCUS_ZOOM = 15.5

/** How long the map takes to move to a place. */
const val MAP_CAMERA_MS = 600

/** OpenFreeMap's map styles (no key, no tracking), light and dark like the app. */
fun mapStyleUrl(dark: Boolean) =
    if (dark) "https://tiles.openfreemap.org/styles/dark" else "https://tiles.openfreemap.org/styles/liberty"
