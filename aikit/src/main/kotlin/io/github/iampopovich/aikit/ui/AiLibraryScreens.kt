package io.github.iampopovich.aikit.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.iampopovich.aikit.R
import io.github.iampopovich.aikit.agent.Agent
import io.github.iampopovich.aikit.core.AiKit
import io.github.iampopovich.aikit.memory.MemoryStore
import io.github.iampopovich.aikit.memory.MemoryVersion
import kotlinx.coroutines.launch

/** Plans, reports and other results the assistant saved: read, go back to an older version, delete. */
@Composable
public fun AiArtifactsScreen(kit: AiKit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    LibraryScreen(kit.artifacts.store, stringResource(R.string.aikit_artifacts_title), stringResource(R.string.aikit_artifacts_empty), onBack, modifier) { _, v ->
        Entry(v.text.substringBefore('\n'), formatTime(v.at), v.text.substringAfter('\n', ""))
    }
}

/** What the assistant learned to do on this device. The skills shipped with the app are not listed. */
@Composable
public fun AiSkillsScreen(kit: AiKit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    LibraryScreen(kit.skills.store, stringResource(R.string.aikit_skills_title), stringResource(R.string.aikit_skills_empty), onBack, modifier) { name, v ->
        Entry(name, v.text.substringBefore('\n'), v.text.substringAfter('\n', ""))
    }
}

/** Names of the experts of [agent] and of the kit's own tools, for `toolLabel` of [AiChatScreen]; [host] names the rest. */
@Composable
public fun agentToolLabels(agent: Agent, host: (String) -> String = { it }): (String) -> String {
    val memory = stringResource(R.string.aikit_tool_memory)
    val skills = stringResource(R.string.aikit_tool_skills)
    val knowledge = stringResource(R.string.aikit_tool_knowledge)
    val chats = stringResource(R.string.aikit_tool_chats)
    val artifacts = stringResource(R.string.aikit_tool_artifacts)
    return { name ->
        agent.expertTitle(name) ?: when (name) {
            "memory" -> memory
            "skill_open", "skill_manage" -> skills
            "knowledge_search" -> knowledge
            "chat_search" -> chats
            "artifact_save", "artifact_open" -> artifacts
            else -> host(name)
        }
    }
}

private class Entry(val title: String, val subtitle: String, val content: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryScreen(
    store: MemoryStore,
    title: String,
    empty: String,
    onBack: () -> Unit,
    modifier: Modifier,
    entry: (String, MemoryVersion) -> Entry,
) {
    // null = still loading: an empty list must not flash "nothing here".
    val documents by remember(store) { store.documents() }.collectAsState(null)
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var showHistory by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val versions = open?.let { documents?.get(it) }.orEmpty()
    val shown = versions.firstOrNull()?.let { entry(open.orEmpty(), it) }
    BackHandler(enabled = shown != null) { open = null }

    Column(modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(shown?.title ?: title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = { if (shown != null) open = null else onBack() }) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.aikit_back))
                }
            },
            actions = {
                if (shown != null) {
                    IconButton(onClick = { showHistory = true }, enabled = versions.size > 1) {
                        Icon(Icons.Outlined.History, contentDescription = stringResource(R.string.aikit_memory_history))
                    }
                    IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Outlined.Delete, contentDescription = stringResource(R.string.aikit_delete)) }
                }
            },
            // The host's Scaffold pads for the status bar.
            windowInsets = WindowInsets(0),
        )
        if (shown != null) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) { AiMarkdown(shown.content) }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                val list = documents?.entries?.sortedByDescending { it.value.first().at }
                if (list != null && list.isEmpty()) item { ListItem(headlineContent = { Text(empty) }) }
                items(list.orEmpty(), key = { it.key }) { (id, all) ->
                    val e = entry(id, all.first())
                    ListItem(headlineContent = { Text(e.title) }, supportingContent = { Text(e.subtitle) }, modifier = Modifier.clickable { open = id })
                }
            }
        }
    }
    val id = open
    if (confirmDelete && id != null && shown != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.aikit_library_delete_q)) },
            text = { Text(shown.title) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    open = null
                    scope.launch { store.clear(id) }
                }) { Text(stringResource(R.string.aikit_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.aikit_cancel)) } },
        )
    }
    if (showHistory && id != null) {
        ModalBottomSheet(onDismissRequest = { showHistory = false }) {
            ListItem(headlineContent = { Text(stringResource(R.string.aikit_memory_history), style = MaterialTheme.typography.titleMedium) })
            LazyColumn(Modifier.padding(bottom = 24.dp)) {
                items(versions.drop(1), key = { it.id }) { v ->
                    ListItem(
                        overlineContent = { Text(formatTime(v.at)) },
                        headlineContent = { Text(v.text, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium) },
                        trailingContent = {
                            TextButton(onClick = {
                                showHistory = false
                                scope.launch { store.restore(v.id, id) }
                            }) { Text(stringResource(R.string.aikit_memory_restore)) }
                        },
                    )
                }
            }
        }
    }
}
