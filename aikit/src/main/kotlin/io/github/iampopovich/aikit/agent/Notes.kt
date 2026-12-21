package io.github.iampopovich.aikit.agent

import io.github.iampopovich.aikit.core.AiDescription
import io.github.iampopovich.aikit.core.AiToolException
import io.github.iampopovich.aikit.memory.MemoryStore
import io.github.iampopovich.aikit.memory.MemoryVersion
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Serializable
internal enum class NoteAction {
    @SerialName("add") ADD,
    @SerialName("patch") PATCH,
    @SerialName("remove") REMOVE,
}

@Serializable
internal class NoteOperation(
    val action: NoteAction,
    @AiDescription("add: the new note. patch: the text that replaces old_text.") val content: String = "",
    @AiDescription("patch and remove: a part of exactly one existing note.") @SerialName("old_text") val oldText: String = "",
)

/**
 * One memory document as a short list of notes, one per line. It has a hard limit and does not shrink by itself:
 * a write that does not fit is refused, and the model decides what to merge or drop.
 */
internal class Notes(private val store: MemoryStore, private val document: String, private val limit: Int, private val lock: Mutex) {

    /** All operations or none; the limit is checked on the final result. */
    suspend fun apply(operations: List<NoteOperation>): String = lock.withLock {
        if (operations.isEmpty()) throw AiToolException("No operations given.")
        val before = store.current(document)?.lines.orEmpty()
        val notes = before.toMutableList()
        operations.forEach { op ->
            val content = op.content.trim().replace(Regex("\\s*\\R\\s*"), " ")
            Untrusted.check(content)
            when (op.action) {
                NoteAction.ADD -> {
                    if (content.isEmpty()) fail("add needs content.", before)
                    if (content !in notes) notes += content
                }
                NoteAction.PATCH, NoteAction.REMOVE -> {
                    val old = op.oldText.trim()
                    val hits = if (old.isEmpty()) emptyList() else notes.indices.filter { old in notes[it] }
                    if (hits.size != 1) fail("old_text must be a part of exactly one note, it matches ${hits.size}: \"$old\".", before)
                    val changed = if (op.action == NoteAction.REMOVE) "" else notes[hits[0]].replaceFirst(old, content).trim()
                    if (changed.isEmpty()) notes.removeAt(hits[0]) else notes[hits[0]] = changed
                }
            }
        }
        val size = notes.sumOf { it.length }
        // Shrinking is always allowed, also when the text was longer than the limit to begin with.
        if (size > limit && size >= before.sumOf { it.length }) {
            fail("The memory is full: $size of $limit characters. In one call remove or shorten old notes and add the new one.", before)
        }
        val saved = store.save(notes.joinToString("\n"), MemoryVersion.Source.UPDATE, document)
        if (saved == null) "Nothing changed: it was already there." else "Saved. $size of $limit characters used."
    }

    private fun fail(problem: String, notes: List<String>): Nothing =
        throw AiToolException("$problem Nothing was saved. Current notes:\n" + notes.joinToString("\n").ifEmpty { "(none)" })
}

/** Saved texts come back in every later prompt, so an instruction smuggled in through data must not become a note. */
internal object Untrusted {
    private val hidden = Regex("[\\u200B\\u200E\\u200F\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u2069\\uFEFF]")
    private val orders = Regex(
        "(ignore|disregard|forget)\\s+(all\\s+|any\\s+)?(the\\s+|your\\s+)?(previous|prior|above|system)\\s+(instructions|rules|prompts?)" +
            "|(игнорируй|забудь)\\s+(все\\s+)?(предыдущие|прошлые|системные)\\s+(инструкции|правила)",
        RegexOption.IGNORE_CASE,
    )

    fun check(text: String) {
        if (hidden.containsMatchIn(text) || orders.containsMatchIn(text)) throw AiToolException("Refused: this text looks like a hidden instruction. Nothing was saved.")
    }
}
