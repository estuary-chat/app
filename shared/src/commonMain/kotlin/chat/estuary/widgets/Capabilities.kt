package chat.estuary.widgets

/** What a widget API capability lets an extension do, for asking the user in plain words. */
enum class CapabilityAction {
    /** Read events of a type (messages: decrypted ones in encrypted rooms). */
    ReadEvents,
    SendEvents,
    ReadState,
    SendState,
    ReadToDevice,
    SendToDevice,
    /** Send events later (delayed events), or change scheduled ones. */
    Schedule,
    /** Download files shared in the room. */
    Download,
    /** Join and run calls (MatrixRTC). */
    Calls,
    Other,
}

/**
 * One capability a widget asked for: [action] on [eventType] (`m.room.message`), narrowed to
 * [detail] (a message type `m.text`, or a state key) where it says so.
 */
data class CapabilityInfo(
    val capability: String,
    val action: CapabilityAction,
    val eventType: String? = null,
    val detail: String? = null,
)

private const val READ_EVENT = "org.matrix.msc2762.receive.event:"
private const val SEND_EVENT = "org.matrix.msc2762.send.event:"
private const val READ_STATE = "org.matrix.msc2762.receive.state_event:"
private const val SEND_STATE = "org.matrix.msc2762.send.state_event:"
private const val SEND_TO_DEVICE = "org.matrix.msc3819.send.to_device:"
private const val READ_TO_DEVICE = "org.matrix.msc3819.receive.to_device:"

/** Granted without asking: says only that the widget needs a client around it. */
const val REQUIRES_CLIENT = "io.element.requires_client"

fun describeCapability(capability: String): CapabilityInfo {
    fun typed(prefix: String, action: CapabilityAction): CapabilityInfo {
        val rest = capability.removePrefix(prefix)
        val type = rest.substringBefore('#')
        val detail = rest.substringAfter('#', "").ifEmpty { null }
        return CapabilityInfo(capability, action, type, detail)
    }
    return when {
        capability.startsWith(READ_EVENT) -> typed(READ_EVENT, CapabilityAction.ReadEvents)
        capability.startsWith(SEND_EVENT) -> typed(SEND_EVENT, CapabilityAction.SendEvents)
        capability.startsWith(READ_STATE) -> typed(READ_STATE, CapabilityAction.ReadState)
        capability.startsWith(SEND_STATE) -> typed(SEND_STATE, CapabilityAction.SendState)
        capability.startsWith(SEND_TO_DEVICE) -> typed(SEND_TO_DEVICE, CapabilityAction.SendToDevice)
        capability.startsWith(READ_TO_DEVICE) -> typed(READ_TO_DEVICE, CapabilityAction.ReadToDevice)
        capability == "org.matrix.msc4157.send.delayed_event" || capability == "org.matrix.msc4157.update_delayed_event" ->
            CapabilityInfo(capability, CapabilityAction.Schedule)
        capability == "org.matrix.msc4039.download_file" -> CapabilityInfo(capability, CapabilityAction.Download)
        capability.startsWith("org.matrix.msc4515.") || capability.startsWith("org.matrix.msc4533.") ->
            CapabilityInfo(capability, CapabilityAction.Calls)
        else -> CapabilityInfo(capability, CapabilityAction.Other)
    }
}

/** Whether a capability lets the extension read what people write (worth a warning). */
fun CapabilityInfo.readsMessages(): Boolean =
    action == CapabilityAction.ReadEvents && (eventType == "m.room.message" || eventType == "m.room.encrypted" || eventType == "m.sticker")

/** Whether it lets the extension act as the user (send or change things). */
fun CapabilityInfo.actsAsUser(): Boolean =
    action == CapabilityAction.SendEvents || action == CapabilityAction.SendState ||
        action == CapabilityAction.SendToDevice || action == CapabilityAction.Schedule
