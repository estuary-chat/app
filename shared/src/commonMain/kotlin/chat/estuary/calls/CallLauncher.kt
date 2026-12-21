package chat.estuary.calls

import chat.estuary.core.ChatRef
import chat.estuary.prefs.WhatsAppCallOption

/**
 * Calls as screens start them (call buttons, swipe actions, call logs), from
 * [chat.estuary.app.AppServices.calls]. Each app places calls with its own media stack: the
 * Android app's (LiveKit for Matrix, the core plus Android's codecs for WhatsApp), the desktop's
 * core ([CoreCalls]); apps without one yet use [NoCalls].
 */
interface CallLauncher {
    /** Whether [chat] can be called here (preferences, network, what this app can do). */
    fun canCall(chat: ChatRef, isDirect: Boolean): Boolean

    /** Calls can have video here (else the call button doesn't offer it). */
    val canVideo: Boolean get() = true

    /** The ways this app can call WhatsApp chats (the call button offers those the user picked). */
    val whatsAppOptions: Set<WhatsAppCallOption> get() = WhatsAppCallOption.entries.toSet()

    /**
     * Starts a call in [chat], or joins the one going on. [video]: with the camera on. A WhatsApp
     * chat is called the first way its call button offers that fits.
     */
    fun start(chat: ChatRef, name: String, isDirect: Boolean, video: Boolean)

    /** Calls WhatsApp chat [chat] the way [option] says (in Estuary, the WhatsApp app, the phone). */
    fun startWhatsApp(chat: ChatRef, name: String, isDirect: Boolean, option: WhatsAppCallOption)

    /** Opens WhatsApp chat [chat] in the WhatsApp app (to call from there). */
    fun openInWhatsApp(chat: ChatRef)

    /**
     * Joins the call of WhatsApp call link [link] with account [accountId], shown as [name];
     * [video]: with the camera on (a video call's link).
     */
    fun joinWhatsAppLink(accountId: String, link: String, name: String, video: Boolean) = Unit
}

/** [CallLauncher] of an app that can't place calls yet: no call buttons. */
object NoCalls : CallLauncher {
    override fun canCall(chat: ChatRef, isDirect: Boolean) = false
    override fun start(chat: ChatRef, name: String, isDirect: Boolean, video: Boolean) = Unit
    override fun startWhatsApp(chat: ChatRef, name: String, isDirect: Boolean, option: WhatsAppCallOption) = Unit
    override fun openInWhatsApp(chat: ChatRef) = Unit
}
