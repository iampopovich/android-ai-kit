package io.github.iampopovich.aikit.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/** A saved dialog in the list of chats. */
public data class Conversation(val id: String, val title: String, val createdAt: Long, val updatedAt: Long, val messageCount: Int)

@Serializable
public data class SavedMessage(val role: ChatMessage.Role, val text: String, val at: Long)

/** A dialog with its content, as stored and as exported. Empty [title] = the first question serves as one. */
@Serializable
public data class ConversationRecord(val id: String, val title: String = "", val messages: List<SavedMessage> = emptyList())

/** Saved chat dialogs: question and answer texts only (no tool calls, no reasoning, no prompts). */
public interface ChatHistoryStore {
    /** All dialogs, the most recently used first. */
    public fun conversations(): Flow<List<Conversation>>

    public suspend fun transcript(conversationId: String): List<ChatMessage>
    public suspend fun delete(conversationId: String)

    /** Appends finished turns; only the gateway writes. */
    public suspend fun append(conversationId: String, messages: List<ChatMessage>)

    /** Empty [title] = back to the first question. */
    public suspend fun rename(conversationId: String, title: String)

    /** Dialogs whose title or messages contain [query], ignoring case. */
    public suspend fun search(query: String): List<Conversation>

    public suspend fun deleteAll()

    /** Everything, for the host's export. */
    public suspend fun all(): List<ConversationRecord>

    /** Replaces everything with [records] (import). */
    public suspend fun replaceAll(records: List<ConversationRecord>)

    public companion object {
        /** How many recent messages go to the model as context (≈10 question-answer pairs). */
        public const val WINDOW: Int = 20
    }
}

/**
 * One small JSON file per conversation in the app's private files dir. A chat has tens of messages, so a
 * database would be more machinery than data. A host with thousands of dialogs passes its own store.
 */
internal class FileChatHistory(
    private val dir: File,
    private val cipher: SecretCipher? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : ChatHistoryStore {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val changes = MutableStateFlow(0)

    private fun name(id: String) = id.replace(UNSAFE, "_") + ".json"
    private fun file(id: String, root: File = dir) = TextFile(File(root, name(id)), cipher)

    private fun parse(id: String, text: String): ConversationRecord {
        // Before aikit was a separate library a file was a bare message list without id and title.
        if (text.trimStart().startsWith("[")) return ConversationRecord(id, messages = json.decodeFromString(ListSerializer(SavedMessage.serializer()), text))
        return json.decodeFromString(ConversationRecord.serializer(), text)
    }

    private fun read(id: String): ConversationRecord? = file(id).read { parse(id, it) }

    private fun readAll(): List<ConversationRecord> =
        dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f -> TextFile(f, cipher).read { parse(f.name.removeSuffix(".json"), it) } }

    private suspend fun <T> locked(changing: Boolean = false, block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { block() }.also { if (changing) changes.update { it + 1 } }
    }

    private fun summary(r: ConversationRecord): Conversation {
        val first = r.messages.firstOrNull { it.role == ChatMessage.Role.USER }?.text.orEmpty()
        val title = r.title.ifBlank { first.trim().lineSequence().first().let { if (it.length <= TITLE) it else it.take(TITLE).trimEnd() + "…" } }
        return Conversation(r.id, title, r.messages.firstOrNull()?.at ?: 0, r.messages.lastOrNull()?.at ?: 0, r.messages.size)
    }

    private fun List<ConversationRecord>.summaries() = map(::summary).sortedByDescending { it.updatedAt }

    override fun conversations(): Flow<List<Conversation>> = changes.map { locked { readAll().summaries() } }

    override suspend fun transcript(conversationId: String): List<ChatMessage> =
        locked { read(conversationId)?.messages.orEmpty().map { ChatMessage(it.role, it.text) } }

    override suspend fun append(conversationId: String, messages: List<ChatMessage>): Unit = locked(changing = true) {
        val now = clock()
        val old = read(conversationId) ?: ConversationRecord(conversationId)
        write(old.copy(messages = old.messages + messages.map { SavedMessage(it.role, it.text, now) }))
    }

    private fun write(record: ConversationRecord, root: File = dir) = file(record.id, root).write(json.encodeToString(ConversationRecord.serializer(), record))

    override suspend fun rename(conversationId: String, title: String): Unit = locked(changing = true) {
        read(conversationId)?.let { write(it.copy(title = title.trim())) }
    }

    override suspend fun search(query: String): List<Conversation> {
        val q = query.trim()
        return locked { readAll().filter { r -> r.title.contains(q, true) || r.messages.any { it.text.contains(q, true) } }.summaries() }
    }

    override suspend fun delete(conversationId: String): Unit = locked(changing = true) { file(conversationId).file.delete() }

    override suspend fun deleteAll(): Unit = locked(changing = true) { dir.deleteRecursively() }

    override suspend fun all(): List<ConversationRecord> = locked { readAll().sortedBy { it.messages.firstOrNull()?.at ?: 0 } }

    /** Written next to the current dir and swapped in, so a failure half-way keeps the old dialogs. */
    override suspend fun replaceAll(records: List<ConversationRecord>): Unit = locked(changing = true) {
        val fresh = File(dir.parentFile, dir.name + ".new")
        val old = File(dir.parentFile, dir.name + ".old")
        fresh.deleteRecursively()
        old.deleteRecursively()
        check(fresh.mkdirs()) { "cannot create $fresh" }
        records.forEach { write(it, fresh) }
        if (dir.exists()) check(dir.renameTo(old)) { "cannot move $dir" }
        if (!fresh.renameTo(dir)) {
            old.renameTo(dir)
            error("cannot replace $dir")
        }
        old.deleteRecursively()
    }

    private companion object {
        val UNSAFE = Regex("[^A-Za-z0-9_-]")
        const val TITLE = 60
    }
}

/**
 * Consent to send the host app's data (per provider: a new provider asks again), the "use my data" toggle
 * and the current conversation id.
 */
public interface ChatPrefs {
    /** Provider keys ([ProviderInfo.key]) the user allowed to receive the app's data. */
    public val consents: Flow<Set<String>>
    public suspend fun hasConsent(providerKey: String): Boolean
    public suspend fun grantConsent(providerKey: String)
    public suspend fun revokeConsent(providerKey: String)
    public suspend fun revokeConsents()
    /** null = the user has not chosen yet (the host decides the default). */
    public suspend fun useContext(): Boolean?
    public suspend fun setUseContext(enabled: Boolean)
    public suspend fun conversationId(): String?
    public suspend fun setConversationId(id: String)

    /** Ids of the context sources ([io.github.iampopovich.aikit.context.ContextSource]) the user switched off. */
    public val disabledSources: Flow<Set<String>> get() = flowOf(emptySet())
    public suspend fun setSourceEnabled(sourceId: String, enabled: Boolean) {}

    /** Everything above, consents included. */
    public suspend fun clear() { revokeConsents() }
}

internal class DataStoreChatPrefs(private val store: DataStore<Preferences>) : ChatPrefs {
    override val consents: Flow<Set<String>> = store.data.map { it[CONSENT].orEmpty() }

    override suspend fun hasConsent(providerKey: String) = consents.first().contains(providerKey)

    override suspend fun grantConsent(providerKey: String) {
        store.edit { it[CONSENT] = it[CONSENT].orEmpty() + providerKey }
    }

    override suspend fun revokeConsent(providerKey: String) {
        store.edit { it[CONSENT] = it[CONSENT].orEmpty() - providerKey }
    }

    override suspend fun revokeConsents() {
        store.edit { it.remove(CONSENT) }
    }

    override suspend fun useContext(): Boolean? = store.data.first()[USE_CONTEXT]

    override suspend fun setUseContext(enabled: Boolean) {
        store.edit { it[USE_CONTEXT] = enabled }
    }

    override suspend fun conversationId(): String? = store.data.first()[CONVERSATION]

    override suspend fun setConversationId(id: String) {
        store.edit { it[CONVERSATION] = id }
    }

    override val disabledSources: Flow<Set<String>> = store.data.map { it[DISABLED].orEmpty() }

    override suspend fun setSourceEnabled(sourceId: String, enabled: Boolean) {
        store.edit { it[DISABLED] = if (enabled) it[DISABLED].orEmpty() - sourceId else it[DISABLED].orEmpty() + sourceId }
    }

    override suspend fun clear() {
        store.edit { it.clear() }
    }

    private companion object {
        val CONSENT = stringSetPreferencesKey("data_consent")
        val USE_CONTEXT = booleanPreferencesKey("use_context")
        val DISABLED = stringSetPreferencesKey("disabled_sources")
        val CONVERSATION = stringPreferencesKey("conversation_id")
    }
}
