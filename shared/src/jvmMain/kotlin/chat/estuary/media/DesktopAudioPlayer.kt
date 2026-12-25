package chat.estuary.media

import chat.estuary.core.AudioDecoder
import chat.estuary.prefs.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * [AudioPlayer] on the desktop: the core decodes ([AudioDecoder]: Ogg/Opus voice notes, MP3,
 * AAC, FLAC, …) and Java's sound output plays it, on a thread of its own; [TimeStretch] speeds it
 * up. The speed is kept in [stored]. A while after playing stops the thread, the decoder and the
 * sound output are let go ([IdleWait]); the next play goes on from the same place.
 */
class DesktopAudioPlayer(private val scope: CoroutineScope, private val stored: KeyValueStore) : AudioPlayer {

    private var speed = stored.getFloat(SPEED, 1f).takeIf { it in AudioPlayer.SPEEDS } ?: 1f
    private val _state = MutableStateFlow(Playback(speed = speed))
    override val state: StateFlow<Playback> = _state.asStateFlow()

    private val lock = Any()
    private var current: Session? = null
    private var ticker: Job? = null

    override fun toggle(id: String, path: String, title: String) {
        synchronized(lock) {
            val session = current
            if (session != null && session.id == id && !session.failed) {
                when {
                    session.ended -> session.restart()
                    session.paused -> session.resume()
                    else -> session.pause()
                }
            } else {
                session?.stop()
                current = Session(id, path).also { it.start() }
            }
        }
        publish()
        watch()
    }

    override fun seek(id: String, fraction: Float) {
        synchronized(lock) {
            val session = current?.takeIf { it.id == id } ?: return
            session.seekTo((session.durationMs * fraction.coerceIn(0f, 1f)).toLong())
        }
        publish()
        // After the end it plays on from there.
        watch()
    }

    override fun nextSpeed() {
        speed = AudioPlayer.SPEEDS[(AudioPlayer.SPEEDS.indexOf(speed) + 1) % AudioPlayer.SPEEDS.size]
        stored.edit { putFloat(SPEED, speed) }
        synchronized(lock) { current?.setSpeed(speed) }
        publish()
    }

    /** Progress while playing. */
    private fun watch() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                publish()
                delay(100)
                val playing = synchronized(lock) { current?.let { !it.paused && !it.ended && !it.failed } == true }
                if (!playing) {
                    publish()
                    break
                }
            }
        }
    }

    private fun publish() {
        val session = synchronized(lock) { current }
        _state.value = if (session == null) {
            Playback(speed = speed)
        } else {
            Playback(
                id = session.id,
                playing = !session.paused && !session.ended && !session.failed,
                positionMs = session.positionMs(),
                durationMs = session.durationMs,
                speed = speed,
            )
        }
    }

    /** One file playing (or paused, or ended). */
    private inner class Session(val id: String, private val path: String) {
        @Volatile var paused = false
        @Volatile var ended = false
        @Volatile var failed = false
        @Volatile private var stopped = false
        @Volatile private var pendingSeek = -1L
        @Volatile private var stretchSpeed = speed

        @Volatile var durationMs = 0L
            private set

        /** Guards what both the thread and its callers change; the thread waits in it while idle. */
        private val idle = IdleWait()

        /** Whether the thread is there (with the decoder and the line): not once let go. */
        private var running = false
        @Volatile private var line: SourceDataLine? = null
        private var rate = 48_000

        // Position = where it was at the last seek or speed change, plus what played since.
        private var baseMs = 0L
        private var baseFrames = 0L

        fun start() {
            running = true
            thread(name = "audio-player", isDaemon = true) { play() }
        }

        private fun play() {
            var opened: SourceDataLine? = null
            try {
                AudioDecoder.open(path).use { decoder ->
                    rate = decoder.sampleRate().toInt()
                    val channels = decoder.channels().toInt()
                    durationMs = decoder.durationMs()?.toLong() ?: 0L
                    val format = AudioFormat(rate.toFloat(), 16, channels, true, false)
                    val output = AudioSystem.getSourceDataLine(format).also { opened = it }
                    // About a fifth of a second buffered: pausing and seeking answer quickly.
                    output.open(format, rate * channels * 2 / 5)
                    line = output
                    val stretch = TimeStretch(rate, channels)
                    // What to play next, given to the line up to `written` (a pause comes in the middle).
                    var samples = ByteArray(0)
                    var written = 0
                    var allDecoded = false
                    while (!stopped) {
                        val seekMs = idle.locked { pendingSeek.also { pendingSeek = -1 } }
                        if (seekMs >= 0) {
                            decoder.seek(seekMs.toULong())
                            output.flush()
                            stretch.reset()
                            samples = ByteArray(0)
                            written = 0
                            allDecoded = false
                            idle.locked { if (pendingSeek < 0) rebase(seekMs) }
                        }
                        if (paused || ended) {
                            output.stop()
                            if (!idle.await(::idleLimitMs, ::letGo)) break
                            continue
                        }
                        // (Does nothing while it runs.)
                        output.start()
                        if (written < samples.size) {
                            val count = output.write(samples, written, samples.size - written)
                            // Only a pause stops a line early, else the output is gone.
                            check(count > 0 || paused || stopped || !output.isRunning) { "the sound output takes no more" }
                            written += count
                        } else if (allDecoded) {
                            output.drain()
                            // Paused or moved during the last bit: not the end yet.
                            idle.change { if (!paused && pendingSeek < 0) ended = true }
                        } else {
                            val bytes = decoder.nextChunk()
                            allDecoded = bytes.isEmpty()
                            stretch.speed = stretchSpeed
                            samples = (if (allDecoded) stretch.flush() else stretch.process(bytes.toShorts())).toBytes()
                            written = 0
                        }
                    }
                }
            } catch (e: Exception) {
                failed = true
            } finally {
                opened?.close()
                publish()
            }
        }

        /** How long the thread may still wait: `null` when there's something to do. */
        private fun idleLimitMs(): Long? = if (stopped || pendingSeek >= 0) null else IdleWait.limitMs(paused, ended)

        /** The thread goes: [resume] starts another, which opens the file again at this place. */
        private fun letGo() {
            val position = positionMs()
            running = false
            line = null
            rebase(position)
            pendingSeek = position
        }

        fun pause() {
            idle.change { paused = true }
            // At once, though the thread may be writing (it writes the rest after the pause).
            line?.stop()
        }

        fun resume() = idle.change {
            paused = false
            if (!running) start()
        }

        fun restart() {
            seekTo(0)
            resume()
        }

        fun seekTo(ms: Long) = idle.change {
            // Let go at the end: it stays at the new place until the next play.
            if (!running) paused = true
            ended = false
            pendingSeek = ms
            rebase(ms)
        }

        fun setSpeed(value: Float) = idle.locked {
            rebase(positionMs())
            stretchSpeed = value
        }

        fun stop() {
            idle.change { stopped = true }
            // Frees the thread if it waits to write into a full line.
            line?.flush()
            line?.close()
        }

        fun positionMs(): Long = idle.locked {
            val played = (line?.longFramePosition ?: 0L) - baseFrames
            val ms = baseMs + (played * 1000 * stretchSpeed / rate).toLong()
            when {
                ended -> durationMs
                durationMs > 0 -> ms.coerceIn(0, durationMs)
                else -> ms
            }
        }

        private fun rebase(ms: Long) {
            baseMs = ms
            baseFrames = line?.longFramePosition ?: 0L
        }
    }

    private companion object {
        const val SPEED = "speed"

        fun ShortArray.toBytes(): ByteArray {
            val bytes = ByteBuffer.allocate(size * 2).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asShortBuffer().put(this)
            return bytes.array()
        }

        fun ByteArray.toShorts(): ShortArray {
            val shorts = ShortArray(size / 2)
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
            return shorts
        }
    }
}

/**
 * Where a player's thread waits while paused or ended, asleep, until something changes ([change])
 * or it has waited long enough to let go of what it holds.
 */
internal class IdleWait {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var changes = 0L

    /** Runs [block] with nothing else changing meanwhile. */
    fun <T> locked(block: () -> T): T = lock.withLock(block)

    /** [locked], after which the waiting thread looks again. */
    fun change(block: () -> Unit) = lock.withLock {
        block()
        changes++
        changed.signalAll()
    }

    /**
     * Waits for the next [change], or not at all when [limitMs] is `null`. After [limitMs] without
     * one it runs [letGo], still locked (so a change comes before it or after), and returns `false`.
     */
    fun await(limitMs: () -> Long?, letGo: () -> Unit): Boolean {
        lock.withLock {
            var left = TimeUnit.MILLISECONDS.toNanos(limitMs() ?: return true)
            val seen = changes
            while (changes == seen) {
                if (left <= 0) {
                    letGo()
                    return false
                }
                left = changed.awaitNanos(left)
            }
            return true
        }
    }

    companion object {
        private const val ENDED_MS = 5_000L
        private const val PAUSED_MS = 120_000L

        /** How long to hold on (as Android's VoicePlayer): a pause to listen again is usually short. */
        fun limitMs(paused: Boolean, ended: Boolean): Long? = when {
            ended -> ENDED_MS
            paused -> PAUSED_MS
            else -> null
        }
    }
}
