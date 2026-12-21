package io.github.iampopovich.aikit.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.iampopovich.aikit.R
import io.github.iampopovich.aikit.context.ContextSource
import io.github.iampopovich.aikit.context.ProfileField
import io.github.iampopovich.aikit.core.AiKit
import kotlinx.coroutines.launch

/** Two fields that fit any app: who the user is and how to answer them. */
@Composable
public fun basicProfileFields(): List<ProfileField> = listOf(
    ProfileField("about", stringResource(R.string.aikit_profile_about), stringResource(R.string.aikit_profile_about_hint), multiline = true, promptName = "About the user"),
    ProfileField("style", stringResource(R.string.aikit_profile_style), stringResource(R.string.aikit_profile_style_hint), multiline = true, promptName = "How the user wants to be answered"),
)

/**
 * The user's profile as a list of settings: one item per field with the current value, edited in a dialog. Put it
 * into the host's settings screen, and pass the same [fields] to [AiKit.contextPlanner].
 */
@Composable
public fun AiProfileList(kit: AiKit, fields: List<ProfileField>, modifier: Modifier = Modifier) {
    val values by kit.profile.values.collectAsStateWithLifecycle(emptyMap())
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(modifier) {
        fields.forEach { field ->
            ListItem(
                headlineContent = { Text(field.label) },
                supportingContent = { Text(values[field.id] ?: stringResource(R.string.aikit_profile_unset)) },
                modifier = Modifier.clickable { editing = field.id },
            )
        }
    }
    fields.firstOrNull { it.id == editing }?.let { field ->
        fun save(value: String) {
            editing = null
            scope.launch { kit.profile.set(field.id, value) }
        }
        if (field.options.isEmpty()) FieldDialog(field, values[field.id].orEmpty(), onDismiss = { editing = null }, onSave = ::save)
        else OptionDialog(field, values[field.id], onDismiss = { editing = null }, onPick = ::save)
    }
}

@Composable
private fun FieldDialog(field: ProfileField, initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(field.label) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text(field.hint) },
                singleLine = !field.multiline,
                minLines = if (field.multiline) 3 else 1,
                maxLines = if (field.multiline) 8 else 1,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text(stringResource(R.string.aikit_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.aikit_cancel)) } },
    )
}

@Composable
private fun OptionDialog(field: ProfileField, current: String?, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(field.label) },
        text = {
            Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                (field.options + "").forEach { option ->
                    ListItem(
                        headlineContent = { Text(option.ifEmpty { stringResource(R.string.aikit_profile_unset) }) },
                        leadingContent = { RadioButton(selected = option == current.orEmpty(), onClick = null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.selectable(selected = option == current.orEmpty(), role = Role.RadioButton, onClick = { onPick(option) }),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.aikit_cancel)) } },
    )
}

/** Which data of the app the assistant may use: one switch per source, on top of the common "use my data". */
@Composable
public fun AiContextSourceList(kit: AiKit, sources: List<ContextSource>, modifier: Modifier = Modifier, header: Boolean = true) {
    val disabled by kit.chatPrefs.disabledSources.collectAsStateWithLifecycle(emptySet())
    val scope = rememberCoroutineScope()
    Column(modifier) {
        if (header) {
            ListItem(headlineContent = {
                Text(stringResource(R.string.aikit_sources_section), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            })
        }
        sources.forEach { source ->
            val on = source.id !in disabled
            ListItem(
                headlineContent = { Text(source.title) },
                trailingContent = { Switch(checked = on, onCheckedChange = null) },
                modifier = Modifier.toggleable(value = on, role = Role.Switch, onValueChange = { scope.launch { kit.chatPrefs.setSourceEnabled(source.id, it) } }),
            )
        }
    }
}
