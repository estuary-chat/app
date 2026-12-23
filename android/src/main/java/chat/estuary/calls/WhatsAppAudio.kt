package chat.estuary.calls

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The sound of a WhatsApp call in Estuary. The microphone (the voice-call source, with the
 * phone's echo cancelling and noise suppression) goes to the core as 16 kHz mono PCM, 60 ms at a
 * time ([send], little-endian bytes); the core encodes it the way WhatsApp does. With one person,
 * their Opus packets ([play]) are decoded by Android's codec; in a group call ([group]) the core
 * decodes and mixes everyone, and the mixed PCM ([playMixed]) is played as it comes. Either way it
 * plays as a voice call. Each direction runs on its own thread until [stop].
 *
 * Mute sends silence rather than nothing, so the call's packets keep coming (WhatsApp expects a
 * steady stream).
 */
internal class WhatsAppAudio(private val send: (ByteArray) -> Unit) {

    companion object {
        private const val TAG = "WhatsAppAudio"
        private const val RATE = 16_000

        /** 60 ms of microphone: one of WhatsApp's packets. */
        private const val FRAME = RATE * 60 / 1000

        /** Packets waiting to be played (60 ms each); older ones go when it's more (catching up). */
        private const val MAX_WAITING = 5

        /** Mixed group sound waiting to be played (20 ms each), likewise. */
        private const val MAX_WAITING_MIXED = 10

        /** Whether this phone can decode Opus (Android 10 and later normally can). */
        fun available(): Boolean {
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1)
            return codecs.findDecoderForFormat(format) != null
        }
    }

    @Volatile
    var muted = false

    /** A group call: the sound comes mixed ([playMixed]). Set before [start]. */
    var group = false

    @Volatile
    private var running = true
    private val waiting = LinkedBlockingDeque<ByteArray>()
    private val mixed = LinkedBlockingDeque<ByteArray>()
    private val threads = mutableListOf<Thread>()

    fun start() {
        threads += thread(name = "wa-call-mic") { runCatching { record() }.onFailure { Log.w(TAG, "microphone", it) } }
        threads += thread(name = "wa-call-speaker") {
            runCatching { if (group) playMixedBack() else playBack() }.onFailure { Log.w(TAG, "speaker", it) }
        }
    }

    /** One packet from the other side. */
    fun play(packet: ByteArray) {
        waiting.offerLast(packet)
        while (waiting.size > MAX_WAITING) waiting.pollFirst()
    }

    /** Group calls: everyone else's sound, mixed (16 kHz mono PCM, little-endian). */
    fun playMixed(pcm: ByteArray) {
        mixed.offerLast(pcm)
        while (mixed.size > MAX_WAITING_MIXED) mixed.pollFirst()
    }

    fun stop() {
        running = false
        threads.forEach { it.interrupt() }
        threads.clear()
    }

    // --- Microphone ---------------------------------------------------------------------------

    // The call screen asks for the microphone before a call starts.
    @SuppressLint("MissingPermission")
    private fun record() {
        val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minimum, FRAME * 2 * 4),
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            Log.w(TAG, "no microphone")
            return
        }
        val effects = buildList<AudioEffect> {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(recorder.audioSessionId)?.let { add(it) }
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(recorder.audioSessionId)?.let { add(it) }
        }
        effects.forEach { val _ = runCatching { it.enabled = true } }
        try {
            recorder.startRecording()
            val pcm = ShortArray(FRAME)
            val bytes = ByteBuffer.allocate(FRAME * 2).order(ByteOrder.LITTLE_ENDIAN)
            while (running) {
                var read = 0
                while (read < FRAME && running) {
                    val n = recorder.read(pcm, read, FRAME - read)
                    if (n < 0) return
                    read += n
                }
                if (muted) pcm.fill(0)
                bytes.clear()
                bytes.asShortBuffer().put(pcm)
                val _ = runCatching { send(bytes.array().copyOf()) }
            }
        } finally {
            val _ = runCatching { recorder.stop() }
            recorder.release()
            effects.forEach { it.release() }
        }
    }

    // --- Speaker ------------------------------------------------------------------------------

    private fun playBack() {
        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        // Android's Opus decoder wants the Ogg Opus header and two times (RFC 7845); it decodes
        // to 48 kHz whatever the stream's rate.
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1).apply {
            setByteBuffer("csd-0", opusHead())
            setByteBuffer("csd-1", nanos(0))
            setByteBuffer("csd-2", nanos(80_000_000))
        }
        var track: AudioTrack? = null
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var time = 0L
            while (running) {
                val packet = try {
                    waiting.pollFirst(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue
                val input = decoder.dequeueInputBuffer(20_000)
                if (input >= 0) {
                    val buffer = decoder.getInputBuffer(input) ?: continue
                    buffer.clear()
                    buffer.put(packet)
                    decoder.queueInputBuffer(input, 0, packet.size, time, 0)
                    time += 60_000
                }
                while (running) {
                    val index = decoder.dequeueOutputBuffer(info, 5_000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Log.i(TAG, "decoder output ${decoder.outputFormat}")
                        track?.release()
                        track = speaker(decoder.outputFormat)
                        continue
                    }
                    if (index < 0) break
                    val buffer = decoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        val out = track ?: speaker(decoder.outputFormat).also { track = it }
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        out.write(buffer, info.size, AudioTrack.WRITE_BLOCKING)
                    }
                    decoder.releaseOutputBuffer(index, false)
                }
            }
        } finally {
            track?.let {
                val _ = runCatching { it.stop() }
                it.release()
            }
            val _ = runCatching { decoder.stop() }
            decoder.release()
        }
    }

    /** Plays a group call's mixed sound as it comes (the core keeps it coming, silent or not). */
    private fun playMixedBack() {
        val track = speaker(RATE, stereo = false)
        try {
            while (running) {
                val pcm = try {
                    mixed.pollFirst(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue
                track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            }
        } finally {
            val _ = runCatching { track.stop() }
            track.release()
        }
    }

    /** A voice-call output at the decoder's rate, playing. */
    private fun speaker(format: MediaFormat): AudioTrack =
        speaker(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2)

    /** A voice-call output at [rate], playing. */
    private fun speaker(rate: Int, stereo: Boolean): AudioTrack {
        val mask = if (stereo) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minimum = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .build(),
            )
            // About 120 ms: enough for the network's unevenness, little delay.
            .setBufferSizeInBytes(maxOf(minimum, rate / 1000 * 120 * 2 * (if (stereo) 2 else 1)))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.play() }
    }

    /** The identification header of a mono Opus stream (RFC 7845 §5.1). */
    private fun opusHead(): ByteBuffer = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("OpusHead".toByteArray(Charsets.US_ASCII))
        put(1.toByte()) // version
        put(1.toByte()) // channels
        putShort(0.toShort()) // pre-skip: a live call trims nothing
        putInt(RATE) // the encoder's rate (informational)
        putShort(0.toShort()) // output gain
        put(0.toByte()) // channel mapping: mono/stereo
        flip()
    }

    private fun nanos(value: Long): ByteBuffer =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).flip() as ByteBuffer
}
