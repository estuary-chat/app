package chat.estuary.security

import chat.estuary.core.DeviceVerification
import chat.estuary.core.OtherDevice
import chat.estuary.core.SecurityState
import chat.estuary.platform.epochMillis
import chat.estuary.prefs.KeyValueStore

/**
 * What the user has already been told about their Matrix accounts' devices, so each thing is said
 * once: that this one isn't verified (again a week after "Later"), and that a new one signed in.
 */
class DeviceNotices(private val store: KeyValueStore, private val now: () -> Long = ::epochMillis) {

    /** Whether to remind the user to verify this device for [accountId]. */
    fun shouldRemind(accountId: String, state: SecurityState): Boolean {
        val unverified = state.verification == DeviceVerification.UNVERIFIED || state.verification == DeviceVerification.NO_IDENTITY
        return unverified && now() >= (store.getString(laterKey(accountId))?.toLongOrNull() ?: 0)
    }

    /** "Later": no reminder for a week. */
    fun remindLater(accountId: String) = store.edit { putString(laterKey(accountId), (now() + WEEK_MS).toString()) }

    /**
     * The devices that signed in to [accountId] since the last look and nobody verified. The ones
     * there when this device was verified (or first looked) aren't news, and only a verified
     * device can tell the others apart.
     */
    fun newDevices(accountId: String, state: SecurityState): List<OtherDevice> {
        if (state.verification == DeviceVerification.UNKNOWN) return emptyList()
        val known = store.getStringSet(knownKey(accountId))
        val fine = if (known == null || state.verification != DeviceVerification.VERIFIED) {
            state.otherDevices
        } else {
            state.otherDevices.filter { it.verified }
        }
        val all = known.orEmpty() + fine.map { it.deviceId }
        if (all != known) store.edit { putStringSet(knownKey(accountId), all) }
        return state.otherDevices.filter { it.deviceId !in all }
    }

    /** The user answered about [deviceId] (or dismissed it). */
    fun answered(accountId: String, deviceId: String) =
        store.edit { putStringSet(knownKey(accountId), store.getStringSet(knownKey(accountId)).orEmpty() + deviceId) }

    private fun laterKey(accountId: String) = "verify_later|$accountId"

    private fun knownKey(accountId: String) = "known_devices|$accountId"

    companion object {
        /** The store's name ([chat.estuary.app.AppServices.preferences]). */
        const val STORE = "device_notices"
        const val WEEK_MS = 7 * 24 * 60 * 60 * 1000L
    }
}
