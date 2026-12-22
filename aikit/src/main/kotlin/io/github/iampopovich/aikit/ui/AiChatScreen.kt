package io.github.iampopovich.aikit.ui

import android.content.ClipData
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.iampopovich.aikit.R
import io.github.iampopovich.aikit.core.ChatMessage
import io.github.iampopovich.aikit.core.ChatStatus
import io.github.iampopovich.aikit.core.ToolCallRequest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

/** Whether the host offers its data to the chat: the toggle label and the consent items come from the host. */
public sealed interface ChatContextOptions {
    public data object None : ChatContextOptions
    public class Toggle(
        public val label: String,
        /** What is sent, in plain words, for the consent dialog. */
        public val consentItems: List<String>,
        /** Empty-chat hint when the data is on. */
        public val hintWithData: String? = null,
    ) : ChatContextOptions
}

/** State and actions of the input field, for a host that draws its own. */
public class AiComposerState internal constructor(
    public val value: String,
    public val onValueChange: (String) -> Unit,
    /** An answer is running: offer Stop instead of Send. */
    public val streaming: Boolean,
    public val onSend: () -> Unit,
    public val onStop: () -> Unit,
)

/**
 * Replaceable parts of [AiChatScreen]; null = the kit's own. Colors, type and shapes come from the host's
 * `MaterialTheme`, and any text can be changed by declaring a string with the same `aikit_…` name in the app.
 */
public class AiChatSlots(
    /** Whole top row. The host then offers "new chat" and settings itself. */
    public val topBar: (@Composable () -> Unit)? = null,
    /** Empty chat with a connected provider. */
    public val empty: (@Composable () -> Unit)? = null,
    public val userMessage: (@Composable (text: String) -> Unit)? = null,
    public val assistantMessage: (@Composable (text: String, streaming: Boolean) -> Unit)? = null,
    /** Extra buttons after Copy and Regenerate under a finished answer (share, save to the app's data). */
    public val answerActions: (@Composable RowScope.(answer: ChatMessage) -> Unit)? = null,
    public val composer: (@Composable (AiComposerState) -> Unit)? = null,
    /** Question about a tool call; must call `resolve` once. */
    public val approval: (@Composable (call: ToolCallRequest, resolve: (Boolean) -> Unit) -> Unit)? = null,
)

/**
 * Chat with streaming Markdown answers, Stop, errors with Retry, a "use my data" toggle with a consent dialog
 * per provider and approval of tool calls. State lives in [controller] (host singleton), so it survives navigation.
 *
 * [suggestions] = chips over the empty chat that fill the input; [toolLabel] = name of a host tool for the user;
 * [onOpenConversations] shows the button of the list of chats ([AiConversationsScreen]).
 */
@Composable
public fun AiChatScreen(
    controller: AiChatController,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    title: String = stringResource(R.string.aikit_chat_title),
    context: ChatContextOptions = ChatContextOptions.None,
    suggestions: List<String> = emptyList(),
    toolLabel: (toolName: String) -> String = { it },
    onOpenConversations: (() -> Unit)? = null,
    slots: AiChatSlots = AiChatSlots(),
) {
    val state by controller.state.collectAsStateWithLifecycle()
    // Back from the settings: the provider may have changed.
    LifecycleResumeEffect(controller) {
        controller.refresh()
        onPauseOrDispose { }
    }
    var input by rememberSaveable { mutableStateOf("") }
    val toggle = context as? ChatContextOptions.Toggle
    state.consent?.let { provider ->
        AiConsentDialog(
            provider = provider,
            items = toggle?.consentItems.orEmpty(),
            onAccept = controller::acceptConsent,
            onCancel = controller::cancelConsent,
            onDecline = controller::declineConsent,
        )
    }
    state.approval?.let { call ->
        if (slots.approval != null) slots.approval.invoke(call, controller::resolveApproval)
        else ApprovalDialog(toolLabel(call.toolName), call, controller::resolveApproval)
    }
    LaunchedEffect(state.draft) {
        state.draft?.let {
            input = it
            controller.draftConsumed()
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    KeepAtEnd(listState, state.messages.size)
    Column(modifier.fillMaxSize().imePadding()) {
        if (slots.topBar != null) slots.topBar.invoke()
        else ChatTopRow(title, state, controller, onOpenSettings, onBack, onOpenConversations)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            if (toggle != null) {
                // The whole row is one touch target; the label is read together with the switch.
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = state.useContext, enabled = !state.streaming, role = Role.Switch, onValueChange = controller::setUseContext),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(toggle.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Switch(checked = state.useContext, onCheckedChange = null, enabled = !state.streaming)
                }
            }
            if (state.provider?.onDevice == true) {
                Text(
                    stringResource(R.string.aikit_on_device_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.loaded && state.messages.isEmpty() && state.error == null) {
                    item { EmptyChat(state, toggle, suggestions, slots, onSuggestion = { input = it }) }
                }
                itemsIndexed(state.messages) { index, message ->
                    if (message.role == ChatMessage.Role.USER) {
                        if (slots.userMessage != null) slots.userMessage.invoke(message.text) else UserBubble(message.text)
                    } else {
                        Answer(index, message, state, slots, toolLabel, controller::regenerate)
                    }
                }
                state.error?.let { error ->
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                            Text(aiErrorMessage(error), color = MaterialTheme.colorScheme.error)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (state.canRetry) OutlinedButton(onClick = controller::retry) { Text(stringResource(R.string.aikit_retry)) }
                                TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.aikit_setup)) }
                            }
                        }
                    }
                }
            }
            val composer = AiComposerState(
                value = input,
                onValueChange = { input = it },
                streaming = state.streaming,
                onSend = {
                    if (input.isNotBlank()) {
                        controller.send(input)
                        input = ""
                        // The answer needs the room.
                        keyboard?.hide()
                    }
                },
                onStop = controller::stop,
            )
            if (slots.composer != null) slots.composer.invoke(composer)
            else ChatComposer(composer, Modifier.padding(top = 4.dp, bottom = 12.dp))
        }
    }
}

/**
 * Keeps the end of the growing answer in view. It follows the layout, not the text: Markdown gets its height later
 * than the text arrives. The user scrolls up = it lets go, until the user is back at the end or asks something.
 */
@Composable
private fun KeepAtEnd(list: LazyListState, messages: Int) {
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(messages) { follow = true }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { if (it is DragInteraction.Start) follow = false }
    }
    LaunchedEffect(list) {
        snapshotFlow { !list.canScrollForward && !list.isScrollInProgress }.collect { atEnd -> if (atEnd) follow = true }
    }
    LaunchedEffect(list) {
        snapshotFlow { if (follow && list.canScrollForward) list.layoutInfo else null }.collect { layout ->
            // A large offset is clamped to the end of the last item.
            if (layout != null) list.scrollToItem(layout.totalItemsCount - 1, Int.MAX_VALUE)
        }
    }
}

@Composable
private fun ChatTopRow(
    title: String,
    state: AiChatState,
    controller: AiChatController,
    onOpenSettings: () -> Unit,
    onBack: (() -> Unit)?,
    onOpenConversations: (() -> Unit)?,
) {
    var confirmNew by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(end = 4.dp, start = if (onBack == null) 16.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.aikit_back)) }
        }
        Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (onOpenConversations != null) {
            IconButton(onClick = onOpenConversations) { Icon(Icons.Outlined.Forum, contentDescription = stringResource(R.string.aikit_conversations_title)) }
        }
        IconButton(
            // Nothing is lost when the dialogs are kept, so there is nothing to confirm.
            onClick = { if (controller.keepsConversations) controller.newDialog() else confirmNew = true },
            enabled = state.messages.isNotEmpty() && !state.streaming,
        ) {
            Icon(Icons.Outlined.AddComment, contentDescription = stringResource(R.string.aikit_new_dialog))
        }
        IconButton(onClick = onOpenSettings) {
            Icon(Icons.Outlined.Tune, contentDescription = stringResource(R.string.aikit_settings_title))
        }
    }
    if (confirmNew) {
        AlertDialog(
            onDismissRequest = { confirmNew = false },
            title = { Text(stringResource(R.string.aikit_new_dialog_title)) },
            text = { Text(stringResource(R.string.aikit_new_dialog_text)) },
            confirmButton = { TextButton(onClick = { confirmNew = false; controller.newDialog() }) { Text(stringResource(R.string.aikit_new_dialog)) } },
            dismissButton = { TextButton(onClick = { confirmNew = false }) { Text(stringResource(R.string.aikit_cancel)) } },
        )
    }
}

@Composable
private fun EmptyChat(state: AiChatState, toggle: ChatContextOptions.Toggle?, suggestions: List<String>, slots: AiChatSlots, onSuggestion: (String) -> Unit) {
    if (state.provider != null && slots.empty != null) {
        slots.empty.invoke()
        return
    }
    Column(Modifier.padding(vertical = 8.dp)) {
        val hint = if (state.provider == null) stringResource(R.string.aikit_chat_not_configured)
        else if (toggle != null && state.useContext && toggle.hintWithData != null) toggle.hintWithData
        else stringResource(R.string.aikit_chat_empty)
        Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.provider != null) {
            suggestions.forEach { text -> SuggestionChip(onClick = { onSuggestion(text) }, label = { Text(text) }) }
        }
    }
}

@Composable
private fun Answer(index: Int, message: ChatMessage, state: AiChatState, slots: AiChatSlots, toolLabel: (String) -> String, onRegenerate: () -> Unit) {
    val last = index == state.messages.lastIndex
    val running = state.streaming && last
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth()) {
        state.notes[index]?.let { note ->
            Text(note, style = MaterialTheme.typography.labelMedium, color = secondary, modifier = Modifier.padding(bottom = 4.dp))
        }
        if (message.text.isNotEmpty()) {
            if (slots.assistantMessage != null) slots.assistantMessage.invoke(message.text, running) else AiMarkdown(message.text, streaming = running)
        }
        // Also between tool rounds, after the first text has arrived.
        if (running && (state.awaitingFirstToken || state.status != null)) TypingIndicator(state.status, toolLabel)
        if (last && !running && state.toolCalls.isNotEmpty()) {
            val names = state.toolCalls.map { toolLabel(it.toolName) }.distinct().joinToString()
            Text(stringResource(R.string.aikit_tools_used, names), style = MaterialTheme.typography.labelMedium, color = secondary)
            ToolTexts(state.toolCalls.filter { it.text != null }, toolLabel)
        }
        if (state.stoppedIndex == index) {
            Text(stringResource(R.string.aikit_answer_stopped), style = MaterialTheme.typography.labelMedium, color = secondary)
        }
        if (!running) {
            val clipboard = LocalClipboard.current
            val scope = rememberCoroutineScope()
            val label = stringResource(R.string.aikit_chat_title)
            Row {
                IconButton(onClick = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, message.text))) } }) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.aikit_copy), tint = secondary, modifier = Modifier.size(18.dp))
                }
                if (last) {
                    IconButton(onClick = onRegenerate) {
                        Icon(Icons.Outlined.Refresh, contentDescription = stringResource(R.string.aikit_regenerate), tint = secondary, modifier = Modifier.size(18.dp))
                    }
                }
                slots.answerActions?.invoke(this, message)
            }
        }
    }
}

/** What the experts said, folded: the answer above already sums it up. */
@Composable
private fun ToolTexts(calls: List<ToolCallState>, toolLabel: (String) -> String) {
    if (calls.isEmpty()) return
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) {
        Text(if (open) stringResource(R.string.aikit_expert_notes_hide) else stringResource(R.string.aikit_expert_notes_show, calls.size))
    }
    if (open) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            calls.forEach { call ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(toolLabel(call.toolName), style = MaterialTheme.typography.titleSmall)
                        AiMarkdown(call.text.orEmpty())
                    }
                }
            }
        }
    }
}

/** What the model wants to do and with which values; closing the dialog refuses the call. */
@Composable
private fun ApprovalDialog(tool: String, call: ToolCallRequest, onResolve: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onResolve(false) },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.aikit_approval_title, tool)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.aikit_approval_text))
                call.args.forEach { (name, value) -> Text("$name: ${(value as? JsonPrimitive)?.content ?: value}", style = MaterialTheme.typography.bodyMedium) }
            }
        },
        confirmButton = { TextButton(onClick = { onResolve(true) }) { Text(stringResource(R.string.aikit_consent_allow)) } },
        dismissButton = { TextButton(onClick = { onResolve(false) }) { Text(stringResource(R.string.aikit_approval_deny)) } },
    )
}

/** User question: a tonal bubble on the right, plain text. */
@Composable
private fun UserBubble(text: String) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier
                .widthIn(max = 320.dp)
                .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp))
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/** Typing indicator until the first chunk: three pulsing dots, plus a status text if any. */
@Composable
internal fun TypingIndicator(status: ChatStatus? = null, toolLabel: (String) -> String = { it }) {
    val text = when (status) {
        ChatStatus.CollectingData -> stringResource(R.string.aikit_status_collecting)
        ChatStatus.Thinking -> stringResource(R.string.aikit_status_thinking)
        is ChatStatus.RunningTool -> stringResource(R.string.aikit_status_tool, toolLabel(status.toolName))
        null -> null
    }
    val typing = stringResource(R.string.aikit_typing)
    val transition = rememberInfiniteTransition(label = "typing")
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 12.dp).semantics { contentDescription = text ?: typing },
    ) {
        repeat(3) { i ->
            val alpha by transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(600, delayMillis = i * 150), RepeatMode.Reverse),
                label = "dot$i",
            )
            Box(Modifier.size(8.dp).alpha(alpha).background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape))
        }
        if (text != null) Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 6.dp))
    }
}

/**
 * Material 3 chat input: one surfaceContainerHigh pill with a borderless field (up to 6 lines) and a round
 * button; empty field = Send disabled; while streaming the same button is Stop.
 */
@Composable
private fun ChatComposer(state: AiComposerState, modifier: Modifier = Modifier) {
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(
            Modifier.heightIn(min = 56.dp).padding(start = 20.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface)
            BasicTextField(
                value = state.value,
                onValueChange = state.onValueChange,
                textStyle = textStyle,
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                maxLines = 6,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (state.value.isEmpty()) Text(stringResource(R.string.aikit_input_hint), style = textStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        inner()
                    }
                },
            )
            if (state.streaming) {
                FilledTonalIconButton(onClick = state.onStop) { Icon(Icons.Filled.Stop, contentDescription = stringResource(R.string.aikit_stop)) }
            } else {
                FilledIconButton(onClick = state.onSend, enabled = state.value.isNotBlank()) {
                    Icon(Icons.Filled.ArrowUpward, contentDescription = stringResource(R.string.aikit_send))
                }
            }
        }
    }
}
