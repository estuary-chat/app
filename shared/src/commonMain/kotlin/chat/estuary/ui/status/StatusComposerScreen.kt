package chat.estuary.ui.status

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.app.LocalApp
import chat.estuary.core.StatusAudience
import chat.estuary.core.userMessage
import chat.estuary.platform.MediaChoice
import chat.estuary.platform.rememberMediaPicker
import chat.estuary.platform.toast
import chat.estuary.resources.Res
import chat.estuary.resources.ic_image
import chat.estuary.resources.ic_palette
import chat.estuary.resources.status_audience_contacts
import chat.estuary.resources.status_audience_except
import chat.estuary.resources.status_audience_hint
import chat.estuary.resources.status_audience_only
import chat.estuary.resources.status_audience_unknown
import chat.estuary.resources.status_audience_unsupported
import chat.estuary.resources.status_caption_hint
import chat.estuary.resources.status_close
import chat.estuary.resources.status_colour
import chat.estuary.resources.status_font
import chat.estuary.resources.status_photo_video
import chat.estuary.resources.status_post
import chat.estuary.resources.status_posted
import chat.estuary.resources.status_text_hint
import chat.estuary.resources.status_text_mode
import chat.estuary.ui.media.MediaPicture
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Posting a WhatsApp status update from [accountId]: text on a colour (both picked in turn with
 * the buttons), or a photo or video with a caption. It goes to whoever the phone's status privacy
 * names, said at the top; when Estuary can't send to them, posting waits.
 */
@Composable
fun StatusComposerScreen(accountId: String, onBack: () -> Unit) {
    val app = LocalApp.current
    val prefs by app.prefs.prefs.collectAsStateWithLifecycle()
    val audience by produceState<StatusAudience?>(null, accountId) {
        value = runCatching { app.core.get().whatsappStatusAudience(accountId) }.getOrDefault(StatusAudience.Unknown)
    }
    val textState = rememberTextFieldState()
    val text = textState.text.toString()
    var background by remember { mutableIntStateOf(0) }
    var font by remember { mutableIntStateOf(0) }
    // A picked photo or video (its URI), posted with [caption] instead of the text.
    var picked by remember { mutableStateOf<String?>(null) }
    var caption by remember { mutableStateOf("") }
    var posting by remember { mutableStateOf(false) }
    val pick = rememberMediaPicker(MediaChoice.ImagesAndVideos, max = 1) { uris -> uris.firstOrNull()?.let { picked = it } }
    val canPost = !posting && (audience is StatusAudience.MyContacts || audience is StatusAudience.ContactsExcept || audience is StatusAudience.OnlyShareWith) &&
        (picked != null || text.isNotBlank())

    fun post() {
        if (!canPost) return
        posting = true
        val uri = picked
        app.appScope.launch {
            val result = runCatching {
                val core = app.core.get()
                if (uri != null) {
                    val upload = app.mediaTools.prepare(uri, caption.trim().ifEmpty { null }, prefs.sendHd, null, null)
                    try {
                        core.whatsappPostMediaStatus(accountId, upload)
                    } finally {
                        app.mediaTools.discard(upload.path)
                        upload.thumbnailPath?.let(app.mediaTools::discard)
                    }
                } else {
                    val argb = STATUS_BACKGROUNDS[background % STATUS_BACKGROUNDS.size]
                    core.whatsappPostTextStatus(accountId, text.trim(), argb.toUInt(), STATUS_FONTS[font % STATUS_FONTS.size])
                }
            }
            posting = false
            result
                .onSuccess {
                    app.platform.toast(Res.string.status_posted)
                    onBack()
                }
                .onFailure { app.platform.toast(it.userMessage(), long = true) }
        }
    }

    val colour = Color(STATUS_BACKGROUNDS[background % STATUS_BACKGROUNDS.size])
    Box(
        Modifier
            .fillMaxSize()
            .background(if (picked != null) Color.Black else colour),
    ) {
        val uri = picked
        if (uri != null) {
            MediaPicture(uri, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        } else {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { val _ = runCatching { focus.requestFocus() } }
            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                val style = statusTextStyle(STATUS_FONTS[font % STATUS_FONTS.size])
                    .copy(color = Color.White, fontSize = if (text.length > 120) 22.sp else 30.sp, textAlign = TextAlign.Center)
                if (text.isEmpty()) {
                    Text(stringResource(Res.string.status_text_hint), style = style.copy(color = Color.White.copy(alpha = 0.6f)))
                }
                BasicTextField(
                    state = textState,
                    inputTransformation = InputTransformation.maxLengthTrim(700),
                    textStyle = style,
                    cursorBrush = SolidColor(Color.White),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            }
        }
        // Top: close, who sees it, and (text) colour and font.
        Column(
            Modifier
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.25f))
                .statusBarsPadding()
                .padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.Default.Close, stringResource(Res.string.status_close), tint = Color.White) }
                Spacer(Modifier.weight(1f))
                if (picked == null) {
                    TextButton(onClick = { font++ }) {
                        Text("Aa", color = Color.White, style = statusTextStyle(STATUS_FONTS[(font + 1) % STATUS_FONTS.size]).copy(fontSize = 18.sp))
                    }
                    IconButton(onClick = { background++ }) {
                        Icon(painterResource(Res.drawable.ic_palette), stringResource(Res.string.status_colour), tint = Color.White)
                    }
                    IconButton(onClick = pick) {
                        Icon(painterResource(Res.drawable.ic_image), stringResource(Res.string.status_photo_video), tint = Color.White)
                    }
                } else {
                    TextButton(onClick = { picked = null; caption = "" }) {
                        Text(stringResource(Res.string.status_text_mode), color = Color.White)
                    }
                }
            }
            AudienceLine(audience)
        }
        // Bottom: the caption (photo or video) and Post.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(16.dp),
        ) {
            if (picked != null) {
                OutlinedTextField(
                    value = caption,
                    onValueChange = { caption = it },
                    placeholder = { Text(stringResource(Res.string.status_caption_hint)) },
                    maxLines = 3,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color.White,
                        unfocusedBorderColor = Color.White.copy(alpha = 0.6f),
                        focusedPlaceholderColor = Color.White.copy(alpha = 0.7f),
                        unfocusedPlaceholderColor = Color.White.copy(alpha = 0.7f),
                        cursorColor = Color.White,
                        focusedContainerColor = Color.Black.copy(alpha = 0.35f),
                        unfocusedContainerColor = Color.Black.copy(alpha = 0.35f),
                    ),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
            }
            ExtendedFloatingActionButton(
                onClick = ::post,
                expanded = true,
                icon = {
                    if (posting) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.padding(2.dp))
                    } else {
                        Icon(Icons.AutoMirrored.Filled.Send, null)
                    }
                },
                text = { Text(stringResource(Res.string.status_post)) },
                containerColor = if (canPost) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                contentColor = if (canPost) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Who will see the update, as the phone's status privacy says (and when Estuary can't post). */
@Composable
private fun AudienceLine(audience: StatusAudience?) {
    val text = when (audience) {
        null -> return
        is StatusAudience.MyContacts -> stringResource(Res.string.status_audience_contacts)
        is StatusAudience.ContactsExcept -> pluralStringResource(Res.plurals.status_audience_except, audience.count.toInt(), audience.count.toInt())
        is StatusAudience.OnlyShareWith -> pluralStringResource(Res.plurals.status_audience_only, audience.count.toInt(), audience.count.toInt())
        is StatusAudience.Unknown -> stringResource(Res.string.status_audience_unknown)
        is StatusAudience.Unsupported -> stringResource(Res.string.status_audience_unsupported)
    }
    val known = audience !is StatusAudience.Unknown && audience !is StatusAudience.Unsupported
    Text(
        if (known) text + "\n" + stringResource(Res.string.status_audience_hint) else text,
        color = Color.White.copy(alpha = 0.85f),
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
    )
}
