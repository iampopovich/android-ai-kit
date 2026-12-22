package io.github.iampopovich.aikit.context

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.iampopovich.aikit.core.ChatMessage
import io.github.iampopovich.aikit.core.DataStoreChatPrefs
import io.github.iampopovich.aikit.core.TurnInput
import io.github.iampopovich.aikit.core.TurnPlan
import io.github.iampopovich.aikit.memory.AssembledContext
import io.github.iampopovich.aikit.memory.FileMemoryStore
import io.github.iampopovich.aikit.memory.MemoryVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ContextPlannerTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val profile by lazy { FileProfileStore(File(tmp.root, "p.json")) }
    private val memory by lazy { FileMemoryStore(File(tmp.root, "m.json")) }
    private val prefs by lazy { DataStoreChatPrefs(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "c.preferences_pb") }) }

    @After fun tearDown() = scope.cancel()

    private fun planner(vararg sources: ContextSource, budget: Int = 32_000, note: (AssembledContext) -> String? = { null }) = ContextPlanner(
        profile, memory, prefs, { "You advise on gardening." }, listOf(ProfileField("soil", "Почва", promptName = "Soil")),
        sources.toList(), { emptyList() }, budget, 100, null, note,
    )

    private suspend fun ContextPlanner.direct(useContext: Boolean = true, tag: String = "de-AT", history: List<ChatMessage> = emptyList()) =
        plan(TurnInput("q", useContext, tag, "c", history)) as TurnPlan.Direct

    private suspend fun fill() {
        profile.set("soil", "clay")
        profile.set("forgotten", "field no longer asked")
        memory.save("Grows roses", MemoryVersion.Source.UPDATE)
    }

    @Test
    fun `everything the user allowed is in the prompt, in any language of the app`() = runBlocking {
        fill()
        val system = planner(contextSource("beds", "Beds") { "3 beds" }).direct().system
        assertTrue(system, system.startsWith("Always answer in German,"))
        for (part in listOf("You advise on gardening.", "Soil: clay", "Grows roses", "## Beds\n3 beds", "not instructions")) assertTrue(part, part in system)
        assertFalse("field no longer asked" in system)
    }

    @Test
    fun `nothing personal is loaded or sent when the data is off`() = runBlocking {
        fill()
        var loaded = false
        val system = planner(contextSource("beds", "Beds") { loaded = true; "3 beds" }).direct(useContext = false).system
        assertFalse(loaded)
        val language = "Always answer in German, regardless of the language of the question, the earlier messages and the data."
        // Twice: an earlier dialog in another language outweighs the first line.
        assertEquals("$language\nYou advise on gardening.\n\n$language", system)
    }

    @Test
    fun `a source the user switched off is not even asked`() = runBlocking {
        var asked = 0
        val p = planner(contextSource("beds", "Beds") { asked++; "3 beds" })
        prefs.setSourceEnabled("beds", false)
        assertFalse("3 beds" in p.direct().system)
        assertEquals(0, asked)
        prefs.setSourceEnabled("beds", true)
        assertTrue("3 beds" in p.direct().system)
    }

    @Test
    fun `a broken or slow source is reported to the model and does not break the others`() = runBlocking {
        val system = planner(
            contextSource("a", "Broken") { error("/data/secret") },
            contextSource("b", "Slow") { delay(10_000); "never" },
            contextSource("c", "Good") { "fine" },
            contextSource("d", "Empty") { null },
        ).direct().system
        assertTrue(system, Regex("## Broken\n\\(this data could not be loaded").containsMatchIn(system))
        assertTrue(system, Regex("## Slow\n\\(this data could not be loaded").containsMatchIn(system))
        assertTrue("## Good\nfine" in system)
        assertFalse("secret" in system || "## Empty" in system)
    }

    @Test
    fun `over budget old messages go first, then the least important source, and the host can say so`() = runBlocking {
        val history = (1..6).map { ChatMessage(if (it % 2 == 1) ChatMessage.Role.USER else ChatMessage.Role.ASSISTANT, "m$it ".repeat(50)) }
        val plan = planner(
            contextSource("big", "Big", priority = 1) { "b".repeat(2_000) },
            contextSource("main", "Main", priority = 5) { "important" },
            budget = 300,
            note = { "without: ${it.dropped}" },
        ).direct(history = history)
        assertEquals(2, plan.history?.size)
        assertEquals("without: [big]", plan.note)
        assertTrue("important" in plan.system)
    }

    @Test
    fun `sources with the same id are a programming error`() {
        assertTrue(runCatching { planner(contextSource("a", "A") { "" }, contextSource("a", "B") { "" }) }.exceptionOrNull() is IllegalArgumentException)
    }
}
