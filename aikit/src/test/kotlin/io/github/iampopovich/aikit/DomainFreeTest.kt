package io.github.iampopovich.aikit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The module must fit any app: words of the apps it came from, and types of the LLM library, must not creep in. */
class DomainFreeTest {
    private val sources = File("src/main").walk().filter { it.extension == "kt" || it.extension == "xml" }.toList()

    @Test
    fun `no words of a particular app domain`() {
        assertTrue(sources.size > 20)
        val words = Regex("workout|exercise|athlete|training|vehicle|\\bcar\\b|\\bengine oil|medical|медицин|трениров|машин|myoframe\\.|eculense", RegexOption.IGNORE_CASE)
        assertEquals(emptyList<String>(), sources.flatMap { f -> f.readLines().filter { words.containsMatchIn(it) }.map { "${f.name}: ${it.trim()}" } })
    }

    @Test
    fun `Koog stays inside two files, so it can be replaced`() {
        val users = sources.filter { f -> f.extension == "kt" && f.readLines().any { it.startsWith("import ai.koog") } }.map { it.name }.sorted()
        assertEquals(listOf("ConnectionChecker.kt", "KoogEngine.kt"), users)
    }

    @Test
    fun `the engine for the phone stays inside three files, a host may leave it out`() {
        val users = sources.filter { f -> f.extension == "kt" && f.readLines().any { it.startsWith("import com.google.ai.edge") } }.map { it.name }.sorted()
        assertEquals(listOf("BenchService.kt", "LocalChat.kt", "LocalLlmRuntime.kt"), users)
    }
}
