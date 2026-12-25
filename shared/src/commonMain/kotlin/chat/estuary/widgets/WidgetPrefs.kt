package chat.estuary.widgets

import chat.estuary.core.ChatRef
import chat.estuary.core.RoomWidget
import chat.estuary.prefs.KeyValueStore

/** Where an open widget is shown. */
enum class WidgetMode {
    /** Over the bottom of the chat (the desktop: a pane beside the messages). */
    Sheet,

    /** Above the messages, the chat still usable below. */
    Pinned,

    /** The whole chat screen, with a short bar. */
    Full,
}

/**
 * What the user chose for room widgets, on this device only: each widget's last
 * place and panel height, what they let it have, and the chip above the messages they closed.
 * Kept per account, room and widget id; consent and permissions also per widget address, so a
 * widget whose address changes is asked about again.
 */
class WidgetPrefs(private val store: KeyValueStore) {

    private fun key(kind: String, chat: ChatRef, widgetId: String) = "$kind|${chat.accountId}|${chat.id}|$widgetId"

    fun mode(chat: ChatRef, widgetId: String): WidgetMode =
        store.getString(key("mode", chat, widgetId))
            ?.let { name -> WidgetMode.entries.firstOrNull { it.name == name } }
            ?: WidgetMode.Sheet

    fun setMode(chat: ChatRef, widgetId: String, mode: WidgetMode) =
        store.edit { putString(key("mode", chat, widgetId), mode.name) }

    /** The pinned panel's height, as a share of the chat's height. */
    fun pinnedHeight(chat: ChatRef, widgetId: String): Float =
        store.getFloat(key("height", chat, widgetId), DEFAULT_PINNED_HEIGHT).coerceIn(MIN_PINNED_HEIGHT, MAX_PINNED_HEIGHT)

    fun setPinnedHeight(chat: ChatRef, widgetId: String, share: Float) =
        store.edit { putFloat(key("height", chat, widgetId), share.coerceIn(MIN_PINNED_HEIGHT, MAX_PINNED_HEIGHT)) }

    /** Whether the pinned widget takes the place of the chat's top bar too. */
    fun coversTopBar(chat: ChatRef, widgetId: String): Boolean = store.getString(key("top-bar", chat, widgetId)) == "covered"

    fun setCoversTopBar(chat: ChatRef, widgetId: String, covers: Boolean) = store.edit {
        if (covers) putString(key("top-bar", chat, widgetId), "covered") else remove(key("top-bar", chat, widgetId))
    }

    /** The side pane's width (a wide window), as a share of the chat's width; `null` until set. */
    fun paneWidth(chat: ChatRef, widgetId: String): Float? =
        store.getFloat(key("width", chat, widgetId), -1f).takeIf { it > 0f }?.coerceIn(MIN_PANE_WIDTH, MAX_PANE_WIDTH)

    fun setPaneWidth(chat: ChatRef, widgetId: String, share: Float) =
        store.edit { putFloat(key("width", chat, widgetId), share.coerceIn(MIN_PANE_WIDTH, MAX_PANE_WIDTH)) }

    /**
     * The policies of Element's integration manager [manager] the user accepted (addresses) when
     * they agreed to sign in there with [chat]'s account; `null` if they haven't.
     */
    fun integrationAccepted(chat: ChatRef, manager: String): Set<String>? =
        store.getStringSet("integration|${chat.accountId}|$manager")

    fun acceptIntegration(chat: ChatRef, manager: String, policies: List<String>) =
        store.edit { putStringSet("integration|${chat.accountId}|$manager", policies.toSet()) }

    /** Whether the user agreed to open [widget] at its current address. */
    fun trusted(chat: ChatRef, widget: RoomWidget): Boolean =
        store.getString(key("trusted", chat, widget.id)) == widget.url

    fun trust(chat: ChatRef, widget: RoomWidget) =
        store.edit { putString(key("trusted", chat, widget.id), widget.url) }

    /**
     * The user's earlier answer for [requested], if they've answered for every one of them at this
     * address: the ones they granted. `null`: ask.
     */
    fun rememberedGrant(chat: ChatRef, widget: RoomWidget, requested: List<String>): List<String>? {
        if (store.getString(key("caps-url", chat, widget.id)) != widget.url) return null
        val answered = store.getStringSet(key("caps-asked", chat, widget.id)).orEmpty()
        if (!answered.containsAll(requested)) return null
        // All it was allowed at this address: what it asked for midway (MSC2974) too, which it
        // doesn't ask for again when it starts.
        return store.getStringSet(key("caps", chat, widget.id)).orEmpty().toList()
    }

    fun rememberGrant(chat: ChatRef, widget: RoomWidget, requested: List<String>, granted: List<String>) {
        val sameAddress = store.getString(key("caps-url", chat, widget.id)) == widget.url
        val asked = if (sameAddress) store.getStringSet(key("caps-asked", chat, widget.id)).orEmpty() else emptySet()
        val kept = if (sameAddress) store.getStringSet(key("caps", chat, widget.id)).orEmpty() else emptySet()
        store.edit {
            putString(key("caps-url", chat, widget.id), widget.url)
            putStringSet(key("caps-asked", chat, widget.id), asked + requested)
            putStringSet(key("caps", chat, widget.id), (kept - requested.toSet()) + granted)
        }
    }

    /** What the widget was granted (for its Permissions screen). */
    fun granted(chat: ChatRef, widget: RoomWidget): Set<String> =
        if (store.getString(key("caps-url", chat, widget.id)) == widget.url) store.getStringSet(key("caps", chat, widget.id)).orEmpty() else emptySet()

    /** Whether it may confirm who the user is (OpenID): `null` to ask. */
    fun identity(chat: ChatRef, widget: RoomWidget): Boolean? =
        when (store.getString(key("identity", chat, widget.id))) {
            "allow|${widget.url}" -> true
            "deny|${widget.url}" -> false
            else -> null
        }

    fun setIdentity(chat: ChatRef, widget: RoomWidget, allowed: Boolean) =
        store.edit { putString(key("identity", chat, widget.id), (if (allowed) "allow|" else "deny|") + widget.url) }

    /** Forgets every permission answer for the widget (asked again next time it opens). */
    fun forgetPermissions(chat: ChatRef, widgetId: String) = store.edit {
        for (kind in listOf("caps-url", "caps-asked", "caps", "identity")) remove(key(kind, chat, widgetId))
    }

    /**
     * Whether the chip above the messages is shown for [widgets]: closing it hides it until the
     * room's widgets change (one added, removed, renamed or moved).
     */
    fun chipShown(chat: ChatRef, widgets: List<RoomWidget>): Boolean =
        store.getString("chip|${chat.accountId}|${chat.id}") != signature(widgets)

    fun closeChip(chat: ChatRef, widgets: List<RoomWidget>) =
        store.edit { putString("chip|${chat.accountId}|${chat.id}", signature(widgets)) }

    fun showChip(chat: ChatRef) = store.edit { remove("chip|${chat.accountId}|${chat.id}") }

    private fun signature(widgets: List<RoomWidget>): String =
        widgets.joinToString("\n") { "${it.id}\t${it.name.orEmpty()}\t${it.url}" }

    companion object {
        const val DEFAULT_PINNED_HEIGHT = 0.4f
        const val MIN_PINNED_HEIGHT = 0.25f
        const val MAX_PINNED_HEIGHT = 0.6f
        const val MIN_PANE_WIDTH = 0.25f
        const val MAX_PANE_WIDTH = 0.7f
    }
}
