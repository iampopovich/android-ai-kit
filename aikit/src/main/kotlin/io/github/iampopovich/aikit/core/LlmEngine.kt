package io.github.iampopovich.aikit.core

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement

/** Generation parameters; null = the provider's default. [extra] = provider-specific request body fields. */
public data class GenerationOptions(
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val extra: Map<String, JsonElement> = emptyMap(),
)

/** One message of a request to an engine, tool rounds included. */
public sealed interface LlmTurn {
    public data class User(val text: String) : LlmTurn

    /** [carry] = what the engine attached with [LlmChunk.Carry] and wants back in the next round. */
    public data class Assistant(val text: String, val calls: List<ToolCallRequest> = emptyList(), val carry: Any? = null) : LlmTurn
    public data class ToolResults(val results: List<ToolResult>) : LlmTurn
}

public data class ToolResult(val callId: String, val toolName: String, val text: String, val isError: Boolean = false)

public data class LlmRequest(
    val system: String,
    val turns: List<LlmTurn>,
    val tools: List<AiTool> = emptyList(),
    /** false = the last round: [tools] stay declared (some APIs require it), but the model must answer in text. */
    val allowToolCalls: Boolean = true,
    val options: GenerationOptions = GenerationOptions(),
)

public sealed interface LlmChunk {
    public data class Text(val delta: String) : LlmChunk
    public data class Reasoning(val delta: String) : LlmChunk
    public data class ToolCall(val call: ToolCallRequest) : LlmChunk
    public data class Usage(val inputTokens: Int?, val outputTokens: Int?) : LlmChunk

    /** Opaque engine state of this round, returned in [LlmTurn.Assistant.carry]. */
    public data class Carry(val value: Any) : LlmChunk
}

/**
 * What a model can do. [contextTokens] = its whole context when that is small (a model on the phone); null = plenty.
 * An engine that throws [LlmProblem.TooLong] must report a smaller context from then on: the chat plans the request again.
 */
public data class EngineLimits(val toolCalls: Boolean = true, val contextTokens: Int? = null)

/**
 * What talks to a model. The default engine uses what the user chose in the settings: a provider or a model on the
 * phone. Pass your own to [AiKit.gateway] for your backend: chat, tools, history, memory and UI work unchanged.
 */
public interface LlmEngine {
    /** Where requests go; null = not configured. Set [ProviderInfo.onDevice] when the data never leaves the phone. */
    public suspend fun provider(): ProviderInfo?

    /** Asked on every question: the user may switch between a cloud model and one on the phone. */
    public suspend fun limits(): EngineLimits = EngineLimits()

    /**
     * One model answer, piece by piece. Failures are thrown from the flow as [LlmException]. The Stop button cancels the
     * collection: the engine must then stop the model itself, not only the flow, or it goes on computing or billing.
     */
    public fun stream(request: LlmRequest): Flow<LlmChunk>
}
