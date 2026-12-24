package io.github.martinzitka.trailog.ui.account

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.martinzitka.trailog.R
import io.github.martinzitka.trailog.remote.SignedOutNotice

/**
 * Server account: sign in to the user's own Trailog server, see who is signed in, sign out.
 * ADR 0033.
 *
 * Two steps when signed out — the server address, then whichever sign-in methods that server
 * offers (`/auth/methods`) — because the buttons to show depend on the server. The identity
 * provider sign-in opens a Custom Tab at the server's own `/oidc/start`, never at a host the app
 * chose; the browser comes back through [BrowserSignInRedirectActivity].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountScreen(
    viewModel: AccountViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** The sync status shown while signed in (ADR 0034); none in tests that do not need it. */
    syncStatus: SyncStatusViewModel? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val password by viewModel.password.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(viewModel) {
        viewModel.openBrowser.collect { url ->
            try {
                CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url))
            } catch (_: ActivityNotFoundException) {
                viewModel.onBrowserUnavailable()
            }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.account_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.account_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (val s = state) {
                AccountUiState.Loading -> Progress(stringResource(R.string.account_loading))

                is AccountUiState.EnterServer -> EnterServer(s, viewModel)

                is AccountUiState.CheckingServer ->
                    Progress(stringResource(R.string.account_checking, s.server.value))

                is AccountUiState.ChooseMethod -> ChooseMethod(s, password, viewModel)

                is AccountUiState.AwaitingBrowser -> if (s.completing) {
                    Progress(stringResource(R.string.account_browser_completing))
                } else {
                    Body(stringResource(R.string.account_browser_waiting))
                    OutlinedButton(onClick = viewModel::cancelBrowserSignIn) {
                        Text(stringResource(R.string.account_cancel))
                    }
                }

                is AccountUiState.SignedIn -> SignedIn(s, viewModel::signOut) {
                    syncStatus?.let { SyncStatusSection(it) }
                }
            }
        }
    }
}

@Composable
private fun EnterServer(state: AccountUiState.EnterServer, viewModel: AccountViewModel) {
    state.notice?.let { Notice(it, viewModel::dismissNotice) }
    Body(stringResource(R.string.account_intro))
    OutlinedTextField(
        value = state.serverInput,
        onValueChange = viewModel::onServerInputChange,
        label = { Text(stringResource(R.string.account_server_label)) },
        placeholder = { Text(stringResource(R.string.account_server_hint)) },
        singleLine = true,
        isError = state.problem != null,
        supportingText = state.problem?.let { problem -> { Text(text(problem.message())) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { viewModel.checkServer() }),
        modifier = Modifier.fillMaxWidth(),
    )
    Button(onClick = viewModel::checkServer, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.account_continue))
    }
}

@Composable
private fun ColumnScope.ChooseMethod(state: AccountUiState.ChooseMethod, password: String, viewModel: AccountViewModel) {
    state.notice?.let { Notice(it, viewModel::dismissNotice) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.account_server_label_value, state.server.value),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = viewModel::changeServer, enabled = !state.signingIn) {
            Text(stringResource(R.string.account_change_server))
        }
    }

    if (state.methods.password) {
        OutlinedTextField(
            value = state.username,
            onValueChange = viewModel::onUsernameChange,
            label = { Text(stringResource(R.string.account_username)) },
            singleLine = true,
            enabled = !state.signingIn,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = viewModel::onPasswordChange,
            label = { Text(stringResource(R.string.account_password)) },
            singleLine = true,
            enabled = !state.signingIn,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { viewModel.signInWithPassword() }),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = viewModel::signInWithPassword,
            enabled = !state.signingIn && state.username.isNotBlank() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(if (state.signingIn) R.string.account_signing_in else R.string.account_sign_in))
        }
    }

    state.methods.oidc?.let { oidc ->
        if (state.methods.password) {
            Text(
                stringResource(R.string.account_or),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }
        OutlinedButton(
            onClick = viewModel::startBrowserSignIn,
            enabled = !state.signingIn,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.account_sign_in_with, oidc.displayName))
        }
    }

    state.error?.let { ErrorText(text(it.message())) }
}

@Composable
private fun SignedIn(state: AccountUiState.SignedIn, onSignOut: () -> Unit, sync: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.account_signed_in_as, state.account.displayName ?: state.account.username),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                stringResource(R.string.account_signed_in_detail, state.account.username, state.server.value),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Body(stringResource(R.string.account_signed_in_note))
    sync()
    OutlinedButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.account_sign_out))
    }
}

// ---- pieces ----------------------------------------------------------------------------------

@Composable
private fun Notice(notice: SignedOutNotice, onDismiss: () -> Unit) {
    val message = when (notice) {
        SignedOutNotice.SessionEnded -> stringResource(R.string.account_notice_session_ended)
        is SignedOutNotice.BrowserSignInFailed -> text(notice.error.message())
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.account_dismiss))
            }
        }
    }
}

@Composable
private fun Progress(label: String) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator()
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Body(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ErrorText(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun text(message: Message): String =
    if (message.arg != null) stringResource(message.res, message.arg) else stringResource(message.res)
