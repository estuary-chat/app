package chat.estuary.calls

import chat.estuary.EstuaryApplication
import chat.estuary.core.ChatRef
import chat.estuary.platform.AndroidPlatform
import chat.estuary.prefs.WhatsAppCallOption
import kotlinx.coroutines.launch

/** The Android app's [CallLauncher]: [Calls] and [WhatsAppCalls], over the activity in front. */
class AndroidCalls(private val app: EstuaryApplication, private val platform: AndroidPlatform) : CallLauncher {

    override fun canCall(chat: ChatRef, isDirect: Boolean) = Calls.canCall(app, chat, isDirect)

    override fun start(chat: ChatRef, name: String, isDirect: Boolean, video: Boolean) =
        Calls.start(app, platform.foreground, chat, name, isDirect, video)

    override fun startWhatsApp(chat: ChatRef, name: String, isDirect: Boolean, option: WhatsAppCallOption) =
        Calls.startWhatsApp(app, platform.foreground, chat, name, isDirect, option)

    override fun joinWhatsAppLink(accountId: String, link: String, name: String, video: Boolean) =
        CallActivity.joinLink(platform.foreground, accountId, link, name, video)

    override fun openInWhatsApp(chat: ChatRef) {
        app.appScope.launch { WhatsAppCalls.openChat(app, platform.foreground, chat, isGroup = chat.id.endsWith("@g.us")) }
    }
}
