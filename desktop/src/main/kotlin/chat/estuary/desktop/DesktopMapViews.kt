package chat.estuary.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import chat.estuary.core.NetworkKind
import chat.estuary.platform.FullScreenDialog
import chat.estuary.resources.Res
import chat.estuary.resources.action_back
import chat.estuary.resources.ic_location
import chat.estuary.resources.ic_my_location
import chat.estuary.resources.location_off_desktop
import chat.estuary.resources.location_open_settings
import chat.estuary.resources.location_pick_current
import chat.estuary.resources.location_pick_failed
import chat.estuary.platform.Locating
import chat.estuary.platform.toast
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.TextButton
import chat.estuary.resources.ic_zoom_out_map
import chat.estuary.resources.location_name
import chat.estuary.resources.location_send_pin
import chat.estuary.resources.location_title
import chat.estuary.resources.map_show_everyone
import chat.estuary.ui.timeline.LiveDot
import chat.estuary.ui.timeline.LiveMarker
import chat.estuary.ui.timeline.MAP_FOCUS_ZOOM
import chat.estuary.ui.timeline.MapButton
import chat.estuary.ui.timeline.MapPlace
import chat.estuary.ui.timeline.MapViews
import chat.estuary.ui.timeline.PIN_TIP
import chat.estuary.ui.timeline.PlaceCard
import chat.estuary.ui.timeline.PlaceMarker
import chat.estuary.ui.timeline.PlainMapViews
import chat.estuary.ui.timeline.coordinates
import chat.estuary.ui.timeline.mapIsDark
import chat.estuary.ui.timeline.mapStyleUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skiko.GraphicsApi
import org.maplibre.compose.camera.CameraFit
import org.maplibre.compose.camera.DpPadding
import org.maplibre.compose.camera.CameraPosition
import org.maplibre.compose.camera.CameraUpdate
import org.maplibre.compose.map.DefaultMapRuntime
import org.maplibre.compose.map.MaplibreMap
import org.maplibre.compose.map.rememberMapState
import org.maplibre.compose.offline.offlineStorage
import org.maplibre.compose.overlay.MapOverlay
import org.maplibre.compose.overlay.include
import org.maplibre.compose.style.BaseStyle
import org.maplibre.spatialk.geojson.BoundingBox
import org.maplibre.spatialk.geojson.Position
import java.io.File
import javax.imageio.ImageIO

/**
 * Maps on the desktop: MapLibre (maplibre-compose) with OpenFreeMap's tiles, like Android. Its map
 * draws with Vulkan into the window's own GPU surface, which needs Skia on Direct3D (Windows) or
 * OpenGL (Linux); in a window drawn in software (a virtual machine, an old driver) the maps are
 * plain ([PlainMapViews]: coordinates, and the place opens on OpenStreetMap's site).
 */
internal class DesktopMapViews(private val app: DesktopApp) : MapViews {

    /** Whether the window's drawing can host MapLibre's maps. */
    private fun gpuMaps(): Boolean {
        val api = (app.platform.window as? ComposeWindow)?.renderApi ?: return false
        return if (DesktopPaths.isWindows) api == GraphicsApi.DIRECT3D else api == GraphicsApi.OPENGL
    }

    /** A picture of the place, drawn once per place, size and theme and kept on disk. */
    @Composable
    override fun Preview(latitude: Double, longitude: Double, modifier: Modifier, zoom: Double) {
        val dark = mapIsDark()
        val density = LocalDensity.current
        val picture by produceState<ImageBitmap?>(null, latitude, longitude, zoom, dark) {
            value = runCatching { previewPicture(latitude, longitude, zoom, dark, density) }.getOrNull()
        }
        val shown = picture
        if (shown == null) {
            PlainMapViews.Preview(latitude, longitude, modifier, zoom)
            return
        }
        Box(modifier, contentAlignment = Alignment.Center) {
            Image(shown, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            Icon(
                painterResource(Res.drawable.ic_location),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                // The pin's tip on the place, in the middle.
                modifier = Modifier.size(36.dp).offset(y = -(36.dp * (PIN_TIP - 0.5f))),
            )
            Text(
                ATTRIBUTION,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomEnd).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f)).padding(horizontal = 4.dp),
            )
        }
    }

    private suspend fun previewPicture(latitude: Double, longitude: Double, zoom: Double, dark: Boolean, density: androidx.compose.ui.unit.Density): ImageBitmap {
        val file = cacheDir.resolve("%.5f_%.5f_%.1f_%s_%.1f.png".format(java.util.Locale.ROOT, latitude, longitude, zoom, if (dark) "dark" else "light", density.density))
        withContext(Dispatchers.IO) { if (file.isFile) return@withContext ImageIO.read(file)?.toComposeImageBitmap() else null }?.let { return it }
        val snapshotter = DefaultMapRuntime.instance.createSnapshotter(BaseStyle.Uri(mapStyleUrl(dark)))
        try {
            val picture = snapshotter.capture(DpSize(PREVIEW_WIDTH, PREVIEW_HEIGHT)) {
                cameraPosition = CameraPosition(center = Position(longitude = longitude, latitude = latitude), zoom = zoom)
                this.density = density
            }
            withContext(Dispatchers.IO) {
                file.parentFile.mkdirs()
                ImageIO.write(picture.toAwtImage(), "png", file)
            }
            return picture
        } finally {
            snapshotter.close()
        }
    }

    @Composable
    override fun Viewer(places: List<MapPlace>, focusKey: String, accountId: String, network: NetworkKind, onDismiss: () -> Unit) {
        if (!gpuMaps()) return PlainMapViews.Viewer(places, focusKey, accountId, network, onDismiss)
        var selectedKey by remember { mutableStateOf(focusKey) }
        val selected = places.firstOrNull { it.key == selectedKey } ?: places.firstOrNull() ?: return
        val scope = rememberCoroutineScope()
        val state = rememberMapState(
            baseStyle = BaseStyle.Uri(mapStyleUrl(mapIsDark())),
            initialCameraPosition = CameraPosition(center = selected.position, zoom = MAP_FOCUS_ZOOM),
        )
        // A live location that moved: the map goes with it.
        LaunchedEffect(selected.latitude, selected.longitude) {
            if (selected.isLive) state.animateCamera(CameraUpdate(center = selected.position))
        }
        fun select(place: MapPlace) {
            selectedKey = place.key
            scope.launch { state.animateCamera(CameraUpdate(center = place.position, zoom = MAP_FOCUS_ZOOM)) }
        }
        FullScreenDialog(onDismissRequest = onDismiss, systemBarsShown = true) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
                MaplibreMap(state = state, modifier = Modifier.fillMaxSize()) {
                    include(MapOverlay.AttributionOnly)
                    // Others under the chosen one.
                    places.sortedBy { it.key == selected.key }.forEach { place ->
                        if (place.liveUntilMs != null) {
                            if (place.isLive) LiveDot(Modifier.placedAt(place.position, Alignment.Center))
                            LiveMarker(
                                place,
                                chosen = place.key == selected.key,
                                accountId = accountId,
                                network = network,
                                modifier = Modifier.placedAt(place.position, Alignment.BottomCenter),
                                onClick = { select(place) },
                            )
                        } else {
                            PlaceMarker(
                                chosen = place.key == selected.key,
                                modifier = Modifier.placedAt(place.position, Alignment.BottomCenter),
                                onClick = { select(place) },
                            )
                        }
                    }
                }
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface, shadowElevation = 4.dp, modifier = Modifier.padding(12.dp)) {
                    IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) }
                }
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                    if (places.size > 1) {
                        Box(Modifier.align(Alignment.End).padding(end = 16.dp, bottom = 12.dp)) {
                            MapButton(Res.drawable.ic_zoom_out_map, stringResource(Res.string.map_show_everyone)) {
                                scope.launch {
                                    val box = BoundingBox(
                                        west = places.minOf { it.longitude }, south = places.minOf { it.latitude },
                                        east = places.maxOf { it.longitude }, north = places.maxOf { it.latitude },
                                    )
                                    state.animateCameraToBounds(box, CameraFit(margin = DpPadding(96.dp, 96.dp, 96.dp, 96.dp)))
                                }
                            }
                        }
                    }
                    PlaceCard(selected = selected, places = places, accountId = accountId, network = network, onSelect = ::select)
                }
            }
        }
    }

    override val canPick: Boolean get() = gpuMaps()

    /** The pin stays in the middle; moving the map picks the place under it. */
    @Composable
    override fun Picker(onDismiss: () -> Unit, onSend: (latitude: Double, longitude: Double, name: String?) -> Unit, onShareLive: ((Long) -> Unit)?) {
        val state = rememberMapState(
            baseStyle = BaseStyle.Uri(mapStyleUrl(mapIsDark())),
            initialCameraPosition = CameraPosition(center = Position(longitude = 10.0, latitude = 25.0), zoom = 1.5),
        )
        var name by remember { mutableStateOf("") }
        // Where the computer is (Windows' location service): looked up on opening, and on the button.
        val platform = app.platform
        val scope = rememberCoroutineScope()
        var finding by remember { mutableStateOf(false) }
        var denied by remember { mutableStateOf(false) }
        val locate: () -> Unit = {
            if (!finding) {
                scope.launch {
                    finding = true
                    denied = false
                    when (val found = platform.locate()) {
                        is Locating.Found -> state.animateCamera(
                            CameraUpdate(center = Position(longitude = found.longitude, latitude = found.latitude), zoom = MAP_FOCUS_ZOOM),
                        )
                        Locating.Denied -> denied = true
                        Locating.Unknown -> platform.toast(Res.string.location_pick_failed)
                    }
                    finding = false
                }
            }
        }
        LaunchedEffect(Unit) { if (platform.canLocate) locate() }
        FullScreenDialog(onDismissRequest = onDismiss, systemBarsShown = true) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
                MaplibreMap(state = state, modifier = Modifier.fillMaxSize()) { include(MapOverlay.AttributionOnly) }
                Icon(
                    painterResource(Res.drawable.ic_location),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.align(Alignment.Center).size(48.dp).offset(y = -(48.dp * (PIN_TIP - 0.5f))),
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(12.dp)) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface, shadowElevation = 4.dp) {
                        IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) }
                    }
                    Spacer(Modifier.width(10.dp))
                    Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surface, shadowElevation = 4.dp) {
                        Text(stringResource(Res.string.location_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                }
                if (platform.canLocate) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface,
                        shadowElevation = 4.dp,
                        modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
                    ) {
                        IconButton(onClick = locate) {
                            if (finding) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(painterResource(Res.drawable.ic_my_location), stringResource(Res.string.location_pick_current))
                            }
                        }
                    }
                }
                val center = state.cameraPosition.center
                Surface(
                    shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shadowElevation = 8.dp,
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (denied) {
                            // Windows decides, for all desktop apps at once: its settings page.
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    stringResource(Res.string.location_off_desktop),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = platform::openLocationSettings) {
                                    Text(stringResource(Res.string.location_open_settings))
                                }
                            }
                        }
                        Text(coordinates(center.latitude, center.longitude), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text(stringResource(Res.string.location_name)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = { onSend(center.latitude, center.longitude, name.trim().ifEmpty { null }) },
                            enabled = !state.cameraMotion.inProgress,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(Res.string.location_send_pin)) }
                        Spacer(Modifier.height(4.dp))
                    }
                }
            }
        }
    }

    override suspend fun cacheBytes(): Long = withContext(Dispatchers.IO) {
        cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } +
            (mapLibreCache().takeIf { it.isFile }?.length() ?: 0L)
    }

    override suspend fun clearCache() {
        val _ = runCatching { DefaultMapRuntime.instance.offlineStorage.clearAmbientCache() }
        withContext(Dispatchers.IO) { cacheDir.deleteRecursively() }
    }

    private val cacheDir: File get() = DesktopPaths.cacheDir.resolve("maps")

    // maplibre-compose keeps its tiles in the per-user cache of the app's package.
    private fun mapLibreCache(): File =
        if (DesktopPaths.isWindows) {
            File(System.getenv("LOCALAPPDATA").orEmpty(), "chat.estuary.desktop/maplibre-cache.db")
        } else {
            File(System.getenv("XDG_CACHE_HOME") ?: (System.getProperty("user.home") + "/.cache"), "chat.estuary.desktop/maplibre-cache.db")
        }

    private val MapPlace.position: Position get() = Position(longitude = longitude, latitude = latitude)

    private companion object {
        val PREVIEW_WIDTH = 260.dp
        val PREVIEW_HEIGHT = 160.dp
        const val ATTRIBUTION = "© OpenFreeMap © OpenStreetMap"
    }
}
