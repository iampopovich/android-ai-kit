package io.github.iampopovich.aikit.core

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress

/** The streaming gateway end to end through the real Koog OpenAI client against a local SSE server. */
class KoogLlmGatewayTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: HttpServer? = null
    private val bodies = mutableListOf<String>()
    private val headers = mutableListOf<Map<String, String?>>()

    /** Answers served before the default one. */
    private val replies = ArrayDeque<String>()

    @After fun tearDown() {
        server?.stop(0)
        scope.cancel()
    }

    private val plain = object : SecretCipher {
        override fun encrypt(plain: String) = plain
        override fun decrypt(encoded: String) = encoded
    }

    private fun sse(vararg pieces: String): String = buildString {
        pieces.forEach { p ->
            val text = p.replace("\"", "\\\"")
            append("data: {\"id\":\"m\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"mock\",\"system_fingerprint\":\"fp\",")
            append("\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"$text\"},\"finish_reason\":null}]}\n\n")
        }
        append("data: {\"id\":\"m\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"mock\",\"system_fingerprint\":\"fp\",")
        append("\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
    }

    private fun serve(status: Int, body: String, type: String = "text/event-stream"): String {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/") { ex ->
            bodies += ex.requestBody.readBytes().decodeToString()
            headers += listOf("X-App", "Authorization").associateWith { ex.requestHeaders.getFirst(it) }
            val bytes = (replies.removeFirstOrNull() ?: body).toByteArray()
            ex.responseHeaders.add("Content-Type", type)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        http.start()
        server = http
        return "http://127.0.0.1:${http.address.port}/v1"
    }

    private suspend fun gateway(url: String, planner: TurnPlanner = TurnPlanner.plain { "You are a helpful assistant ($it)." }): Pair<LlmGateway, ChatHistoryStore> {
        val store = LlmSettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }, plain)
        store.save(LlmProviderKind.OTHER, "mock-mini", url, "sk-test")
        val history = FileChatHistory(tmp.newFolder("chat"))
        return DefaultLlmGateway(KoogEngine(store), history, planner, languageTag = { "ru" }) to history
    }

    @Test
    fun `stream returns the text deltas`() = runBlocking {
        val (gw, _) = gateway(serve(200, sse("## Hello", " **world**")))
        assertEquals("## Hello **world**", gw.stream("system text", listOf(ChatMessage(ChatMessage.Role.USER, "hi"))).toList().joinToString(""))
        assertTrue(bodies.single(), bodies.single().contains("system text"))
        assertTrue(bodies.single(), bodies.single().contains("\"stream\":true"))
    }

    @Test
    fun `chat uses the planner prompt with the language line and keeps the dialog`() = runBlocking {
        val planner = TurnPlanner { input ->
            TurnPlan.Direct("Always answer in the language ${input.languageTag}.\nDATA=" + input.useContext)
        }
        val (gw, history) = gateway(serve(200, sse("answer one")), planner)
        val first = gw.chat("c1", "question one", useContext = true).filterIsInstance<ChatEvent.Text>().toList()
        assertEquals("answer one", first.joinToString("") { it.delta })
        assertTrue(bodies[0], bodies[0].contains("Always answer in the language ru."))
        assertTrue(bodies[0], bodies[0].contains("DATA=true"))
        assertEquals(
            listOf(ChatMessage(ChatMessage.Role.USER, "question one"), ChatMessage(ChatMessage.Role.ASSISTANT, "answer one")),
            history.transcript("c1"),
        )
        gw.chat("c1", "question two", useContext = false).toList()
        // The saved dialog goes along with the next question.
        assertTrue(bodies[1], bodies[1].contains("question one") && bodies[1].contains("answer one") && bodies[1].contains("DATA=false"))
        assertEquals(4, gw.history("c1").size)
        gw.deleteConversation("c1")
        assertEquals(0, gw.history("c1").size)
    }

    @Test
    fun `a planner note is emitted before the answer text and not saved in the dialog`() = runBlocking {
        val planner = TurnPlanner { TurnPlan.Direct("system", note = "Used the last 21 days of records") }
        val (gw, history) = gateway(serve(200, sse("answer")), planner)
        val events = gw.chat("c2", "q", useContext = true).toList()
        val note = events.indexOfFirst { it is ChatEvent.Note }
        assertEquals(ChatEvent.Note("Used the last 21 days of records"), events[note])
        assertTrue(note < events.indexOfFirst { it is ChatEvent.Text })
        assertEquals(listOf("q", "answer"), history.transcript("c2").map { it.text })
    }

    @Test
    fun `http errors become typed problems and nothing is saved`() = runBlocking {
        val (gw, history) = gateway(serve(401, """{"error":{"message":"Invalid API key (mock)"}}""", "application/json"))
        try {
            gw.chat("c2", "q", useContext = false).toList()
            fail("expected an error")
        } catch (e: LlmException) {
            assertEquals(LlmProblem.Unauthorized, e.problem)
            assertEquals("Invalid API key (mock)", e.serverDetail)
        }
        assertEquals(0, history.transcript("c2").size)
    }

    @Test
    fun `not configured is reported before any request`() = runBlocking {
        val store = LlmSettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "empty.preferences_pb") }, plain)
        val gw = DefaultLlmGateway(KoogEngine(store), FileChatHistory(tmp.newFolder("c")), TurnPlanner.plain { "You are a helpful assistant ($it)." }, { "en" })
        try {
            gw.stream("s", emptyList()).toList()
            fail("expected an error")
        } catch (e: LlmException) {
            assertEquals(LlmProblem.NotConfigured, e.problem)
        }
    }

    /** SSE of one streamed tool call, split in two chunks like real servers do. */
    private fun sseCall(name: String, vararg args: String): String = buildString {
        fun chunk(delta: String, finish: String = "null") = append(
            "data: {\"id\":\"m\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"mock\",\"system_fingerprint\":\"fp\"," +
                "\"choices\":[{\"index\":0,\"delta\":$delta,\"finish_reason\":$finish}]}\n\n",
        )
        chunk("{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"$name\",\"arguments\":\"\"}}]}")
        args.forEach { chunk("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":${Json.encodeToString(it)}}}]}") }
        chunk("{}", "\"tool_calls\"")
        append("data: [DONE]\n\n")
    }

    @Serializable
    private class City(@AiDescription("City name") val city: String, val days: Int = 1)

    @Test
    fun `a tool call goes over the wire and its result comes back in the next request`() = runBlocking {
        replies += sseCall("weather", "{\"city\":", "\"Oslo\"}")
        val seen = mutableListOf<String>()
        val tool = aiTool<City>("weather", "Weather of a city") { seen += "${it.city}/${it.days}"; "sunny" }
        val (gw, history) = gateway(serve(200, sse("It is sunny")), { TurnPlan.Direct("sys", tools = listOf(tool)) })
        val events = gw.chat("c", "weather?", useContext = true).toList()
        assertEquals(listOf("Oslo/1"), seen)
        val first = Json.parseToJsonElement(bodies[0]).jsonObject
        val function = first.getValue("tools").jsonArray.single().jsonObject.getValue("function").jsonObject
        assertEquals("weather", function.getValue("name").jsonPrimitive.content)
        val parameters = function.getValue("parameters").jsonObject
        assertEquals("[\"city\"]", parameters.getValue("required").toString())
        assertTrue(parameters.toString(), parameters.toString().contains("City name"))
        val messages = Json.parseToJsonElement(bodies[1]).jsonObject.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("system", "user", "assistant", "tool"), messages.map { it.getValue("role").jsonPrimitive.content })
        assertTrue(bodies[1], messages[2].toString().contains("call_1") && messages[3].toString().contains("sunny") && messages[3].toString().contains("call_1"))
        assertEquals(listOf("weather" to true), events.filterIsInstance<ChatEvent.ToolDone>().map { it.toolName to it.ok })
        assertEquals(listOf("weather?", "It is sunny"), history.transcript("c").map { it.text })
    }

    @Test
    fun `the last round keeps the tools declared but forbids calls`() = runBlocking {
        replies += sseCall("noop", "{}")
        val store = LlmSettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "l.preferences_pb") }, plain)
        store.save(LlmProviderKind.OTHER, "mock-mini", serve(200, sse("done")), null)
        val gw = DefaultLlmGateway(
            KoogEngine(store), FileChatHistory(tmp.newFolder("l")), { TurnPlan.Direct("s", tools = listOf(aiTool<NoArgs>("noop", "Nothing") { "ok" })) },
            { "en" }, limits = ToolLimits(maxRounds = 1),
        )
        gw.chat("c", "q", useContext = true).toList()
        val last = Json.parseToJsonElement(bodies[1]).jsonObject
        assertEquals("none", last.getValue("tool_choice").jsonPrimitive.content)
        assertEquals(1, last.getValue("tools").jsonArray.size)
    }

    @Test
    fun `generation options reach the request body`() = runBlocking {
        val (gw, _) = gateway(serve(200, sse("x")), { TurnPlan.Direct("s", options = GenerationOptions(temperature = 0.3, extra = mapOf("top_k" to JsonPrimitive(7)))) })
        gw.chat("c", "q", useContext = false).toList()
        val body = Json.parseToJsonElement(bodies.single()).jsonObject
        assertEquals("0.3", body.getValue("temperature").jsonPrimitive.content)
        assertEquals("7", body["top_k"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a host provider works with its own address and headers, without an address in the settings`() = runBlocking {
        val url = serve(200, sse("hello"))
        val own = LlmProviderKind.openAiCompatible("ACME", "Acme", url, headers = mapOf("X-App" to "sample"))
        val store = LlmSettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "o.preferences_pb") }, plain, listOf(own))
        store.save(own, "m", null, "sk-1")
        val gw = DefaultLlmGateway(KoogEngine(store), FileChatHistory(tmp.newFolder("o")), TurnPlanner.plain { "s" }, { "en" })
        assertEquals("hello", gw.stream("s", listOf(ChatMessage(ChatMessage.Role.USER, "q"))).toList().joinToString(""))
        assertEquals("sample", headers.single()["X-App"])
        assertEquals("Bearer sk-1", headers.single()["Authorization"])
        assertEquals(ProviderInfo("ACME", "Acme", "m"), gw.provider())
        assertEquals(url, store.settings.first()?.baseUrl)
    }
}
