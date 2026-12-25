package chat.estuary.security

import chat.estuary.core.DeviceVerification
import chat.estuary.core.OtherDevice
import chat.estuary.core.RecoveryStatus
import chat.estuary.core.SecurityState
import chat.estuary.prefs.PropertiesFileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class DeviceNoticesTest {
    private var now = 1_000L
    private val notices = DeviceNotices(PropertiesFileStore(Files.createTempDirectory("estuary-notices").resolve("s.properties").toFile())) { now }

    private fun state(verification: DeviceVerification, vararg devices: Pair<String, Boolean>) =
        SecurityState(verification, RecoveryStatus.ENABLED, false, devices.map { (id, verified) -> OtherDevice(id, null, verified) })

    private fun news(state: SecurityState) = notices.newDevices("a", state).map { it.deviceId }

    @Test
    fun remindsUntilVerifiedAndAWeekAfterLater() {
        assertFalse(notices.shouldRemind("a", state(DeviceVerification.UNKNOWN)))
        assertFalse(notices.shouldRemind("a", state(DeviceVerification.VERIFIED)))
        assertTrue(notices.shouldRemind("a", state(DeviceVerification.UNVERIFIED)))
        assertTrue(notices.shouldRemind("a", state(DeviceVerification.NO_IDENTITY)))
        notices.remindLater("a")
        assertFalse(notices.shouldRemind("a", state(DeviceVerification.UNVERIFIED)))
        assertTrue(notices.shouldRemind("b", state(DeviceVerification.UNVERIFIED)))
        now += DeviceNotices.WEEK_MS
        assertTrue(notices.shouldRemind("a", state(DeviceVerification.UNVERIFIED)))
    }

    @Test
    fun onlyDevicesThatSignInLaterAreNews() {
        assertEquals(emptyList<String>(), news(state(DeviceVerification.VERIFIED, "old" to false)))
        assertEquals(listOf("new"), news(state(DeviceVerification.VERIFIED, "old" to false, "new" to false)))
        // Still so until answered, also after an offline start, where nothing is known.
        assertEquals(emptyList<String>(), news(state(DeviceVerification.UNKNOWN)))
        assertEquals(listOf("new"), news(state(DeviceVerification.VERIFIED, "old" to false, "new" to false)))
        notices.answered("a", "new")
        assertEquals(emptyList<String>(), news(state(DeviceVerification.VERIFIED, "old" to false, "new" to false)))
    }

    @Test
    fun verifiedDevicesArentNewsNorAnyWhileThisOneIsnt() {
        assertEquals(emptyList<String>(), news(state(DeviceVerification.UNVERIFIED, "a1" to false)))
        assertEquals(emptyList<String>(), news(state(DeviceVerification.UNVERIFIED, "a1" to false, "a2" to false)))
        assertEquals(emptyList<String>(), news(state(DeviceVerification.VERIFIED, "a1" to false, "a2" to false, "a3" to true)))
        assertEquals(listOf("a4"), news(state(DeviceVerification.VERIFIED, "a1" to false, "a4" to false)))
    }
}
