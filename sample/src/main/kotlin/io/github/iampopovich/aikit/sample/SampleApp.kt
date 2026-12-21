package io.github.iampopovich.aikit.sample

import android.app.Application
import io.github.iampopovich.aikit.agent.Agent
import io.github.iampopovich.aikit.agent.DomainPack
import io.github.iampopovich.aikit.agent.Expert
import io.github.iampopovich.aikit.agent.Knowledge
import io.github.iampopovich.aikit.agent.Skill
import io.github.iampopovich.aikit.context.ProfileField
import io.github.iampopovich.aikit.context.contextSource
import io.github.iampopovich.aikit.core.AiDescription
import io.github.iampopovich.aikit.core.AiKit
import io.github.iampopovich.aikit.core.AiKitConfig
import io.github.iampopovich.aikit.core.AiToolException
import io.github.iampopovich.aikit.core.KeyUse
import io.github.iampopovich.aikit.core.LlmProviderKind
import io.github.iampopovich.aikit.core.aiTool
import io.github.iampopovich.aikit.ui.AiChatController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import java.util.Locale

data class Book(val title: String, val pages: Int, val read: Boolean)

@Serializable
class NewBook(
    @AiDescription("Title and author, e.g. \"Dune, Frank Herbert\"") val title: String,
    @AiDescription("Number of pages") val pages: Int,
)

/** All the wiring a host needs; with Hilt or Koin the same objects are singletons of the graph. */
class SampleApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val books = MutableStateFlow(listOf(Book("Roadside Picnic, Strugatsky", 224, true), Book("Solaris, Stanislaw Lem", 204, false)))

    val profileFields = listOf(
        ProfileField("genres", "Favourite genres", "Science fiction, history"),
        ProfileField("pace", "Reading pace", options = listOf("A book a week", "A book a month", "Rarely")),
    )

    val sources = listOf(
        contextSource("books", "Reading list") {
            books.value.joinToString("\n") { "${it.title}; ${it.pages} pages; ${if (it.read) "read" else "not read yet"}" }
        },
    )

    private val addBook = aiTool<NewBook>("add_book", "Adds a book to the user's reading list.", needsApproval = true) { book ->
        if (books.value.any { it.title.equals(book.title, ignoreCase = true) }) throw AiToolException("This book is already in the list.")
        books.update { it + Book(book.title, book.pages, read = false) }
        "Added."
    }

    private val pack = DomainPack(
        instructions = "You help the user choose what to read. Suggest at most three books at a time.",
        experts = listOf(
            Expert("critic", "Critic", "quality, style and place of a book in literature", "You judge books by their text, not by their fame."),
            Expert("librarian", "Librarian", "what to read next, order of series, reading plans", "You start from what the user has already read and their pace."),
        ),
        knowledge = listOf(
            Knowledge("lengths", "Reading times", "how long it takes to read a book") {
                "# Pages per hour\n\nAn average reader reads about 40 pages of fiction per hour.\n\n# Dense books\n\nNon-fiction takes about twice as long."
            },
        ),
        skills = listOf(Skill("reading-plan", "When the user wants a plan for reading.", "1. Ask how many evenings a week they read.\n2. Count with knowledge_search.\n3. Save the plan as an artifact.")),
        tools = listOf(addBook),
    )

    lateinit var kit: AiKit
        private set
    lateinit var agent: Agent
        private set
    lateinit var chat: AiChatController
        private set

    override fun onCreate() {
        super.onCreate()
        kit = AiKit.create(
            this,
            AiKitConfig(
                providers = LlmProviderKind.entries +
                    LlmProviderKind.openAiCompatible("MOCK", "Mock server (tools/mock_openai_server.py)", "http://127.0.0.1:8089/v1", KeyUse.NONE),
                languageTag = { Locale.getDefault().toLanguageTag() },
            ),
        )
        agent = kit.agent(pack, scope, sources, profileFields)
        chat = AiChatController(agent.gateway, kit.chatPrefs, scope, keepsConversations = true, onAnswer = agent::onAnswer)
    }
}
