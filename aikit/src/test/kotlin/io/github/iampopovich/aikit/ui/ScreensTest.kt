package io.github.iampopovich.aikit.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.sun.net.httpserver.HttpServer
import io.github.iampopovich.aikit.context.ProfileField
import io.github.iampopovich.aikit.context.contextSource
import io.github.iampopovich.aikit.core.AiKit
import io.github.iampopovich.aikit.core.AiKitConfig
import io.github.iampopovich.aikit.core.AiStores
import io.github.iampopovich.aikit.core.FakeEngine
import io.github.iampopovich.aikit.core.KeyUse
import io.github.iampopovich.aikit.core.LlmProviderKind
import io.github.iampopovich.aikit.core.ReversingCipher
import io.github.iampopovich.aikit.core.UserData
import io.github.iampopovich.aikit.core.aiTool
import io.github.iampopovich.aikit.core.call
import io.github.iampopovich.aikit.core.text
import io.github.iampopovich.aikit.memory.MemoryVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetSocketAddress

/**
 * The screens on the JVM through the public API, wired the way a host does it. Dialogs with a text field are not
 * opened here: under Robolectric 4.18 even a bare AlertDialog with OutlinedTextField never becomes idle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp")
class ScreensTest {
    @get:Rule val compose = createComposeRule()
    private var server: HttpServer? = null
    private var kit: AiKit = kit()

    @After fun tearDown() {
        server?.stop(0)
        kit.close()
    }

    private fun kit(providers: List<LlmProviderKind> = LlmProviderKind.entries) = AiKit.create(
        RuntimeEnvironment.getApplication(), AiKitConfig(providers = providers, stores = AiStores(cipher = ReversingCipher)),
    )

    private fun show(content: @Composable () -> Unit) = compose.setContent { MaterialTheme { content() } }
    private fun waitFor(text: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Serializable private class Note(val text: String)

    @Test
    fun `chat with consent, a tool approval, host labels and replaced parts`() {
        val saved = mutableListOf<String>()
        val tool = aiTool<Note>("save_note", "d", needsApproval = true) { saved += it.text; "ok" }
        val engine = FakeEngine(listOf(call("save_note", "text" to "Buy milk")), listOf(text("Saved **it**")))
        val gateway = kit.gateway(kit.contextPlanner({ "You help." }, listOf(contextSource("n", "Notes") { "none" }), tools = { listOf(tool) }), engine)
        val chat = AiChatController(gateway, kit.chatPrefs, CoroutineScope(SupervisorJob() + Dispatchers.Main))
        show {
            AiChatScreen(
                chat, onOpenSettings = {}, context = ChatContextOptions.Toggle("Use my notes", listOf("your notes")),
                suggestions = listOf("Note: buy milk"), toolLabel = { "Save a note" },
                slots = AiChatSlots(answerActions = { Text("Share") }),
            )
        }
        waitFor("Note: buy milk")
        compose.onNodeWithText("Note: buy milk").performClick()
        compose.onNodeWithContentDescription("Send").performClick()
        waitFor("Send your data to the AI provider?")
        compose.onNodeWithText("• your notes").assertIsDisplayed()
        assertEquals(0, engine.requests.size)
        compose.onNodeWithText("Allow").performClick()
        waitFor("Allow “Save a note”?")
        compose.onNodeWithText("text: Buy milk").assertIsDisplayed()
        assertTrue(saved.isEmpty())
        compose.onNodeWithText("Allow").performClick()
        waitFor("Used: Save a note")
        assertEquals(listOf("Buy milk"), saved)
        compose.onNodeWithText("Saved it").assertIsDisplayed()
        compose.onNodeWithText("Share").assertIsDisplayed()
        compose.onNodeWithContentDescription("Answer again").assertIsDisplayed()
        assertTrue("## Notes" in engine.requests.first().system)
    }

    @Test
    fun `wizard connects a host provider and saves the model from the live list`() {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/v1/models") { ex ->
            val body = """{"object":"list","data":[{"id":"acme-1","object":"model","created":1,"owned_by":"a"}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        http.start()
        server = http
        kit.close()
        kit = kit(listOf(LlmProviderKind.openAiCompatible("ACME", "Acme cloud", "http://127.0.0.1:${http.address.port}/v1", KeyUse.NONE)))
        show { AiSettingsScreen(kit, onBack = {}) }
        waitFor("Acme cloud")
        compose.onAllNodesWithText("OpenRouter").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
        compose.onNodeWithText("Check connection").performClick()
        waitFor("acme-1")
        compose.onNodeWithText("acme-1").performClick()
        compose.onNodeWithText("Save").performClick()
        waitFor("Acme cloud · acme-1")
        assertEquals("ACME", runBlocking { kit.settings.settings.first() }?.provider?.name)
    }

    @Test
    fun `profile fields and data sources are edited in place`() {
        val fields = listOf(ProfileField("diet", "Diet", options = listOf("Vegan", "Any")), ProfileField("name", "Name"))
        show {
            androidx.compose.foundation.layout.Column {
                AiProfileList(kit, fields)
                AiContextSourceList(kit, listOf(contextSource("fridge", "My fridge") { "" }))
            }
        }
        compose.onNodeWithText("Diet").performClick()
        compose.onNodeWithText("Vegan").performClick()
        waitFor("Vegan")
        compose.onNodeWithText("My fridge").performClick()
        compose.waitUntil(5_000) { runBlocking { kit.chatPrefs.disabledSources.first() } == setOf("fridge") }
        assertEquals(mapOf("diet" to "Vegan"), runBlocking { kit.profile.current() })
    }

    @Test
    fun `memory is shown, a line is deleted and an old version restored`() {
        runBlocking { kit.memory.save("Likes tea\nLives in Riga", MemoryVersion.Source.UPDATE) }
        show { AiMemoryScreen(kit, onBack = {}) }
        waitFor("Likes tea")
        compose.onNodeWithText("Add a note").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Delete this line")[0].performClick()
        compose.waitUntil(5_000) { runBlocking { kit.memory.current() }?.text == "Lives in Riga" }
        compose.onNodeWithContentDescription("Version history").performClick()
        compose.onNodeWithText("Restore").performClick()
        compose.waitUntil(5_000) { runBlocking { kit.memory.current() }?.text == "Likes tea\nLives in Riga" }
    }

    @Test
    fun `chats are listed, found and deleted`() {
        val engine = FakeEngine(listOf(text("a")))
        val chat = AiChatController(kit.gateway(engine = engine), kit.chatPrefs, CoroutineScope(SupervisorJob() + Dispatchers.Main), contextAvailable = false, keepsConversations = true)
        show { AiConversationsScreen(kit, chat, onOpen = {}, onBack = {}) }
        waitFor("No saved chats yet.")
        chat.send("About cats")
        waitFor("About cats")
        compose.onNodeWithContentDescription("More").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete").performClick()
        waitFor("No saved chats yet.")
    }

    @Test
    fun `user data moves to another storage and can be forgotten, the connection stays`() = runBlocking {
        kit.settings.save(LlmProviderKind.OPENAI, "gpt", null, "sk-secret")
        kit.profile.set("a", "b")
        kit.memory.save("m", MemoryVersion.Source.UPDATE)
        val json = kit.exportUserData().toJson()
        assertTrue("sk-secret" !in json)
        kit.chatPrefs.grantConsent("OPENAI")
        kit.deleteUserData()
        assertEquals(UserData(), kit.exportUserData())
        assertEquals(emptySet<String>(), kit.chatPrefs.consents.first())
        assertTrue(kit.settings.settings.first()!!.hasKey)
        kit.importUserData(UserData.fromJson(json))
        assertEquals("m", kit.memory.current()?.text)
        assertEquals("b", kit.profile.current()["a"])
    }
}
