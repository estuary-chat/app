package chat.estuary.ui.timeline

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.jetbrains.compose.resources.DrawableResource
import chat.estuary.platform
import chat.estuary.platform.toast
import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import chat.estuary.core.NetworkKind
import chat.estuary.resources.*
import chat.estuary.ui.common.InitialsAvatar
import chat.estuary.ui.common.formatTime
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.OnMapReadyCallback
import org.maplibre.android.maps.Style
import kotlin.math.roundToInt

/**
 * The places of a chat on a whole-screen map: the one tapped, and everyone else sharing their live
 * location there (markers move as their positions come in). The card below says what the chosen
 * one is, opens it in a maps app or shares it; buttons show where the user is and fit everyone in.
 */
@Composable
internal fun AndroidLocationViewer(places: List<MapPlace>, focusKey: String, accountId: String, network: NetworkKind, onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        LocationMap(places, focusKey, accountId, network, onDismiss)
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun LocationMap(places: List<MapPlace>, focusKey: String, accountId: String, network: NetworkKind, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val dark = mapIsDark()
    var selectedKey by remember { mutableStateOf(focusKey) }
    val selected = places.firstOrNull { it.key == selectedKey } ?: places.firstOrNull() ?: return
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    // Bumped as the camera moves: markers follow without recomposing the screen.
    var cameraTick by remember { mutableIntStateOf(0) }
    // The camera stays on the chosen live location as it moves, until the user moves the map.
    var following by remember { mutableStateOf(true) }
    var showingSelf by remember { mutableStateOf(false) }

    val mapView = rememberMapView()
    val topInset = with(density) { WindowInsets.statusBars.getTop(this) }
    LaunchedEffect(mapView, dark) {
        mapView.getMapAsync(
            object : OnMapReadyCallback {
                override fun onMapReady(ready: MapLibreMap) {
                    ready.setStyle(Style.Builder().fromUri(Maps.styleUrl(dark)))
                    ready.uiSettings.apply {
                        setLogoEnabled(false)
                        setAttributionGravity(android.view.Gravity.TOP or android.view.Gravity.END)
                        setAttributionMargins(0, topInset + with(density) { 72.dp.roundToPx() }, with(density) { 12.dp.roundToPx() }, 0)
                        setAttributionTintColor(android.graphics.Color.GRAY)
                        setCompassGravity(android.view.Gravity.TOP or android.view.Gravity.END)
                        setCompassMargins(0, topInset + with(density) { 104.dp.roundToPx() }, with(density) { 12.dp.roundToPx() }, 0)
                    }
                    if (map == null) {
                        ready.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(selected.latitude, selected.longitude), MAP_FOCUS_ZOOM))
                        ready.addOnCameraMoveListener(object : MapLibreMap.OnCameraMoveListener {
                            override fun onCameraMove() { cameraTick++ }
                        })
                        ready.addOnCameraIdleListener(object : MapLibreMap.OnCameraIdleListener {
                            override fun onCameraIdle() { cameraTick++ }
                        })
                        ready.addOnCameraMoveStartedListener(object : MapLibreMap.OnCameraMoveStartedListener {
                            override fun onCameraMoveStarted(reason: Int) {
                                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) following = false
                            }
                        })
                    }
                    map = ready
                    cameraTick++
                }
            },
        )
    }
    // A live location that moved: the camera goes with it (while following).
    LaunchedEffect(map, selected.latitude, selected.longitude) {
        val m = map ?: return@LaunchedEffect
        if (following && selected.isLive) m.animateCamera(CameraUpdateFactory.newLatLng(LatLng(selected.latitude, selected.longitude)))
        cameraTick++
    }

    fun select(place: MapPlace) {
        selectedKey = place.key
        following = true
        map?.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(place.latitude, place.longitude), MAP_FOCUS_ZOOM), MAP_CAMERA_MS)
    }

    fun showEveryone() {
        val m = map ?: return
        following = false
        if (places.size == 1) {
            m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(places[0].latitude, places[0].longitude), MAP_FOCUS_ZOOM), MAP_CAMERA_MS)
            return
        }
        val bounds = LatLngBounds.Builder().apply { places.forEach { include(LatLng(it.latitude, it.longitude)) } }.build()
        val padding = with(density) { 96.dp.roundToPx() }
        m.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, padding), MAP_CAMERA_MS)
    }

    fun showSelf() {
        val m = map ?: return
        val style = m.style ?: return
        val component = m.locationComponent
        if (!component.isLocationComponentActivated) {
            component.activateLocationComponent(
                LocationComponentActivationOptions.Builder(context, style).useDefaultLocationEngine(true).build(),
            )
        }
        component.isLocationComponentEnabled = true
        component.renderMode = RenderMode.COMPASS
        following = false
        showingSelf = true
        val last = component.lastKnownLocation
        if (last != null) {
            m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(last.latitude, last.longitude), MAP_FOCUS_ZOOM), MAP_CAMERA_MS)
        } else {
            component.cameraMode = CameraMode.TRACKING
        }
    }

    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.any { it }) {
            showSelf()
        } else {
            context.platform.toast(Res.string.map_location_denied, long = true)
        }
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())

        // Markers, over the map at their places.
        val current = map
        if (current != null) {
            fun pointOf(place: MapPlace): Offset? {
                @Suppress("UNUSED_EXPRESSION") cameraTick
                val p = current.projection.toScreenLocation(LatLng(place.latitude, place.longitude))
                return Offset(p.x, p.y)
            }
            // Others under the chosen one.
            places.sortedBy { it.key == selected.key }.forEach { place ->
                if (place.liveUntilMs != null) {
                    if (place.isLive) LiveDot(Modifier.anchoredAt(0.5f) { pointOf(place) })
                    LiveMarker(
                        place,
                        chosen = place.key == selected.key,
                        accountId = accountId,
                        network = network,
                        modifier = Modifier.anchoredAt(1f, lift = with(density) { 6.dp.toPx() }) { pointOf(place) },
                        onClick = { select(place) },
                    )
                } else {
                    PlaceMarker(
                        chosen = place.key == selected.key,
                        modifier = Modifier.anchoredAt(PIN_TIP) { pointOf(place) },
                        onClick = { select(place) },
                    )
                }
            }
        }

        // Top: back, and how many are sharing live.
        Box(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.35f), Color.Transparent)))
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface, shadowElevation = 4.dp) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back))
                    }
                }
                val live = places.count { it.isLive }
                if (live > 0) {
                    Spacer(Modifier.width(10.dp))
                    Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surface, shadowElevation = 4.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                            Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.error, CircleShape))
                            Spacer(Modifier.width(8.dp))
                            Text(pluralStringResource(Res.plurals.map_sharing_live, live, live), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }

        // Bottom: map buttons, then the card of the chosen place.
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.align(Alignment.End).padding(end = 16.dp, bottom = 12.dp),
            ) {
                if (places.size > 1) {
                    MapButton(Res.drawable.ic_zoom_out_map, stringResource(Res.string.map_show_everyone)) { showEveryone() }
                }
                MapButton(Res.drawable.ic_my_location, stringResource(Res.string.map_my_location), active = showingSelf) {
                    val granted = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                        .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
                    if (granted) {
                        showSelf()
                    } else {
                        askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                }
            }
            PlaceCard(
                selected = selected,
                places = places,
                accountId = accountId,
                network = network,
                onSelect = { select(it) },
            )
        }
    }
}

/** A map view that follows the screen's lifecycle, destroyed with the composition. */
@Composable
internal fun rememberMapView(): MapView {
    val context = LocalContext.current
    val mapView = remember {
        Maps.init(context)
        MapView(context, MapLibreMapOptions.createFromAttributes(context).textureMode(true))
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, mapView) {
        mapView.onCreate(null)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }
    return mapView
}


