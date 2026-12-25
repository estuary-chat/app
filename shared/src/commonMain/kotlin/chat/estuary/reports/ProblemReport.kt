package chat.estuary.reports

import chat.estuary.platform.encodeURLComponent

/** What the user wants to tell the project. */
enum class ReportKind { Problem, Idea, Security }

/** Where reports go. */
object ReportAddress {
    /** Issues, for everyone to read. */
    const val NEW_ISSUE = "https://github.com/estuary-chat/app/issues/new"

    /** Security problems, in private. */
    const val EMAIL = "contact@sanyamseac.rf.gd"
    const val MATRIX = "@sanyamseac:matrix.org"
}

/**
 * A report the user wrote: [title] and [text], [app] ("Estuary 0.10.0 on Android 17, Matrix and
 * WhatsApp"), and for one offered after a failure, [crash]. It's only ever put into a page, an
 * email or a message that the user then sends themselves.
 */
data class ProblemReport(val title: String, val text: String, val app: String, val crash: String? = null) {

    /** GitHub's "New issue" page with it filled in. */
    fun issueUrl(): String {
        val body = body(code = true)
        val start = "${ReportAddress.NEW_ISSUE}?title=${title.trim().take(MAX_TITLE).encodeURLComponent()}&body="
        // Longer addresses than GitHub (8 KB) and browsers take are refused.
        var kept = body
        while (start.length + kept.encodeURLComponent().length > MAX_URL) kept = kept.take(kept.length * 9 / 10).withoutHalfPair()
        // A cut inside the stack trace leaves its block open; Markdown closes it at the end.
        return start + kept.encodeURLComponent()
    }

    /** An email with it filled in. */
    fun emailUrl(): String =
        "mailto:${ReportAddress.EMAIL}?subject=${title.trim().take(MAX_TITLE).encodeURLComponent()}&body=${body(code = false).take(MAX_EMAIL).withoutHalfPair().encodeURLComponent()}"

    /** As a message in a chat. */
    fun message(): String = listOf(title.trim(), body(code = false)).filter { it.isNotEmpty() }.joinToString("\n\n")

    private fun body(code: Boolean): String = buildString {
        append(text.trim())
        if (isNotEmpty()) append("\n\n")
        append(app)
        crash?.trimEnd()?.takeIf { it.isNotEmpty() }?.let { trace ->
            append("\n\n")
            if (code) append("```\n").append(trace).append("\n```") else append(trace)
        }
    }

    private companion object {
        const val MAX_TITLE = 200
        const val MAX_URL = 7_000
        const val MAX_EMAIL = 1_500
    }
}

/** Without half of a character that takes two (an emoji) at its end. */
private fun String.withoutHalfPair(): String = if (lastOrNull()?.isHighSurrogate() == true) dropLast(1) else this
