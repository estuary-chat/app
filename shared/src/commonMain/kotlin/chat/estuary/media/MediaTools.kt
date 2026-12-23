package chat.estuary.media

import androidx.compose.ui.graphics.ImageBitmap
import chat.estuary.core.MediaKind
import chat.estuary.core.MediaUpload

/**
 * Preparing pictures and other files before they're sent, each app with its own image tools
 * (Android's bitmaps, Skia on the desktop). Takes picked files' URIs ([chat.estuary.platform]
 * pickers); returns paths of new files in the core's outgoing folder. From
 * [chat.estuary.app.AppServices.mediaTools].
 */
interface MediaTools {
    /** The picture at [uri] as a square JPEG for avatars: centre crop, at most 640 px. */
    suspend fun squarePicture(uri: String): String

    /**
     * The picture at [uri] (or a file path) as a PNG at most [maxSide] pixels on its longer side,
     * transparency kept, an animation's first frame.
     */
    suspend fun scaledPng(uri: String, maxSide: Int): Picture

    /** The file's name as the user sees it (a picked file's), if known. */
    suspend fun displayName(uri: String): String?

    /** Removes a file made here once it has been sent. */
    fun discard(path: String)

    /** A picked file's MIME type, if known. */
    fun mimeType(uri: String): String?

    /**
     * The picked [uri] as an upload: pictures scaled down and re-encoded (larger with [hd]),
     * videos made smaller where the platform can, other files as they are. [edited]: the picture
     * as the image editor left it, sent instead.
     */
    suspend fun prepare(uri: String, caption: String?, hd: Boolean, edited: ImageBitmap?, replyTo: String?): MediaUpload

    /** A GIF or sticker from the keyboard as it is (no re-encoding: animation and transparency survive). */
    suspend fun prepareOriginal(uri: String, mime: String, kind: MediaKind, replyTo: String?): MediaUpload

    /** A keyboard sticker as WhatsApp wants stickers: a 512×512 WebP, transparent around it. */
    suspend fun prepareWhatsAppSticker(uri: String, replyTo: String?): MediaUpload

    /** The GIF at [uri] as a video for WhatsApp; `null` if it couldn't be converted (or can't be here). */
    suspend fun gifAsVideo(uri: String, caption: String?, replyTo: String?): MediaUpload?

    /** The picture at [uri], at most [longEdge] pixels on its long side, upright: for the image editor. */
    suspend fun decodePicture(uri: String, longEdge: Int): ImageBitmap

    /** A video's first frame, small, for previews; `null` where it can't be read. */
    suspend fun videoFrame(uri: String): ImageBitmap?

    /** A picture's width and height as stored (headers only, nothing decoded); `null` if unreadable. */
    suspend fun pictureSize(uri: String): Pair<Int, Int>?
}

/** A picture made by [MediaTools]: its file, width and height. */
data class Picture(val path: String, val width: Int, val height: Int)
