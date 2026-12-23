package chat.estuary.calls

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.opengl.GLES20
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.livekit.android.room.track.screencapture.ScreenCaptureService
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.Camera2Enumerator
import livekit.org.webrtc.CameraVideoCapturer
import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.EncodedImage
import livekit.org.webrtc.GlRectDrawer
import livekit.org.webrtc.HardwareVideoDecoderFactory
import livekit.org.webrtc.PlatformSoftwareVideoDecoderFactory
import livekit.org.webrtc.ScreenCapturerAndroid
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoCodecInfo
import livekit.org.webrtc.VideoCodecStatus
import livekit.org.webrtc.VideoDecoder
import livekit.org.webrtc.VideoFrame
import livekit.org.webrtc.VideoFrameDrawer
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * The video of a WhatsApp call in Estuary. The camera (WebRTC's Camera2 capturer) is shown in
 * [local] and encoded to H.264 here, upright, Constrained Baseline as WhatsApp sends it
 * ([send]: an access unit with its capture time in µs; `false` when the call dropped it). A
 * shared screen (WebRTC's MediaProjection capturer, with LiveKit's screen-capture service) goes
 * out the same way instead of the camera, sharper and not shown back. The other side's access
 * units ([play]) are decoded by Android's codec (through WebRTC's decoder) straight into
 * [remote]; in a group call each person's ([playFrom]) has its own decoder and feed
 * ([remoteOf]). The feeds draw in the call screen's views, which share [egl].
 */
internal class WhatsAppVideo(
    private val context: Context,
    private val send: (ByteArray, Long) -> Boolean,
    /** The decoder lost track: ask the other side for a keyframe. */
    private val askKeyframe: () -> Unit,
) {

    companion object {
        private const val TAG = "WhatsAppVideo"
        private const val CAPTURE_WIDTH = 640
        private const val CAPTURE_HEIGHT = 480
        const val FPS = 15

        /** The longer side of a shared screen's pictures. */
        private const val SCREEN_SIDE = 1280
        private const val SCREEN_REPEAT_MS = 300L
    }

    val egl: EglBase = EglBase.create()

    /** Our camera. */
    val local = VideoFeed()

    /** The other side's camera. */
    val remote = VideoFeed()

    /** When a picture of the other side was last shown ([SystemClock.elapsedRealtime]); 0: never. */
    @Volatile
    var lastRemoteFrameMs = 0L
        private set

    /** The camera in use faces the user (its picture shows mirrored). */
    @Volatile
    var frontCamera = true
        private set

    private val enumerator = Camera2Enumerator(context)
    private var capturer: CameraVideoCapturer? = null
    private var cameraHelper: SurfaceTextureHelper? = null
    private var screen: ScreenCapturerAndroid? = null
    private var screenHelper: SurfaceTextureHelper? = null
    private var screenService: ServiceConnection? = null

    /** A still screen sends no pictures: its last one goes again now and then (so keyframes can go out). */
    private val main = Handler(Looper.getMainLooper())
    private val repeatScreen = object : Runnable {
        override fun run() {
            screenHelper?.forceFrame() ?: return
            main.postDelayed(this, SCREEN_REPEAT_MS)
        }
    }
    private val encoder = H264Encoder(egl.eglBaseContext) { data, timeUs -> send(data, timeUs) }
    private val decoder = H264Decoder(
        egl.eglBaseContext,
        show = { frame ->
            lastRemoteFrameMs = SystemClock.elapsedRealtime()
            remote.deliver(frame)
        },
        askKeyframe = askKeyframe,
    )

    /** Starts the camera (the front one first); `false` when there's none to use. */
    fun startCamera(): Boolean {
        if (capturer != null) return true
        val names = enumerator.deviceNames
        val name = names.firstOrNull { enumerator.isFrontFacing(it) == frontCamera } ?: names.firstOrNull() ?: return false
        frontCamera = enumerator.isFrontFacing(name)
        val helper = SurfaceTextureHelper.create("wa-camera", egl.eglBaseContext) ?: return false
        val camera = runCatching { enumerator.createCapturer(name, CameraEvents) }.getOrNull()
        if (camera == null) {
            helper.dispose()
            return false
        }
        camera.initialize(
            helper,
            context,
            object : CapturerObserver {
                override fun onCapturerStarted(success: Boolean) {
                    if (!success) Log.w(TAG, "the camera didn't start")
                }

                override fun onCapturerStopped() = Unit

                override fun onFrameCaptured(frame: VideoFrame) {
                    local.deliver(frame)
                    encoder.encode(frame)
                }
            },
        )
        camera.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, FPS)
        capturer = camera
        cameraHelper = helper
        return true
    }

    fun stopCamera() {
        val camera = capturer ?: return
        capturer = null
        val _ = runCatching { camera.stopCapture() }
        camera.dispose()
        cameraHelper?.dispose()
        cameraHelper = null
        encoder.stop()
    }

    /**
     * Shares the screen (in place of the camera, which stops) with [permission], the result of
     * Android's screen capture prompt; [onStopped]: sharing was stopped from outside (the
     * system's own control). `false` when it can't start.
     */
    suspend fun startScreen(permission: Intent, onStopped: () -> Unit): Boolean {
        stopCamera()
        stopScreen()
        // Android lets the screen be captured only from a media-projection foreground service.
        val service = screenCaptureService() ?: return false
        val helper = SurfaceTextureHelper.create("wa-screen", egl.eglBaseContext)
        if (helper == null) {
            context.unbindService(service)
            return false
        }
        val capturer = ScreenCapturerAndroid(
            permission,
            object : MediaProjection.Callback() {
                override fun onStop() = onStopped()
            },
        )
        encoder.screen = true
        capturer.initialize(
            helper,
            context,
            object : CapturerObserver {
                override fun onCapturerStarted(success: Boolean) = Unit

                override fun onCapturerStopped() = Unit

                override fun onFrameCaptured(frame: VideoFrame) = encoder.encode(frame)
            },
        )
        val metrics = context.resources.displayMetrics
        val scale = min(1f, SCREEN_SIDE.toFloat() / max(metrics.widthPixels, metrics.heightPixels))
        val ok = runCatching {
            capturer.startCapture((metrics.widthPixels * scale).toInt(), (metrics.heightPixels * scale).toInt(), FPS)
        }.onFailure { Log.w(TAG, "cannot capture the screen", it) }.isSuccess
        if (!ok) {
            capturer.dispose()
            helper.dispose()
            context.unbindService(service)
            encoder.screen = false
            return false
        }
        screen = capturer
        screenHelper = helper
        screenService = service
        main.postDelayed(repeatScreen, SCREEN_REPEAT_MS)
        return true
    }

    fun stopScreen() {
        val capturer = screen ?: return
        screen = null
        main.removeCallbacks(repeatScreen)
        val _ = runCatching { capturer.stopCapture() }
        capturer.dispose()
        screenHelper?.dispose()
        screenHelper = null
        screenService?.let { val _ = runCatching { context.unbindService(it) } }
        screenService = null
        encoder.stop()
        encoder.screen = false
    }

    /**
     * LiveKit's media-projection service, bound and in the foreground (it leaves the foreground
     * when unbound); `null` when it didn't come up.
     */
    private suspend fun screenCaptureService(): ServiceConnection? {
        var connection: ServiceConnection? = null
        val service = withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine { waiting ->
                val bound = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val service = (binder as? ScreenCaptureService.ScreenCaptureBinder)?.service
                        if (waiting.isActive) waiting.resumeWith(Result.success(service))
                    }

                    override fun onServiceDisconnected(name: ComponentName?) = Unit
                }
                connection = bound
                val intent = Intent(context, ScreenCaptureService::class.java)
                if (!context.bindService(intent, bound, Context.BIND_AUTO_CREATE)) {
                    waiting.resumeWith(Result.success(null))
                }
            }
        }
        val bound = connection ?: return null
        val started = service != null && runCatching { service.start(null, null) }
            .onFailure { Log.w(TAG, "cannot start the screen capture service", it) }
            .isSuccess
        if (!started) {
            val _ = runCatching { context.unbindService(bound) }
            return null
        }
        return bound
    }

    /** Group calls: each person's pictures, by their key. */
    private val people = ConcurrentHashMap<String, RemotePerson>()

    @Volatile
    private var released = false

    /** Group calls: one access unit of [key]'s camera or screen; [rotation] in degrees clockwise. */
    fun playFrom(key: String, data: ByteArray, keyframe: Boolean, rotation: Int) {
        if (released) return
        val person = people[key] ?: synchronized(people) {
            if (released) return
            people.getOrPut(key) { RemotePerson(egl.eglBaseContext, askKeyframe) }
        }
        person.decoder.decode(data, keyframe, rotation)
    }

    /** Group calls: what [key]'s pictures show in. */
    fun remoteOf(key: String): VideoFeed? = people[key]?.feed

    /** Group calls: when a picture of [key] was last shown ([SystemClock.elapsedRealtime]); 0: never. */
    fun lastFrameOf(key: String): Long = people[key]?.lastFrameMs ?: 0L

    /** Group calls: forgets the decoders of everyone but [keys] (they left). */
    fun retainPeople(keys: Set<String>) {
        synchronized(people) {
            people.keys.filter { it !in keys }.forEach { key -> people.remove(key)?.decoder?.release() }
        }
    }

    /** Switches between the front and back cameras. */
    fun flipCamera() {
        capturer?.switchCamera(
            object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                    frontCamera = isFrontCamera
                }

                override fun onCameraSwitchError(error: String?) {
                    Log.w(TAG, "cannot switch cameras: $error")
                }
            },
        )
    }

    /** The call needs a keyframe from the camera. */
    fun requestKeyframe() = encoder.requestKeyframe()

    /** One access unit of the other side's camera; [rotation] in degrees clockwise. */
    fun play(data: ByteArray, keyframe: Boolean, rotation: Int) = decoder.decode(data, keyframe, rotation)

    fun release() {
        stopCamera()
        stopScreen()
        encoder.release()
        decoder.release()
        synchronized(people) {
            released = true
            people.values.forEach { it.decoder.release() }
            people.clear()
        }
        egl.release()
    }

    private object CameraEvents : CameraVideoCapturer.CameraEventsHandler {
        override fun onCameraError(error: String?) {
            Log.w(TAG, "camera error: $error")
        }

        override fun onCameraDisconnected() = Unit

        override fun onCameraFreezed(error: String?) {
            Log.w(TAG, "camera froze: $error")
        }

        override fun onCameraOpening(cameraName: String?) = Unit

        override fun onFirstFrameAvailable() = Unit

        override fun onCameraClosed() = Unit
    }
}

/**
 * Encodes camera (or screen) pictures with Android's H.264 encoder: each picture is drawn
 * (turned upright) into the encoder's input surface on its own thread, at most
 * [WhatsAppVideo.FPS] a second. Keyframes go out with their SPS and PPS.
 */
private class H264Encoder(
    private val shared: EglBase.Context,
    private val output: (ByteArray, Long) -> Boolean,
) {

    companion object {
        private const val TAG = "WhatsAppVideo"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val BITRATE = 600_000

        /** A shared screen: sharper, so text can be read. */
        private const val SCREEN_BITRATE = 1_200_000

        /** The longer side of the pictures sent. */
        private const val MAX_SIDE = 640
        private const val SCREEN_MAX_SIDE = 1280

        /** Closest two pictures may be (a bit under 1/FPS s: cameras are a little irregular). */
        private const val MIN_INTERVAL_NS = 800_000_000L / WhatsAppVideo.FPS

        /** A dropped picture asks for a keyframe at most this often. */
        private const val KEYFRAME_AFTER_DROP_MS = 500L
    }

    private val thread = HandlerThread("wa-video-encode").apply { start() }
    private val handler = Handler(thread.looper)

    /** Drawing into the encoder: made on the thread when first needed, kept for every encoder. */
    private var egl: EglBase? = null
    private val drawer = GlRectDrawer()
    private val frameDrawer = VideoFrameDrawer()
    private var codec: MediaCodec? = null
    private var input: Surface? = null
    private var width = 0
    private var height = 0

    /** Encoding a shared screen (larger pictures, more bits): set before its pictures come. */
    @Volatile
    var screen = false

    /** What the encoder was made for. */
    private var encodingScreen = false

    /** The encoder's SPS and PPS, for keyframes that come without them. */
    private var parameters: ByteArray? = null
    private val busy = AtomicBoolean(false)

    /** Read on the camera's thread only. */
    private var lastFrameNs = 0L
    private var lastDropKeyframeMs = 0L

    @Volatile
    private var released = false

    /** Encodes [frame] unless the last one is still being drawn, or it comes too soon. */
    fun encode(frame: VideoFrame) {
        if (released) return
        // One clock for every source (a repeated screen picture keeps its old timestamp).
        val time = System.nanoTime()
        if (lastFrameNs != 0L && time - lastFrameNs in 0 until MIN_INTERVAL_NS) return
        if (!busy.compareAndSet(false, true)) return
        lastFrameNs = time
        frame.retain()
        handler.post {
            try {
                if (!released) draw(frame, time)
            } catch (e: RuntimeException) {
                Log.w(TAG, "cannot encode the camera", e)
                releaseCodec()
            } finally {
                frame.release()
                busy.set(false)
            }
        }
    }

    fun requestKeyframe() {
        handler.post {
            val _ = runCatching {
                codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }
        }
    }

    /** The camera stopped: the encoder goes (a new one starts with the camera). */
    fun stop() {
        handler.post { releaseCodec() }
    }

    fun release() {
        released = true
        handler.post {
            // Its GL objects go with the context; released first while it can still be current.
            egl?.takeIf { it.hasSurface() }?.let { egl ->
                egl.makeCurrent()
                drawer.release()
                frameDrawer.release()
            }
            releaseCodec()
            egl?.release()
            egl = null
        }
        thread.quitSafely()
    }

    private fun draw(frame: VideoFrame, timeNs: Long) {
        val screen = screen
        val (w, h) = size(frame.rotatedWidth, frame.rotatedHeight, if (screen) SCREEN_MAX_SIDE else MAX_SIDE)
        if (codec == null || w != width || h != height || screen != encodingScreen) {
            if (!configure(w, h, screen)) return
        }
        val egl = egl ?: return
        egl.makeCurrent()
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        frameDrawer.drawFrame(frame, drawer, null, 0, 0, w, h)
        egl.swapBuffers(timeNs)
    }

    /** At most [side] on the longer side, in whole macroblocks (16 pixels). */
    private fun size(w: Int, h: Int, side: Int): Pair<Int, Int> {
        val scale = min(1f, side.toFloat() / max(w, h))
        fun align(v: Float) = max(16, v.toInt() / 16 * 16)
        return align(w * scale) to align(h * scale)
    }

    /** A new encoder for [w]×[h] pictures (of the [screen]); `false` when none can be made. */
    private fun configure(w: Int, h: Int, screen: Boolean): Boolean {
        releaseCodec()
        val (codec, format) = create(w, h, if (screen) SCREEN_BITRATE else BITRATE) ?: run {
            Log.w(TAG, "no H.264 encoder takes ${w}x$h")
            return false
        }
        codec.setCallback(
            object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    if (codec !== this@H264Encoder.codec) return
                    val _ = runCatching {
                        codec.getOutputBuffer(index)?.let { buffer -> deliver(buffer, info) }
                        codec.releaseOutputBuffer(index, false)
                    }
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    Log.w(TAG, "encoder error", e)
                    if (codec === this@H264Encoder.codec) releaseCodec()
                }

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
            },
            handler,
        )
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            val egl = egl ?: EglBase.create(shared, EglBase.CONFIG_RECORDABLE).also { this.egl = it }
            egl.createSurface(surface)
            codec.start()
            this.codec = codec
            this.input = surface
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot start the encoder", e)
            codec.release()
            return false
        }
        width = w
        height = h
        encodingScreen = screen
        parameters = null
        Log.i(TAG, "encoding ${w}x$h with ${codec.name}")
        return true
    }

    /** An encoder and the format it took: Constrained Baseline first, then plain Baseline, then its default. */
    private fun create(w: Int, h: Int, bitrate: Int): Pair<MediaCodec, MediaFormat>? {
        val names = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals(MIME, ignoreCase = true) } }
            .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
            .map { it.name }
        val profiles = listOf(
            MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
            null,
        )
        for (name in names) {
            for (profile in profiles) {
                val format = MediaFormat.createVideoFormat(MIME, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    setInteger(MediaFormat.KEY_FRAME_RATE, WhatsAppVideo.FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (profile != null) {
                        setInteger(MediaFormat.KEY_PROFILE, profile)
                        setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
                    }
                }
                val codec = runCatching { MediaCodec.createByCodecName(name) }.getOrNull() ?: break
                // Tried for real: some encoders only refuse a format when configured.
                val takes = runCatching {
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    codec.reset()
                }.isSuccess
                if (takes) return codec to format
                codec.release()
            }
        }
        return null
    }

    private fun deliver(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (info.size <= 0) return
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val bytes = ByteArray(info.size)
        buffer.get(bytes)
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            parameters = bytes
            return
        }
        val keyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        val sps = parameters
        val unit = if (keyframe && sps != null && !hasNal(bytes, 7)) sps + bytes else bytes
        if (!output(unit, info.presentationTimeUs)) {
            // Dropped: the next pictures would refer to it.
            val now = SystemClock.elapsedRealtime()
            if (now - lastDropKeyframeMs >= KEYFRAME_AFTER_DROP_MS) {
                lastDropKeyframeMs = now
                val _ = runCatching {
                    codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                }
            }
        }
    }

    private fun releaseCodec() {
        val codec = codec ?: return
        this.codec = null
        val _ = runCatching { codec.stop() }
        codec.release()
        egl?.releaseSurface()
        input?.release()
        input = null
    }
}

/** Someone in a group call: their decoder, what it shows, and when it last showed something. */
private class RemotePerson(shared: EglBase.Context, askKeyframe: () -> Unit) {
    val feed = VideoFeed()

    /** [SystemClock.elapsedRealtime]; 0: never. */
    @Volatile
    var lastFrameMs = 0L
    val decoder = H264Decoder(
        shared,
        show = { frame ->
            lastFrameMs = SystemClock.elapsedRealtime()
            feed.deliver(frame)
        },
        askKeyframe = askKeyframe,
    )
}

/** Whether the Annex-B access unit [au] has a NAL unit of [type] (7: SPS). */
private fun hasNal(au: ByteArray, type: Int): Boolean {
    var i = 0
    while (i + 3 < au.size) {
        if (au[i] == 0.toByte() && au[i + 1] == 0.toByte() && au[i + 2] == 1.toByte()) {
            if (au[i + 3].toInt() and 0x1f == type) return true
            i += 3
        } else {
            i++
        }
    }
    return false
}

/**
 * Decodes the other side's pictures with Android's H.264 decoder (WebRTC's wrapper, which draws
 * into a texture the views take), on its own thread. After a loss it waits for a keyframe and
 * asks for one.
 */
private class H264Decoder(
    private val shared: EglBase.Context,
    private val show: (VideoFrame) -> Unit,
    private val askKeyframe: () -> Unit,
) {

    companion object {
        private const val TAG = "WhatsAppVideo"

        /** Pictures waiting to be decoded; any more and the rest are skipped to a keyframe. */
        private const val MAX_WAITING = 6
    }

    private val thread = HandlerThread("wa-video-decode").apply { start() }
    private val handler = Handler(thread.looper)
    private var decoder: VideoDecoder? = null
    private val waiting = AtomicInteger(0)

    /** Skipping to the next keyframe (at the start, and after a loss). */
    @Volatile
    private var needKeyframe = true

    @Volatile
    private var released = false

    fun decode(data: ByteArray, keyframe: Boolean, rotation: Int) {
        if (released) return
        if (waiting.incrementAndGet() > MAX_WAITING) {
            // Behind: skip to a keyframe.
            waiting.decrementAndGet()
            if (!needKeyframe) {
                needKeyframe = true
                askKeyframe()
            }
            return
        }
        handler.post {
            waiting.decrementAndGet()
            if (released) return@post
            if (needKeyframe && !keyframe) return@post
            val decoder = decoder ?: create() ?: return@post
            needKeyframe = false
            val buffer = ByteBuffer.allocateDirect(data.size).put(data)
            buffer.rewind()
            val image = EncodedImage.builder()
                .setBuffer(buffer) {}
                .setFrameType(if (keyframe) EncodedImage.FrameType.VideoFrameKey else EncodedImage.FrameType.VideoFrameDelta)
                .setRotation(rotation)
                .setCaptureTimeNs(System.nanoTime())
                .createEncodedImage()
            val status = runCatching { decoder.decode(image, VideoDecoder.DecodeInfo(false, 0)) }
                .getOrDefault(VideoCodecStatus.ERROR)
            if (status != VideoCodecStatus.OK) {
                Log.w(TAG, "decoding failed: $status")
                if (status == VideoCodecStatus.ERROR || status == VideoCodecStatus.FALLBACK_SOFTWARE) {
                    val _ = runCatching { decoder.release() }
                    this.decoder = null
                }
                needKeyframe = true
                askKeyframe()
            }
        }
    }

    private fun create(): VideoDecoder? {
        val info = VideoCodecInfo(
            "H264",
            mapOf(
                VideoCodecInfo.H264_FMTP_PROFILE_LEVEL_ID to VideoCodecInfo.H264_CONSTRAINED_BASELINE_3_1,
                VideoCodecInfo.H264_FMTP_LEVEL_ASYMMETRY_ALLOWED to "1",
                VideoCodecInfo.H264_FMTP_PACKETIZATION_MODE to "1",
            ),
            emptyList(),
        )
        val created = runCatching { HardwareVideoDecoderFactory(shared).createDecoder(info) }.getOrNull()
            ?: runCatching { PlatformSoftwareVideoDecoderFactory(shared).createDecoder(info) }.getOrNull()
        if (created == null) {
            Log.w(TAG, "no H.264 decoder")
            return null
        }
        val status = created.initDecode(VideoDecoder.Settings(1, 480, 640)) { frame, _, _ -> show(frame) }
        if (status != VideoCodecStatus.OK) {
            Log.w(TAG, "cannot start the decoder: $status")
            val _ = runCatching { created.release() }
            return null
        }
        Log.i(TAG, "decoding with ${created.implementationName}")
        decoder = created
        return created
    }

    fun release() {
        released = true
        handler.post {
            val _ = runCatching { decoder?.release() }
            decoder = null
        }
        thread.quitSafely()
    }
}
