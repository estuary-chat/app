package chat.estuary.desktop

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.maplibre.compose.ExperimentalMaplibreComposeApi
import org.maplibre.compose.camera.CameraPosition
import org.maplibre.compose.map.createMapRuntime
import org.maplibre.compose.style.BaseStyle
import org.maplibre.spatialk.geojson.Position
import javax.imageio.ImageIO

/**
 * Draws one map preview the way the app does ([DesktopMapViews]' snapshotter), to see why maps
 * fail on a computer. It needs the network and the GPU, so it runs only when asked:
 * `ESTUARY_MAP_CHECK=1 ./gradlew :desktop:test --tests '*MapSnapshotCheck*'`.
 */
@OptIn(ExperimentalMaplibreComposeApi::class)
class MapSnapshotCheck {

    @Test
    fun drawsAPreview() {
        assumeTrue(System.getenv("ESTUARY_MAP_CHECK") == "1")
        runBlocking {
            // Its own cache, in the build folder (the app's is under its package name).
            val cache = java.io.File("build/map-check/maplibre-cache.db").absoluteFile.also { it.parentFile.mkdirs() }
            val runtime = createMapRuntime { cacheFile = kotlinx.io.files.Path(cache.path) }
            val snapshotter = runtime.createSnapshotter(BaseStyle.Uri("https://tiles.openfreemap.org/styles/liberty"))
            try {
                val picture = snapshotter.capture(DpSize(260.dp, 160.dp)) {
                    cameraPosition = CameraPosition(center = Position(longitude = 2.3522, latitude = 48.8566), zoom = 12.0)
                    density = Density(1.5f)
                }
                // A real map has many colours (a blank or failed one has one or two).
                val image = picture.toAwtImage()
                val colours = HashSet<Int>()
                for (y in 0 until image.height step 4) for (x in 0 until image.width step 4) colours += image.getRGB(x, y)
                ImageIO.write(image, "png", cache.resolveSibling("preview.png"))
                println("MAP CHECK: drew ${picture.width}x${picture.height}, ${colours.size} colours")
                assertTrue("the preview is blank", colours.size > 20)
            } finally {
                snapshotter.close()
            }
        }
    }
}
