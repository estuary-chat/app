package chat.estuary.media

import chat.estuary.core.VoiceNoteWriter
import kotlinx.coroutines.CoroutineScope
import java.io.File
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.TargetDataLine
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * [VoiceRecorder] on the desktop: the microphone through Java's sound input, 48 kHz mono 16-bit,
 * encoded by the core ([VoiceNoteWriter]: Opus in Ogg, as the Android app records). Notes go in
 * [outgoing], where the core sends files from.
 */
class DesktopVoiceRecorder(private val outgoing: File) : VoiceRecorder {

    @Volatile override var level: Float = 0f
        private set

    @Volatile private var line: TargetDataLine? = null
    @Volatile private var writer: VoiceNoteWriter? = null
    @Volatile private var file: File? = null
    @Volatile private var recording = false
    private var startedAt = 0L
    private var worker: Thread? = null
    private val levels = ArrayList<Float>()

    override val elapsedMs: Long get() = if (line == null) 0 else System.currentTimeMillis() - startedAt

    override fun start(scope: CoroutineScope): Boolean {
        cancel()
        val format = AudioFormat(RATE.toFloat(), 16, 1, true, false)
        val input = runCatching { AudioSystem.getTargetDataLine(format).apply { open(format) } }.getOrNull() ?: return false
        val out = File(outgoing.apply { mkdirs() }, "voice_${System.nanoTime()}.ogg")
        val encoder = runCatching { VoiceNoteWriter.create(out.path) }.getOrElse {
            input.close()
            return false
        }
        line = input
        writer = encoder
        file = out
        synchronized(levels) { levels.clear() }
        level = 0f
        recording = true
        startedAt = System.currentTimeMillis()
        input.start()
        worker = thread(name = "voice-recorder", isDaemon = true) { capture(input, encoder) }
        return true
    }

    /** Reads the microphone 20 ms at a time until stopped; a loudness value every 100 ms. */
    private fun capture(input: TargetDataLine, encoder: VoiceNoteWriter) {
        val chunk = ByteArray(RATE / 50 * 2)
        var peak = 0
        var samplesSinceLevel = 0
        while (recording) {
            val read = input.read(chunk, 0, chunk.size)
            if (read <= 0) continue
            val _ = runCatching { encoder.write(chunk.copyOf(read)) }
            for (i in 0 until read - 1 step 2) {
                val sample = (chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8)
                peak = maxOf(peak, abs(sample.toShort().toInt()))
            }
            samplesSinceLevel += read / 2
            if (samplesSinceLevel >= RATE / 10) {
                level = sqrt(peak / 32767f).coerceIn(0f, 1f)
                synchronized(levels) { levels += level }
                peak = 0
                samplesSinceLevel = 0
            }
        }
    }

    override fun stop(): Recording? {
        val input = line ?: return null
        val encoder = writer
        val out = file
        val duration = elapsedMs
        finishCapture(input)
        val ok = encoder != null && runCatching { encoder.finish() }.isSuccess
        encoder?.close()
        if (!ok || out == null || duration < VoiceRecorder.MIN_MS) {
            out?.delete()
            return null
        }
        return Recording(out.path, duration, VoiceRecorder.waveform(synchronized(levels) { levels.toList() }))
    }

    override fun cancel() {
        val input = line ?: return
        finishCapture(input)
        writer?.let { val _ = runCatching { it.finish() }; it.close() }
        file?.delete()
        writer = null
        file = null
    }

    private fun finishCapture(input: TargetDataLine) {
        recording = false
        input.stop()
        input.close()
        worker?.join(500)
        worker = null
        line = null
    }

    private companion object {
        const val RATE = 48_000
    }
}
