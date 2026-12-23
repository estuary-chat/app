package chat.estuary.media

import android.content.Context
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.sqrt

/** [VoiceRecorder] on Android: its MediaRecorder, with a loudness sample every 100 ms. */
class AndroidVoiceRecorder(private val context: Context) : VoiceRecorder {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L
    private var sampler: Job? = null
    private val levels = ArrayList<Float>()

    /** The latest loudness, 0..1, for the recording indicator. */
    override var level: Float = 0f
        private set

    override fun start(scope: CoroutineScope): Boolean {
        cancel()
        val out = File(File(context.cacheDir, "core/outgoing").apply { mkdirs() }, "voice_${System.nanoTime()}.ogg")
        val started = MediaRecorder(context).runCatching {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.OGG)
            setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            setAudioChannels(1)
            setAudioSamplingRate(48_000)
            setAudioEncodingBitRate(32_000)
            setOutputFile(out)
            prepare()
            start()
            this
        }.getOrNull() ?: return false
        recorder = started
        file = out
        startedAt = System.currentTimeMillis()
        levels.clear()
        sampler = scope.launch {
            while (isActive) {
                delay(100)
                val amplitude = runCatching { started.maxAmplitude }.getOrDefault(0)
                level = sqrt(amplitude / 32767f).coerceIn(0f, 1f)
                levels += level
            }
        }
        return true
    }

    override val elapsedMs: Long get() = if (recorder == null) 0 else System.currentTimeMillis() - startedAt

    /** Stops and returns the note, or `null` if it was too short or failed. */
    override fun stop(): Recording? {
        val r = recorder ?: return null
        val out = file
        val duration = elapsedMs
        sampler?.cancel()
        recorder = null
        file = null
        val ok = runCatching { r.stop() }.isSuccess
        r.release()
        if (!ok || out == null || duration < VoiceRecorder.MIN_MS) {
            out?.delete()
            return null
        }
        return Recording(out.path, duration, VoiceRecorder.waveform(levels))
    }

    override fun cancel() {
        sampler?.cancel()
        recorder?.let { val _ = runCatching { it.stop() }; it.release() }
        recorder = null
        file?.delete()
        file = null
    }
}
