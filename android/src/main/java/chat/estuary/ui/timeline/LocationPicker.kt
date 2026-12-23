package chat.estuary.ui.timeline

import chat.estuary.platform.rememberHere
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.jetbrains.compose.resources.painterResource
import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import chat.estuary.resources.*
import org.jetbrains.compose.resources.stringResource
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.OnMapReadyCallback
import org.maplibre.android.maps.Style
import kotlin.math.roundToInt

/**
 * Picks a place to send on a map: where the phone is at first; moving the map moves the pin
 * (fixed in the middle) to another place. Matrix chats can share the location live instead.
 * Location permission is asked for before this opens.
 */
@Composable
internal fun AndroidLocationPicker(
    onDismiss: () -> Unit,
    onSend: (latitude: Double, longitude: Double, name: String?) -> Unit,
    /** Matrix: share it live for a while instead (milliseconds). */
    onShareLive: ((Long) -> Unit)?,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        PickerMap(onDismiss, onSend, onShareLive)
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun PickerMap(
    onDismiss: () -> Unit,
    onSend: (latitude: Double, longitude: Double, name: String?) -> Unit,
    onShareLive: ((Long) -> Unit)?,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val dark = mapIsDark()
    val here = rememberHere()
    val mapView = rememberMapView()
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    // The user moved the map: the pin, not the phone, is the place to send.
    var pinned by rememberSaveable { mutableStateOf(false) }
    // The user is moving the map: the pin lifts.
    var dragging by remember { mutableStateOf(false) }
    var center by remember { mutableStateOf<LatLng?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    val located = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    val topInset = with(density) { WindowInsets.statusBars.getTop(this) }
    LaunchedEffect(mapView, dark) {
        mapView.getMapAsync(
            object : OnMapReadyCallback {
                override fun onMapReady(ready: MapLibreMap) {
                    ready.setStyle(
                        Style.Builder().fromUri(Maps.styleUrl(dark)),
                        object : Style.OnStyleLoaded {
                            override fun onStyleLoaded(style: Style) {
                                if (!located) return
                                // Where the phone is, as a dot (the pin is the place to send).
                                val _ = runCatching {
                                    val component = ready.locationComponent
                                    if (!component.isLocationComponentActivated) {
                                        component.activateLocationComponent(
                                            LocationComponentActivationOptions.Builder(context, style).useDefaultLocationEngine(true).build(),
                                        )
                                    }
                                    component.isLocationComponentEnabled = true
                                    component.renderMode = RenderMode.NORMAL
                                    component.cameraMode = CameraMode.NONE
                                }
                            }
                        },
                    )
                    ready.uiSettings.apply {
                        setLogoEnabled(false)
                        setAttributionGravity(android.view.Gravity.TOP or android.view.Gravity.END)
                        setAttributionMargins(0, topInset + with(density) { 72.dp.roundToPx() }, with(density) { 12.dp.roundToPx() }, 0)
                        setAttributionTintColor(android.graphics.Color.GRAY)
                        setCompassGravity(android.view.Gravity.TOP or android.view.Gravity.END)
                        setCompassMargins(0, topInset + with(density) { 104.dp.roundToPx() }, with(density) { 12.dp.roundToPx() }, 0)
                    }
                    if (map == null) {
                        val start = here.location?.let { LatLng(it.latitude, it.longitude) }
                        if (start != null) {
                            ready.moveCamera(CameraUpdateFactory.newLatLngZoom(start, PICK_ZOOM))
                        } else {
                            ready.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(20.0, 0.0), 1.0))
                        }
                        ready.addOnCameraMoveStartedListener(object : MapLibreMap.OnCameraMoveStartedListener {
                            override fun onCameraMoveStarted(reason: Int) {
                                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                                    pinned = true
                                    dragging = true
                                }
                            }
                        })
                        ready.addOnCameraIdleListener(object : MapLibreMap.OnCameraIdleListener {
                            override fun onCameraIdle() {
                                dragging = false
                                center = ready.cameraPosition.target
                            }
                        })
                    }
                    map = ready
                    center = ready.cameraPosition.target
                }
            },
        )
    }
    // Until the user moves the map, it shows where the phone is (the fresh fix comes later).
    var centeredOnPhone by remember { mutableStateOf(false) }
    LaunchedEffect(map, here.location) {
        val m = map ?: return@LaunchedEffect
        val at = here.location ?: return@LaunchedEffect
        if (pinned) return@LaunchedEffect
        val target = LatLng(at.latitude, at.longitude)
        if (centeredOnPhone) {
            m.animateCamera(CameraUpdateFactory.newLatLng(target), CAMERA_MS)
        } else {
            m.moveCamera(CameraUpdateFactory.newLatLngZoom(target, PICK_ZOOM))
            centeredOnPhone = true
        }
        center = target
    }

    fun backToPhone() {
        val m = map ?: return
        val at = here.location ?: return
        pinned = false
        m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(at.latitude, at.longitude), PICK_ZOOM), CAMERA_MS)
    }

    // The place that Send sends.
    val place: Pair<Double, Double>? = if (pinned) {
        center?.let { it.latitude to it.longitude }
    } else {
        here.location?.let { it.latitude to it.longitude }
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())

        // The pin, its tip on the middle of the map; lifted while the map moves under it.
        val lift by animateDpAsState(if (dragging) 14.dp else 0.dp, label = "pin lift")
        Box(Modifier.align(Alignment.Center).size(6.dp).background(Color.Black.copy(alpha = 0.35f), CircleShape))
        Icon(
            painterResource(Res.drawable.ic_location),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier
                .align(Alignment.Center)
                .offset(y = -(PIN_SIZE * PIN_TIP_FROM_MIDDLE) - lift)
                .size(PIN_SIZE),
        )

        // Top: back and title.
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
                Spacer(Modifier.width(10.dp))
                Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surface, shadowElevation = 4.dp) {
                    Text(
                        stringResource(Res.string.location_title),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }

        // Bottom: back to where the phone is, then the card.
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().imePadding()) {
            if (here.location != null) {
                Box(Modifier.align(Alignment.End).padding(end = 16.dp, bottom = 12.dp)) {
                    MapButton(Res.drawable.ic_my_location, stringResource(Res.string.map_my_location), active = !pinned) { backToPhone() }
                }
            }
            Surface(
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shadowElevation = 8.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 20.dp, vertical = 16.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painterResource(if (pinned) Res.drawable.ic_location else Res.drawable.ic_my_location),
                            null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(if (pinned) Res.string.location_pick_pin else Res.string.location_pick_current),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            val detail = when {
                                pinned -> place?.let { coordinates(it.first, it.second) }
                                here.location != null -> here.location?.accuracy
                                    ?.let { stringResource(Res.string.location_accuracy, it.roundToInt()) }
                                    ?: here.location?.let { coordinates(it.latitude, it.longitude) }
                                here.failed -> stringResource(Res.string.location_pick_failed)
                                else -> null
                            }
                            if (detail != null) {
                                Text(
                                    detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        stringResource(Res.string.location_finding),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(Res.string.location_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = place != null,
                        onClick = { place?.let { onSend(it.first, it.second, name.trim().ifEmpty { null }) } },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(if (pinned) Res.string.location_send_pin else Res.string.location_send_current))
                    }
                    if (onShareLive != null) {
                        Text(
                            stringResource(Res.string.location_live),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(15 to Res.string.location_live_15m, 60 to Res.string.location_live_1h, 480 to Res.string.location_live_8h)
                                .forEach { (minutes, label) ->
                                    OutlinedButton(onClick = { onShareLive(minutes * 60_000L) }, modifier = Modifier.weight(1f)) {
                                        Text(stringResource(label), maxLines = 1)
                                    }
                                }
                        }
                    }
                }
            }
        }
    }
}

private val PIN_SIZE = 48.dp

/** How far above the icon's middle its tip is, as a share of its size (the path ends at 22 of 24). */
private const val PIN_TIP_FROM_MIDDLE = 22f / 24f - 0.5f

private const val PICK_ZOOM = 16.0
private const val CAMERA_MS = 500
