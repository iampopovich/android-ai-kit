package io.github.iampopovich.aikit.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * A function of the host app that the model may call. Create one from a `@Serializable` argument class with
 * [aiTool], or implement the interface with a raw JSON schema (e.g. tools that come from an MCP server).
 */
public interface AiTool {
    /** Latin letters, digits, `_` and `-`, at most 64 characters (a rule of the providers). */
    public val name: String

    /** For the model: what it does and when to call it. */
    public val description: String

    /** JSON schema of the arguments: an object with `properties` and `required`. */
    public val parameters: JsonObject

    /** Ask the user before every call. Set it for anything that changes data or costs money. */
    public val needsApproval: Boolean get() = false

    /**
     * The result contains the user's data, so the tool is offered only while "use my data" is on (which needs
     * the user's consent). true by default: forgetting to think about it must not leak data.
     */
    public val usesUserData: Boolean get() = true

    /** Several calls of one round may run at the same time. Only for tools that change nothing in the app. */
    public val parallel: Boolean get() = false

    /** The result is a text worth reading for the user too: the chat offers it under the answer. */
    public val showsResult: Boolean get() = false

    /** Time limit of one call; null = [ToolLimits.callTimeoutMillis]. */
    public val timeoutMillis: Long? get() = null

    /** Result for the model, text or compact JSON. Throw [AiToolException] to tell the model what went wrong. */
    public suspend fun call(args: JsonObject): String
}

/** A failure whose [message] may be sent to the model. Texts of all other exceptions stay on the device. */
public class AiToolException(message: String) : Exception(message)

/** Arguments of a tool that takes none. */
@Serializable
public class NoArgs

/** A call the model wants to make; [args] as it sent them. */
public data class ToolCallRequest(val id: String, val toolName: String, val args: JsonObject)

/** Decides about calls of tools with [AiTool.needsApproval]. */
public fun interface ToolApprover {
    public suspend fun approve(call: ToolCallRequest): Boolean

    public companion object {
        /** Default without a UI that can ask: such calls are refused. */
        public val DenyAll: ToolApprover = ToolApprover { false }
    }
}

/** Tool from a `@Serializable` argument class; describe its properties with [AiDescription]. */
public inline fun <reified A : Any> aiTool(
    name: String,
    description: String,
    needsApproval: Boolean = false,
    usesUserData: Boolean = true,
    noinline block: suspend (A) -> String,
): AiTool = aiTool(name, description, serializer<A>(), needsApproval, usesUserData, block)

public fun <A : Any> aiTool(
    name: String,
    description: String,
    serializer: KSerializer<A>,
    needsApproval: Boolean = false,
    usesUserData: Boolean = true,
    block: suspend (A) -> String,
): AiTool {
    require(TOOL_NAME.matches(name)) { "tool name '$name' must match ${TOOL_NAME.pattern}" }
    return SerializerTool(name, description, serializer, needsApproval, usesUserData, block)
}

private val TOOL_NAME = Regex("[a-zA-Z0-9_-]{1,64}")

/** Models send numbers as strings and invent keys: read what can be read. */
internal val lenientJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
}

private class SerializerTool<A : Any>(
    override val name: String,
    override val description: String,
    private val serializer: KSerializer<A>,
    override val needsApproval: Boolean,
    override val usesUserData: Boolean,
    private val block: suspend (A) -> String,
) : AiTool {
    override val parameters: JsonObject = JsonSchema.of(serializer.descriptor)

    override suspend fun call(args: JsonObject): String {
        val parsed = try {
            lenientJson.decodeFromJsonElement(serializer, args)
        } catch (e: IllegalArgumentException) { // SerializationException included
            throw AiToolException("Invalid arguments: ${e.message?.lineSequence()?.firstOrNull()}")
        }
        return block(parsed)
    }
}
