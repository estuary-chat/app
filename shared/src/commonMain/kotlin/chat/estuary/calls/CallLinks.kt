package chat.estuary.calls

import chat.estuary.core.ChatRef
import chat.estuary.core.NetworkKind

/*
 * A call joined by a WhatsApp call link has no chat: it's started as the link's own "chat"
 * ([callLinkChat]), and the link travels where a ringing call's id does ([callLinkAnswer]), so
 * the call screens and Android's call activity carry it as they are.
 */

private const val LINK_PREFIX = "call-link:"

/** Call link [link], where a call start takes the ringing call it answers. */
fun callLinkAnswer(link: String): String = LINK_PREFIX + link

/** The call link that [answer] (of a call start) stands for, if it's one. */
fun callLinkOf(answer: String?): String? = answer?.takeIf { it.startsWith(LINK_PREFIX) }?.removePrefix(LINK_PREFIX)

/** What a call joined by [link] with account [accountId] shows as. */
fun callLinkChat(accountId: String, link: String) = ChatRef(accountId = accountId, network = NetworkKind.WHATS_APP, id = link)
