package chat.estuary.media

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import chat.estuary.core.MediaKind
import chat.estuary.core.MediaUpload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.EncodedOrigin
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.io.File
import java.net.URI
import java.net.URLConnection
import java.nio.file.Files
import kotlin.math.roundToInt
import kotlin.math.min

/** [MediaTools] on the desktop: Skia (part of Compose) decodes, crops, scales and encodes. */
class DesktopMediaTools(private val outgoing: File) : MediaTools {

    override suspend fun squarePicture(uri: String): String = withContext(Dispatchers.IO) {
        val bytes = fileOf(uri).readBytes()
        val image = upright(bytes)
        val side = min(image.width, image.height)
        val size = min(side, AVATAR_SIZE)
        val surface = Surface.makeRasterN32Premul(size, size)
        surface.canvas.drawImageRect(
            image,
            Rect.makeXYWH(((image.width - side) / 2).toFloat(), ((image.height - side) / 2).toFloat(), side.toFloat(), side.toFloat()),
            Rect.makeWH(size.toFloat(), size.toFloat()),
        )
        val jpeg = surface.makeImageSnapshot().encodeToData(EncodedImageFormat.JPEG, 88)
            ?: error("the picture couldn't be encoded")
        val file = File(outgoing.apply { mkdirs() }, "avatar_${System.nanoTime()}.jpg")
        file.writeBytes(jpeg.bytes)
        file.path
    }

    override suspend fun scaledPng(uri: String, maxSide: Int): Picture = withContext(Dispatchers.IO) {
        val image = upright(fileOf(uri).readBytes())
        val side = maxOf(image.width, image.height)
        val scale = if (side > maxSide) maxSide.toFloat() / side else 1f
        val width = (image.width * scale).toInt().coerceAtLeast(1)
        val height = (image.height * scale).toInt().coerceAtLeast(1)
        val surface = Surface.makeRasterN32Premul(width, height)
        surface.canvas.drawImageRect(image, Rect.makeWH(width.toFloat(), height.toFloat()))
        val png = surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG) ?: error("the picture couldn't be encoded")
        val file = File(outgoing.apply { mkdirs() }, "sticker_${System.nanoTime()}.png")
        file.writeBytes(png.bytes)
        Picture(file.path, width, height)
    }

    override suspend fun displayName(uri: String): String? = fileOf(uri).name

    override fun discard(path: String) {
        File(path).delete()
    }

    override fun mimeType(uri: String): String? {
        val file = fileOf(uri)
        return runCatching { Files.probeContentType(file.toPath()) }.getOrNull()
            ?: URLConnection.guessContentTypeFromName(file.name)
    }

    override suspend fun prepare(uri: String, caption: String?, hd: Boolean, edited: ImageBitmap?, replyTo: String?): MediaUpload =
        withContext(Dispatchers.IO) {
            val file = fileOf(uri)
            val mime = mimeType(uri) ?: "application/octet-stream"
            val picture = when {
                edited != null -> Image.makeFromBitmap(edited.asSkiaBitmap())
                mime.startsWith("image/") && mime != "image/gif" -> runCatching { upright(file.readBytes()) }.getOrNull()
                else -> null
            }
            if (picture != null) {
                return@withContext picture(scaled(picture, if (hd) HD_LONG_EDGE else LONG_EDGE), file.name, caption, hd, replyTo)
            }
            // Videos and other files go as they are: the desktop has no video encoder.
            MediaUpload(
                path = copy(file).path,
                filename = file.name,
                mimetype = mime,
                kind = when {
                    mime.startsWith("video/") -> MediaKind.VIDEO
                    mime.startsWith("audio/") -> MediaKind.AUDIO
                    mime == "image/gif" -> MediaKind.IMAGE
                    else -> MediaKind.FILE
                },
                caption = caption,
                waveform = emptyList(),
                replyTo = replyTo,
            )
        }

    override suspend fun prepareOriginal(uri: String, mime: String, kind: MediaKind, replyTo: String?): MediaUpload =
        withContext(Dispatchers.IO) {
            val file = fileOf(uri)
            val copy = copy(file)
            val image = runCatching { Image.makeFromEncoded(copy.readBytes()) }.getOrNull()
            MediaUpload(
                path = copy.path,
                filename = file.name,
                mimetype = mime,
                kind = kind,
                width = image?.width?.toUInt(),
                height = image?.height?.toUInt(),
                waveform = emptyList(),
                replyTo = replyTo,
            )
        }

    override suspend fun prepareWhatsAppSticker(uri: String, replyTo: String?): MediaUpload = withContext(Dispatchers.IO) {
        val picture = scaled(upright(fileOf(uri).readBytes()), STICKER_EDGE)
        val surface = Surface.makeRasterN32Premul(STICKER_EDGE, STICKER_EDGE)
        surface.canvas.drawImage(picture, (STICKER_EDGE - picture.width) / 2f, (STICKER_EDGE - picture.height) / 2f)
        val webp = surface.makeImageSnapshot().encodeToData(EncodedImageFormat.WEBP, 80) ?: error("the sticker couldn't be encoded")
        val file = File(outgoing.apply { mkdirs() }, "${System.nanoTime()}_sticker.webp")
        file.writeBytes(webp.bytes)
        MediaUpload(
            path = file.path,
            filename = "sticker.webp",
            mimetype = "image/webp",
            kind = MediaKind.STICKER,
            width = STICKER_EDGE.toUInt(),
            height = STICKER_EDGE.toUInt(),
            waveform = emptyList(),
            replyTo = replyTo,
        )
    }

    // No video encoder here: GIFs go as pictures.
    override suspend fun gifAsVideo(uri: String, caption: String?, replyTo: String?): MediaUpload? = null

    override suspend fun decodePicture(uri: String, longEdge: Int): ImageBitmap = withContext(Dispatchers.IO) {
        scaled(upright(fileOf(uri).readBytes()), longEdge).toComposeImageBitmap()
    }

    override suspend fun videoFrame(uri: String): ImageBitmap? = null

    override suspend fun pictureSize(uri: String): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        runCatching {
            Codec.makeFromData(Data.makeFromBytes(fileOf(uri).readBytes())).let { it.width to it.height }
        }.getOrNull()
    }

    /** [image] at most [longEdge] pixels on its long side. */
    private fun scaled(image: Image, longEdge: Int): Image {
        val side = maxOf(image.width, image.height)
        if (side <= longEdge) return image
        val scale = longEdge.toFloat() / side
        val width = (image.width * scale).roundToInt().coerceAtLeast(1)
        val height = (image.height * scale).roundToInt().coerceAtLeast(1)
        val surface = Surface.makeRasterN32Premul(width, height)
        surface.canvas.drawImageRect(image, Rect.makeWH(width.toFloat(), height.toFloat()))
        return surface.makeImageSnapshot()
    }

    /** A picture as a JPEG upload, with a small thumbnail. */
    private fun picture(image: Image, name: String, caption: String?, hd: Boolean, replyTo: String?): MediaUpload {
        val stamp = System.nanoTime()
        val dir = outgoing.apply { mkdirs() }
        val file = File(dir, "img_$stamp.jpg")
        file.writeBytes(image.encodeToData(EncodedImageFormat.JPEG, if (hd) HD_QUALITY else QUALITY)?.bytes ?: error("the picture couldn't be encoded"))
        val thumb = scaled(image, THUMBNAIL_EDGE)
        val thumbFile = File(dir, "thumb_$stamp.jpg")
        val thumbBytes = thumb.encodeToData(EncodedImageFormat.JPEG, 60)?.bytes
        thumbBytes?.let(thumbFile::writeBytes)
        return MediaUpload(
            path = file.path,
            filename = name.substringBeforeLast('.') + ".jpg",
            mimetype = "image/jpeg",
            kind = MediaKind.IMAGE,
            caption = caption,
            width = image.width.toUInt(),
            height = image.height.toUInt(),
            waveform = emptyList(),
            thumbnailPath = thumbFile.path.takeIf { thumbBytes != null },
            thumbnailWidth = thumb.width.toUInt().takeIf { thumbBytes != null },
            thumbnailHeight = thumb.height.toUInt().takeIf { thumbBytes != null },
            replyTo = replyTo,
        )
    }

    /** A copy of [file] in the outgoing folder (the core moves or deletes what it sends). */
    private fun copy(file: File): File {
        val target = File(outgoing.apply { mkdirs() }, "${System.nanoTime()}_${file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
        file.copyTo(target)
        return target
    }

    /** The picture turned the way its camera said (EXIF orientation), which Skia doesn't do itself. */
    private fun upright(bytes: ByteArray): Image {
        val image = Image.makeFromEncoded(bytes)
        val origin = runCatching { Codec.makeFromData(Data.makeFromBytes(bytes)).encodedOrigin }.getOrNull()
        val degrees = when (origin) {
            EncodedOrigin.RIGHT_TOP -> 90
            EncodedOrigin.BOTTOM_RIGHT -> 180
            EncodedOrigin.LEFT_BOTTOM -> 270
            else -> return image
        }
        val turned = degrees % 180 != 0
        val width = if (turned) image.height else image.width
        val height = if (turned) image.width else image.height
        val surface = Surface.makeRasterN32Premul(width, height)
        surface.canvas.apply {
            translate(width / 2f, height / 2f)
            rotate(degrees.toFloat())
            drawImage(image, -image.width / 2f, -image.height / 2f)
        }
        return surface.makeImageSnapshot()
    }

    private companion object {
        const val AVATAR_SIZE = 640
        const val LONG_EDGE = 1600
        const val HD_LONG_EDGE = 4096
        const val QUALITY = 80
        const val HD_QUALITY = 92
        const val THUMBNAIL_EDGE = 320
        const val STICKER_EDGE = 512

        fun fileOf(uri: String): File = if (uri.startsWith("file:")) File(URI(uri)) else File(uri)
    }
}
