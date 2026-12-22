package io.github.iampopovich.aikit.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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

/** One answer of the model with as many tool rounds as [limits] allow. Used by the chat, the experts and the review. */
internal class ToolLoop(private val engine: LlmEngine, private val limits: ToolLimits) {

    fun run(request: LlmRequest, approver: ToolApprover = ToolApprover.DenyAll): Flow<ChatEvent> = flow {
        val tools = request.tools
        val turns = request.turns.toMutableList()
        var anyText = false
        for (round in 0..limits.maxRounds) {
            val text = StringBuilder()
            val calls = mutableListOf<ToolCallRequest>()
            var carry: Any? = null
            var thinking = false
            val mayCall = round < limits.maxRounds
            engine.stream(request.copy(turns = turns.toList(), allowToolCalls = mayCall)).collect { chunk ->
                when (chunk) {
                    is LlmChunk.Text -> {
                        // Text of different rounds must not run together.
                        if (text.isEmpty() && anyText) emit(ChatEvent.Text("\n\n"))
                        text.append(chunk.delta)
                        anyText = true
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
            val results = mutableMapOf<ToolCallRequest, ToolResult>()
            val (together, oneByOne) = calls.partition { c -> tools.firstOrNull { it.name == c.toolName }.let { it != null && it.parallel && !it.needsApproval } }
            if (together.isNotEmpty()) {
                together.forEach { emit(ChatEvent.ToolCall(it)) }
                emit(ChatEvent.Status(ChatStatus.RunningTool(together.first().toolName)))
                coroutineScope { together.map { c -> async { c to call(c, tools, approver) } }.awaitAll() }.forEach { (c, result) ->
                    results[c] = result
                    emit(done(c, result, tools))
                }
            }
            oneByOne.forEach { c ->
                emit(ChatEvent.ToolCall(c))
                emit(ChatEvent.Status(ChatStatus.RunningTool(c.toolName)))
                results[c] = call(c, tools, approver).also { emit(done(c, it, tools)) }
            }
            turns += LlmTurn.ToolResults(calls.map(results::getValue))
        }
    }

    private fun done(call: ToolCallRequest, result: ToolResult, tools: List<AiTool>) = ChatEvent.ToolDone(
        call.id, call.toolName, !result.isError,
        result.text.takeIf { !result.isError && tools.any { it.name == call.toolName && it.showsResult } },
    )

    /** Never throws except on cancellation: the model gets the failure as a result and can answer without the tool. */
    private suspend fun call(call: ToolCallRequest, tools: List<AiTool>, approver: ToolApprover): ToolResult {
        fun error(text: String) = ToolResult(call.id, call.toolName, text, isError = true)
        val tool = tools.firstOrNull { it.name == call.toolName } ?: return error("There is no tool with this name.")
        if (tool.needsApproval && !approver.approve(call)) return error("The user did not allow this call. Do not repeat it.")
        return try {
            val text = withTimeout(tool.timeoutMillis ?: limits.callTimeoutMillis) { tool.call(call.args) }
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
}
