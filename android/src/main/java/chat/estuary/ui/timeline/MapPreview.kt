package chat.estuary.ui.timeline

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.resources.*
import org.jetbrains.compose.resources.painterResource
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.Style
import org.maplibre.android.snapshotter.MapSnapshotter
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.resume

/**
 * Maps: MapLibre drawing OpenFreeMap's vector tiles (light or dark with the app's theme). No key,
 * no account, no limits; the tile server sees the area looked at and the phone's address, which
 * is why Settings › Preferences › Map previews can turn the small maps in chats off.
 */
object Maps {

    /** The credit the tiles ask for, short (the map's ⓘ has the full one). */
    const val CREDIT = "OpenFreeMap © OpenMapTiles © OpenStreetMap"

    fun styleUrl(dark: Boolean) = mapStyleUrl(dark)

    /** MapLibre is set up once, on the main thread, before any map or snapshot. */
    fun init(context: Context) {
        if (!MapLibre.hasInstance()) MapLibre.getInstance(context.applicationContext)
    }
}


/**
 * A small map of a shared place, a pin on it and the tiles' credit. Drawn once per place, size and
 * theme, then kept (memory and disk) so scrolling past it doesn't fetch it again.
 */
@Composable
internal fun AndroidMapPreview(latitude: Double, longitude: Double, modifier: Modifier, zoom: Double) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val dark = mapIsDark()
    BoxWithConstraints(modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        val request = MapSnapshots.Request(latitude, longitude, zoom, maxWidth.value.toInt(), maxHeight.value.toInt(), density, dark)
        var image by remember(request) { mutableStateOf(MapSnapshots.cached(request)) }
        LaunchedEffect(request) {
            if (image == null) image = MapSnapshots.get(context, request)
        }
        image?.let {
            Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        // The pin's tip on the place.
        val pin = 32.dp
        Icon(
            painterResource(Res.drawable.ic_location),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.align(Alignment.Center).offset(y = -pin / 2).size(pin),
        )
        Text(
            Maps.CREDIT,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f))
                .padding(horizontal = 4.dp, vertical = 1.dp),
        )
    }
}

/** Map pictures of places, drawn with MapLibre's snapshotter and kept in memory and on disk. */
private object MapSnapshots {
    data class Request(
        val latitude: Double,
        val longitude: Double,
        val zoom: Double,
        val widthDp: Int,
        val heightDp: Int,
        val density: Float,
        val dark: Boolean,
    ) {
        val key = "%.5f,%.5f,%.1f,%dx%d@%.2f,%s".format(
            java.util.Locale.ROOT, latitude, longitude, zoom, widthDp, heightDp, density, if (dark) "dark" else "light",
        )
    }

    private val memory = object : LruCache<String, ImageBitmap>(MEMORY_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    // A few at a time: each is a renderer of its own.
    private val drawing = Semaphore(2)

    fun cached(request: Request): ImageBitmap? = memory.get(request.key)

    suspend fun get(context: Context, request: Request): ImageBitmap? {
        memory.get(request.key)?.let { return it }
        val file = fileFor(context, request)
        val stored = withContext(Dispatchers.IO) {
            file.takeIf { it.exists() && System.currentTimeMillis() - it.lastModified() < MAX_AGE_MS }
                ?.let { BitmapFactory.decodeFile(it.path) }
        }
        val bitmap = stored ?: drawing.withPermit { draw(context, request) }?.also { drawn ->
            withContext(Dispatchers.IO) {
                val _ = runCatching {
                    file.parentFile?.mkdirs()
                    file.outputStream().use { drawn.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
        }
        return bitmap?.asImageBitmap()?.also { memory.put(request.key, it) }
    }

    /** Draws the map (on the main thread, as MapLibre wants); `null` if it can't be. */
    private suspend fun draw(context: Context, request: Request): Bitmap? = withContext(Dispatchers.Main) {
        Maps.init(context)
        suspendCancellableCoroutine { continuation ->
            val options = MapSnapshotter.Options(request.widthDp.coerceAtLeast(1), request.heightDp.coerceAtLeast(1))
                .withStyleBuilder(Style.Builder().fromUri(Maps.styleUrl(request.dark)))
                .withCameraPosition(CameraPosition.Builder().target(LatLng(request.latitude, request.longitude)).zoom(request.zoom).build())
                .withPixelRatio(request.density)
                .withLogo(false)
                .withAttribution(false)
            val snapshotter = MapSnapshotter(context.applicationContext, options)
            continuation.invokeOnCancellation { snapshotter.cancel() }
            snapshotter.start(
                object : MapSnapshotter.SnapshotReadyCallback {
                    override fun onSnapshotReady(snapshot: org.maplibre.android.snapshotter.MapSnapshot) {
                        if (continuation.isActive) continuation.resume(snapshot.bitmap)
                    }
                },
                object : MapSnapshotter.ErrorHandler {
                    override fun onError(error: String) {
                        Log.w(TAG, "cannot draw a map: $error")
                        if (continuation.isActive) continuation.resume(null)
                    }
                },
            )
        }
    }

    private fun fileFor(context: Context, request: Request): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(request.key.toByteArray())
        val name = digest.take(16).joinToString("") { "%02x".format(it) }
        return File(File(context.cacheDir, "map-previews"), "$name.png")
    }

    private const val MEMORY_BYTES = 16 * 1024 * 1024
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val TAG = "MapPreview"
}

