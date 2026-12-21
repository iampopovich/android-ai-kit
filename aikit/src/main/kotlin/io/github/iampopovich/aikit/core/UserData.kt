package io.github.iampopovich.aikit.core

import io.github.iampopovich.aikit.memory.MemoryVersion
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Everything the kit knows about the user, for a backup or a move to another phone. No API key, provider or
 * consents: the key cannot leave the Keystore, and a consent must be given again.
 */
@Serializable
public data class UserData(
    val profile: Map<String, String> = emptyMap(),
    val memory: Map<String, List<MemoryVersion>> = emptyMap(),
    val conversations: List<ConversationRecord> = emptyList(),
    val skills: Map<String, List<MemoryVersion>> = emptyMap(),
    val artifacts: Map<String, List<MemoryVersion>> = emptyMap(),
    val version: Int = VERSION,
) {
    public fun toJson(): String = json.encodeToString(serializer(), this)

    public companion object {
        public const val VERSION: Int = 1
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** Throws [IllegalArgumentException] when [text] is not such an export or comes from a newer version. */
        public fun fromJson(text: String): UserData {
            val data = json.decodeFromString(serializer(), text)
            require(data.version <= VERSION) { "the file was made by a newer version (${data.version})" }
            return data
        }
    }
}
