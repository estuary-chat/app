package chat.estuary.links

import chat.estuary.ui.timeline.percentDecode

/** What a WhatsApp link asks for, as Estuary opens it (see [parseWhatsAppLink]). */
sealed interface WhatsAppLink {
    /** A chat with [number] (digits, with the country code); [text] goes into the composer. */
    data class Person(val number: String, val text: String? = null) : WhatsAppLink

    /** Text to send to a chat the user picks (`wa.me/?text=…`). */
    data class Share(val text: String) : WhatsAppLink

    /**
     * A contact QR (`wa.me/qr/<code>`) or business message link (`wa.me/message/<code>`):
     * WhatsApp's servers say who it leads to (the core asks them).
     */
    data class Coded(val link: String) : WhatsAppLink

    /** A group or community invite, as `https://chat.whatsapp.com/<code>`. */
    data class Invite(val link: String) : WhatsAppLink

    /** One of WhatsApp's sticker packs (`wa.me/stickerpack/<id>`), to add to the user's stickers. */
    data class StickerPack(val link: String) : WhatsAppLink

    /** A WhatsApp channel (`https://whatsapp.com/channel/<code>`), to look at and follow. */
    data class Channel(val link: String) : WhatsAppLink

    /** A WhatsApp call link (`https://call.whatsapp.com/voice/<token>`, or `/video/`), to join. */
    data class CallLink(val link: String, val video: Boolean) : WhatsAppLink
}

/**
 * Reads the WhatsApp links Estuary can open itself. `null` for anything else, including
 * WhatsApp links it can't open (the website): those open like other web links
 * ([isWhatsAppHost] tells them apart).
 *
 * - `https://wa.me/<number>[?text=…]`, also `wa.me/send?phone=…`, a business's catalog
 *   (`wa.me/c/<number>`) or product (`wa.me/p/<id>/<number>`), which open the chat;
 * - `https://wa.me/?text=…`: text to send to a chat the user picks;
 * - `https://wa.me/qr/<code>`, `https://wa.me/message/<code>`;
 * - `https://wa.me/stickerpack/<id>` (also on `api.whatsapp.com`): a sticker pack to add;
 * - `https://api.whatsapp.com/send?phone=…&text=…` (and `/send/`), `web.whatsapp.com/send?…`,
 *   `api.whatsapp.com/message/<code>`;
 * - `https://chat.whatsapp.com/<code>` (and `/invite/<code>`) group invites;
 * - `https://whatsapp.com/channel/<code>` channels;
 * - `https://call.whatsapp.com/voice/<token>` (or `/video/`, also `web.whatsapp.com/call/…`) calls;
 * - `whatsapp://send?phone=…&text=…`, `whatsapp://chat?code=…`.
 */
fun parseWhatsAppLink(url: String): WhatsAppLink? {
    val link = url.trim()
    val schemeEnd = link.indexOf("://")
    if (schemeEnd <= 0) return null
    val scheme = link.substring(0, schemeEnd).lowercase()
    val rest = link.substring(schemeEnd + 3).substringBefore('#')
    val authority = rest.substringBefore('/').substringBefore('?')
    val path = rest.substring(authority.length).substringBefore('?').trim('/')
    val query = queryOf(rest.substringAfter('?', ""))
    val host = authority.substringAfterLast('@').substringBefore(':').lowercase().removePrefix("www.")
    if (scheme == "whatsapp") {
        return when (host) {
            "send" -> sendLink(query)
            "chat" -> query["code"]?.let(::inviteOf)
            else -> null
        }
    }
    if (scheme != "https" && scheme != "http") return null
    val parts = path.split('/').filter { it.isNotEmpty() }
    return when (host) {
        "wa.me" -> when {
            parts.isEmpty() -> sendLink(query)
            parts[0].equals("send", ignoreCase = true) && parts.size == 1 -> sendLink(query)
            parts[0].equals("qr", ignoreCase = true) || parts[0].equals("message", ignoreCase = true) ->
                coded(parts, host)
            parts[0].equals("stickerpack", ignoreCase = true) && parts.size == 2 -> stickerPackOf(parts[1])
            parts[0].equals("c", ignoreCase = true) && parts.size == 2 -> numberOf(parts[1])?.let { WhatsAppLink.Person(it) }
            parts[0].equals("p", ignoreCase = true) && parts.size == 3 -> numberOf(parts[2])?.let { WhatsAppLink.Person(it) }
            parts.size == 1 -> numberOf(parts[0])?.let { WhatsAppLink.Person(it, textOf(query)) }
            else -> null
        }
        "call.whatsapp.com" -> callLinkOf(parts)
        "api.whatsapp.com", "web.whatsapp.com" -> when {
            parts.isEmpty() && host == "web.whatsapp.com" -> null
            host == "web.whatsapp.com" && parts.size == 3 && parts[0].equals("call", ignoreCase = true) ->
                callLinkOf(parts.drop(1))
            parts.isEmpty() || (parts.size == 1 && parts[0].equals("send", ignoreCase = true)) -> sendLink(query)
            parts[0].equals("message", ignoreCase = true) || parts[0].equals("qr", ignoreCase = true) ->
                coded(parts, host)
            parts[0].equals("stickerpack", ignoreCase = true) && parts.size == 2 && host == "api.whatsapp.com" ->
                stickerPackOf(parts[1])
            else -> null
        }
        "chat.whatsapp.com" -> when {
            parts.size == 1 -> inviteOf(parts[0])
            parts.size == 2 && parts[0].equals("invite", ignoreCase = true) -> inviteOf(parts[1])
            else -> null
        }
        "whatsapp.com" -> parts.takeIf { it.size == 2 && it[0].equals("channel", ignoreCase = true) }
            ?.get(1)
            ?.takeIf { code -> code.length in 10..64 && code.all { it.isLetterOrDigit() && it.code < 128 } }
            ?.let { WhatsAppLink.Channel("https://whatsapp.com/channel/$it") }
        else -> null
    }
}

/** A call link from its path ([parts]: `voice` or `video`, then the token), as WhatsApp writes it. */
private fun callLinkOf(parts: List<String>): WhatsAppLink? {
    if (parts.size != 2) return null
    val video = when (parts[0].lowercase()) {
        "video" -> true
        "voice", "audio" -> false
        else -> return null
    }
    val token = parts[1].takeIf { it.isNotEmpty() && it.length <= 128 && it.all { c -> c.isLetterOrDigit() && c.code < 128 || c in "_-" } }
        ?: return null
    return WhatsAppLink.CallLink("https://call.whatsapp.com/${if (video) "video" else "voice"}/$token", video)
}

/** A sticker pack link, if [id] looks like a pack id (plain letters, digits, `_`, `-`, `.`). */
private fun stickerPackOf(id: String): WhatsAppLink? =
    id.takeIf { it.isNotEmpty() && it.length <= 128 && it.all { c -> c.isLetterOrDigit() && c.code < 128 || c in "_-." } }
        ?.let { WhatsAppLink.StickerPack("https://wa.me/stickerpack/$it") }

/** Whether [url] is on one of WhatsApp's link domains (open or not by Estuary). */
fun isWhatsAppHost(url: String): Boolean {
    val link = url.trim()
    val schemeEnd = link.indexOf("://")
    if (schemeEnd <= 0) return false
    val scheme = link.substring(0, schemeEnd).lowercase()
    if (scheme == "whatsapp") return true
    if (scheme != "https" && scheme != "http") return false
    val host = link.substring(schemeEnd + 3).substringBefore('/').substringBefore('?').substringBefore('#')
        .substringAfterLast('@').substringBefore(':').lowercase().removePrefix("www.")
    return host == "wa.me" || host == "whatsapp.com" || host.endsWith(".whatsapp.com")
}

/** `send?phone=…&text=…`: a chat with the number, or text to share when there's no number. */
private fun sendLink(query: Map<String, String>): WhatsAppLink? {
    val text = textOf(query)
    val phone = query["phone"]?.takeIf { it.isNotBlank() }
    if (phone != null) return numberOf(phone)?.let { WhatsAppLink.Person(it, text) }
    return text?.let { WhatsAppLink.Share(it) }
}

private fun coded(parts: List<String>, host: String): WhatsAppLink? {
    val code = parts.getOrNull(1)?.takeIf { parts.size == 2 && it.all(Char::isLetterOrDigit) } ?: return null
    return WhatsAppLink.Coded("https://$host/${parts[0].lowercase()}/$code")
}

private fun inviteOf(code: String): WhatsAppLink? {
    val clean = code.trim()
    if (clean.length !in 10..64 || !clean.all { it.isLetterOrDigit() }) return null
    return WhatsAppLink.Invite("https://chat.whatsapp.com/$clean")
}

private fun textOf(query: Map<String, String>): String? = query["text"]?.takeIf { it.isNotBlank() }

/**
 * The digits of a phone number in international format (punctuation and a leading `+` or `00`
 * allowed), or `null` if it isn't one: E.164 numbers have up to 15 digits and country codes never
 * start with 0.
 */
internal fun numberOf(raw: String): String? {
    val text = raw.trim()
    if (text.any { !(it.isDigit() || it in " +-().") }) return null
    var digits = text.filter { it.isDigit() }
    if (digits.startsWith("00")) digits = digits.drop(2)
    return digits.takeIf { it.length in 7..15 && !it.startsWith('0') }
}

/** The query's arguments, decoded (`+` is a space, as in forms); the first of repeats wins. */
private fun queryOf(query: String): Map<String, String> {
    if (query.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (pair in query.split('&')) {
        if (pair.isEmpty()) continue
        val key = decode(pair.substringBefore('=')).lowercase()
        val value = decode(pair.substringAfter('=', ""))
        out.putIfAbsent(key, value)
    }
    return out
}

/** A query value as form encoding writes it: `+` for spaces, `%XX` (UTF-8) for the rest. */
private fun decode(text: String): String = percentDecode(text.replace('+', ' '))
