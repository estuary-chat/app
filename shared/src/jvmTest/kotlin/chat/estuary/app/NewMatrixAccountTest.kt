package chat.estuary.app

import chat.estuary.core.Account
import chat.estuary.core.AccountDetails
import chat.estuary.core.ConnectionState
import chat.estuary.core.CoreState
import chat.estuary.core.NetworkKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NewMatrixAccountTest {
    private fun account(id: String, network: NetworkKind = NetworkKind.MATRIX) =
        Account(id, network, "@$id:example.org", null, ConnectionState.Connected, AccountDetails.Matrix("D", "https://example.org"))

    private fun running(vararg accounts: Account) = CoreState.Running(accounts.toList())

    @Test
    fun theAccountJustSignedInToIsTakenOnce() {
        val requests = AppRequestsState()
        val before = running(account("old"))
        val after = running(account("old"), account("w", NetworkKind.WHATS_APP), account("new"))
        // Without a sign-in here (a start, say), nothing is new.
        assertNull(requests.takeNewMatrixAccount(after))
        requests.matrixAccountsBefore.value = before.matrixAccountIds()
        assertNull(requests.takeNewMatrixAccount(before))
        assertEquals("new", requests.takeNewMatrixAccount(after))
        assertNull(requests.takeNewMatrixAccount(after))
    }
}
