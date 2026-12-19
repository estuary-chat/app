package chat.estuary.ui.timeline

import chat.estuary.ui.media.MediaPicture
import chat.estuary.app.AppServices
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.estuary.ui.common.asUiText
import chat.estuary.ui.common.with
import chat.estuary.platform.toast
import chat.estuary.app.LocalApp
import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.MediaKind
import chat.estuary.core.MessageBody
import chat.estuary.core.userMessage
import chat.estuary.resources.*
import chat.estuary.ui.media.LOTTIE_STICKER_TYPE
import chat.estuary.ui.media.LottieSticker
import coil3.compose.AsyncImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import chat.estuary.platform.deleteTree
import chat.estuary.platform.epochMillis
import chat.estuary.platform.hex
import chat.estuary.platform.ioDispatcher
import chat.estuary.platform.isFile
import chat.estuary.platform.listFiles
import chat.estuary.platform.moveTree
import chat.estuary.platform.readText
import chat.estuary.platform.sha256
import chat.estuary.platform.unzipFlat
import chat.estuary.platform.writeText
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** A sticker pack the user added (shared in a WhatsApp chat, or from a pack link); files as paths. */
data class InstalledPack(
    val accountId: String,
    val id: String,
    val name: String,
    val publisher: String?,
    val tray: String?,
    val stickers: List<String>,
    val dir: String,
)

/**
 * The sticker packs the user added, by account, kept in the app's files (`sticker-packs/<account>/
 * <pack>/`: the pack's stickers (WebP, or WhatsApp's animated `.was` Lottie files), its icon, and
 * `pack.json`). WhatsApp only: Matrix has its own packs (MSC2545).
 */
object StickerPacks {
    private const val DIR = "sticker-packs"
    private const val MANIFEST = "pack.json"
    private val all = MutableStateFlow<List<InstalledPack>>(emptyList())
    private val loading = Mutex()
    private var loaded = false

    /** The added packs (none until they've been read from disk, at once). */
    fun flow(app: AppServices): StateFlow<List<InstalledPack>> {
        if (!loaded) app.appScope.launch { load(app) }
        return all.asStateFlow()
    }

    private fun root(app: AppServices) = app.platform.dataDir(DIR)

    private suspend fun load(app: AppServices) = loading.withLock {
        if (loaded) return@withLock
        loaded = true
        all.value = withContext(ioDispatcher) {
            listFiles(root(app)).flatMap { account ->
                listFiles(account).mapNotNull { dir -> read(account.substringAfterLast('/').substringAfterLast('\\'), dir) }
            }.sortedBy { it.name.lowercase() }
        }
    }

    private suspend fun read(accountId: String, dir: String): InstalledPack? = try {
        val json = Json.parseToJsonElement(readText("$dir/$MANIFEST")).jsonObject
        val names = json["stickers"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        InstalledPack(
            accountId = accountId,
            id = json["id"]!!.jsonPrimitive.content,
            name = json["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            publisher = json["publisher"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            tray = json["tray"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { "$dir/$it" }?.takeIf(::isFile),
            stickers = names.map { "$dir/$it" }.filter(::isFile),
            dir = dir,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    fun isInstalled(accountId: String, id: String) = all.value.any { it.accountId == accountId && it.id == id }

    /** Downloads pack [body] (shared in a chat of [accountId]) and adds it. */
    suspend fun install(app: AppServices, accountId: String, body: MessageBody.StickerPack): InstalledPack {
        load(app)
        val zip = app.core.get().loadMedia(accountId, body.source)
        val id = body.id.ifBlank { body.name }
        val dir = "${root(app)}/$accountId/${folderOf(id)}"
        withContext(ioDispatcher) {
            deleteTree(dir)
            app.platform.dataDir("$DIR/$accountId/${folderOf(id)}")
        }
        val written = unzipFlat(zip, dir) { name ->
            name != MANIFEST && (name.endsWith(".webp", ignoreCase = true) || isLottie(name) || name == body.tray)
        }
        val tray = written.firstOrNull { it == body.tray }
        val stickers = written.filter { it != body.tray }
        if (stickers.isEmpty()) {
            withContext(ioDispatcher) { deleteTree(dir) }
            throw IllegalStateException("no stickers")
        }
        return save(accountId, dir, id, body.name, body.publisher, tray, stickers)
    }

    /**
     * Adds the pack WhatsApp sticker pack link [link] (`https://wa.me/stickerpack/<id>`) leads to,
     * downloading it with [accountId].
     */
    suspend fun importFromLink(app: AppServices, accountId: String, link: String): InstalledPack {
        load(app)
        val staging = app.platform.cacheDir("sticker-import/${epochMillis()}")
        try {
            val imported = app.core.get().importStickerPack(accountId, link.trim(), staging)
            val dir = "${root(app)}/$accountId/${folderOf(imported.id)}"
            moveTree(staging, dir)
            return save(accountId, dir, imported.id, imported.name, imported.publisher, imported.tray, imported.stickers)
        } finally {
            withContext(ioDispatcher) { deleteTree(staging) }
        }
    }

    /** Writes the pack's `pack.json` and lists it. */
    private suspend fun save(
        accountId: String,
        dir: String,
        id: String,
        name: String,
        publisher: String?,
        tray: String?,
        stickers: List<String>,
    ): InstalledPack {
        val json = buildJsonObject {
            put("id", id)
            put("name", name)
            put("publisher", publisher.orEmpty())
            put("tray", tray.orEmpty())
            put("stickers", JsonArray(stickers.map(::JsonPrimitive)))
        }
        writeText("$dir/$MANIFEST", json.toString())
        val pack = read(accountId, dir) ?: throw IllegalStateException("unreadable pack")
        all.update { packs -> (packs.filterNot { it.accountId == accountId && it.id == pack.id } + pack).sortedBy { it.name.lowercase() } }
        return pack
    }

    fun remove(pack: InstalledPack) {
        deleteTree(pack.dir)
        all.update { it - pack }
    }

    private fun folderOf(id: String): String = hex(sha256(id.encodeToByteArray())).take(24)
}

/** Whether the sticker file at [path] is one of WhatsApp's animated (Lottie) stickers. */
fun isLottie(path: String) = path.substringAfterLast('.', "").equals("was", ignoreCase = true)

/**
 * Sends sticker [file] (from an added pack) to [chat], as WhatsApp's stickers are sent. A Lottie
 * one goes as it is: it carries WhatsApp's signature.
 */
fun sendPackSticker(app: AppServices, chat: ChatRef, file: String, reply: ReplyTarget?) {
    app.appScope.launch {
        try {
            val prepared = if (isLottie(file)) {
                // WhatsApp's Lottie stickers are 512 by 512.
                app.mediaTools.prepareOriginal(file, LOTTIE_STICKER_TYPE, MediaKind.STICKER, null)
                    .copy(filename = "sticker.was", width = 512u, height = 512u)
            } else {
                app.mediaTools.prepareOriginal(file, "image/webp", MediaKind.STICKER, null).copy(filename = "sticker.webp")
            }
            val upload = prepared.replying(reply)
            val timeline = app.core.get().openTimeline(chat)
            try {
                timeline.sendMedia(upload)
            } finally {
                timeline.close()
            }
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                val message = (e as? CoreException)?.userMessage()?.takeIf { it.isNotBlank() }?.asUiText() ?: Res.string.sticker_send_failed.with()
                app.platform.toast(message, long = true)
            }
        }
    }
}

/** A sticker pack shared in a chat: its name and size, and adding it to the user's stickers. */
@Composable
fun StickerPackContent(body: MessageBody.StickerPack, accountId: String) {
    val app = LocalApp.current
    val platform = app.platform
    val scope = rememberCoroutineScope()
    val packs by StickerPacks.flow(app).collectAsStateWithLifecycle()
    val installed = packs.firstOrNull { it.accountId == accountId && it.id == body.id.ifBlank { body.name } }
    var adding by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.widthIn(min = 220.dp, max = 300.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(12.dp)) {
            Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                val icon = installed?.tray ?: installed?.stickers?.firstOrNull()
                if (icon != null) {
                    PackSticker(icon, Modifier.size(56.dp))
                } else {
                    Icon(painterResource(Res.drawable.ic_sticker), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    body.name.ifBlank { stringResource(Res.string.sticker_pack) },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOfNotNull(
                        body.publisher,
                        pluralStringResource(Res.plurals.sticker_pack_count, body.count.toInt(), body.count.toInt()),
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FilledTonalButton(
                    enabled = installed == null && !adding,
                    onClick = {
                        adding = true
                        scope.launch {
                            val result = runCatching { StickerPacks.install(app, accountId, body) }
                            adding = false
                            platform.toast(if (result.isSuccess) Res.string.sticker_pack_added else Res.string.sticker_pack_failed)
                        }
                    },
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    if (adding) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(if (installed != null) Res.string.sticker_pack_in_yours else Res.string.sticker_pack_add))
                    }
                }
            }
        }
    }
}

/** A pack's sticker or icon: a picture, or a Lottie animation playing. */
@Composable
fun PackSticker(file: String, modifier: Modifier = Modifier) {
    if (isLottie(file)) {
        LottieSticker(file, modifier) { Box(Modifier.fillMaxSize()) }
    } else {
        MediaPicture(file, contentDescription = null, contentScale = ContentScale.Fit, modifier = modifier)
    }
}

/**
 * Adding a WhatsApp sticker pack by its link with [accountId]: [link] when it came from one
 * (opened or tapped), else a field to paste it in (filled from the clipboard if it holds one).
 */
@Composable
fun AddStickerPackSheet(accountId: String, link: String?, onDismiss: () -> Unit) {
    val app = LocalApp.current
    val platform = app.platform
    val scope = rememberCoroutineScope()
    var typed by remember {
        mutableStateOf(link ?: platform.clipboardText()?.takeIf { it.contains("stickerpack/") }?.trim().orEmpty())
    }
    var adding by remember { mutableStateOf(false) }
    chat.estuary.ui.common.SheetDialog(
        onDismissRequest = { if (!adding) onDismiss() },
        icon = { Icon(painterResource(Res.drawable.ic_sticker), null) },
        title = { Text(stringResource(Res.string.sticker_pack_add_link)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.sticker_pack_link_text))
                if (link == null) {
                    androidx.compose.material3.OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it },
                        placeholder = { Text("wa.me/stickerpack/…") },
                        singleLine = true,
                        enabled = !adding,
                    )
                } else {
                    Text(link, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = typed.isNotBlank() && !adding,
                onClick = {
                    adding = true
                    scope.launch {
                        val result = runCatching { StickerPacks.importFromLink(app, accountId, typed) }
                        adding = false
                        result.onSuccess {
                            platform.toast(Res.string.sticker_pack_added)
                            onDismiss()
                        }.onFailure { e ->
                            val message = (e as? CoreException)?.userMessage()?.takeIf { it.isNotBlank() }?.asUiText()
                                ?: Res.string.sticker_pack_failed.with()
                            platform.toast(message, long = true)
                        }
                    }
                },
            ) {
                if (adding) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(stringResource(Res.string.sticker_pack_add))
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(enabled = !adding, onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) }
        },
    )
}
