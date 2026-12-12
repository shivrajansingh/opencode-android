package ai.opencode.feature.settings

import ai.opencode.core.R as CoreR
import ai.opencode.core.motion.MotionPresence
import ai.opencode.core.ui.AlertTextFields
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeErrorText
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.feature.voice.SpeechServer
import ai.opencode.feature.voice.SpeechVoice
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/** Settings › Voice › Speech Servers: every saved server, the one calls use, and adding or editing one. */
@Composable
internal fun SpeechServersPage(store: SettingsStore) {
    val voice = rememberVoiceStore(store)
    val state = rememberVoiceState(voice)
    var draft by remember { mutableStateOf<Draft?>(null) }
    var removing by remember { mutableStateOf<SpeechServer?>(null) }
    val servers = state.speechServers

    val footer = stringResource(R.string.settings_voice_speech_servers_footer)
    val addLabel = stringResource(R.string.settings_voice_speech_servers_add)

    SettingsPageScaffold(title = stringResource(R.string.settings_voice_speech_servers_title), store = store) {
        settingsSection(key = "servers", footer = footerText(footer)) {
            servers.forEachIndexed { index, server ->
                if (index > 0) SettingsDivider()
                SpeechServerRow(
                    server = server,
                    isSelected = server.id == state.speechServer?.id,
                    onSelect = { voice.send(VoiceSettingsFeature.Action.SpeechServerSelected(server.id)) },
                    onEdit = { draft = Draft(server.id, server.name, server.address) },
                )
            }
            if (servers.isNotEmpty()) SettingsDivider()
            SettingsButtonRow(addLabel, onClick = { draft = Draft(null, "", "") }, symbol = SFSymbol.Plus)
        }
    }

    draft?.let { editing ->
        SpeechServerDialog(
            draft = editing,
            canRemove = editing.id != null,
            onDismiss = { draft = null },
            onSave = { name, address ->
                draft = null
                voice.send(VoiceSettingsFeature.Action.SpeechServerSaved(editing.id, name, address))
            },
            onRemove = {
                draft = null
                editing.id?.let { id -> removing = servers.firstOrNull { it.id == id } }
            },
        )
    }

    removing?.let { server ->
        OpenCodeAlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.settings_voice_speech_servers_remove_title, server.title)) },
            text = { Text(stringResource(R.string.settings_voice_speech_servers_remove_message)) },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    voice.send(VoiceSettingsFeature.Action.SpeechServerRemoved(server.id))
                }) { Text(stringResource(R.string.settings_voice_speech_servers_remove), color = OpenCodeTheme.colors.destructive) }
            },
            dismissButton = {
                TextButton(onClick = { removing = null }) { Text(stringResource(CoreR.string.common_cancel)) }
            },
        )
    }
}

private data class Draft(val id: String?, val name: String, val address: String)

@Composable
private fun SpeechServerRow(
    server: SpeechServer,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
) {
    val editLabel = stringResource(R.string.settings_voice_speech_servers_edit_description, server.title)
    Row(verticalAlignment = Alignment.CenterVertically) {
        SettingsRowFrame(
            Modifier.weight(1f).semantics(mergeDescendants = true) { selected = isSelected },
            onClick = onSelect,
            role = Role.RadioButton,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(server.title, style = SettingsText.title, color = OpenCodeTheme.colors.text)
                Text(server.baseURL, style = SettingsText.summary, color = OpenCodeTheme.colors.secondaryText)
            }
            Box(Modifier.size(20.dp)) {
                MotionPresence(isOpen = isSelected) {
                    OpenCodeIcon(SFSymbol.Checkmark, contentDescription = null, size = 20.dp, tint = OpenCodeTheme.colors.selection)
                }
            }
        }
        Box(
            Modifier
                .padding(end = 8.dp)
                .clickable(role = Role.Button, onClick = onEdit)
                .openCodeTapTarget()
                .semantics { contentDescription = editLabel },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(OpenCodeTheme.colors.text.copy(alpha = 0.06f)),
                contentAlignment = Alignment.Center,
            ) {
                OpenCodeIcon(SFSymbol.Pencil, contentDescription = null, size = 15.dp, tint = OpenCodeTheme.colors.secondaryText)
            }
        }
    }
}

@Composable
private fun SpeechServerDialog(
    draft: Draft,
    canRemove: Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, address: String) -> Unit,
    onRemove: () -> Unit,
) {
    var name by remember { mutableStateOf(draft.name) }
    var address by remember { mutableStateOf(draft.address) }
    val isNew = draft.id == null
    OpenCodeAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (isNew) R.string.settings_voice_speech_servers_add_title else R.string.settings_voice_speech_servers_edit_title,
                ),
            )
        },
        text = {
            Column {
                OpenCodeTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = stringResource(R.string.settings_voice_speech_servers_name_placeholder),
                    label = stringResource(R.string.settings_voice_speech_servers_name),
                    trailingIcon = AlertTextFields.clearButton(name) { name = "" },
                    singleLine = true,
                    textStyle = SettingsText.title,
                    modifier = Modifier.fillMaxWidth(),
                )
                OpenCodeTextField(
                    value = address,
                    onValueChange = { address = it },
                    placeholder = stringResource(R.string.settings_voice_speech_servers_address_placeholder),
                    label = stringResource(R.string.settings_voice_speech_servers_address),
                    trailingIcon = AlertTextFields.clearButton(address) { address = "" },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    textStyle = SettingsText.title,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name, address) }, enabled = address.trim().isNotEmpty()) {
                Text(stringResource(ai.opencode.core.R.string.common_save))
            }
        },
        dismissButton = {
            if (canRemove) {
                TextButton(onClick = onRemove) {
                    Text(stringResource(R.string.settings_voice_speech_servers_remove), color = OpenCodeTheme.colors.destructive)
                }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(CoreR.string.common_cancel)) }
            }
        },
    )
}

/** Settings › Voice › Voice: the chosen speech server's voices, each with a spoken preview. */
@Composable
internal fun SpeechVoicesPage(store: SettingsStore) {
    val voice = rememberVoiceStore(store)
    val state = rememberVoiceState(voice)
    LaunchedEffect(voice) { voice.send(VoiceSettingsFeature.Action.SpeechVoicesShown) }
    DisposableEffect(voice) { onDispose { voice.send(VoiceSettingsFeature.Action.VoicePickerDisappeared) } }
    val server = state.speechServer
    val listed = state.speechVoiceList
    val needServerLabel = stringResource(R.string.settings_voice_voices_need_server)
    val loadingLabel = stringResource(R.string.settings_voice_voices_loading)
    val emptyLabel = stringResource(R.string.settings_voice_voices_empty)
    val retryLabel = stringResource(R.string.settings_voice_voices_retry)

    SettingsPageScaffold(title = stringResource(R.string.settings_voice_call_voice), store = store) {
        if (server == null) {
            settingsSection(key = "no-server") {
                SettingsRowFrame {
                    OpenCodeErrorText(needServerLabel)
                }
            }
            return@SettingsPageScaffold
        }
        state.previewError?.let { error ->
            settingsSection(key = "error") {
                SettingsRowFrame {
                    OpenCodeIcon(SFSymbol.ExclamationmarkCircleFill, contentDescription = null, size = 18.dp, tint = OpenCodeTheme.colors.danger)
                    OpenCodeErrorText(error, style = OpenCodeTextStyles.subheadline)
                }
            }
        }
        val voices = listed?.voices.orEmpty()
        when {
            listed == null || (state.isLoadingSpeechVoices && voices.isEmpty()) ->
                settingsSection(key = "loading") {
                    SettingsRowFrame { Text(loadingLabel, style = SettingsText.title, color = OpenCodeTheme.colors.secondaryText) }
                }
            voices.isEmpty() -> settingsSection(key = "empty", footer = footerText(state.speechVoicesError ?: emptyLabel)) {
                SettingsButtonRow(retryLabel, onClick = { voice.send(VoiceSettingsFeature.Action.SpeechVoicesShown) })
            }
            else -> settingsSection(key = "voices", header = server.title) {
                voices.forEachIndexed { index, option ->
                    if (index > 0) SettingsDivider()
                    SpeechVoiceRow(
                        voice = option,
                        isSelected = option.id == state.speechVoice,
                        isPlaying = state.previewingSpeechVoice == option.id,
                        onSelect = { voice.send(VoiceSettingsFeature.Action.SpeechVoiceSelected(option.id)) },
                        onPreview = { voice.send(VoiceSettingsFeature.Action.PreviewSpeechVoiceTapped(option)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeechVoiceRow(
    voice: SpeechVoice,
    isSelected: Boolean,
    isPlaying: Boolean,
    onSelect: () -> Unit,
    onPreview: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SettingsRowFrame(
            Modifier.weight(1f).semantics(mergeDescendants = true) { selected = isSelected },
            onClick = onSelect,
            role = Role.RadioButton,
        ) {
            Column(Modifier.weight(1f)) {
                Text(voice.title, style = SettingsText.title, color = OpenCodeTheme.colors.text)
                if (voice.summary.isNotEmpty()) {
                    Text(voice.summary, style = SettingsText.summary, color = OpenCodeTheme.colors.secondaryText)
                }            }
            Box(Modifier.size(20.dp)) {
                MotionPresence(isOpen = isSelected) {
                    OpenCodeIcon(SFSymbol.Checkmark, contentDescription = null, size = 20.dp, tint = OpenCodeTheme.colors.selection)
                }
            }
        }
        val accent = MaterialTheme.colorScheme.primary
        val previewDescription = if (isPlaying) {
            stringResource(R.string.settings_voice_stop_preview_description, voice.title)
        } else {
            stringResource(R.string.settings_voice_preview_description, voice.title)
        }
        val previewState = if (isPlaying) stringResource(R.string.settings_voice_preview_playing) else ""
        Box(
            Modifier
                .padding(end = 8.dp)
                .clickable(role = Role.Button, onClick = onPreview)
                .openCodeTapTarget()
                .semantics {
                    contentDescription = previewDescription
                    stateDescription = previewState
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(if (isPlaying) accent.copy(alpha = 0.15f) else OpenCodeTheme.colors.text.copy(alpha = 0.06f)),
                contentAlignment = Alignment.Center,
            ) {
                OpenCodeIcon(
                    if (isPlaying) SFSymbol.StopFill else SFSymbol.PlayFill,
                    contentDescription = null,
                    size = 14.dp,
                    tint = if (isPlaying) accent else OpenCodeTheme.colors.secondaryText,
                )
            }
        }
    }
}
