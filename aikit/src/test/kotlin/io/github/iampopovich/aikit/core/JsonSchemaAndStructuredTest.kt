package io.github.iampopovich.aikit.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files

class JsonSchemaAndStructuredTest {
    @Serializable private enum class Level { LOW, HIGH }

    @Serializable private class Item(val name: String, val price: Double?)

    @Serializable @AiDescription("A plan")
    private class Plan(
        @AiDescription("Why") val reason: String,
        val level: Level = Level.LOW,
        val items: List<Item>,
        val counts: Map<String, Int> = emptyMap(),
    )

    @Serializable private class Node(val next: Node?)

    @Test
    fun `schema covers descriptions, enums, lists, maps, nullable and optional properties`() {
        val expected = """{"type":"object","properties":{
            "reason":{"type":"string","description":"Why"},
            "level":{"type":"string","enum":["LOW","HIGH"]},
            "items":{"type":"array","items":{"type":"object","properties":{"name":{"type":"string"},"price":{"type":["number","null"]}},"required":["name","price"]}},
            "counts":{"type":"object","additionalProperties":{"type":"integer"}}},
            "required":["reason","items"],"description":"A plan"}"""
        assertEquals(Json.parseToJsonElement(expected), JsonSchema.of(serializer<Plan>().descriptor))
    }

    @Test
    fun `recursive classes are refused with their name`() {
        try {
            JsonSchema.of(serializer<Node>().descriptor)
            fail("expected an error")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!, e.message!!.contains("Node") && e.message!!.contains("recursive"))
        }
    }

    private fun gateway(engine: LlmEngine) = DefaultLlmGateway(engine, FileChatHistory(Files.createTempDirectory("c").toFile()), TurnPlanner.plain { "" }, { "en" })

    @Test
    fun `an object is found inside a fence and prose, braces in strings do not confuse it`() = runBlocking {
        val engine = FakeEngine(listOf(text("Sure {here}:\n```json\n{\"name\":\"a } b\","), text("\"price\":1.5}\n``` enjoy {}")))
        val item = gateway(engine).structured<Item>("sys", "q")
        assertEquals("a } b" to 1.5, item.name to item.price)
        assertTrue(engine.requests.single().system.contains("\"required\""))
    }

    @Test
    fun `a wrong answer is returned to the model once, then it is an error`() = runBlocking {
        val good = FakeEngine(listOf(text("no idea")), listOf(text("{\"name\":\"x\",\"price\":null}")))
        assertEquals("x", gateway(good).structured<Item>("s", "q").name)
        assertEquals(3, good.requests[1].turns.size)
        try {
            gateway(FakeEngine(listOf(text("{\"price\":1}")))).structured<Item>("s", "q")
            fail("expected an error")
        } catch (e: LlmException) {
            assertTrue(e.problem is LlmProblem.BadStructuredAnswer)
        }
    }
}
