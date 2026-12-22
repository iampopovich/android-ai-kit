package io.github.iampopovich.aikit.core

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Dialog turns over any [LlmEngine]: planning and history around the [ToolLoop]. Knows nothing about providers. */
internal class DefaultLlmGateway(
    private val engine: LlmEngine,
    private val historyStore: ChatHistoryStore,
    private val planner: TurnPlanner,
    /** App language; read on every request (the user may switch it between questions). */
    private val languageTag: () -> String,
    private val options: GenerationOptions = GenerationOptions(),
    private val limits: ToolLimits = ToolLimits(),
    private val historyWindow: Int = ChatHistoryStore.WINDOW,
) : LlmGateway {

    override suspend fun history(conversationId: String): List<ChatMessage> = historyStore.transcript(conversationId)

    override suspend fun deleteConversation(conversationId: String) = historyStore.delete(conversationId)

    override suspend fun provider(): ProviderInfo? = engine.provider()

    override fun stream(system: String, history: List<ChatMessage>): Flow<String> =
        engine.stream(LlmRequest(system, history.map(::turn), options = options)).filterIsInstance<LlmChunk.Text>().map { it.delta }

    override fun chat(conversationId: String, userText: String, useContext: Boolean): Flow<ChatEvent> =
        chat(conversationId, userText, useContext, ToolApprover.DenyAll)

    override fun chat(conversationId: String, userText: String, useContext: Boolean, approver: ToolApprover): Flow<ChatEvent> = flow {
        if (useContext) emit(ChatEvent.Status(ChatStatus.CollectingData))
        val past = historyStore.transcript(conversationId).takeLast(historyWindow)
        val answer = StringBuilder()
        try {
            var attempt = 0
            while (true) {
                val plan = planner.plan(TurnInput(userText, useContext, languageTag(), conversationId, past)) as TurnPlan.Direct
                plan.note?.let { emit(ChatEvent.Note(it)) }
                val tools = plan.tools.filter { useContext || !it.usesUserData }
                val turns = (plan.history ?: past).map(::turn) + LlmTurn.User(userText)
                try {
                    ToolLoop(engine, limits).run(LlmRequest(plan.system, turns, tools, options = plan.options ?: options), approver).collect { event ->
                        if (event is ChatEvent.Text) answer.append(event.delta)
                        emit(event)
                    }
                    break
                } catch (e: LlmException) {
                    // The engine now knows better how much fits, so the next plan is shorter.
                    if (e.problem !is LlmProblem.TooLong || answer.isNotEmpty() || ++attempt > REPLANS) throw e
                }
            }
            if (answer.isBlank()) throw LlmException(LlmProblem.EmptyAnswer)
        } finally {
            // A stopped answer is kept as far as it got; a failed request without any text is not saved.
            if (answer.isNotBlank()) {
                withContext(NonCancellable) {
                    historyStore.append(
                        conversationId,
                        listOf(ChatMessage(ChatMessage.Role.USER, userText), ChatMessage(ChatMessage.Role.ASSISTANT, answer.toString())),
                    )
                }
            }
        }
    }

    private fun turn(message: ChatMessage): LlmTurn = when (message.role) {
        ChatMessage.Role.USER -> LlmTurn.User(message.text)
        ChatMessage.Role.ASSISTANT -> LlmTurn.Assistant(message.text)
    }

    private companion object {
        const val REPLANS = 3
    }
}
