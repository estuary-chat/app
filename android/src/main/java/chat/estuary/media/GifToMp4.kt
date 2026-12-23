package chat.estuary.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import android.graphics.Paint
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import chat.estuary.core.MediaKind
import chat.estuary.core.MediaUpload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turns a GIF into the silent H.264 MP4 WhatsApp sends GIFs as (with `gifPlayback`), using only
 * the platform: frames from [Movie], encoded with [MediaCodec] and written by [MediaMuxer].
 * Any failure gives `null`, and the caller sends the GIF as a picture instead.
 */
object GifToMp4 {
    private const val LONG_EDGE = 480
    private const val FPS = 20
    private const val MAX_DURATION_MS = 30_000
    private const val THUMBNAIL_EDGE = 320
    private const val TIMEOUT_US = 10_000L

    /** The GIF at [uri] as a video upload for WhatsApp, or `null` if it couldn't be converted. */
    suspend fun prepare(context: Context, uri: Uri, caption: String?, replyTo: String?): MediaUpload? =
        withContext(Dispatchers.Default) {
            val dir = File(context.cacheDir, "core/outgoing").apply { mkdirs() }
            val stamp = System.nanoTime()
            val out = File(dir, "gif_$stamp.mp4")
            val converted = try {
                convert(context, uri, out)
            } catch (e: Exception) {
                null
            }
            if (converted == null) {
                out.delete()
                return@withContext null
            }
            val thumbnail = File(dir, "gif_thumb_$stamp.jpg")
            val thumbSize = runCatching {
                val frame = converted.firstFrame
                val scale = min(1f, THUMBNAIL_EDGE.toFloat() / max(frame.width, frame.height))
                val small = Bitmap.createScaledBitmap(
                    frame,
                    (frame.width * scale).roundToInt().coerceAtLeast(1),
                    (frame.height * scale).roundToInt().coerceAtLeast(1),
                    true,
                )
                thumbnail.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 70, it) }
                small.width to small.height
            }.getOrNull()
            val name = MediaPrep.displayName(context, uri).substringBeforeLast('.').ifBlank { "gif" }
            MediaUpload(
                path = out.absolutePath,
                filename = "$name.mp4",
                mimetype = "video/mp4",
                kind = MediaKind.VIDEO,
                caption = caption,
                width = converted.width.toUInt(),
                height = converted.height.toUInt(),
                durationMs = converted.durationMs.toULong(),
                waveform = emptyList(),
                thumbnailPath = thumbSize?.let { thumbnail.absolutePath },
                thumbnailWidth = thumbSize?.first?.toUInt(),
                thumbnailHeight = thumbSize?.second?.toUInt(),
                replyTo = replyTo,
            )
        }

    private class Converted(val width: Int, val height: Int, val durationMs: Long, val firstFrame: Bitmap)

    @Suppress("DEPRECATION") // Movie is the platform's only GIF decoder that can seek to a time.
    private suspend fun convert(context: Context, uri: Uri, out: File): Converted? {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val movie = Movie.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val sourceW = movie.width()
        val sourceH = movie.height()
        if (sourceW <= 0 || sourceH <= 0) return null
        // A still GIF has no duration: half a second of it.
        val durationMs = movie.duration().takeIf { it > 0 }?.coerceAtMost(MAX_DURATION_MS) ?: 500
        val frames = max(1, (durationMs.toLong() * FPS / 1000).toInt())
        val scale = min(1f, LONG_EDGE.toFloat() / max(sourceW, sourceH))
        // Encoders handle sizes in multiples of 16 everywhere.
        val width = align16(sourceW * scale)
        val height = align16(sourceH * scale)

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, width * height * 5)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxing = false
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val pixels = IntArray(width * height)
        var firstFrame: Bitmap? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var track = -1
            var frame = 0
            var inputDone = false
            var idle = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                var progressed = false
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        progressed = true
                        val timeUs = frame * 1_000_000L / FPS
                        if (frame >= frames) {
                            codec.queueInputBuffer(index, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            movie.setTime((frame * 1000 / FPS) % durationMs)
                            canvas.drawColor(Color.WHITE)
                            canvas.save()
                            canvas.scale(width.toFloat() / sourceW, height.toFloat() / sourceH)
                            movie.draw(canvas, 0f, 0f, paint)
                            canvas.restore()
                            if (firstFrame == null) firstFrame = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                            val image = codec.getInputImage(index) ?: return null
                            writeYuv(image, pixels, width, height)
                            codec.queueInputBuffer(index, 0, width * height * 3 / 2, timeUs, 0)
                            frame++
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    progressed = true
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxing = true
                } else if (outIndex >= 0) {
                    progressed = true
                    val buffer = codec.getOutputBuffer(outIndex)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buffer != null && !config && info.size > 0 && muxing) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        muxer.writeSampleData(track, buffer, info)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                // An encoder that stopped answering: give up rather than hang.
                idle = if (progressed) 0 else idle + 1
                if (idle > 1000) return null
            }
            if (!muxing) return null
            muxer.stop()
            muxing = false
            val first = firstFrame ?: return null
            return Converted(width, height, frames * 1000L / FPS, first)
        } finally {
            val _ = runCatching { codec.stop() }
            codec.release()
            if (muxing) { val _ = runCatching { muxer.stop() } }
            val _ = runCatching { muxer.release() }
        }
    }

    private fun align16(size: Float): Int = max(16, (size / 16).roundToInt() * 16)

    /** BT.601 (limited range) YUV 4:2:0 of [argb] into the encoder's input [image], whatever its layout. */
    private fun writeYuv(image: Image, argb: IntArray, width: Int, height: Int) {
        val (yPlane, uPlane, vPlane) = image.planes
        val y = yPlane.buffer
        val u = uPlane.buffer
        val v = vPlane.buffer
        for (row in 0 until height) {
            val base = row * yPlane.rowStride
            for (col in 0 until width) {
                val c = argb[row * width + col]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                y.put(base + col * yPlane.pixelStride, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
            }
        }
        for (row in 0 until height / 2) {
            for (col in 0 until width / 2) {
                // The average of the 2×2 pixels the sample covers.
                var r = 0
                var g = 0
                var b = 0
                for (dy in 0..1) {
                    for (dx in 0..1) {
                        val c = argb[(row * 2 + dy) * width + col * 2 + dx]
                        r += (c shr 16) and 0xff
                        g += (c shr 8) and 0xff
                        b += c and 0xff
                    }
                }
                r /= 4
                g /= 4
                b /= 4
                u.put(row * uPlane.rowStride + col * uPlane.pixelStride, (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte())
                v.put(row * vPlane.rowStride + col * vPlane.pixelStride, (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte())
            }
        }
    }
}
