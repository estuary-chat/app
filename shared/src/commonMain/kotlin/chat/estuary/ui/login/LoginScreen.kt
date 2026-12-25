package chat.estuary.ui.login

import chat.estuary.app.LocalApp
import chat.estuary.ui.common.PasswordField
import chat.estuary.ui.common.AppBackHandler
import androidx.compose.runtime.getValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilledTonalButton
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.estuary.core.NetworkKind
import chat.estuary.resources.*
import chat.estuary.ui.common.AuthScaffold
import chat.estuary.ui.common.coreViewModel
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * Matrix sign-in. [onBack] leaves the screen from its first step (null: nowhere to go back to);
 * [onSignedIn] runs once the account has been added; [onQrLogin] (when given) offers signing in
 * with a QR code from another session instead.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    onSignedIn: () -> Unit = {},
    onQrLogin: (() -> Unit)? = null,
) {
    val app = LocalApp.current
    val platform = app.platform
    val viewModel = coreViewModel { LoginViewModel(it, platform, app) }
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is LoginEvent.OpenBrowser -> if (!platform.openSignInPage(event.url)) viewModel.onBrowserUnavailable(event.url)
                LoginEvent.SignedIn -> onSignedIn()
            }
        }
    }
    val goBack = { if (!viewModel.back()) onBack?.invoke() }
    // From the first step, system back belongs to the navigation (predictive back animation).
    AppBackHandler(enabled = state.step != LoginStep.Server) { viewModel.back() }

    val homeserver = state.homeserver
    val signingIn = state.step == LoginStep.SignIn && homeserver != null
    AuthScaffold(
        network = NetworkKind.MATRIX,
        title = if (signingIn) {
            stringResource(Res.string.login_sign_in_title, hostOf(homeserver.url) ?: homeserver.url)
        } else {
            stringResource(Res.string.login_title)
        },
        subtitle = if (signingIn) homeserver.url else stringResource(Res.string.login_server_subtitle),
        onBack = if (state.step != LoginStep.Server || onBack != null) goBack else null,
        modifier = modifier,
    ) {
        AnimatedContent(targetState = state.step, label = "login-step") { step ->
            when (step) {
                LoginStep.Server -> ServerStep(state, viewModel, onQrLogin)
                LoginStep.SignIn -> SignInStep(state, viewModel)
            }
        }
        state.error?.let { error ->
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ServerStep(state: LoginUiState, viewModel: LoginViewModel, onQrLogin: (() -> Unit)?) {
    val busy = state.busy == LoginBusy.CheckingServer
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        OutlinedTextField(
            value = state.server,
            onValueChange = viewModel::onServerChange,
            label = { Text(stringResource(Res.string.login_server_label)) },
            supportingText = { Text(stringResource(Res.string.login_server_hint)) },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { viewModel.checkServer() }),
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SUGGESTED_SERVERS.forEach { server ->
                SuggestionChip(onClick = { viewModel.useServer(server) }, label = { Text(server) }, enabled = !busy)
            }
        }
        BusyButton(
            text = stringResource(Res.string.action_continue),
            busy = busy,
            enabled = state.server.isNotBlank(),
            onClick = viewModel::checkServer,
        )
        if (onQrLogin != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HorizontalDivider(Modifier.weight(1f))
                Text(
                    stringResource(Res.string.login_or),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
                HorizontalDivider(Modifier.weight(1f))
            }
            // The code names the server, so nothing needs typing first.
            OutlinedButton(onClick = onQrLogin, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Icon(painterResource(Res.drawable.ic_qr_scan), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(Res.string.matrix_qr_sign_in))
            }
        }
    }
}

@Composable
private fun SignInStep(state: LoginUiState, viewModel: LoginViewModel) {
    val homeserver = state.homeserver ?: return
    val idle = state.busy == LoginBusy.None
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {

        if (homeserver.supportsOauth) {
            if (state.busy == LoginBusy.WaitingForBrowser) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(12.dp))
                        Text(stringResource(Res.string.login_waiting_for_browser))
                    }
                    // No browser could be opened: the link, to open in one by hand.
                    state.signInUrl?.let { url ->
                        val platform = LocalApp.current.platform
                        Text(
                            stringResource(Res.string.login_no_browser),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SelectionContainer {
                            Text(url, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
                        }
                        FilledTonalButton(onClick = { platform.copyText(url) }) {
                            Text(stringResource(Res.string.login_copy_link))
                        }
                    }
                    Row {
                        TextButton(onClick = viewModel::signInWithBrowser) {
                            Text(stringResource(Res.string.login_open_browser_again))
                        }
                        TextButton(onClick = viewModel::cancelBrowser) {
                            Text(stringResource(Res.string.action_cancel))
                        }
                    }
                }
            } else {
                BusyButton(
                    text = stringResource(Res.string.login_continue_in_browser),
                    busy = false,
                    enabled = idle,
                    onClick = viewModel::signInWithBrowser,
                )
                Text(
                    stringResource(Res.string.login_browser_explainer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (homeserver.supportsOauth && homeserver.supportsPassword) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HorizontalDivider(Modifier.weight(1f))
                Text(
                    stringResource(Res.string.login_or),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
                HorizontalDivider(Modifier.weight(1f))
            }
        }

        if (homeserver.supportsPassword) {
            PasswordForm(state, viewModel, enabled = idle || state.busy == LoginBusy.SigningIn)
        }
    }
}

@Composable
private fun PasswordForm(state: LoginUiState, viewModel: LoginViewModel, enabled: Boolean) {
    val signingIn = state.busy == LoginBusy.SigningIn
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = state.username,
            onValueChange = viewModel::onUsernameChange,
            label = { Text(stringResource(Res.string.login_username)) },
            singleLine = true,
            enabled = enabled && !signingIn,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        PasswordField(
            value = state.password,
            onValueChange = viewModel::onPasswordChange,
            label = stringResource(Res.string.login_password),
            leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null) },
            enabled = enabled && !signingIn,
            onDone = { viewModel.signInWithPassword() },
            modifier = Modifier.fillMaxWidth(),
        )
        BusyButton(
            text = stringResource(Res.string.login_sign_in),
            busy = signingIn,
            enabled = enabled && state.username.isNotBlank() && state.password.isNotEmpty(),
            onClick = viewModel::signInWithPassword,
            outlined = state.homeserver?.supportsOauth == true,
        )
    }
}

@Composable
private fun BusyButton(
    text: String,
    busy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    outlined: Boolean = false,
) {
    val content: @Composable () -> Unit = {
        if (busy) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        } else {
            Text(text)
        }
    }
    val modifier = Modifier.fillMaxWidth().height(52.dp)
    if (outlined) {
        OutlinedButton(onClick = onClick, enabled = enabled && !busy, modifier = modifier) { content() }
    } else {
        Button(onClick = onClick, enabled = enabled && !busy, modifier = modifier) { content() }
    }
}

/** The host of [url] ("matrix.org" of "https://matrix.org:443/"), if it has one. */
internal fun hostOf(url: String): String? =
    url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        .substringAfterLast('@').substringBefore(':').ifEmpty { null }
