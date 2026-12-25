package chat.estuary.reports

import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app's last failure, noted in [file] as it happens and offered for a bug report the next time
 * the app opens: once ([answered]). Nothing leaves the device by itself.
 */
class Crashes(private val file: File) {
    private val _pending = MutableStateFlow(read())

    /** The failure to offer a report for (from before this start), until the user has answered. */
    val pending: StateFlow<String?> = _pending.asStateFlow()

    /** Called where the app fails, perhaps with little left working: nothing here may throw. */
    fun note(text: String) {
        val _ = runCatching {
            file.parentFile?.mkdirs()
            file.writeText(text.take(MAX_CHARS))
        }
    }

    fun note(error: Throwable) = note(crashText(error))

    /** A failure the system noted, found at this start. */
    fun found(text: String) {
        note(text)
        _pending.value = read()
    }

    fun answered() {
        _pending.value = null
        val _ = runCatching { file.delete() }
    }

    private fun read(): String? =
        runCatching { file.takeIf { it.isFile }?.readText()?.take(MAX_CHARS)?.takeIf { it.isNotBlank() } }.getOrNull()

    private companion object {
        const val MAX_CHARS = 16_000
    }
}

private const val MAX_CAUSES = 5
private const val MAX_FRAMES = 60

/** What failed and where: the classes and the calls, without the messages, which may quote a chat. */
fun crashText(error: Throwable): String = buildString {
    var cause: Throwable? = error
    var depth = 0
    while (cause != null && depth < MAX_CAUSES) {
        append(if (depth == 0) "" else "Caused by: ").append(cause.javaClass.name).append('\n')
        cause.stackTrace.take(MAX_FRAMES).forEach { append("    at ").append(it).append('\n') }
        cause = cause.cause.takeIf { it !== cause }
        depth++
    }
}
