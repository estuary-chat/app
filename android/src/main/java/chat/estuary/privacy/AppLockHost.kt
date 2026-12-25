package chat.estuary.privacy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import chat.estuary.R
import chat.estuary.resources.*
import kotlinx.coroutines.flow.first
import org.jetbrains.compose.resources.stringResource

/** The activity's [LockPrompt], for turning the app lock on (Settings › Privacy). */
val LocalLockPrompt = staticCompositionLocalOf<LockPrompt?> { null }

/**
 * Shows [content] while the app is unlocked, else the lock screen. Locked, [content] leaves the
 * composition altogether: nothing of it stays on screen (dialogs and sheets are windows of their
 * own), plays, or counts as seen. What it keeps with `rememberSaveable` (where the user was, the
 * open tab, scroll positions) comes back when it is unlocked.
 *
 * Each time the app locks, the prompt comes up by itself once the screen is in front.
 */
@Composable
fun AppLockHost(lock: AppLock, prompt: LockPrompt, content: @Composable () -> Unit) {
    val locked by lock.locked.collectAsState()
    val saved = rememberSaveableStateHolder()
    CompositionLocalProvider(LocalLockPrompt provides prompt, LocalUserCheck provides prompt) {
        if (locked) {
            val error by prompt.error.collectAsState()
            LockScreen(error = error, onUnlock = { prompt.authenticate() })
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            LaunchedEffect(Unit) {
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                if (!lock.isPrompting) prompt.authenticate()
            }
        } else {
            saved.SaveableStateProvider(CONTENT_KEY, content)
        }
    }
}

/** The app's name and a lock, the reason the last attempt failed, and an Unlock button. */
@Composable
private fun LockScreen(error: String?, onUnlock: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(32.dp),
        ) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = colors.primary, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(Res.string.app_lock_locked_title, stringResource(Res.string.app_name)),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(Res.string.app_lock_locked_summary),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (error != null) {
                Spacer(Modifier.height(12.dp))
                Text(error, style = MaterialTheme.typography.bodyMedium, color = colors.error, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(24.dp))
            Button(onClick = onUnlock) { Text(stringResource(Res.string.app_lock_unlock)) }
        }
    }
}

private const val CONTENT_KEY = "app"
