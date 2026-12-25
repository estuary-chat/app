package chat.estuary.ui.home

import chat.estuary.resources.*
import chat.estuary.ui.common.AppPopup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.core.Account
import chat.estuary.ui.common.AccountAvatar
import chat.estuary.ui.common.AccountBadge
import chat.estuary.ui.common.accountName
import chat.estuary.ui.common.networkName
import org.jetbrains.compose.resources.stringResource

/** Long press on Chats or Spaces: show only one account's chats (or spaces), or all of them. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountFilterSheet(
    title: String,
    accounts: List<Account>,
    current: String?,
    onDismiss: () -> Unit,
    onPick: (accountId: String?) -> Unit,
) {
    AppPopup(onDismissRequest = onDismiss, scrollable = true) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            ListItem(
                leadingContent = { Icon(Icons.Default.AccountCircle, null, Modifier.size(40.dp)) },
                trailingContent = { if (current == null) Icon(Icons.Default.Check, null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { onPick(null) }.padding(horizontal = 8.dp),
            ) {
                Text(stringResource(Res.string.filter_all_accounts))
            }
            accounts.forEach { account ->
                ListItem(
                    supportingContent = {
                        Text(
                            if (accountName(account) != account.userId) account.userId else networkName(account.network),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingContent = {
                        AccountAvatar(account, size = 40.dp)
                    },
                    trailingContent = { if (current == account.id) Icon(Icons.Default.Check, null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { onPick(account.id) }.padding(horizontal = 8.dp),
                ) {
                    Text(accountName(account), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Above a list showing one account only; tapping it shows all accounts again. */
@Composable
fun AccountFilterChip(account: Account, onClear: () -> Unit, modifier: Modifier = Modifier) {
    InputChip(
        selected = true,
        onClick = onClear,
        label = { Text(accountName(account), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        avatar = { AccountBadge(account, Modifier.size(18.dp)) },
        trailingIcon = { Icon(Icons.Default.Close, stringResource(Res.string.filter_all_accounts), Modifier.size(18.dp)) },
        modifier = modifier,
    )
}
