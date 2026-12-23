package chat.estuary.media

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Voice messages as text, made on the phone: the voice note is decoded here and handed to the
 * phone's own on-device speech recognizer (Android 13+), so neither it nor the text leaves the
 * phone. No model ships with the app.
 */
object Transcriber {
    /** What the recognizer is given: 16 kHz mono 16-bit PCM. */
    private const val RATE = 16_000

    /** Transcripts so far, by message (account, chat, event id), for this run of the app. */
    private val done = MutableStateFlow<Map<String, Transcript>>(emptyMap())
    val transcripts: StateFlow<Map<String, Transcript>> = done.asStateFlow()

    /** The phone can transcribe on the device. */
    fun available(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /** Transcribes the voice note in [file], kept under [key]. */
    suspend fun transcribe(context: Context, key: String, file: File) {
        if (done.value[key] is Transcript.Working) return
        done.value = done.value + (key to Transcript.Working)
        val result = if (!available(context) || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Transcript.Failed(TranscriptFailure.Unavailable)
        } else {
            val pcm = withContext(Dispatchers.IO) { runCatching { decode(file, context.cacheDir) }.getOrNull() }
            if (pcm == null) {
                Transcript.Failed(TranscriptFailure.Other)
            } else {
                try {
                    withContext(Dispatchers.Main) { recognize(context, pcm) }
                } finally {
                    pcm.delete()
                }
            }
        }
        done.value = done.value + (key to result)
    }

    /** Runs the on-device recognizer over [pcm] (16 kHz mono PCM). Main thread. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun recognize(context: Context, pcm: File): Transcript =
        suspendCancellableCoroutine { continuation ->
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            val audio = ParcelFileDescriptor.open(pcm, ParcelFileDescriptor.MODE_READ_ONLY)
            val parts = mutableListOf<String>()
            fun finish(result: Transcript) {
                if (!continuation.isActive) return
                val _ = runCatching { recognizer.destroy() }
                val _ = runCatching { audio.close() }
                continuation.resume(result)
            }
            fun take(results: Bundle?) {
                results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let { parts += it.trim() }
            }
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onSegmentResults(segmentResults: Bundle) = take(segmentResults)
                override fun onEndOfSegmentedSession() = finish(text(parts))
                override fun onResults(results: Bundle?) {
                    take(results)
                    finish(text(parts))
                }
                override fun onError(error: Int) = finish(
                    when {
                        parts.isNotEmpty() -> text(parts)
                        error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            Transcript.Failed(TranscriptFailure.NoSpeech)
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> Transcript.Failed(TranscriptFailure.Language)
                        else -> Transcript.Failed(TranscriptFailure.Other)
                    },
                )
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audio)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
            continuation.invokeOnCancellation {
                val _ = runCatching { recognizer.cancel() }
                val _ = runCatching { recognizer.destroy() }
                val _ = runCatching { audio.close() }
            }
            recognizer.startListening(intent)
        }

    private fun text(parts: List<String>): Transcript =
        if (parts.isEmpty()) Transcript.Failed(TranscriptFailure.NoSpeech) else Transcript.Text(parts.joinToString(" "))

    /**
     * [file] (a voice note: Opus, AAC, …) decoded to 16 kHz mono 16-bit PCM, in a file under
     * [dir] (the caller deletes it).
     */
    private fun decode(file: File, dir: File): File {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: throw IOException("no audio in the file")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        val out = File.createTempFile("transcribe", ".pcm", dir)
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val resampler = Resampler(RATE)
        try {
            FileOutputStream(out).buffered().use { sink ->
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                while (true) {
                    if (!inputDone) {
                        val inIndex = codec.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            val buffer = codec.getInputBuffer(inIndex)!!
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        outIndex >= 0 -> {
                            val buffer = codec.getOutputBuffer(outIndex)!!.order(ByteOrder.LITTLE_ENDIAN)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val samples = buffer.asShortBuffer()
                            val frames = samples.remaining() / channels.coerceAtLeast(1)
                            val mono = ShortArray(frames) { i ->
                                var sum = 0
                                for (c in 0 until channels) sum += samples.get(i * channels + c)
                                (sum / channels.coerceAtLeast(1)).toShort()
                            }
                            sink.write(resampler.feed(mono, rate))
                            codec.releaseOutputBuffer(outIndex, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                        }
                    }
                }
            }
        } catch (e: Exception) {
            out.delete()
            throw e
        } finally {
            val _ = runCatching { codec.stop() }
            codec.release()
            extractor.release()
        }
        return out
    }

    /** Linear resampling to [target] Hz, carried across buffers; out as little-endian bytes. */
    private class Resampler(private val target: Int) {
        private var position = 0.0
        private var last: Short = 0

        fun feed(input: ShortArray, rate: Int): ByteArray {
            if (input.isEmpty()) return ByteArray(0)
            val step = rate.toDouble() / target
            val out = java.io.ByteArrayOutputStream(input.size * 2 * target / rate.coerceAtLeast(1) + 4)
            while (position < input.size) {
                val i = position.toInt()
                val frac = position - i
                val a = if (i == 0) last.toInt() else input[i - 1].toInt()
                val b = input[i].toInt()
                val value = (a + (b - a) * frac).toInt()
                out.write(value and 0xff)
                out.write((value shr 8) and 0xff)
                position += step
            }
            position -= input.size
            last = input.last()
            return out.toByteArray()
        }
    }
}
