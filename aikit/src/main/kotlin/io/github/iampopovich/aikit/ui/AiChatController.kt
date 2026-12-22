package io.github.iampopovich.aikit.ui

import io.github.iampopovich.aikit.core.ChatEvent
import io.github.iampopovich.aikit.core.ChatMessage
import io.github.iampopovich.aikit.core.ChatPrefs
import io.github.iampopovich.aikit.core.ChatStatus
import io.github.iampopovich.aikit.core.LlmException
import io.github.iampopovich.aikit.core.LlmGateway
import io.github.iampopovich.aikit.core.LlmProblem
import io.github.iampopovich.aikit.core.ProviderInfo
import io.github.iampopovich.aikit.core.ToolCallRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

public data class AiChatState(
    val loaded: Boolean = false,
    val provider: ProviderInfo? = null,
    val messages: List<ChatMessage> = emptyList(),
    val streaming: Boolean = false,
    /** Waiting for the first chunk of the answer. */
    val awaitingFirstToken: Boolean = false,
    val status: ChatStatus? = null,
    val error: Throwable? = null,
    /** The user's "use my data" toggle (only when the host offers data). */
    val useContext: Boolean = true,
    /** Consent dialog to show before the app's data first goes to this provider. */
    val consent: ProviderInfo? = null,
    /** Text to put back into the input field (consent dialog cancelled). */
    val draft: String? = null,
    /** Index of an answer the user stopped. */
    val stoppedIndex: Int? = null,
    /**
     * Host notes per answer index ([io.github.iampopovich.aikit.core.ChatEvent.Note]), e.g. that the data were
     * trimmed to fit the request. Kept for this process only; a reloaded dialog shows the answers without them.
     */
    val notes: Map<Int, String> = emptyMap(),
    /** A tool call waiting for the user's decision. */
    val approval: ToolCallRequest? = null,
    /** Host tools the current answer has called, in order. Kept for this process only, like [notes]. */
    val toolCalls: List<ToolCallState> = emptyList(),
    /** Thinking text of the current answer (reasoning models only). */
    val reasoning: String = "",
) {
    val canRetry: Boolean get() = error != null && (error as? LlmException)?.problem != LlmProblem.NotConfigured
}

/** One tool call of the current answer; [ok] = null while it runs; [text] = a result the user may read (an expert's view). */
public data class ToolCallState(val callId: String, val toolName: String, val ok: Boolean? = null, val text: String? = null)

/**
 * Chat state holder that the host keeps for the whole process (a DI singleton), so a streaming answer survives
 * tab switches. [contextAvailable] = the host offers its data for the chat (the toggle and the consent dialog).
 */
public class AiChatController(
    private val gateway: LlmGateway,
    private val prefs: ChatPrefs,
    private val scope: CoroutineScope,
    private val contextAvailable: Boolean = true,
    private val defaultUseContext: Boolean = true,
    /** true = "New chat" keeps the old dialog in the list ([AiConversationsScreen]); false = one dialog, the old one is deleted. */
    public val keepsConversations: Boolean = false,
    /**
     * Called once after a complete answer (not after a stop or an error), e.g. to update the assistant memory.
     * [useContext] = the question went with the host's data. Runs in [scope]; a failure here never affects the chat.
     */
    private val onAnswer: (suspend (question: String, answer: String, useContext: Boolean) -> Unit)? = null,
) {
    private val _state = MutableStateFlow(AiChatState())
    public val state: StateFlow<AiChatState> = _state.asStateFlow()
    private var job: Job? = null
    private var generation = 0
    private var conversationId: String? = null
    private var pending: String? = null
    private var lastQuestion: String? = null
    private var decision: CompletableDeferred<Boolean>? = null
    private val preparing = AtomicBoolean()

    /** Load the provider (it may have changed in the settings), the saved dialog and the toggle. */
    public fun refresh() {
        scope.launch {
            val id = conversation()
            val provider = gateway.provider()
            val use = contextAvailable && (prefs.useContext() ?: defaultUseContext)
            val messages = if (_state.value.streaming) _state.value.messages else gateway.history(id)
            _state.update {
                it.copy(loaded = true, provider = provider, useContext = use, messages = messages, error = if (provider != null && it.error.isNotConfigured()) null else it.error)
            }
        }
    }

    private fun Throwable?.isNotConfigured() = (this as? LlmException)?.problem == LlmProblem.NotConfigured

    private suspend fun conversation(): String =
        conversationId ?: (prefs.conversationId() ?: UUID.randomUUID().toString().also { prefs.setConversationId(it) }).also { conversationId = it }

    public fun setUseContext(enabled: Boolean) {
        if (!contextAvailable) return
        _state.update { it.copy(useContext = enabled) }
        scope.launch { prefs.setUseContext(enabled) }
    }

    public fun send(text: String) {
        val question = text.trim()
        // The second of two quick taps must not wait behind the first one and ask again after its answer.
        if (question.isEmpty() || _state.value.streaming || !preparing.compareAndSet(false, true)) return
        scope.launch {
            try {
                prepare(question)
            } finally {
                preparing.set(false)
            }
        }
    }

    private suspend fun prepare(question: String) {
        val provider = gateway.provider()
        _state.update { it.copy(provider = provider) }
        if (provider == null) {
            _state.update { it.copy(error = LlmException(LlmProblem.NotConfigured)) }
            return
        }
        val use = contextAvailable && _state.value.useContext
        if (use && !provider.onDevice && !prefs.hasConsent(provider.key)) {
            pending = question
            _state.update { it.copy(consent = provider) }
            return
        }
        start(question, use)
    }

    public fun acceptConsent() {
        val provider = _state.value.consent ?: return
        val question = pending ?: return
        pending = null
        _state.update { it.copy(consent = null) }
        scope.launch {
            prefs.grantConsent(provider.key)
            start(question, true)
        }
    }

    /** "Without my data": the toggle goes off and the question is sent without data. */
    public fun declineConsent() {
        val question = pending ?: return
        pending = null
        _state.update { it.copy(consent = null, useContext = false) }
        scope.launch {
            prefs.setUseContext(false)
            start(question, false)
        }
    }

    /** Dialog dismissed: nothing is sent, the question goes back into the field. */
    public fun cancelConsent() {
        _state.update { it.copy(consent = null, draft = pending) }
        pending = null
    }

    public fun draftConsumed() {
        _state.update { it.copy(draft = null) }
    }

    private fun start(question: String, useContext: Boolean) {
        if (_state.value.streaming) return // a second tap while the first question was being prepared
        val gen = ++generation
        lastQuestion = question
        _state.update {
            it.copy(
                messages = it.messages + ChatMessage(ChatMessage.Role.USER, question) + ChatMessage(ChatMessage.Role.ASSISTANT, ""),
                streaming = true,
                awaitingFirstToken = true,
                status = null,
                error = null,
                stoppedIndex = null,
                toolCalls = emptyList(),
                reasoning = "",
            )
        }
        job = scope.launch {
            val id = conversation()
            val answer = StringBuilder()
            try {
                gateway.chat(id, question, useContext, ::askApproval).collect { event ->
                    if (event is ChatEvent.Text) answer.append(event.delta)
                    when (event) {
                        is ChatEvent.Text -> _state.update { s ->
                            val last = s.messages.last()
                            s.copy(messages = s.messages.dropLast(1) + last.copy(text = last.text + event.delta), awaitingFirstToken = false, status = null)
                        }
                        is ChatEvent.Status -> _state.update { it.copy(status = event.key) }
                        is ChatEvent.Reasoning -> _state.update { it.copy(reasoning = it.reasoning + event.delta) }
                        is ChatEvent.ToolCall -> _state.update { it.copy(toolCalls = it.toolCalls + ToolCallState(event.call.id, event.call.toolName)) }
                        is ChatEvent.ToolDone -> _state.update { s ->
                            s.copy(toolCalls = s.toolCalls.map { if (it.callId == event.callId) it.copy(ok = event.ok, text = event.text) else it }, status = null)
                        }
                        is ChatEvent.Usage -> Unit
                        is ChatEvent.Note -> _state.update { it.copy(notes = it.notes + (it.messages.lastIndex to event.text)) }
                    }
                }
                val hook = onAnswer
                if (hook != null && answer.isNotBlank() && gen == generation) {
                    scope.launch { runCatching { hook(question, answer.toString(), useContext) } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen == generation) {
                    _state.update { s ->
                        // An empty answer bubble is dropped; the question stays with the error under it.
                        val messages = if (s.messages.lastOrNull()?.text.isNullOrEmpty()) s.messages.dropLast(1) else s.messages
                        s.copy(messages = messages, error = e, notes = s.notes.filterKeys { it <= messages.lastIndex })
                    }
                }
            } finally {
                if (gen == generation) _state.update { it.copy(streaming = false, awaitingFirstToken = false, status = null, approval = null) }
            }
        }
    }

    private suspend fun askApproval(call: ToolCallRequest): Boolean {
        val answer = CompletableDeferred<Boolean>()
        decision = answer
        _state.update { it.copy(approval = call) }
        try {
            return answer.await()
        } finally {
            decision = null
            _state.update { if (it.approval == call) it.copy(approval = null) else it }
        }
    }

    /** The user's answer to [AiChatState.approval]. */
    public fun resolveApproval(allowed: Boolean) {
        decision?.complete(allowed)
    }

    /** Stop the answer; what arrived so far stays (and is saved by the gateway). Not restarted automatically. */
    public fun stop() {
        val s = _state.value
        if (!s.streaming) return
        job?.cancel()
        generation++
        _state.update { st ->
            val empty = st.messages.lastOrNull()?.let { it.role == ChatMessage.Role.ASSISTANT && it.text.isEmpty() } == true
            val messages = if (empty) st.messages.dropLast(2) else st.messages
            st.copy(
                messages = messages,
                streaming = false,
                awaitingFirstToken = false,
                status = null,
                approval = null,
                stoppedIndex = if (empty) null else messages.lastIndex,
                draft = if (empty) lastQuestion else null,
                notes = st.notes.filterKeys { it <= messages.lastIndex },
            )
        }
    }

    public fun retry() {
        val question = lastQuestion ?: return
        if (_state.value.streaming) return
        _state.update { s ->
            val messages = if (s.messages.lastOrNull()?.role == ChatMessage.Role.USER) s.messages.dropLast(1) else s.messages
            s.copy(messages = messages, error = null)
        }
        send(question)
    }

    /** Asks the last answered question again; the new answer is added below. */
    public fun regenerate() {
        val question = _state.value.messages.lastOrNull { it.role == ChatMessage.Role.USER }?.text ?: return
        send(question)
    }

    /** "New chat". The old dialog is deleted, unless [keepsConversations]. */
    public fun newDialog() {
        val running = interrupt()
        scope.launch {
            // A stopped answer is saved on cancellation: wait for it, or it would bring the deleted dialog back.
            running?.join()
            if (!keepsConversations) conversationId?.let { gateway.deleteConversation(it) }
            show(UUID.randomUUID().toString())
        }
    }

    /** Opens a saved dialog of the list. */
    public fun openConversation(id: String) {
        if (id == conversationId) return
        val running = interrupt()
        scope.launch {
            running?.join()
            show(id)
        }
    }

    /** Deletes a dialog of the list; the open one is replaced by an empty chat. */
    public fun deleteConversation(id: String) {
        val open = id == conversationId
        val running = if (open) interrupt() else null
        scope.launch {
            running?.join()
            gateway.deleteConversation(id)
            if (open) show(UUID.randomUUID().toString())
        }
    }

    private fun interrupt(): Job? {
        stop()
        return job
    }

    private suspend fun show(id: String) {
        prefs.setConversationId(id)
        conversationId = id
        lastQuestion = null
        val messages = gateway.history(id)
        _state.update {
            it.copy(messages = messages, error = null, stoppedIndex = null, notes = emptyMap(), toolCalls = emptyList(), reasoning = "", draft = null)
        }
    }
}
