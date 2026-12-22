package io.github.iampopovich.aikit.agent

import io.github.iampopovich.aikit.core.AiDescription
import io.github.iampopovich.aikit.core.AiKit
import io.github.iampopovich.aikit.core.AiTool
import io.github.iampopovich.aikit.core.AiToolException
import io.github.iampopovich.aikit.core.ChatMessage
import io.github.iampopovich.aikit.core.JsonSchema
import io.github.iampopovich.aikit.core.aiTool
import io.github.iampopovich.aikit.core.lenientJson
import io.github.iampopovich.aikit.memory.MemoryStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The kit's own tools of an [Agent]. */
internal class AgentTools(private val kit: AiKit, private val packOf: () -> DomainPack, private val learning: LearningOptions) {
    private val pack: DomainPack get() = packOf()
    private val notesLock = Mutex()
    private val skillsLock = Mutex()
    private val texts = mutableMapOf<String, List<String>>()
    private val textsLock = Mutex()

    @Serializable
    private enum class Target {
        @SerialName("memory") MEMORY,
        @SerialName("user") USER,
    }

    @Serializable
    private class MemoryArgs(
        @AiDescription("user: notes about the user. memory: facts and lessons for your work.") val target: Target,
        val operations: List<NoteOperation>,
    )

    @Serializable private class NotesArgs(val operations: List<NoteOperation>)
    @Serializable private class QueryArgs(@AiDescription("Key words, in the language of the texts") val query: String)
    @Serializable private class NameArgs(val name: String)
    @Serializable private class IdArgs(val id: String)
    @Serializable private class QuestionArgs(@AiDescription("The complete question with all details from the chat: the expert does not see the chat") val question: String)

    @Serializable
    private enum class SkillAction {
        @SerialName("create") CREATE,
        @SerialName("patch") PATCH,
        @SerialName("delete") DELETE,
    }

    @Serializable
    private class SkillArgs(
        val action: SkillAction,
        @AiDescription("Lowercase letters, digits, - and _") val name: String,
        @AiDescription("create: one line, when to use the skill. patch: the new line, if it changes.") val description: String = "",
        @AiDescription("create: the steps, what to check and the pitfalls, in Markdown") val content: String = "",
        @AiDescription("patch: a part of the content that occurs once") @SerialName("old_text") val oldText: String = "",
        @AiDescription("patch: what replaces old_text") @SerialName("new_text") val newText: String = "",
    )

    @Serializable
    private class ArtifactArgs(
        @AiDescription("Id of the artifact to replace; empty = a new one") val id: String = "",
        val title: String,
        @AiDescription("The complete text in Markdown") val content: String,
    )

    fun memory(): AiTool = aiTool<MemoryArgs>(
        "memory",
        "Changes your notes that are kept between chats. Operations: add, patch (replaces old_text inside one note), remove. All of them are applied or none.",
        needsApproval = learning.confirmMemory,
    ) { args ->
        if (args.target == Target.USER) Notes(kit.memory, MemoryStore.USER, learning.userChars, notesLock).apply(args.operations)
        else Notes(kit.memory, MemoryStore.MAIN, learning.memoryChars, notesLock).apply(args.operations)
    }

    fun expertMemory(document: String): AiTool = aiTool<NotesArgs>(
        "memory",
        "Changes your own notes, kept between consultations: findings about this user in your area and what to follow up. One note = one short sentence; only durable facts, no guesses, no copies of the user's data. Most consultations need no note.",
    ) { Notes(kit.memory, document, learning.expertChars, notesLock).apply(it.operations) }

    /** Learned skills may tell about the user, so without the user's data only those of the pack are visible. */
    suspend fun skills(withLearned: Boolean): List<Skill> {
        val learned = if (withLearned) kit.skills.learned() else emptyList()
        return (learned + pack.skills).distinctBy { it.name }.sortedBy { it.name }
    }

    fun openSkill(visible: List<Skill>): AiTool = aiTool<NameArgs>("skill_open", "Opens a skill from the list of skills.", usesUserData = false) { args ->
        visible.firstOrNull { it.name == args.name }?.content ?: throw AiToolException("There is no skill with this name.")
    }

    fun manageSkill(): AiTool = aiTool<SkillArgs>(
        "skill_manage",
        "Creates, patches or deletes a skill: a reusable way of doing a kind of task. Write rules and reasons, not the story of this chat.",
        needsApproval = learning.confirmSkills,
    ) { args -> skillsLock.withLock { change(args) } }

    private suspend fun change(args: SkillArgs): String {
        val learned = kit.skills.learned()
        val current = (learned + pack.skills).firstOrNull { it.name == args.name }
        if (args.action == SkillAction.DELETE) {
            if (learned.none { it.name == args.name }) throw AiToolException("Only skills you wrote can be deleted.")
            kit.skills.delete(args.name)
            return "Deleted."
        }
        val next = try {
            if (args.action == SkillAction.CREATE) {
                if (current != null) throw AiToolException("This skill exists: open it and patch it.")
                if (learned.size >= learning.maxSkills) throw AiToolException("There are already ${learned.size} skills: merge or delete some first.")
                Skill(args.name, args.description.trim(), args.content.trim())
            } else {
                if (current == null) throw AiToolException("There is no skill with this name.")
                val changed = if (args.oldText.isEmpty()) current.content else {
                    if (current.content.split(args.oldText).size != 2) throw AiToolException("old_text must occur exactly once in the content.")
                    current.content.replace(args.oldText, args.newText)
                }
                Skill(current.name, args.description.trim().ifEmpty { current.description }, changed.trim())
            }
        } catch (e: IllegalArgumentException) {
            throw AiToolException(e.message.orEmpty())
        }
        if (next.content.isEmpty()) throw AiToolException("The content is empty.")
        if (next.content.length > learning.skillChars) throw AiToolException("Too long: ${next.content.length} of ${learning.skillChars} characters.")
        if (next.description.length > 200) throw AiToolException("The description is longer than 200 characters.")
        Untrusted.check(next.description + "\n" + next.content)
        kit.skills.save(next)
        return "Saved."
    }

    fun searchChats(): AiTool = aiTool<QueryArgs>("chat_search", "Searches the texts of all saved chats with the user.") { args ->
        val all = kit.history.all().flatMap { r -> r.messages.map { r to it } }
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        TextSearch.best(args.query, all, 6) { it.second.text }.joinToString("\n\n") { (_, m) ->
            "[${day.format(Date(m.at))}, ${if (m.role == ChatMessage.Role.USER) "user" else "assistant"}] " + m.text.take(700)
        }.ifEmpty { "Nothing found." }
    }

    fun saveArtifact(): AiTool = aiTool<ArtifactArgs>("artifact_save", "Saves a finished result the user can open later outside the chat. Earlier versions are kept.") { args ->
        if (args.title.isBlank() || args.content.isBlank()) throw AiToolException("title and content are required.")
        val existing = kit.artifacts.artifacts()
        if (args.id.isNotEmpty() && existing.none { it.id == args.id }) throw AiToolException("There is no artifact with this id; leave it empty for a new one.")
        val id = args.id.ifEmpty { "a" + ((existing.mapNotNull { it.id.removePrefix("a").toIntOrNull() }.maxOrNull() ?: 0) + 1) }
        kit.artifacts.save(id, args.title, args.content)
        "Saved with id $id."
    }

    fun openArtifact(): AiTool = aiTool<IdArgs>("artifact_open", "Opens a saved artifact.") { args ->
        kit.artifacts.artifacts().firstOrNull { it.id == args.id }?.let { it.title + "\n\n" + it.content } ?: throw AiToolException("There is no artifact with this id.")
    }

    fun searchKnowledge(texts: List<Knowledge>): AiTool =
        aiTool<QueryArgs>("knowledge_search", "Searches the reference texts and returns the passages that fit.", usesUserData = false) { args ->
            lookup(texts, args.query).ifEmpty { "Nothing found." }
        }

    suspend fun lookup(from: List<Knowledge>, query: String): String {
        val pieces = from.flatMap { k -> pieces(k).map { k.title to it } }
        return TextSearch.best(query, pieces, 4) { it.first + "\n" + it.second }.joinToString("\n\n") { "[${it.first}]\n${it.second}" }
    }

    private suspend fun pieces(k: Knowledge): List<String> = textsLock.withLock { texts.getOrPut(k.id + "\n" + k.title) { TextSearch.pieces(k.load()) } }

    companion object {
        val questionSchema: JsonObject = JsonSchema.of(QuestionArgs.serializer().descriptor)

        fun question(args: JsonObject): String = try {
            lenientJson.decodeFromJsonElement(QuestionArgs.serializer(), args).question
        } catch (_: IllegalArgumentException) {
            throw AiToolException("question is required.")
        }
    }
}
