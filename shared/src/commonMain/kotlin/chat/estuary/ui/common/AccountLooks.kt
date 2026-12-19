package chat.estuary.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInspectionMode
import chat.estuary.app.AppServices
import chat.estuary.app.LocalApp
import chat.estuary.core.Account
import chat.estuary.core.CoreState
import chat.estuary.prefs.AccountLook
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Colours an account can have. No greens (WhatsApp's badge is green) and none too close to each
 * other; mid tones, so they read on light and dark backgrounds alike.
 */
val ACCOUNT_COLORS = listOf(
    Color(0xFF1E88E5), // blue
    Color(0xFFF4511E), // orange
    Color(0xFF8E24AA), // purple
    Color(0xFFFFB300), // amber
    Color(0xFFD81B60), // pink
    Color(0xFF00ACC1), // cyan
    Color(0xFF5E35B1), // indigo
    Color(0xFF6D4C41), // brown
)

/**
 * How one account is told apart from the user's other accounts on the same network: its
 * [label] (the user's own, else its name or address) and [color] (the user's choice, else one by
 * its place in the list). [distinguish]: the user has another account on that network, so chats
 * show these.
 */
@Immutable
data class AccountLookInfo(val label: String, val color: Color, val colorIndex: Int, val distinguish: Boolean, val hasOwnLabel: Boolean)

/** The [AccountLookInfo] of each account, by account id. Equal when the looks are. */
@Immutable
data class AccountLooks(private val byId: Map<String, AccountLookInfo>) {
    /** The account's look, whether or not it needs telling apart. */
    fun of(accountId: String?): AccountLookInfo? = accountId?.let(byId::get)

    /** The account's look when the user has another account on its network, else `null`. */
    fun shown(accountId: String?): AccountLookInfo? = of(accountId)?.takeIf { it.distinguish }
}

/** The accounts' looks; empty where there's no app (previews). */
val LocalAccountLooks = staticCompositionLocalOf { AccountLooks(emptyMap()) }

/** Works out every account's look from the [accounts] (in their order) and the user's [chosen] ones. */
fun accountLooks(accounts: List<Account>, chosen: Map<String, AccountLook>): AccountLooks {
    val byNetwork = accounts.groupBy { it.network }
    val looks = accounts.mapIndexed { index, account ->
        val own = chosen[account.id]
        val siblings = byNetwork[account.network].orEmpty()
        // Its name, unless another account on the network has the same one (the same person
        // twice): then its address.
        val name = account.displayName?.takeIf { name -> siblings.count { it.displayName == name } == 1 }
        val colorIndex = own?.color?.takeIf { it in ACCOUNT_COLORS.indices } ?: (index % ACCOUNT_COLORS.size)
        account.id to AccountLookInfo(
            label = own?.label?.takeIf { it.isNotBlank() } ?: name ?: account.userId,
            color = ACCOUNT_COLORS[colorIndex],
            colorIndex = colorIndex,
            distinguish = siblings.size > 1,
            hasOwnLabel = !own?.label.isNullOrBlank(),
        )
    }.toMap()
    return AccountLooks(looks)
}

/**
 * The account's name in account lists and chips: the user's label for it, else its name (its
 * address when another account on the network has the same name).
 */
@Composable
fun accountName(account: Account): String =
    LocalAccountLooks.current.of(account.id)?.label ?: account.displayName ?: account.userId

/** The accounts' looks now, for code outside Compose (notifications). */
fun AppServices.currentAccountLooks(): AccountLooks =
    accountLooks((core.state.value as? CoreState.Running)?.accounts.orEmpty(), prefs.current.accountLooks)

/** The accounts' looks for everything in [content], kept up to date with accounts and preferences. */
@Composable
fun ProvideAccountLooks(content: @Composable () -> Unit) {
    // Previews have no app: no accounts.
    val app = if (LocalInspectionMode.current) null else LocalApp.current
    // A new value of this (static) local recomposes everything under it, the whole app: so a new
    // one only when the looks change, not each time an account's connection does (often).
    val looks by remember(app) {
        if (app == null) {
            MutableStateFlow(AccountLooks(emptyMap()))
        } else {
            combine(
                app.core.state.map { (it as? CoreState.Running)?.accounts.orEmpty() },
                app.prefs.prefs.map { it.accountLooks },
            ) { accounts, chosen -> accountLooks(accounts, chosen) }.distinctUntilChanged()
        }
    }.collectAsState(AccountLooks(emptyMap()))
    CompositionLocalProvider(LocalAccountLooks provides looks, content = content)
}
