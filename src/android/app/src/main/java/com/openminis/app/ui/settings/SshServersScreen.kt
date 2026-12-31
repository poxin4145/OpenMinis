package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.ssh.SshAuthType
import com.openminis.app.ssh.SshClient
import com.openminis.app.ssh.SshServerProfile
import com.openminis.app.ssh.SshServerStore
import com.openminis.app.ui.components.MinisButton
import com.openminis.app.ui.components.MinisOutlinedButton
import com.openminis.app.ui.components.MinisTextButton
import com.openminis.app.ui.components.SectionTextField
import com.openminis.app.ui.components.SecretKeyboardOptions
import com.openminis.app.ui.util.bringIntoViewOnFocus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings > SSH Servers: saved servers the agent's `ssh` tool can
 * operate. Profiles are metadata; credentials stay in encrypted
 * storage (see [SshServerStore]).
 */
@Composable
fun SshServersScreen(
    onBack: () -> Unit,
    onServerClick: (String) -> Unit,
    onFreestyleClick: () -> Unit = {},
) {
    val context = LocalContext.current
    val version by SshServerStore.version.collectAsState()
    var servers by remember { mutableStateOf<List<SshServerProfile>>(emptyList()) }

    LaunchedEffect(version) {
        servers = withContext(Dispatchers.IO) { SshServerStore.list(context) }
    }

    SettingsScaffold(
        title = stringResource(R.string.ssh_title),
        onBack = onBack,
        actions = {
            IconButton(onClick = { onServerClick(NEW_SERVER_ID) }) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.ssh_add_server))
            }
        },
    ) {
        SettingsSection(footer = stringResource(R.string.ssh_help)) {
            if (servers.isEmpty()) {
                SettingsRow(
                    title = stringResource(R.string.ssh_empty),
                    showChevron = false,
                    showDivider = false,
                )
            } else {
                servers.forEachIndexed { index, server ->
                    SettingsRow(
                        title = server.name,
                        subtitle = server.displayTarget,
                        onClick = { onServerClick(server.id) },
                        showDivider = index < servers.lastIndex,
                    )
                }
            }
        }
        SettingsSection {
            SettingsCardBlock {
                MinisButton(
                    onClick = { onServerClick(NEW_SERVER_ID) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.ssh_add_server))
                }
                Spacer(Modifier.height(12.dp))
                MinisOutlinedButton(
                    onClick = onFreestyleClick,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.freestyle_connect_entry))
                }
            }
        }
    }
}

const val NEW_SERVER_ID = "new"

@Composable
fun SshServerDetailScreen(
    serverId: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isNew = serverId == NEW_SERVER_ID

    var profileId by remember { mutableStateOf(if (isNew) "" else serverId) }
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("22") }
    var username by remember { mutableStateOf("") }
    var authType by remember { mutableStateOf(SshAuthType.PASSWORD) }
    var password by remember { mutableStateOf("") }
    var privateKey by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var secretVisible by remember { mutableStateOf(false) }
    var hasSavedCredential by remember { mutableStateOf(false) }
    var hostKeyFingerprint by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(serverId) {
        if (!isNew) {
            val loaded = withContext(Dispatchers.IO) {
                val profile = SshServerStore.get(context, serverId)
                profile to (profile?.let { SshServerStore.hasCredential(context, it) } ?: false)
            }
            loaded.first?.let { profile ->
                profileId = profile.id
                name = profile.name
                host = profile.host
                port = profile.port.toString()
                username = profile.username
                authType = profile.authType
                hostKeyFingerprint = profile.hostKeyFingerprint
            }
            hasSavedCredential = loaded.second
        }
    }

    val requiredFieldsMessage = stringResource(R.string.ssh_required_fields)
    val testOkTemplate = stringResource(R.string.ssh_test_ok)
    val testFailedTemplate = stringResource(R.string.ssh_test_failed)
    val saveFirstHint = stringResource(R.string.ssh_save_first_hint)

    fun currentProfile(): SshServerProfile? {
        if (name.isBlank() || host.isBlank() || username.isBlank()) return null
        val base = if (profileId.isEmpty()) {
            SshServerProfile(
                name = name.trim(), host = host.trim(),
                port = port.toIntOrNull()?.coerceIn(1, 65535) ?: 22,
                username = username.trim(), authType = authType,
            )
        } else {
            SshServerProfile(
                id = profileId,
                name = name.trim(), host = host.trim(),
                port = port.toIntOrNull()?.coerceIn(1, 65535) ?: 22,
                username = username.trim(), authType = authType,
                hostKeyFingerprint = hostKeyFingerprint,
            )
        }
        return base
    }

    SettingsScaffold(
        title = stringResource(if (isNew) R.string.ssh_add_server else R.string.ssh_edit_server),
        onBack = onBack,
    ) {
        SettingsSection {
            SettingsCardBlock {
                Column {
                    FieldLabel(stringResource(R.string.ssh_name_label))
                    SectionTextField(
                        value = name, onValueChange = { name = it },
                        placeholder = stringResource(R.string.ssh_name_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                    Spacer(Modifier.height(12.dp))
                    FieldLabel(stringResource(R.string.ssh_host_label))
                    SectionTextField(
                        value = host, onValueChange = { host = it },
                        placeholder = stringResource(R.string.ssh_host_placeholder),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                    Spacer(Modifier.height(12.dp))
                    Row {
                        Column(Modifier.weight(1f)) {
                            FieldLabel(stringResource(R.string.ssh_port_label))
                            SectionTextField(
                                value = port,
                                onValueChange = { port = it.filter { c -> c.isDigit() }.take(5) },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth(),
                                fieldModifier = Modifier.bringIntoViewOnFocus(),
                            )
                        }
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(2f)) {
                            FieldLabel(stringResource(R.string.ssh_username_label))
                            SectionTextField(
                                value = username, onValueChange = { username = it },
                                modifier = Modifier.fillMaxWidth(),
                                fieldModifier = Modifier.bringIntoViewOnFocus(),
                            )
                        }
                    }
                }
            }
        }

        SettingsSection(header = stringResource(R.string.ssh_auth_label)) {
            SettingsChoiceRow(
                title = stringResource(R.string.ssh_auth_password),
                selected = authType == SshAuthType.PASSWORD,
                onSelect = { authType = SshAuthType.PASSWORD },
            )
            SettingsChoiceRow(
                title = stringResource(R.string.ssh_auth_private_key),
                selected = authType == SshAuthType.PRIVATE_KEY,
                onSelect = { authType = SshAuthType.PRIVATE_KEY },
                showDivider = false,
            )
        }

        SettingsSection {
            SettingsCardBlock {
                Column {
                    if (authType == SshAuthType.PASSWORD) {
                        FieldLabel(stringResource(R.string.ssh_password_label))
                        SectionTextField(
                            value = password, onValueChange = { password = it },
                            keyboardOptions = SecretKeyboardOptions,
                            visualTransformation = if (secretVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(onClick = { secretVisible = !secretVisible }) {
                                    Icon(
                                        if (secretVisible) Icons.Filled.VisibilityOff
                                        else Icons.Filled.Visibility,
                                        contentDescription = null,
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            fieldModifier = Modifier.bringIntoViewOnFocus(),
                        )
                    } else {
                        FieldLabel(stringResource(R.string.ssh_private_key_label))
                        SectionTextField(
                            value = privateKey, onValueChange = { privateKey = it },
                            placeholder = stringResource(R.string.ssh_private_key_placeholder),
                            singleLine = false,
                            keyboardOptions = SecretKeyboardOptions,
                            visualTransformation = if (secretVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(onClick = { secretVisible = !secretVisible }) {
                                    Icon(
                                        if (secretVisible) Icons.Filled.VisibilityOff
                                        else Icons.Filled.Visibility,
                                        contentDescription = null,
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            fieldModifier = Modifier.bringIntoViewOnFocus(),
                        )
                        Spacer(Modifier.height(12.dp))
                        FieldLabel(stringResource(R.string.ssh_passphrase_label))
                        SectionTextField(
                            value = passphrase, onValueChange = { passphrase = it },
                            keyboardOptions = SecretKeyboardOptions,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                            fieldModifier = Modifier.bringIntoViewOnFocus(),
                        )
                    }
                    if (hasSavedCredential) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.ssh_credential_saved_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        if (!isNew) {
            SettingsSection(header = stringResource(R.string.ssh_host_key_label)) {
                SettingsRow(
                    title = hostKeyFingerprint ?: stringResource(R.string.ssh_host_key_none),
                    showChevron = false,
                    showDivider = hostKeyFingerprint != null,
                )
                if (hostKeyFingerprint != null) {
                    SettingsRow(
                        title = stringResource(R.string.ssh_host_key_clear),
                        titleColor = MaterialTheme.colorScheme.error,
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    SshServerStore.setHostKeyFingerprint(context, profileId, null)
                                }
                                hostKeyFingerprint = null
                            }
                        },
                        showChevron = false,
                        showDivider = false,
                    )
                }
            }
        }

        SettingsSection {
            SettingsCardBlock {
                Column {
                    MinisButton(
                        onClick = {
                            val profile = currentProfile()
                            if (profile == null) {
                                statusIsError = true
                                statusMessage = requiredFieldsMessage
                                return@MinisButton
                            }
                            busy = true
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    // Blank credential fields keep what is saved;
                                    // typed values replace it.
                                    val typedCredential = password.isNotEmpty() ||
                                        privateKey.isNotEmpty() || passphrase.isNotEmpty()
                                    SshServerStore.save(
                                        context, profile,
                                        updateCredentials = typedCredential || !hasSavedCredential,
                                        password = password.ifEmpty { null },
                                        privateKey = privateKey.ifEmpty { null },
                                        passphrase = passphrase.ifEmpty { null },
                                    )
                                }
                                profileId = profile.id
                                if (password.isNotEmpty() || privateKey.isNotEmpty()) {
                                    hasSavedCredential = true
                                }
                                password = ""; privateKey = ""; passphrase = ""
                                busy = false
                                onBack()
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.common_save))
                    }
                    Spacer(Modifier.height(12.dp))
                    MinisOutlinedButton(
                        onClick = {
                            if (profileId.isEmpty()) {
                                statusIsError = true
                                statusMessage = saveFirstHint
                                return@MinisOutlinedButton
                            }
                            busy = true
                            statusMessage = null
                            scope.launch {
                                try {
                                    val profile = withContext(Dispatchers.IO) {
                                        SshServerStore.get(context, profileId)
                                    } ?: throw IllegalStateException("server not saved")
                                    val fingerprint = SshClient.testConnection(context, profile)
                                    hostKeyFingerprint = fingerprint.ifEmpty { hostKeyFingerprint }
                                    statusIsError = false
                                    statusMessage = testOkTemplate.format(fingerprint)
                                } catch (e: Exception) {
                                    statusIsError = true
                                    statusMessage = testFailedTemplate.format(
                                        e.message ?: e.javaClass.simpleName,
                                    )
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.ssh_test_connection))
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
                    if (!isNew) {
                        Spacer(Modifier.height(12.dp))
                        MinisTextButton(
                            onClick = { showDeleteConfirm = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                stringResource(R.string.ssh_delete_server),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.ssh_delete_confirm_title)) },
            text = { Text(stringResource(R.string.ssh_delete_confirm_body)) },
            confirmButton = {
                MinisTextButton(onClick = {
                    showDeleteConfirm = false
                    scope.launch {
                        withContext(Dispatchers.IO) { SshServerStore.delete(context, profileId) }
                        onBack()
                    }
                }) {
                    Text(
                        stringResource(R.string.common_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                MinisTextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
internal fun FieldLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
}
