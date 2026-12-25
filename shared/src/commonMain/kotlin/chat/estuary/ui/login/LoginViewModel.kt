package chat.estuary.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.estuary.app.AppRequests
import chat.estuary.app.matrixAccountIds
import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.core.MatrixHomeserver
import chat.estuary.core.MatrixLogin
import chat.estuary.core.userMessage
import chat.estuary.platform.Platform
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class LoginStep { Server, SignIn }

enum class LoginBusy { None, CheckingServer, SigningIn, WaitingForBrowser }

data class LoginUiState(
    val step: LoginStep = LoginStep.Server,
    val server: String = "",
    val homeserver: MatrixHomeserver? = null,
    val username: String = "",
    val password: String = "",
    val busy: LoginBusy = LoginBusy.None,
    val error: String? = null,
    /** The sign-in page's link, shown to open by hand when no browser could be opened. */
    val signInUrl: String? = null,
)

/** Servers offered under the box, for people who don't know what to type. */
val SUGGESTED_SERVERS = listOf("matrix.org", "matrix.iiit.ac.in")

sealed interface LoginEvent {
    data class OpenBrowser(val url: String) : LoginEvent
    data object SignedIn : LoginEvent
}

/**
 * Matrix sign-in: pick a homeserver, then OAuth (browser) and/or password. On success the core
 * adds the account (the app root switches to the inbox if it was the first one) and
 * [LoginEvent.SignedIn] lets the screen leave.
 */
class LoginViewModel(
    private val holder: CoreHolder,
    private val platform: Platform,
    private val requests: AppRequests,
) : ViewModel() {

    private val _state = MutableStateFlow(LoginUiState())
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    private val _events = Channel<LoginEvent>(Channel.BUFFERED)
    val events: Flow<LoginEvent> = _events.receiveAsFlow()

    private var login: MatrixLogin? = null

    init {
        // The browser redirects back to the app (MainActivity on Android, a loopback listener on
        // the desktop), which parks the URI in the holder.
        viewModelScope.launch {
            holder.pendingOAuthRedirect.filterNotNull().collect { finishOAuth() }
        }
    }

    fun onServerChange(value: String) = _state.update { it.copy(server = value, error = null) }
    fun onUsernameChange(value: String) = _state.update { it.copy(username = value, error = null) }
    fun onPasswordChange(value: String) = _state.update { it.copy(password = value, error = null) }

    /** One of the servers offered: no typing. */
    fun useServer(server: String) {
        onServerChange(server)
        checkServer()
    }

    fun checkServer() = run(LoginBusy.CheckingServer) {
        val newLogin = holder.get().matrixBeginLogin(_state.value.server.trim())
        replaceLogin(newLogin)
        _state.update { it.copy(step = LoginStep.SignIn, homeserver = newLogin.homeserver()) }
    }

    fun signInWithPassword() = run(LoginBusy.SigningIn) {
        val current = _state.value
        signingIn { requireLogin().loginWithPassword(current.username.trim(), current.password) }
        _events.send(LoginEvent.SignedIn)
    }

    fun signInWithBrowser() = run(LoginBusy.WaitingForBrowser, keepBusy = true) {
        val redirect = platform.prepareSignInReturn(holder::deliverOAuthRedirect)
        val url = try {
            requireLogin().startOauth(redirect)
        } catch (e: Exception) {
            platform.endSignIn()
            throw e
        }
        _events.send(LoginEvent.OpenBrowser(url))
    }

    fun cancelBrowser() {
        platform.endSignIn()
        viewModelScope.launch {
            login?.cancelOauth()
            _state.update { it.copy(busy = LoginBusy.None, signInUrl = null) }
        }
    }

    /**
     * No browser could be opened for [url]: it's shown to open by hand (copied into any browser),
     * and the sign-in keeps waiting for the browser's return as it would have.
     */
    fun onBrowserUnavailable(url: String) = _state.update { it.copy(signInUrl = url) }

    /** Handles back: returns false when there is no earlier step. */
    fun back(): Boolean {
        if (_state.value.step == LoginStep.Server) return false
        cancelBrowser()
        _state.update { it.copy(step = LoginStep.Server, homeserver = null, error = null, password = "") }
        return true
    }

    private suspend fun finishOAuth() {
        val redirect = holder.consumeOAuthRedirect() ?: return
        platform.endSignIn()
        val pending = login
        if (pending == null) {
            _state.update { it.copy(error = "That sign-in expired. Please try again.") }
            return
        }
        _state.update { it.copy(busy = LoginBusy.SigningIn, error = null, signInUrl = null) }
        try {
            signingIn { pending.finishOauth(redirect) }
            _events.send(LoginEvent.SignedIn)
        } catch (e: CoreException) {
            _state.update { it.copy(error = e.userMessage()) }
        } finally {
            _state.update { it.copy(busy = LoginBusy.None) }
        }
    }

    /**
     * Runs [signIn], after which the new account is asked to verify this device. Noted before, not
     * told after: the first account replaces the whole sign-in flow, this view model included, the
     * moment the core adds it.
     */
    private suspend fun signingIn(signIn: suspend () -> Unit) {
        requests.matrixAccountsBefore.value = holder.state.value.matrixAccountIds()
        try {
            signIn()
        } catch (e: CoreException) {
            requests.matrixAccountsBefore.value = null
            throw e
        }
    }

    private fun requireLogin(): MatrixLogin =
        checkNotNull(login) { "no homeserver selected" }

    private fun replaceLogin(newLogin: MatrixLogin) {
        login?.close()
        login = newLogin
    }

    /** Runs [block] with a busy indicator; errors become an inline message. */
    private fun run(busy: LoginBusy, keepBusy: Boolean = false, block: suspend () -> Unit) {
        if (_state.value.busy != LoginBusy.None) return
        _state.update { it.copy(busy = busy, error = null) }
        viewModelScope.launch {
            var failed = false
            try {
                block()
            } catch (e: CoreException) {
                failed = true
                _state.update { it.copy(error = e.userMessage()) }
            } finally {
                if (!keepBusy || failed) _state.update { it.copy(busy = LoginBusy.None) }
            }
        }
    }

    override fun onCleared() {
        platform.endSignIn()
        login?.close()
    }
}
