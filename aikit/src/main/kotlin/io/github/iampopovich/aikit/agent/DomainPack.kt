package io.github.iampopovich.aikit.agent

import io.github.iampopovich.aikit.core.AiTool

/**
 * Everything that makes the assistant competent in one area. The app ships it; the kit has no words about any area.
 * All texts here are for the model and are never shown to the user, except [Expert.title].
 */
public class DomainPack(
    /** Who the assistant is in this app and how it answers. */
    public val instructions: String,
    public val experts: List<Expert> = emptyList(),
    public val knowledge: List<Knowledge> = emptyList(),
    /** Skills the assistant has from the first start; it may improve them, the originals stay in the pack. */
    public val skills: List<Skill> = emptyList(),
    /** Functions of the app. Those with [AiTool.needsApproval] are used only by the assistant itself, never by an expert. */
    public val tools: List<AiTool> = emptyList(),
    /** What is worth remembering in this area, added to the kit's own rules of learning. */
    public val remember: String = "",
    /** Rules for the assistant and for every expert alike: safety, how to treat the data. */
    public val rules: String = "",
) {
    init {
        unique("expert", experts.map { it.id })
        unique("knowledge", knowledge.map { it.id })
        unique("skill", skills.map { it.name })
        unique("tool", tools.map { it.name })
        experts.forEach { e ->
            val unknown = e.tools.orEmpty() - tools.map { it.name }.toSet() + (e.knowledge.orEmpty() - knowledge.map { it.id }.toSet())
            require(unknown.isEmpty()) { "expert '${e.id}' refers to unknown tools or knowledge: $unknown" }
        }
    }

    private fun unique(what: String, ids: List<String>) {
        require(ids.toSet().size == ids.size) { "every $what of a pack needs its own id" }
    }
}

/** The app's decision about one question. */
public class Route(
    /** Ids of the experts: null = the model chooses, one answers directly, several are all asked, none = the assistant alone. */
    public val experts: List<String>? = null,
    /** Added to the instructions of the assistant and of the asked experts, e.g. the period the question is about. */
    public val forAll: String = "",
    /** Added to the instructions of whoever answers the user, e.g. the form of the answer. */
    public val forAnswer: String = "",
)

/** A role with its own view, tools, knowledge and notes. [id] names its notes on disk: never rename it. */
public class Expert(
    public val id: String,
    /** Shown to the user while the expert works, in the app language. */
    public val title: String,
    /** One line for the assistant: which questions to bring to this expert. */
    public val focus: String,
    /** Who the expert is, what to look at and in what order. */
    public val instructions: String,
    /** What the expert must not do and when to send the user to a live specialist. Repeated to the assistant itself. */
    public val boundaries: String = "",
    /** Names of the pack's tools this expert may use; null = all. */
    public val tools: Set<String>? = null,
    /** Ids of the pack's knowledge this expert may search; null = all. */
    public val knowledge: Set<String>? = null,
) {
    init {
        require(ID.matches(id)) { "expert id '$id' must match ${ID.pattern}" }
    }

    internal val toolName: String get() = TOOL_PREFIX + id

    internal companion object {
        const val TOOL_PREFIX = "expert_"
        private val ID = Regex("[a-z0-9_-]{1,40}")
    }
}

/** A reference text (Markdown) the assistant searches instead of guessing. [load] is called on the first search. */
public class Knowledge(
    public val id: String,
    /** Named as the source in answers. */
    public val title: String,
    /** One line for the assistant: what can be found here. */
    public val description: String,
    public val load: suspend () -> String,
)

/** How to do one kind of task. The assistant always sees [name] and [description], and opens [content] when needed. */
public data class Skill(val name: String, val description: String, val content: String) {
    init {
        require(NAME.matches(name)) { "skill name '$name' must match ${NAME.pattern}" }
        require(description.isNotBlank() && '\n' !in description) { "skill '$name' needs a description of one line" }
    }

    internal companion object {
        val NAME = Regex("[a-z0-9][a-z0-9_-]{0,63}")
    }
}

/** A finished result worth keeping: a plan, a report, a checklist. */
public data class Artifact(val id: String, val title: String, val content: String, val updatedAt: Long)

/** Limits and freedom of learning. The defaults follow Hermes Agent. */
public data class LearningOptions(
    /** true = every write to the memory asks the user first; the background review then does not touch the memory. */
    val confirmMemory: Boolean = false,
    /** The same for skills. */
    val confirmSkills: Boolean = false,
    /** After this many answers the assistant looks back in the background and saves what it learned; 0 = never. */
    val reviewEvery: Int = 10,
    /** Characters of the assistant's own notes. A full memory makes it merge and drop notes, so it stays useful. */
    val memoryChars: Int = 2_200,
    /** Characters of the notes about the user. */
    val userChars: Int = 1_375,
    /** Characters of the notes of each expert. */
    val expertChars: Int = 1_375,
    val maxSkills: Int = 50,
    val skillChars: Int = 8_000,
)
