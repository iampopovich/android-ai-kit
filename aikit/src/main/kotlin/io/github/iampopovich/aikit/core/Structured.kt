package io.github.iampopovich.aikit.core

import kotlinx.coroutines.flow.toList
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * One request whose answer is an object of [T] instead of text: the JSON schema goes into the prompt, the reply
 * is parsed, and on a mistake the model gets it back [retries] times. Works with every provider, because it does
 * not depend on their JSON modes. Throws [LlmException] with [LlmProblem.BadStructuredAnswer] when it still fails.
 *
 * Like [LlmGateway.stream], it does not check the data consent: do that before putting user data into [user].
 */
public suspend inline fun <reified T : Any> LlmGateway.structured(system: String, user: String, retries: Int = 1): T =
    structured(system, user, serializer<T>(), retries)

public suspend fun <T : Any> LlmGateway.structured(system: String, user: String, serializer: KSerializer<T>, retries: Int = 1): T {
    val prompt = "$system\n\nReply with one JSON object and nothing else. It must match this JSON schema:\n${JsonSchema.of(serializer.descriptor)}"
    val dialog = mutableListOf(ChatMessage(ChatMessage.Role.USER, user))
    var attempt = 0
    while (true) {
        val reply = stream(prompt, dialog.toList()).toList().joinToString("")
        val problem = try {
            return lenientJson.decodeFromString(serializer, StructuredReply.json(reply))
        } catch (e: IllegalArgumentException) { // SerializationException included
            e.message?.lineSequence()?.firstOrNull().orEmpty()
        }
        if (attempt++ >= retries) throw LlmException(LlmProblem.BadStructuredAnswer(problem))
        dialog += ChatMessage(ChatMessage.Role.ASSISTANT, reply.ifBlank { "-" })
        dialog += ChatMessage(ChatMessage.Role.USER, "That was not valid: $problem\nSend the corrected JSON object only.")
    }
}

internal object StructuredReply {
    /** The first complete object of the reply: models like to add a code fence or a sentence around it. */
    fun json(reply: String): String {
        var start = reply.indexOf('{')
        while (start >= 0) {
            val end = close(reply, start)
            if (end > 0) {
                val candidate = reply.substring(start, end)
                if (runCatching { lenientJson.parseToJsonElement(candidate) }.getOrNull() is JsonObject) return candidate
            }
            start = reply.indexOf('{', start + 1)
        }
        throw IllegalArgumentException("no JSON object in the reply")
    }

    /** Index after the brace that closes the one at [start]; -1 when it stays open. Braces in strings do not count. */
    private fun close(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var i = start
        while (i < text.length) {
            when (val c = text[i]) {
                '\\' -> if (inString) i++
                '"' -> inString = !inString
                '{', '}' -> if (!inString) {
                    depth += if (c == '{') 1 else -1
                    if (depth == 0) return i + 1
                }
            }
            i++
        }
        return -1
    }
}
