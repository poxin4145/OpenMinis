package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.github.GitHubApi
import com.openminis.app.github.GitHubOAuth
import com.openminis.app.github.GitHubStore
import com.openminis.app.ui.components.MinisButton
import com.openminis.app.ui.components.MinisOutlinedButton
import com.openminis.app.ui.components.MinisTextButton
import com.openminis.app.ui.components.SectionTextField
import com.openminis.app.ui.components.SecretKeyboardOptions
import com.openminis.app.ui.components.openExternalUrl
import com.openminis.app.ui.util.bringIntoViewOnFocus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings > GitHub: connect a Personal Access Token so the agent's
 * `github` tool can work with the user's repositories. The token is
 * verified against GET /user before it is saved, and stored encrypted
 * via [GitHubStore].
 */
@Composable
fun GitHubSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version by GitHubStore.version.collectAsState()

    var connectedLogin by remember { mutableStateOf<String?>(null) }
    var hasToken by remember { mutableStateOf(false) }
    var tokenInput by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var showDisconnectConfirm by remember { mutableStateOf(false) }
    var clientIdInput by remember { mutableStateOf("") }
    var oauthUserCode by remember { mutableStateOf<String?>(null) }
    var oauthVerificationUri by remember { mutableStateOf<String?>(null) }
    var oauthJob by remember { mutableStateOf<Job?>(null) }

    // Encrypted prefs do disk + crypto work on first open: keep off main.
    LaunchedEffect(version) {
        val (login, configured) = withContext(Dispatchers.IO) {
            GitHubStore.login(context) to GitHubStore.isConfigured(context)
        }
        connectedLogin = login
        hasToken = configured
        if (clientIdInput.isEmpty()) {
            clientIdInput = withContext(Dispatchers.IO) { GitHubStore.clientId(context) } ?: ""
        }
    }

    val connectedOkTemplate = stringResource(R.string.github_connected_ok)
    val verifyFailedTemplate = stringResource(R.string.github_verify_failed)
    val oauthFailedTemplate = stringResource(R.string.github_oauth_failed)

    SettingsScaffold(title = stringResource(R.string.github_title), onBack = onBack) {
        SettingsSection(
            header = stringResource(R.string.github_title),
            footer = stringResource(R.string.github_help),
        ) {
            SettingsRow(
                title = when {
                    hasToken && connectedLogin != null ->
                        stringResource(R.string.github_status_connected, connectedLogin!!)
                    hasToken -> stringResource(R.string.github_status_connected, "GitHub")
                    else -> stringResource(R.string.github_status_not_connected)
                },
                subtitle = stringResource(R.string.github_subtitle),
                showChevron = false,
                showDivider = false,
            )
        }


        SettingsSection(
            header = stringResource(R.string.github_oauth_label),
            footer = stringResource(R.string.github_oauth_help),
        ) {
            SettingsCardBlock {
                Column {
                    SectionTextField(
                        value = clientIdInput,
                        onValueChange = { clientIdInput = it },
                        placeholder = stringResource(R.string.github_oauth_client_id_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                    Spacer(Modifier.height(12.dp))
                    if (oauthUserCode == null) {
                        MinisButton(
                            onClick = {
                                val clientId = clientIdInput.trim()
                                if (clientId.isEmpty() || busy) return@MinisButton
                                busy = true
                                statusMessage = null
                                oauthJob = scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            GitHubStore.saveClientId(context, clientId)
                                        }
                                        val device = GitHubOAuth.requestDeviceCode(clientId)
                                        oauthUserCode = device.userCode
                                        oauthVerificationUri = device.verificationUri
                                        val token = GitHubOAuth.pollForToken(clientId, device)
                                        val login = GitHubApi.verifyToken(context, token)
                                        withContext(Dispatchers.IO) {
                                            GitHubStore.save(context, token, login)
                                        }
                                        statusIsError = false
                                        statusMessage = connectedOkTemplate.format(login)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        statusIsError = true
                                        statusMessage = oauthFailedTemplate.format(
                                            e.message ?: e.javaClass.simpleName,
                                        )
                                    } finally {
                                        oauthUserCode = null
                                        oauthVerificationUri = null
                                        oauthJob = null
                                        busy = false
                                    }
                                }
                            },
                            enabled = clientIdInput.isNotBlank() && !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.github_oauth_sign_in))
                        }
                        Spacer(Modifier.height(12.dp))
                        MinisOutlinedButton(
                            onClick = { openExternalUrl(context, GitHubOAuth.CREATE_APP_URL) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.github_oauth_create_app))
                        }
                    } else {
                        Text(
                            oauthUserCode!!,
                            style = MaterialTheme.typography.headlineMedium,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.github_oauth_waiting),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        MinisButton(
                            onClick = {
                                oauthVerificationUri?.let { openExternalUrl(context, it) }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.github_oauth_open_github))
                        }
                        Spacer(Modifier.height(12.dp))
                        MinisTextButton(
                            onClick = { oauthJob?.cancel() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.github_oauth_cancel))
                        }
                    }
                }
            }
        }

        SettingsSection(header = stringResource(R.string.github_pat_label)) {
            SettingsCardBlock {
                Column {
                    SectionTextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        placeholder = stringResource(R.string.github_token_placeholder),
                        keyboardOptions = SecretKeyboardOptions,
                        visualTransformation = if (tokenVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { tokenVisible = !tokenVisible }) {
                                Icon(
                                    if (tokenVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = null,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                    Spacer(Modifier.height(12.dp))
                    MinisButton(
                        onClick = {
                            val token = tokenInput.trim()
                            if (token.isEmpty() || busy) return@MinisButton
                            busy = true
                            statusMessage = null
                            scope.launch {
                                try {
                                    val login = GitHubApi.verifyToken(context, token)
                                    withContext(Dispatchers.IO) {
                                        GitHubStore.save(context, token, login)
                                    }
                                    tokenInput = ""
                                    statusIsError = false
                                    statusMessage = connectedOkTemplate.format(login)
                                } catch (e: Exception) {
                                    statusIsError = true
                                    statusMessage = verifyFailedTemplate.format(
                                        e.message ?: e.javaClass.simpleName,
                                    )
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = tokenInput.isNotBlank() && !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.github_connect))
                    }
                    statusMessage?.let { message ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            message,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (statusIsError) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                }
            }
        }

        SettingsSection {
            SettingsCardBlock {
                Column {
                    MinisOutlinedButton(
                        onClick = {
                            openExternalUrl(
                                context,
                                "https://github.com/settings/personal-access-tokens/new",
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.github_create_token))
                    }
                    if (hasToken) {
                        Spacer(Modifier.height(12.dp))
                        MinisTextButton(
                            onClick = { showDisconnectConfirm = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                stringResource(R.string.github_disconnect),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showDisconnectConfirm) {
        AlertDialog(
            onDismissRequest = { showDisconnectConfirm = false },
            title = { Text(stringResource(R.string.github_disconnect_confirm_title)) },
            text = { Text(stringResource(R.string.github_disconnect_confirm_body)) },
            confirmButton = {
                MinisTextButton(onClick = {
                    showDisconnectConfirm = false
                    scope.launch(Dispatchers.IO) { GitHubStore.clear(context) }
                    statusMessage = null
                }) {
                    Text(
                        stringResource(R.string.github_disconnect),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                MinisTextButton(onClick = { showDisconnectConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
