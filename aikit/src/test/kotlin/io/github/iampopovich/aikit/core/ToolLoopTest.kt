package io.github.iampopovich.aikit.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files

/** Plays the given rounds; the last one repeats. */
internal class FakeEngine(private vararg val rounds: List<LlmChunk>, var info: ProviderInfo? = ProviderInfo("P", "Provider", "m")) : LlmEngine {
    val requests = mutableListOf<LlmRequest>()
    override suspend fun provider() = info
    override fun stream(request: LlmRequest): Flow<LlmChunk> {
        requests += request
        return rounds[minOf(requests.size, rounds.size) - 1].asFlow()
    }
}

internal fun call(name: String, vararg args: Pair<String, String>, id: String = "1") =
    LlmChunk.ToolCall(ToolCallRequest(id, name, JsonObject(args.associate { it.first to JsonPrimitive(it.second) })))

internal fun text(t: String) = LlmChunk.Text(t)

class ToolLoopTest {
    private val history = FileChatHistory(Files.createTempDirectory("chat").toFile())

    @Serializable private class Amount(val n: Int)

    private fun gateway(engine: LlmEngine, vararg tools: AiTool, limits: ToolLimits = ToolLimits()) =
        DefaultLlmGateway(engine, history, { TurnPlan.Direct("s", tools = tools.toList()) }, { "en" }, limits = limits)

    private fun FakeEngine.result(round: Int = 1) = (requests[round].turns.last() as LlmTurn.ToolResults).results.single()

    @Test
    fun `text of two rounds is one answer with a paragraph between, carry goes back to the engine`() = runBlocking {
        val engine = FakeEngine(listOf(text("Let me check."), call("t"), LlmChunk.Carry("opaque")), listOf(text("Done.")))
        val out = gateway(engine, aiTool<NoArgs>("t", "d") { "ok" }).chat("c", "q", true).toList()
        assertEquals("Let me check.\n\nDone.", out.filterIsInstance<ChatEvent.Text>().joinToString("") { it.delta })
        assertEquals("Let me check.\n\nDone.", history.transcript("c").last().text)
        val assistant = engine.requests[1].turns[1] as LlmTurn.Assistant
        assertEquals("opaque", assistant.carry)
        assertEquals("t", assistant.calls.single().toolName)
    }

    @Test
    fun `tools with user data are not offered without the user's data`() = runBlocking {
        val engine = FakeEngine(listOf(text("a")))
        val gw = gateway(engine, aiTool<NoArgs>("mine", "d") { "" }, aiTool<NoArgs>("public", "d", usesUserData = false) { "" })
        gw.chat("c", "q", useContext = false).toList()
        gw.chat("c", "q", useContext = true).toList()
        assertEquals(listOf(listOf("public"), listOf("mine", "public")), engine.requests.map { r -> r.tools.map { it.name } })
    }

    @Test
    fun `a tool that needs approval runs only when approved, and is refused without an approver`() = runBlocking {
        var ran = 0
        val tool = aiTool<NoArgs>("write", "d", needsApproval = true) { ran++; "ok" }
        val rounds = arrayOf(listOf(call("write")), listOf(text("a")))
        val refused = FakeEngine(*rounds)
        gateway(refused, tool).chat("c", "q", true).toList()
        assertTrue(refused.result().isError)
        gateway(FakeEngine(*rounds), tool).chat("c", "q", true) { false }.toList()
        assertEquals(0, ran)
        val allowed = FakeEngine(*rounds)
        gateway(allowed, tool).chat("c", "q", true) { it.toolName == "write" }.toList()
        assertEquals(1, ran)
        assertEquals("ok", allowed.result().text)
    }

    @Test
    fun `failures go to the model without private details and do not break the answer`() = runBlocking {
        suspend fun resultOf(tool: AiTool, chunk: LlmChunk = call("t")): ToolResult {
            val engine = FakeEngine(listOf(chunk), listOf(text("a")))
            gateway(engine, tool, limits = ToolLimits(callTimeoutMillis = 50)).chat("c", "q", true).toList()
            return engine.result().also { assertTrue(it.isError) }
        }
        assertEquals("The tool failed.", resultOf(aiTool<NoArgs>("t", "d") { error("/data/user/0/secret") }).text)
        assertEquals("Shop is closed.", resultOf(aiTool<NoArgs>("t", "d") { throw AiToolException("Shop is closed.") }).text)
        assertEquals("The tool did not finish in time.", resultOf(aiTool<NoArgs>("t", "d") { delay(5_000); "" }).text)
        assertTrue(resultOf(aiTool<Amount>("t", "d") { "" }, call("t", "n" to "many")).text.startsWith("Invalid arguments"))
        assertEquals("There is no tool with this name.", resultOf(aiTool<NoArgs>("t", "d") { "" }, call("ghost")).text)
    }

    @Test
    fun `numbers sent as strings are accepted and long results are cut`() = runBlocking {
        val engine = FakeEngine(listOf(call("t", "n" to "42", "extra" to "x")), listOf(text("a")))
        gateway(engine, aiTool<Amount>("t", "d") { "x".repeat(it.n) }, limits = ToolLimits(maxResultChars = 10)).chat("c", "q", true).toList()
        assertEquals("x".repeat(10) + "\n[cut: the result was longer]", engine.result().text)
    }

    @Test
    fun `a model that only calls tools is stopped and an empty answer is an error, nothing is saved`() = runBlocking {
        val engine = FakeEngine(listOf(call("t")))
        try {
            gateway(engine, aiTool<NoArgs>("t", "d") { "ok" }, limits = ToolLimits(maxRounds = 2)).chat("c", "q", true).toList()
            fail("expected an error")
        } catch (e: LlmException) {
            assertEquals(LlmProblem.EmptyAnswer, e.problem)
        }
        assertEquals(listOf(true, true, false), engine.requests.map { it.allowToolCalls })
        assertEquals(0, history.transcript("c").size)
    }

    @Test
    fun `tool names that providers refuse are caught when the tool is created`() {
        try {
            aiTool<NoArgs>("add book", "d") { "" }
            fail("expected an error")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("add book"))
        }
    }
}
