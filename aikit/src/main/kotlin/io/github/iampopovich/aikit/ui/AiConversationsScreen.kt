package io.github.iampopovich.aikit.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.iampopovich.aikit.R
import io.github.iampopovich.aikit.core.AiKit
import io.github.iampopovich.aikit.core.Conversation
import kotlinx.coroutines.launch

/**
 * Saved chats: search, open, rename, delete. For a controller with [AiChatController.keepsConversations].
 * [onOpen] is called after a chat was picked or a new one started: the host goes to the chat screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun AiConversationsScreen(kit: AiKit, controller: AiChatController, onOpen: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    var query by rememberSaveable { mutableStateOf("") }
    // null = still loading: an empty list must not flash "no chats".
    val chats by produceState<List<Conversation>?>(null, kit, query) {
        kit.history.conversations().collect { all -> value = if (query.isBlank()) all else kit.history.search(query) }
    }
    var renaming by remember { mutableStateOf<Conversation?>(null) }
    var deleting by remember { mutableStateOf<Conversation?>(null) }
    val scope = rememberCoroutineScope()

    Column(modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.aikit_conversations_title)) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.aikit_back)) } },
            actions = {
                IconButton(onClick = { controller.newDialog(); onOpen() }) { Icon(Icons.Outlined.AddComment, contentDescription = stringResource(R.string.aikit_new_dialog)) }
            },
            // The host's Scaffold pads for the status bar.
            windowInsets = WindowInsets(0),
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(R.string.aikit_conversations_search)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )
        LazyColumn(Modifier.fillMaxSize()) {
            val list = chats
            if (list != null && list.isEmpty()) {
                item { ListItem(headlineContent = { Text(stringResource(if (query.isBlank()) R.string.aikit_conversations_empty else R.string.aikit_conversations_not_found)) }) }
            }
            items(list.orEmpty(), key = { it.id }) { chat ->
                ListItem(
                    headlineContent = { Text(chat.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(formatTime(chat.updatedAt)) },
                    trailingContent = { ChatMenu(onRename = { renaming = chat }, onDelete = { deleting = chat }) },
                    modifier = Modifier.clickable { controller.openConversation(chat.id); onOpen() },
                )
            }
        }
    }
    renaming?.let { chat ->
        TextDialog(stringResource(R.string.aikit_rename), chat.title, onDismiss = { renaming = null }) { title ->
            renaming = null
            scope.launch { kit.history.rename(chat.id, title) }
        }
    }
    deleting?.let { chat ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.aikit_conversation_delete_q)) },
            text = { Text(chat.title) },
            confirmButton = { TextButton(onClick = { deleting = null; controller.deleteConversation(chat.id) }) { Text(stringResource(R.string.aikit_delete)) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.aikit_cancel)) } },
        )
    }
}

@Composable
private fun ChatMenu(onRename: () -> Unit, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Outlined.MoreVert, contentDescription = stringResource(R.string.aikit_more)) }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        DropdownMenuItem(text = { Text(stringResource(R.string.aikit_rename)) }, onClick = { open = false; onRename() })
        DropdownMenuItem(text = { Text(stringResource(R.string.aikit_delete)) }, onClick = { open = false; onDelete() })
    }
}

/** One text value with Save and Cancel. */
@Composable
internal fun TextDialog(title: String, initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, maxLines = 6, modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text(stringResource(R.string.aikit_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.aikit_cancel)) } },
    )
}
