package io.github.iampopovich.aikit.local

import io.github.iampopovich.aikit.core.LlmProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextFitTest {
    private val fit = ContextFit(4_096)

    @Test
    fun `a request that fits passes and changes nothing`() {
        assertNull(fit.check("m", listOf("word ".repeat(2_000))))
        assertEquals(4_096, fit.contextTokens("m"))
    }

    @Test
    fun `Cyrillic is taken for twice as long, so the planner gets half the context`() {
        val problem = fit.check("m", listOf("\u0434".repeat(12_000)))!!.problem
        assertEquals(LlmProblem.TooLong(6_000, 4_096), problem)
        assertEquals(2_048, fit.contextTokens("m"))
        assertEquals("other models are not affected", 4_096, fit.contextTokens("n"))
    }

    @Test
    fun `the real size is learned from the refusal of the engine and never forgotten`() {
        val text = listOf("a".repeat(8_000))
        val e = fit.refused("m", text, "Status Code: 3. Message: Input token ids are too long. Exceeding the maximum number of tokens allowed: 8249 >= 4096")!!
        assertEquals(LlmProblem.TooLong(8_249, 4_096), e.problem)
        val small = fit.contextTokens("m")
        assertTrue("$small", small in 980..1_000)
        fit.refused("m", text, "5000 >= 4096")
        assertEquals(small, fit.contextTokens("m"))
        assertNull(fit.refused("m", text, "Failed to create engine"))
    }
}
