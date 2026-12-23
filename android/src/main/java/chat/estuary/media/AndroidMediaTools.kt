package chat.estuary.media

import android.media.MediaMetadataRetriever
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import chat.estuary.core.MediaKind
import chat.estuary.core.MediaUpload
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** [MediaTools] on Android: its bitmaps ([MediaPrep], [ImageDecoder]). */
class AndroidMediaTools(private val context: Context) : MediaTools {
    override suspend fun squarePicture(uri: String): String = squarePicture(context, Uri.parse(uri)).path

    override suspend fun scaledPng(uri: String, maxSide: Int): Picture = withContext(Dispatchers.IO) {
        val source = if (uri.startsWith("content:") || uri.startsWith("file:")) {
            ImageDecoder.createSource(context.contentResolver, Uri.parse(uri))
        } else {
            ImageDecoder.createSource(File(uri))
        }
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val side = maxOf(info.size.width, info.size.height)
            if (side > maxSide) {
                val scale = maxSide.toFloat() / side
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1),
                )
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val out = File(context.cacheDir, "core/outgoing/sticker_${System.currentTimeMillis()}.png")
        out.parentFile?.mkdirs()
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Picture(out.path, bitmap.width, bitmap.height)
    }

    override suspend fun displayName(uri: String): String? = withContext(Dispatchers.IO) {
        if (!uri.startsWith("content:")) return@withContext uri.substringAfterLast('/')
        runCatching {
            context.contentResolver.query(Uri.parse(uri), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    override fun discard(path: String) {
        File(path).delete()
    }

    override fun mimeType(uri: String): String? = context.contentResolver.getType(Uri.parse(uri))

    override suspend fun prepare(uri: String, caption: String?, hd: Boolean, edited: ImageBitmap?, replyTo: String?): MediaUpload =
        MediaPrep.prepare(context, Uri.parse(uri), caption, hd, edited?.asAndroidBitmap(), replyTo)

    override suspend fun prepareOriginal(uri: String, mime: String, kind: MediaKind, replyTo: String?): MediaUpload =
        MediaPrep.prepareOriginal(context, Uri.parse(uri), mime, kind, replyTo)

    override suspend fun prepareWhatsAppSticker(uri: String, replyTo: String?): MediaUpload =
        MediaPrep.prepareWhatsAppSticker(context, Uri.parse(uri), replyTo)

    override suspend fun gifAsVideo(uri: String, caption: String?, replyTo: String?): MediaUpload? =
        GifToMp4.prepare(context, Uri.parse(uri), caption, replyTo)

    override suspend fun decodePicture(uri: String, longEdge: Int): ImageBitmap = withContext(Dispatchers.IO) {
        MediaPrep.decode(context, Uri.parse(uri), longEdge).asImageBitmap()
    }

    override suspend fun videoFrame(uri: String): ImageBitmap? = withContext(Dispatchers.IO) {
        runCatching {
            MediaMetadataRetriever().run {
                try {
                    setDataSource(context, Uri.parse(uri))
                    getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, VIDEO_FRAME_EDGE, VIDEO_FRAME_EDGE)
                } finally {
                    release()
                }
            }
        }.getOrNull()?.asImageBitmap()
    }

    override suspend fun pictureSize(uri: String): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(Uri.parse(uri))?.use { BitmapFactory.decodeStream(it, null, bounds) }
            (bounds.outWidth to bounds.outHeight).takeIf { it.first > 0 && it.second > 0 }
        }.getOrNull()
    }

    private companion object {
        const val VIDEO_FRAME_EDGE = 1280
    }
}

/** [uri] as a square JPEG (centre crop, at most 640 px), for avatars. */
private suspend fun squarePicture(context: Context, uri: Uri): File = withContext(Dispatchers.IO) {
    val bitmap = MediaPrep.decode(context, uri, 1280)
    val side = min(bitmap.width, bitmap.height)
    val square = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
    val scaled = if (side > 640) Bitmap.createScaledBitmap(square, 640, 640, true) else square
    val file = File(File(context.cacheDir, "core/outgoing").apply { mkdirs() }, "avatar_${System.nanoTime()}.jpg")
    file.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 88, it) }
    file
}
