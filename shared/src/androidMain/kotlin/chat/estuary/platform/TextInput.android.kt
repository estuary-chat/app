package chat.estuary.platform

import android.icu.text.BreakIterator
import android.os.Bundle
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.core.view.inputmethod.EditorInfoCompat

actual fun previousCharacterStart(text: String, offset: Int): Int {
    val characters = BreakIterator.getCharacterInstance().apply { setText(text) }
    return characters.preceding(offset).takeIf { it != BreakIterator.DONE } ?: (offset - 1)
}

/**
 * The rich-text editor's text field refuses keyboard images, so its input connection is wrapped
 * here to take them.
 */
@Composable
actual fun AcceptKeyboardImages(onImage: (String) -> Unit, modifier: Modifier, content: @Composable () -> Unit) {
    val current by rememberUpdatedState(onImage)
    // An image's read permission lasts as long as its InputContentInfo: the last few are kept
    // until the composer goes, long after they've been read.
    val held = remember { ArrayDeque<InputContentInfo>() }
    DisposableEffect(Unit) {
        onDispose {
            held.forEach { val _ = runCatching { it.releasePermission() } }
            held.clear()
        }
    }
    val interceptor = remember {
        PlatformTextInputInterceptor { request, next ->
            next.startInputMethod(
                PlatformTextInputMethodRequest { attributes ->
                    val connection = request.createInputConnection(attributes)
                    EditorInfoCompat.setContentMimeTypes(attributes, arrayOf("image/*"))
                    object : InputConnectionWrapper(connection, false) {
                        override fun commitContent(info: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
                            if (!info.description.hasMimeType("image/*")) return super.commitContent(info, flags, opts)
                            if (flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0) {
                                try {
                                    info.requestPermission()
                                } catch (_: Exception) {
                                    return false
                                }
                            }
                            held.addLast(info)
                            while (held.size > 8) { val _ = runCatching { held.removeFirst().releasePermission() } }
                            current(info.contentUri.toString())
                            return true
                        }
                    }
                },
            )
        }
    }
    Box(modifier) { InterceptPlatformTextInput(interceptor, content) }
}

private val glyphPaint = ThreadLocal.withInitial { android.graphics.Paint() }

actual fun canShowEmoji(emoji: String): Boolean = glyphPaint.get()!!.hasGlyph(emoji)

actual fun unicodeName(codePoint: Int): String? = runCatching { android.icu.lang.UCharacter.getName(codePoint) }.getOrNull()

actual val systemEmojiStyle: androidx.compose.ui.text.PlatformTextStyle? =
    androidx.compose.ui.text.PlatformTextStyle(emojiSupportMatch = androidx.compose.ui.text.EmojiSupportMatch.None)

actual fun isEmojiCluster(cluster: String): Boolean {
    var pictographic = false
    var i = 0
    while (i < cluster.length) {
        val cp = cluster.codePointAt(i)
        when {
            android.icu.lang.UCharacter.hasBinaryProperty(cp, android.icu.lang.UProperty.EXTENDED_PICTOGRAPHIC) ||
                android.icu.lang.UCharacter.hasBinaryProperty(cp, android.icu.lang.UProperty.REGIONAL_INDICATOR) ||
                cp == KEYCAP -> pictographic = true
            // Skin tones, joiners, variation selectors, tags and keycap bases (digits, # and *)
            // only build emoji: on their own they aren't one.
            android.icu.lang.UCharacter.hasBinaryProperty(cp, android.icu.lang.UProperty.EMOJI_COMPONENT) || cp == VARIATION_TEXT -> Unit
            else -> return false
        }
        i += Character.charCount(cp)
    }
    return pictographic
}

private const val KEYCAP = 0x20E3
private const val VARIATION_TEXT = 0xFE0E

// Compose's text fields don't expose IME flags, so the text input request is wrapped on its way
// to the system. A new interceptor restarts an open input session, so a change applies at once.
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
actual fun IncognitoKeyboard(enabled: Boolean, content: @Composable () -> Unit) {
    val interceptor = remember(enabled) {
        object : PlatformTextInputInterceptor {
            override suspend fun interceptStartInputMethod(
                request: PlatformTextInputMethodRequest,
                nextHandler: androidx.compose.ui.platform.PlatformTextInputSession,
            ): Nothing = if (!enabled) {
                nextHandler.startInputMethod(request)
            } else {
                nextHandler.startInputMethod(
                    object : PlatformTextInputMethodRequest {
                        override fun createInputConnection(outAttributes: android.view.inputmethod.EditorInfo): InputConnection {
                            val connection = request.createInputConnection(outAttributes)
                            outAttributes.imeOptions =
                                outAttributes.imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                            return connection
                        }
                    },
                )
            }
        }
    }
    InterceptPlatformTextInput(interceptor = interceptor, content = content)
}
