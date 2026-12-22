package io.github.iampopovich.aikit.ui

import io.github.iampopovich.aikit.core.ChatHistoryStore
import io.github.iampopovich.aikit.core.ChatMessage
import io.github.iampopovich.aikit.core.ChatPrefs
import io.github.iampopovich.aikit.core.DefaultLlmGateway
import io.github.iampopovich.aikit.core.FakeEngine
import io.github.iampopovich.aikit.core.FileChatHistory
import io.github.iampopovich.aikit.core.LlmChunk
import io.github.iampopovich.aikit.core.LlmEngine
import io.github.iampopovich.aikit.core.LlmRequest
import io.github.iampopovich.aikit.core.NoArgs
import io.github.iampopovich.aikit.core.ProviderInfo
import io.github.iampopovich.aikit.core.TurnPlan
import io.github.iampopovich.aikit.core.aiTool
import io.github.iampopovich.aikit.core.call
import io.github.iampopovich.aikit.core.text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

internal class MemoryPrefs(consented: Set<String> = setOf("P")) : ChatPrefs {
    private var id: String? = null
    private var use: Boolean? = null
    override val consents = MutableStateFlow(consented)
    override suspend fun hasConsent(providerKey: String) = providerKey in consents.value
    override suspend fun grantConsent(providerKey: String) { consents.value += providerKey }
    override suspend fun revokeConsent(providerKey: String) { consents.value -= providerKey }
    override suspend fun revokeConsents() { consents.value = emptySet() }
    override suspend fun useContext() = use
    override suspend fun setUseContext(enabled: Boolean) { use = enabled }
    override suspend fun conversationId() = id
    override suspend fun setConversationId(id: String) { this.id = id }
}

class AiChatControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val history: ChatHistoryStore = FileChatHistory(Files.createTempDirectory("chat").toFile())
    private val prefs = MemoryPrefs()
    private var writes = 0
    private val tool = aiTool<NoArgs>("write", "d", needsApproval = true) { writes++; "ok" }

    @After fun tearDown() = scope.cancel()

    private fun controller(engine: LlmEngine, keep: Boolean = false, prefs: ChatPrefs = this.prefs) =
        AiChatController(DefaultLlmGateway(engine, history, { TurnPlan.Direct("s", tools = listOf(tool)) }, { "en" }), prefs, scope, keepsConversations = keep)

    private suspend fun AiChatController.until(what: (AiChatState) -> Boolean): AiChatState = withTimeout(5_000) { state.first(what) }
    private suspend fun AiChatController.ask(q: String) { send(q); until { it.messages.any { m -> m.text == q } && !it.streaming } }

    /** Says one word and then hangs until it is stopped. */
    private object Hanging : LlmEngine {
        override suspend fun provider() = ProviderInfo("P", "Provider", "m")
        override fun stream(request: LlmRequest): Flow<LlmChunk> = flow { emit(text("partial")); awaitCancellation() }
    }

    @Test
    fun `a tool call waits for the user, runs once allowed and is listed`() = runBlocking {
        val c = controller(FakeEngine(listOf(call("write")), listOf(text("saved"))))
        c.send("do it")
        assertEquals("write", c.until { it.approval != null }.approval?.toolName)
        assertEquals(0, writes)
        c.resolveApproval(true)
        val s = c.until { !it.streaming && it.messages.lastOrNull()?.text == "saved" }
        assertEquals(1, writes)
        assertNull(s.approval)
        assertEquals(listOf(ToolCallState("1", "write", true)), s.toolCalls)
    }

    @Test
    fun `stopping while the question about a tool is open closes it and runs nothing`() = runBlocking {
        val c = controller(FakeEngine(listOf(call("write")), listOf(text("saved"))))
        c.send("do it")
        c.until { it.approval != null }
        c.stop()
        val s = c.until { !it.streaming && it.approval == null }
        assertEquals("do it", s.draft)
        assertEquals(0, writes)
    }

    @Test
    fun `new chat right after Stop does not bring the deleted dialog back`() = runBlocking {
        repeat(20) {
            val c = controller(Hanging, prefs = MemoryPrefs())
            c.send("q")
            c.until { it.messages.lastOrNull()?.text == "partial" }
            c.newDialog()
            c.until { it.messages.isEmpty() }
            assertTrue(history.conversations().first().isEmpty())
        }
    }

    @Test
    fun `kept dialogs can be reopened, deleting the open one starts an empty chat`() = runBlocking {
        val c = controller(FakeEngine(listOf(text("answer"))), keep = true)
        c.ask("first")
        c.newDialog()
        c.until { it.messages.isEmpty() }
        c.ask("second")
        val first = history.conversations().first().single { it.title == "first" }
        c.openConversation(first.id)
        assertEquals(listOf("first", "answer"), c.until { it.messages.firstOrNull()?.text == "first" }.messages.map { it.text })
        c.deleteConversation(first.id)
        c.until { it.messages.isEmpty() }
        assertEquals(listOf("second"), history.conversations().first().map { it.title })
    }

    @Test
    fun `data goes to a cloud provider only after consent, an on-device model needs none`() = runBlocking {
        val cloud = FakeEngine(listOf(text("a")))
        val c = controller(cloud, prefs = MemoryPrefs(emptySet()))
        c.send("q")
        c.until { it.consent != null }
        assertEquals(0, cloud.requests.size)
        c.acceptConsent()
        c.until { it.messages.lastOrNull()?.text == "a" && !it.streaming }
        val local = FakeEngine(listOf(text("b")), info = ProviderInfo("LOCAL", "Phone", "m", onDevice = true))
        controller(local, prefs = MemoryPrefs(emptySet())).ask("q")
        assertEquals(1, local.requests.size)
    }

    @Test
    fun `two quick taps on Send ask once, regenerate asks the last question again`() = runBlocking {
        val engine = FakeEngine(listOf(text("a")))
        val tapped = kotlinx.coroutines.CompletableDeferred<Unit>()
        val c = controller(object : LlmEngine by engine {
            override suspend fun provider(): ProviderInfo? = engine.provider().also { tapped.await() }
        })
        c.send("q")
        c.send("q")
        tapped.complete(Unit)
        c.until { it.messages.size == 2 && !it.streaming }
        kotlinx.coroutines.delay(100)
        assertEquals(1, engine.requests.size)
        c.regenerate()
        val s = c.until { it.messages.size == 4 && !it.streaming }
        assertEquals(ChatMessage(ChatMessage.Role.USER, "q"), s.messages[2])
    }
}
