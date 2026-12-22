package io.github.iampopovich.aikit.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.iampopovich.aikit.R
import io.github.iampopovich.aikit.core.AiKit
import io.github.iampopovich.aikit.core.LlmProviderKind
import io.github.iampopovich.aikit.core.ModelInfo
import io.github.iampopovich.aikit.local.LocalModelInfo
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Connection settings: the wizard (provider -> key/URL -> check -> model from the live list) or, once saved,
 * a summary card with Change / Delete key, plus revoking data-sharing consents. "On device" in the provider step opens
 * the models for this phone ([AiLocalModelsScreen]) inside this screen. No navigation or DI inside.
 *
 * [header] = the host's own part above both, [footer] = below the summary (links to the memory).
 * [onSaved] is called when the user has connected a provider. [onBack] = null: the host draws its own way back.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
public fun AiSettingsScreen(
    kit: AiKit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onSaved: () -> Unit = {},
    header: @Composable () -> Unit = {},
    footer: @Composable () -> Unit = {},
) {
    val viewModel = viewModel { AiSettingsViewModel(kit.settings, kit.checker, kit.chatPrefs, kit.config.providers, kit.local) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var models by rememberSaveable { mutableStateOf(false) }
    if (models) {
        BackHandler { models = false }
        AiLocalModelsScreen(kit, onBack = { models = false }, modifier)
        return
    }
    Column(modifier.fillMaxSize()) {
        androidx.compose.material3.TopAppBar(
            title = { Text(stringResource(R.string.aikit_settings_title)) },
            navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.aikit_back)) } },
            // The host's Scaffold pads for the status bar.
            windowInsets = androidx.compose.foundation.layout.WindowInsets(0),
        )
        if (!state.loaded) return@Column
        if (!state.editing && state.configured) {
            SavedSummary(kit, state, viewModel, header, footer, onModels = { models = true })
        } else {
            Wizard(state, viewModel, Modifier.weight(1f), header, onSaved, onModels = { models = true })
        }
    }
}

@Composable
private fun SavedSummary(kit: AiKit, state: AiSettingsUiState, vm: AiSettingsViewModel, header: @Composable () -> Unit, footer: @Composable () -> Unit, onModels: () -> Unit) {
    val saved = state.saved
    val local = state.local
    var confirmReset by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        header()
        val cloud = saved?.let { "${aiProviderTitle(it.provider)} · ${it.model}" }
        if (local != null) LocalSummary(local, saved?.provider, onModels, vm::stopLocal)
        val key = if (saved == null) "" else stringResource(
            when {
                !saved.provider.usesKey -> R.string.aikit_key_none
                saved.hasKey -> R.string.aikit_key_saved
                saved.provider.needsKey -> R.string.aikit_key_missing
                else -> R.string.aikit_key_none
            },
        )
        if (saved != null && local == null) Card(Modifier.fillMaxWidth().padding(16.dp)) {
            androidx.compose.material3.ListItem(
                headlineContent = { Text(cloud.orEmpty()) },
                supportingContent = { Text("$key\n${saved.baseUrl}") },
                colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
            )
        }
        androidx.compose.material3.ListItem(
            headlineContent = { Text(stringResource(if (local == null) R.string.aikit_change else R.string.aikit_local_cloud)) },
            supportingContent = if (local == null) null else {
                { Text(cloud?.let { stringResource(R.string.aikit_local_cloud_unused, it) } ?: stringResource(R.string.aikit_local_cloud_none)) }
            },
            leadingContent = { Icon(Icons.Outlined.Edit, contentDescription = null) },
            modifier = Modifier.clickable(onClick = vm::edit),
        )
        if (saved?.hasKey == true) androidx.compose.material3.ListItem(
            headlineContent = { Text(stringResource(R.string.aikit_clear_key)) },
            supportingContent = { Text(stringResource(R.string.aikit_key_storage)) },
            leadingContent = { Icon(Icons.Outlined.Key, contentDescription = null) },
            modifier = Modifier.clickable(onClick = vm::clearKey),
        )
        if (saved != null) androidx.compose.material3.ListItem(
            headlineContent = { Text(stringResource(R.string.aikit_reset)) },
            leadingContent = { Icon(Icons.Outlined.RestartAlt, contentDescription = null) },
            modifier = Modifier.clickable { confirmReset = true },
        )
        HorizontalDivider()
        AiConsentList(kit)
        footer()
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.aikit_reset_q)) },
            confirmButton = { TextButton(onClick = { confirmReset = false; vm.reset() }) { Text(stringResource(R.string.aikit_reset)) } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.aikit_cancel)) } },
        )
    }
}

/** The model on the phone answers now. */
@Composable
private fun LocalSummary(local: LocalModelInfo, cloud: LlmProviderKind?, onModels: () -> Unit, onStop: () -> Unit) {
    val speed = local.tokensPerSecond?.let { stringResource(R.string.aikit_local_tokens_per_second, String.format(LocalConfiguration.current.locales[0], "%.1f", it)) }
    Card(Modifier.fillMaxWidth().padding(16.dp)) {
        androidx.compose.material3.ListItem(
            headlineContent = { Text("${stringResource(R.string.aikit_local_provider)} · ${local.title}") },
            supportingContent = { Text(listOfNotNull(local.backend, speed).joinToString(" · ") + "\n" + stringResource(R.string.aikit_local_provider_hint)) },
            colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
        )
    }
    androidx.compose.material3.ListItem(
        headlineContent = { Text(stringResource(R.string.aikit_local_choose_other)) },
        leadingContent = { Icon(Icons.Outlined.PhoneAndroid, contentDescription = null) },
        modifier = Modifier.clickable(onClick = onModels),
    )
    androidx.compose.material3.ListItem(
        headlineContent = { Text(stringResource(R.string.aikit_local_stop_using)) },
        supportingContent = { Text(cloud?.let { stringResource(R.string.aikit_local_stop_hint_cloud, aiProviderTitle(it)) } ?: stringResource(R.string.aikit_local_stop_hint)) },
        leadingContent = { Icon(Icons.Outlined.Block, contentDescription = null) },
        modifier = Modifier.clickable(onClick = onStop),
    )
}

@Composable
private fun Wizard(state: AiSettingsUiState, vm: AiSettingsViewModel, modifier: Modifier, header: @Composable () -> Unit, onSaved: () -> Unit, onModels: () -> Unit) {
    Column(modifier.fillMaxWidth()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) {
            item { header() }
            item { ProviderStep(state, vm::selectProvider, vm::selectOnDevice) }
            if (state.onDevice) {
                item { LocalStep(onModels) }
                return@LazyColumn
            }
            item { ConnectionStep(state, vm) }
            item { StepTitle(stringResource(R.string.aikit_step_model), enabled = state.modelStepEnabled) }
            when {
                !state.modelStepEnabled -> item {
                    Text(
                        stringResource(R.string.aikit_model_locked),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                        modifier = Modifier.padding(bottom = 16.dp),
                    )
                }
                state.manualModel -> item {
                    OutlinedTextField(
                        value = state.model,
                        onValueChange = vm::selectModel,
                        label = { Text(stringResource(R.string.aikit_model_id)) },
                        placeholder = { Text(stringResource(R.string.aikit_model_id_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                    )
                }
                else -> {
                    item {
                        val total = (state.check as? CheckState.Passed)?.models?.size ?: 0
                        OutlinedTextField(
                            value = state.query,
                            onValueChange = vm::setQuery,
                            label = { Text(stringResource(R.string.aikit_model_search)) },
                            singleLine = true,
                            supportingText = { Text(stringResource(R.string.aikit_models_shown, state.visibleModels.size, total)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    items(state.visibleModels, key = { it.id }) { model ->
                        ModelRow(model, selected = model.id == state.model, onClick = { vm.selectModel(model.id) })
                    }
                }
            }
        }
        // On the phone there is nothing to save: the model is chosen in its list.
        if (!state.onDevice || state.configured) BottomBar(state, vm, onSaved)
    }
}

@Composable
private fun StepTitle(text: String, enabled: Boolean = true) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun ProviderStep(state: AiSettingsUiState, onProvider: (LlmProviderKind) -> Unit, onDevice: () -> Unit) {
    Column {
        StepTitle(stringResource(R.string.aikit_step_provider))
        Column(Modifier.selectableGroup()) {
            state.providers.forEach { kind -> ProviderRow(aiProviderTitle(kind), !state.onDevice && kind == state.provider) { onProvider(kind) } }
            if (state.localAvailable) ProviderRow(stringResource(R.string.aikit_local_provider), state.onDevice, onDevice)
        }
    }
}

@Composable
private fun ProviderRow(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onClick, role = Role.RadioButton).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(title, Modifier.padding(start = 8.dp))
    }
}

/** No key and no address: only a model to download. */
@Composable
private fun LocalStep(onModels: () -> Unit) {
    Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.aikit_local_provider_text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = onModels) { Text(stringResource(R.string.aikit_local_choose)) }
    }
}

@Composable
private fun ConnectionStep(state: AiSettingsUiState, vm: AiSettingsViewModel) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val checking = state.check is CheckState.Checking
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StepTitle(stringResource(R.string.aikit_step_connection))
        if (state.provider == LlmProviderKind.OLLAMA) {
            Text(stringResource(R.string.aikit_ollama_note), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.showUrlField) OutlinedTextField(
            value = state.baseUrl,
            onValueChange = vm::setBaseUrl,
            label = { Text(stringResource(R.string.aikit_api_url)) },
            placeholder = { Text("http://192.168.1.5:1234/v1") },
            isError = state.urlError != null,
            supportingText = { Text(state.urlError?.asString() ?: stringResource(R.string.aikit_api_url_help)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        if (state.showKeyField) OutlinedTextField(
            value = state.apiKey,
            onValueChange = vm::setApiKey,
            label = { Text(stringResource(if (state.provider.needsKey) R.string.aikit_api_key else R.string.aikit_api_key_optional)) },
            placeholder = { Text(stringResource(if (state.canReuseSavedKey) R.string.aikit_key_saved_hint else R.string.aikit_key_paste_hint)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { vm.check() }),
            trailingIcon = {
                TextButton(onClick = {
                    scope.launch {
                        val text = clipboard.getClipEntry()?.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                        if (!text.isNullOrBlank()) vm.setApiKey(text.trim())
                    }
                }) { Text(stringResource(R.string.aikit_paste)) }
            },
            supportingText = { Text(stringResource(R.string.aikit_key_storage_short)) },
            modifier = Modifier.fillMaxWidth(),
        )
        val uriHandler = LocalUriHandler.current
        state.provider.keyUrl?.takeIf { state.showKeyField }?.let { url ->
            // openUri throws when the phone has no browser.
            TextButton(onClick = { runCatching { uriHandler.openUri(url) } }) { Text(stringResource(R.string.aikit_get_key)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = vm::check, enabled = !checking) { Text(stringResource(R.string.aikit_check)) }
            if (checking) {
                Spacer(Modifier.width(12.dp))
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.aikit_checking))
            }
        }
        when (val check = state.check) {
            is CheckState.Passed -> Text("✓ ${check.message.asString()}", color = MaterialTheme.colorScheme.primary)
            is CheckState.Failed -> Text(check.message.asString(), color = MaterialTheme.colorScheme.error)
            else -> Unit
        }
    }
}

@Composable
private fun ModelRow(model: ModelInfo, selected: Boolean, onClick: () -> Unit) {
    Column {
        Row(
            Modifier.fillMaxWidth().selectable(selected = selected, onClick = onClick, role = Role.RadioButton).padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null)
            Column(Modifier.padding(start = 8.dp)) {
                Text(model.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (model.recommended) FontWeight.Medium else null)
                val tags = buildList {
                    if (model.name != model.id) add(model.id)
                    model.contextLength?.let { add(stringResource(R.string.aikit_context, contextLabel(it))) }
                    if (model.isFree == true) add(stringResource(R.string.aikit_free))
                    if (model.recommended) add(stringResource(R.string.aikit_recommended))
                }
                if (tags.isNotEmpty()) {
                    Text(
                        tags.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        HorizontalDivider()
    }
}

private fun contextLabel(tokens: Long): String = when {
    tokens >= 1_000_000 && tokens % 1_000_000 < 50_000 -> "${tokens / 1_000_000}M"
    tokens >= 1_000_000 -> String.format(Locale.getDefault(), "%.1fM", tokens / 1_000_000.0)
    tokens >= 1_000 -> "${tokens / 1_000}K"
    else -> tokens.toString()
}

@Composable
private fun BottomBar(state: AiSettingsUiState, vm: AiSettingsViewModel, onSaved: () -> Unit) {
    Surface(tonalElevation = 3.dp) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.onDevice) Spacer(Modifier.weight(1f)) else Text(
                if (state.model.isNotBlank() && state.modelStepEnabled) stringResource(R.string.aikit_model_selected, state.model)
                else stringResource(R.string.aikit_model_none),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (state.configured) TextButton(onClick = vm::cancelEdit) { Text(stringResource(R.string.aikit_cancel)) }
            if (!state.onDevice) Button(onClick = { vm.save(onSaved) }, enabled = state.canSave) { Text(stringResource(R.string.aikit_save)) }
        }
    }
}
