package chat.estuary.ui.media

import androidx.compose.runtime.getValue
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * First pages of downloaded PDFs, rendered small with the platform's [PdfRenderer] on a
 * background thread, one at a time, and kept in memory and as JPEGs in the cache directory.
 */
private object PdfPages {
    private const val WIDTH = 480
    private const val QUALITY = 80

    private val memory = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val rendering = Mutex()

    fun known(file: File): Bitmap? = memory.get(file.absolutePath)

    suspend fun firstPage(context: Context, file: File): Bitmap? {
        memory.get(file.absolutePath)?.let { return it }
        return withContext(Dispatchers.IO) {
            rendering.withLock {
                memory.get(file.absolutePath)?.let { return@withLock it }
                // Downloads are named by a hash of their source, so the name identifies the file.
                val stored = File(context.cacheDir, "pdf_pages/${file.name}.jpg")
                val page = stored.takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }
                    ?: render(file)?.also { save(it, stored) }
                page?.also { memory.put(file.absolutePath, it) }
            }
        }
    }

    private fun render(file: File): Bitmap? {
        val descriptor = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: Exception) {
            return null
        }
        // The renderer closes the descriptor.
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (_: Exception) {
            // Password-protected, damaged or not a PDF.
            val _ = runCatching { descriptor.close() }
            return null
        }
        return try {
            renderer.use {
                if (it.pageCount == 0) return null
                it.openPage(0).use { page ->
                    val height = (WIDTH * page.height.toFloat() / page.width.coerceAtLeast(1))
                        .roundToInt()
                        .coerceIn(1, WIDTH * 2)
                    val bitmap = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
                    // Pages are transparent where nothing is drawn.
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun save(page: Bitmap, stored: File) {
        val _ = runCatching {
            stored.parentFile?.mkdirs()
            stored.outputStream().use { page.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }
        }
    }
}

/** The first page of the downloaded PDF [file], top part, cropped to [modifier]'s size. */
@Composable
fun AndroidPdfPagePreview(path: String?, modifier: Modifier = Modifier) {
    val file = remember(path) { path?.let(::File) }
    val context = LocalContext.current
    val page by produceState(file?.let(PdfPages::known), file) {
        if (file != null && value == null) value = PdfPages.firstPage(context.applicationContext, file)
    }
    val image = remember(page) { page?.asImageBitmap() } ?: return
    Image(
        image,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        alignment = Alignment.TopCenter,
        modifier = modifier,
    )
}
