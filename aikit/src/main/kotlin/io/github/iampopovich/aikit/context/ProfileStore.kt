package io.github.iampopovich.aikit.context

import io.github.iampopovich.aikit.core.SecretCipher
import io.github.iampopovich.aikit.core.TextFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * One thing the user tells about themselves. The host decides what to ask: "Allergies" in a recipe app,
 * "Home currency" in a budget app. [id] is stored on disk; [promptName] is how the model sees the field.
 */
public data class ProfileField(
    val id: String,
    /** Shown to the user, in the app language. */
    val label: String,
    val hint: String = "",
    val multiline: Boolean = false,
    /** Not empty = the user picks one of these instead of typing. */
    val options: List<String> = emptyList(),
    val promptName: String = label,
)

/** What the user wrote about themselves: field id -> value. Only the user changes it, never the model. */
public interface ProfileStore {
    public val values: Flow<Map<String, String>>
    public suspend fun current(): Map<String, String>

    /** Blank [value] = the field is empty. */
    public suspend fun set(fieldId: String, value: String)
    public suspend fun replaceAll(values: Map<String, String>)
    public suspend fun clear(): Unit = replaceAll(emptyMap())
}

internal class FileProfileStore(file: File, cipher: SecretCipher? = null) : ProfileStore {
    private val text = TextFile(file, cipher)
    private val mutex = Mutex()
    private val serializer = MapSerializer(String.serializer(), String.serializer())
    private val cache = MutableStateFlow<Map<String, String>?>(null)

    private suspend fun <T> locked(block: () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    private fun read() = cache.value ?: text.read { Json.decodeFromString(serializer, it) }.orEmpty().also { cache.value = it }

    private fun write(values: Map<String, String>) {
        text.write(Json.encodeToString(serializer, values))
        cache.value = values
    }

    override val values: Flow<Map<String, String>> = cache.onStart { current() }.filterNotNull()

    override suspend fun current(): Map<String, String> = locked { read() }

    override suspend fun set(fieldId: String, value: String): Unit = locked {
        write(if (value.isBlank()) read() - fieldId else read() + (fieldId to value.trim()))
    }

    override suspend fun replaceAll(values: Map<String, String>): Unit = locked { write(values.filterValues { it.isNotBlank() }) }
}
