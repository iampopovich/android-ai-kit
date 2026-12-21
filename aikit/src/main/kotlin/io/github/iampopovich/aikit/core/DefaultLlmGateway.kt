package io.github.iampopovich.aikit.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Limits of the tool loop, so a confused model cannot spend the user's money in circles. */
public data class ToolLimits(
    /** Rounds with tool calls; after them the model must answer in text. */
    val maxRounds: Int = 5,
    /** One call, without the time the user takes to approve it. */
    val callTimeoutMillis: Long = 60_000,
    /** A longer result is cut before it goes to the model. */
    val maxResultChars: Int = 16_000,
)

/** Dialog turns over any [LlmEngine]: planning, history, the tool loop. Knows nothing about providers. */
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
        val plan = planner.plan(TurnInput(userText, useContext, languageTag(), conversationId, past)) as TurnPlan.Direct
        plan.note?.let { emit(ChatEvent.Note(it)) }
        val tools = plan.tools.filter { useContext || !it.usesUserData }
        val turns = (plan.history ?: past).map(::turn).toMutableList()
        turns += LlmTurn.User(userText)
        val answer = StringBuilder()
        try {
            for (round in 0..limits.maxRounds) {
                val text = StringBuilder()
                val calls = mutableListOf<ToolCallRequest>()
                var carry: Any? = null
                var thinking = false
                val mayCall = round < limits.maxRounds
                engine.stream(LlmRequest(plan.system, turns.toList(), tools, mayCall, plan.options ?: options)).collect { chunk ->
                    when (chunk) {
                        is LlmChunk.Text -> {
                            // Text of different rounds must not run together.
                            if (text.isEmpty() && answer.isNotEmpty()) {
                                answer.append(PARAGRAPH)
                                emit(ChatEvent.Text(PARAGRAPH))
                            }
                            text.append(chunk.delta)
                            answer.append(chunk.delta)
                            emit(ChatEvent.Text(chunk.delta))
                        }
                        is LlmChunk.Reasoning -> {
                            if (!thinking) emit(ChatEvent.Status(ChatStatus.Thinking))
                            thinking = true
                            emit(ChatEvent.Reasoning(chunk.delta))
                        }
                        is LlmChunk.ToolCall -> calls += chunk.call
                        is LlmChunk.Usage -> emit(ChatEvent.Usage(chunk.inputTokens, chunk.outputTokens))
                        is LlmChunk.Carry -> carry = chunk.value
                    }
                }
                if (calls.isEmpty() || !mayCall) break
                turns += LlmTurn.Assistant(text.toString(), calls.toList(), carry)
                turns += LlmTurn.ToolResults(
                    calls.map { call ->
                        emit(ChatEvent.ToolCall(call))
                        emit(ChatEvent.Status(ChatStatus.RunningTool(call.toolName)))
                        run(call, tools, approver).also { emit(ChatEvent.ToolDone(call.id, call.toolName, !it.isError)) }
                    },
                )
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

    /** Never throws except on cancellation: the model gets the failure as a result and can answer without the tool. */
    private suspend fun run(call: ToolCallRequest, tools: List<AiTool>, approver: ToolApprover): ToolResult {
        fun error(text: String) = ToolResult(call.id, call.toolName, text, isError = true)
        val tool = tools.firstOrNull { it.name == call.toolName } ?: return error("There is no tool with this name.")
        if (tool.needsApproval && !approver.approve(call)) return error("The user did not allow this call. Do not repeat it.")
        return try {
            val text = withTimeout(limits.callTimeoutMillis) { tool.call(call.args) }
            ToolResult(call.id, call.toolName, if (text.length <= limits.maxResultChars) text else text.take(limits.maxResultChars) + "\n[cut: the result was longer]")
        } catch (_: TimeoutCancellationException) {
            error("The tool did not finish in time.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiToolException) {
            error(e.message.orEmpty())
        } catch (_: Exception) {
            // The text may hold paths or user data, so it is not sent out.
            error("The tool failed.")
        }
    }

    private fun turn(message: ChatMessage): LlmTurn = when (message.role) {
        ChatMessage.Role.USER -> LlmTurn.User(message.text)
        ChatMessage.Role.ASSISTANT -> LlmTurn.Assistant(message.text)
    }

    private companion object {
        const val PARAGRAPH = "\n\n"
    }
}
