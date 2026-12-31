package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.openminis.app.ssh.FreestyleConnect
import com.openminis.app.ui.components.MinisButton
import com.openminis.app.ui.components.SectionTextField
import com.openminis.app.ui.components.SecretKeyboardOptions
import com.openminis.app.ui.util.bringIntoViewOnFocus
import kotlinx.coroutines.launch

private enum class FreestyleUserMode { DEFAULT, ROOT, CUSTOM }

/**
 * Settings > SSH Servers > Connect a Freestyle VM: paste an account
 * API key and a VM id (or the whole `npx freestyle@latest vm ssh ...`
 * command) and the app mints a scoped identity token and saves it as
 * a normal SSH server profile. The API key itself is never stored.
 */
@Composable
fun FreestyleConnectScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var apiKey by remember { mutableStateOf("") }
    var apiKeyVisible by remember { mutableStateOf(false) }
    var vmInput by remember { mutableStateOf("") }
    var userMode by remember { mutableStateOf(FreestyleUserMode.DEFAULT) }
    var customUser by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    val requiredMessage = stringResource(R.string.freestyle_required)
    val successNewTemplate = stringResource(R.string.freestyle_success_new)
    val successUpdatedTemplate = stringResource(R.string.freestyle_success_updated)
    val vmStateTemplate = stringResource(R.string.freestyle_vm_state)
    val errorTemplates = mapOf(
        FreestyleConnect.Step.VERIFY_VM to stringResource(R.string.freestyle_error_verify),
        FreestyleConnect.Step.CREATE_IDENTITY to stringResource(R.string.freestyle_error_identity),
        FreestyleConnect.Step.GRANT to stringResource(R.string.freestyle_error_grant),
        FreestyleConnect.Step.CREATE_TOKEN to stringResource(R.string.freestyle_error_token),
        FreestyleConnect.Step.SAVE_PROFILE to stringResource(R.string.freestyle_error_save),
    )

    SettingsScaffold(
        title = stringResource(R.string.freestyle_title),
        onBack = onBack,
    ) {
        SettingsSection(footer = stringResource(R.string.freestyle_help)) {
            SettingsCardBlock {
                Column {
                    FieldLabel(stringResource(R.string.freestyle_api_key_label))
                    SectionTextField(
                        value = apiKey, onValueChange = { apiKey = it },
                        placeholder = stringResource(R.string.freestyle_api_key_placeholder),
                        singleLine = false,
                        keyboardOptions = SecretKeyboardOptions,
                        visualTransformation = if (apiKeyVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                                Icon(
                                    if (apiKeyVisible) Icons.Filled.VisibilityOff
                                    else Icons.Filled.Visibility,
                                    contentDescription = null,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                    Spacer(Modifier.height(12.dp))
                    FieldLabel(stringResource(R.string.freestyle_vm_label))
                    SectionTextField(
                        value = vmInput, onValueChange = { vmInput = it },
                        placeholder = stringResource(R.string.freestyle_vm_placeholder),
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth(),
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                    Spacer(Modifier.height(12.dp))
                    FieldLabel(stringResource(R.string.ssh_name_label))
                    SectionTextField(
                        value = name, onValueChange = { name = it },
                        placeholder = stringResource(R.string.freestyle_name_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                }
            }
        }

        SettingsSection(header = stringResource(R.string.freestyle_linux_user_label)) {
            SettingsChoiceRow(
                title = stringResource(R.string.freestyle_user_default),
                selected = userMode == FreestyleUserMode.DEFAULT,
                onSelect = { userMode = FreestyleUserMode.DEFAULT },
            )
            SettingsChoiceRow(
                title = stringResource(R.string.freestyle_user_root),
                selected = userMode == FreestyleUserMode.ROOT,
                onSelect = { userMode = FreestyleUserMode.ROOT },
            )
            SettingsChoiceRow(
                title = stringResource(R.string.freestyle_user_custom),
                selected = userMode == FreestyleUserMode.CUSTOM,
                onSelect = { userMode = FreestyleUserMode.CUSTOM },
                showDivider = userMode == FreestyleUserMode.CUSTOM,
            )
            if (userMode == FreestyleUserMode.CUSTOM) {
                SettingsCardBlock {
                    SectionTextField(
                        value = customUser, onValueChange = { customUser = it },
                        placeholder = stringResource(R.string.freestyle_user_custom_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                        fieldModifier = Modifier.bringIntoViewOnFocus(),
                    )
                }
            }
        }

        SettingsSection(footer = stringResource(R.string.freestyle_after_help)) {
            SettingsCardBlock {
                Column {
                    MinisButton(
                        onClick = {
                            if (apiKey.isBlank() || vmInput.isBlank() ||
                                (userMode == FreestyleUserMode.CUSTOM && customUser.isBlank())
                            ) {
                                statusIsError = true
                                statusMessage = requiredMessage
                                return@MinisButton
                            }
                            busy = true
                            statusMessage = null
                            val linuxUser = when (userMode) {
                                FreestyleUserMode.DEFAULT -> ""
                                FreestyleUserMode.ROOT -> "root"
                                FreestyleUserMode.CUSTOM -> customUser
                            }
                            scope.launch {
                                try {
                                    val result = FreestyleConnect.connect(
                                        context = context,
                                        apiKeyRaw = apiKey,
                                        vmSelectorRaw = vmInput,
                                        linuxUserRaw = linuxUser,
                                        nameRaw = name,
                                    )
                                    // The API key has done its job; drop it.
                                    apiKey = ""
                                    statusIsError = false
                                    val base = if (result.updatedExisting) {
                                        successUpdatedTemplate.format(result.profile.name)
                                    } else {
                                        successNewTemplate.format(result.profile.name)
                                    }
                                    statusMessage = if (result.vmState != null) {
                                        base + " " + vmStateTemplate.format(result.vmState)
                                    } else {
                                        base
                                    }
                                } catch (e: FreestyleConnect.FreestyleException) {
                                    statusIsError = true
                                    statusMessage = errorTemplates[e.step]?.format(e.detail)
                                        ?: e.detail
                                } catch (e: Exception) {
                                    statusIsError = true
                                    statusMessage = e.message ?: e.javaClass.simpleName
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            stringResource(
                                if (busy) R.string.freestyle_connecting
                                else R.string.freestyle_connect_button,
                            ),
                        )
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
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
}
