package chat.estuary.core

import chat.estuary.prefs.AppPrefs

/**
 * The preferences the core itself follows, rather than the UI: whether links sent on WhatsApp get
 * a preview, whether WhatsApp's Status and Channels are kept and fetched at all, whether
 * clearing and deleting WhatsApp chats go between Estuary and the phone, and the kinds of Matrix
 * messages left out of chats (what their types start with).
 */
internal data class CorePrefs(
    val sendLinkPreviews: Boolean,
    val whatsAppStatus: Boolean,
    val whatsAppChannels: Boolean,
    val whatsAppSyncDeletes: Boolean,
    val hiddenEventTypes: List<String>,
) {
    constructor(prefs: AppPrefs) : this(
        prefs.sendLinkPreviews,
        prefs.whatsAppStatus,
        prefs.whatsAppChannels,
        prefs.whatsAppSyncDeletes,
        prefs.hiddenEventTypes,
    )
}

/** Hands [prefs] to the core (before it starts, and again whenever they change). */
internal fun EstuaryCore.applyPrefs(prefs: CorePrefs) {
    setSendLinkPreviews(prefs.sendLinkPreviews)
    setWhatsappUpdates(prefs.whatsAppStatus, prefs.whatsAppChannels)
    setWhatsappSyncDeletes(prefs.whatsAppSyncDeletes)
    matrixSetHiddenEventTypes(prefs.hiddenEventTypes)
}
