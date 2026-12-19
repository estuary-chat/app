package chat.estuary.media

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Plays one voice note or audio file at a time through [PlaybackService]. The service is bound
 * (and becomes a foreground service) only once the user taps play, and let go again a little
 * after playing stops ([release]), so it and its player don't stay around all day.
 */
class VoicePlayer(private val context: Context) : AudioPlayer {

    private val scope = MainScope()
    private var controller: MediaController? = null
    /** Publishes the position while playing, and only then. */
    private var ticker: Job? = null
    /** Lets the controller go once playing has stopped for a while. */
    private var idle: Job? = null
    /** The item and position a paused item was at when its controller was let go, to go on from. */
    private var resumeAt: Pair<String, Long>? = null

    /** The chosen speed, kept across items and restarts (like WhatsApp's 1×/1.5×/2× button). */
    private val stored = context.getSharedPreferences("voice_player", Context.MODE_PRIVATE)
    private var speed = stored.getFloat("speed", 1f).takeIf { it in AudioPlayer.SPEEDS } ?: 1f

    private val _state = MutableStateFlow(Playback(speed = speed))
    override val state: StateFlow<Playback> = _state.asStateFlow()

    override fun toggle(id: String, path: String, title: String) = toggle(id, File(path), title)

    /** Plays [file] as [id], or pauses / resumes it if it is the current one. */
    fun toggle(id: String, file: File, title: String) {
        scope.launch {
            idle?.cancel()
            val player = controller()
            if (player.currentMediaItem?.mediaId == id) {
                when {
                    player.isPlaying -> player.pause()
                    player.playbackState == Player.STATE_ENDED -> {
                        player.seekTo(0)
                        player.play()
                    }
                    else -> player.play()
                }
            } else {
                player.setMediaItem(
                    MediaItem.Builder()
                        .setMediaId(id)
                        .setUri(Uri.fromFile(file))
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
                        .build(),
                )
                player.prepare()
                resumeAt?.takeIf { it.first == id }?.let { player.seekTo(it.second) }
                resumeAt = null
                player.play()
            }
            publish()
        }
    }

    /** Jumps within the current item, `fraction` 0..1 of its length. */
    override fun seek(id: String, fraction: Float) {
        val player = controller
        if (player == null) {
            // Let go while paused: play goes on from here.
            val paused = _state.value
            if (paused.id == id && paused.durationMs > 0) {
                val position = (paused.durationMs * fraction.coerceIn(0f, 1f)).toLong()
                resumeAt = id to position
                _state.value = paused.copy(positionMs = position)
            }
            return
        }
        if (player.currentMediaItem?.mediaId != id || player.duration <= 0) return
        player.seekTo((player.duration * fraction.coerceIn(0f, 1f)).toLong())
        publish()
    }

    /** Goes to the next of [SPEEDS] (after the last, back to the first). */
    override fun nextSpeed() {
        speed = AudioPlayer.SPEEDS[(AudioPlayer.SPEEDS.indexOf(speed) + 1) % AudioPlayer.SPEEDS.size]
        stored.edit().putFloat("speed", speed).apply()
        controller?.setPlaybackSpeed(speed)
        publish()
    }

    private suspend fun controller(): MediaController {
        controller?.let { return it }
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        val built = suspendCancellableCoroutine { continuation ->
            future.addListener(
                {
                    try {
                        continuation.resume(future.get())
                    } catch (e: Exception) {
                        continuation.resumeWithException(e)
                    }
                },
                ContextCompat.getMainExecutor(context),
            )
        }
        built.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = publish()

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                ticker?.cancel()
                idle?.cancel()
                if (isPlaying) {
                    ticker = scope.launch {
                        while (true) {
                            delay(100)
                            publish()
                        }
                    }
                } else {
                    // Ended: soon. Paused: after a while (a pause to listen again is usually short).
                    val wait = if (built.playbackState == Player.STATE_ENDED) 5_000L else 120_000L
                    idle = scope.launch {
                        delay(wait)
                        release()
                    }
                }
            }
        })
        controller = built
        built.setPlaybackSpeed(speed)
        return built
    }

    /**
     * Lets the controller go, so [PlaybackService] (bound by it) and its player can be destroyed;
     * the next play builds a new one ([controller]). A paused item's place is kept ([resumeAt]).
     */
    private fun release() {
        val player = controller ?: return
        if (player.isPlaying) return
        publish()
        val id = player.currentMediaItem?.mediaId
        resumeAt = if (id != null && player.playbackState != Player.STATE_ENDED) id to player.currentPosition else null
        ticker?.cancel()
        controller = null
        player.release()
    }

    private fun publish() {
        val player = controller ?: run {
            // Let go: what was shown stays, at the chosen speed.
            _state.value = _state.value.copy(speed = speed)
            return
        }
        _state.value = Playback(
            id = player.currentMediaItem?.mediaId,
            playing = player.isPlaying,
            positionMs = player.currentPosition.coerceAtLeast(0),
            durationMs = player.duration.coerceAtLeast(0),
            speed = speed,
        )
    }

}
