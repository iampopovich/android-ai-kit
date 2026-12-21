package io.github.iampopovich.aikit.core

import io.github.iampopovich.aikit.context.FileProfileStore
import io.github.iampopovich.aikit.memory.FileMemoryStore
import io.github.iampopovich.aikit.memory.MemoryVersion
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal object ReversingCipher : SecretCipher {
    override fun encrypt(plain: String) = plain.reversed()
    override fun decrypt(encoded: String) = encoded.reversed()
}

class StorageTest {
    @get:Rule val tmp = TemporaryFolder()
    private var now = 100L
    private fun user(t: String) = ChatMessage(ChatMessage.Role.USER, t)
    private fun bot(t: String) = ChatMessage(ChatMessage.Role.ASSISTANT, t)
    private fun chats(cipher: SecretCipher? = null) = FileChatHistory(File(tmp.root, "chats"), cipher) { now++ }

    @Test
    fun `dialogs are listed newest first with a title from the first question, renamed and searched`() = runBlocking {
        val h = chats()
        h.append("a", listOf(user("What is\na monad?"), bot("A burrito")))
        h.append("b", listOf(user("x".repeat(80)), bot("ok")))
        h.append("a", listOf(user("And a functor?"), bot("A box")))
        val list = h.conversations().first()
        assertEquals(listOf("a", "b"), list.map { it.id })
        assertEquals(listOf("What is", "x".repeat(60) + "…"), list.map { it.title })
        assertEquals(4, list[0].messageCount)
        h.rename("b", " Letters ")
        assertEquals("Letters", h.conversations().first().first { it.id == "b" }.title)
        assertEquals(listOf("a"), h.search("BURRITO").map { it.id })
        assertEquals(listOf("b"), h.search("letters").map { it.id })
        h.delete("a")
        assertEquals(listOf("b"), h.conversations().first().map { it.id })
    }

    @Test
    fun `dialogs written by the old in-app module are read and continued`() = runBlocking {
        File(tmp.root, "chats").mkdirs()
        File(tmp.root, "chats/old-1.json").writeText("""[{"role":"USER","text":"q","at":5},{"role":"ASSISTANT","text":"a","at":5}]""")
        val h = chats()
        assertEquals(listOf(user("q"), bot("a")), h.transcript("old-1"))
        h.append("old-1", listOf(user("q2"), bot("a2")))
        assertEquals(4, chats().transcript("old-1").size)
        assertEquals("q", h.conversations().first().single().title)
    }

    @Test
    fun `an unreadable file is kept aside, not overwritten`() = runBlocking {
        val f = File(tmp.root, "memory.json").apply { writeText("{broken") }
        val m = FileMemoryStore(f)
        assertNull(m.current())
        m.save("new", MemoryVersion.Source.UPDATE)
        assertEquals("{broken", File(tmp.root, "memory.json.bad").readText())
        assertEquals("new", FileMemoryStore(f).current()?.text)
    }

    @Test
    fun `encryption can be switched on later, texts are not readable on disk`() = runBlocking {
        chats().append("a", listOf(user("plain secret"), bot("ok")))
        val h = chats(ReversingCipher)
        assertEquals("plain secret", h.transcript("a").first().text)
        h.append("a", listOf(user("second"), bot("ok")))
        assertFalse(File(tmp.root, "chats/a.json").readText().contains("plain secret"))
        assertEquals(4, chats(ReversingCipher).transcript("a").size)
        val f = File(tmp.root, "profile.json")
        FileProfileStore(f, ReversingCipher).set("about", "allergic to nuts")
        assertFalse(f.readText().contains("allergic"))
        assertEquals("allergic to nuts", FileProfileStore(f, ReversingCipher).current()["about"])
    }

    @Test
    fun `replaceAll swaps every dialog and leaves no temporary dirs`() = runBlocking {
        val h = chats()
        h.append("a", listOf(user("old"), bot("old")))
        h.replaceAll(listOf(ConversationRecord("n/1", "New", listOf(SavedMessage(ChatMessage.Role.USER, "hi", 1)))))
        assertEquals(listOf("n/1"), h.conversations().first().map { it.id })
        assertEquals(1, h.transcript("n/1").size)
        assertEquals(listOf("chats"), tmp.root.list()!!.toList())
    }

    @Test
    fun `memory lines are edited, added and removed as new versions`() = runBlocking {
        val m = FileMemoryStore(File(tmp.root, "m.json"))
        m.editLine(0, "one")
        m.editLine(1, "two\nlines")
        assertEquals("one\ntwo lines", m.current()?.text)
        m.editLine(0, "ONE")
        m.editLine(1, "  ")
        assertEquals("ONE", m.current()?.text)
        assertNull(m.editLine(7, "x"))
        assertEquals(MemoryVersion.Source.EDIT, m.current()?.source)
        m.save("other", MemoryVersion.Source.UPDATE, "second")
        m.clear()
        assertNull(m.current())
        assertEquals("other", m.current("second")?.text)
    }

    @Test
    fun `an export survives the round trip and a foreign or newer file is refused before anything changes`() {
        val data = UserData(mapOf("about" to "me"), mapOf("main" to listOf(MemoryVersion(3, "t", 1, MemoryVersion.Source.UPDATE))), listOf(ConversationRecord("a", "T")))
        assertEquals(data, UserData.fromJson(data.toJson()))
        for (bad in listOf("nonsense", "[]", data.toJson().replace("\"version\":1", "\"version\":99"))) {
            try {
                UserData.fromJson(bad)
                fail("accepted: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `storage names differ per user and do not contain the user id`() {
        val a = AiStorage().forUser("ann@example.com")
        assertEquals(a, AiStorage().forUser("ann@example.com"))
        assertNotEquals(a.chatDirectory, AiStorage().forUser("bob@example.com").chatDirectory)
        assertFalse(a.toString().contains("ann"))
        val names = listOf(a.settingsDataStore, a.chatPrefsDataStore, a.keystoreAlias, a.memoryDirectory, a.profileDirectory, a.chatDirectory)
        assertTrue(names.all { it.substringAfterLast('_').length == 16 })
    }

    @Test
    fun `host providers are validated when they are declared`() {
        fun refused(name: String, url: String) = runCatching { LlmProviderKind.openAiCompatible(name, "T", url) }.exceptionOrNull() is IllegalArgumentException
        assertTrue(refused("OPENAI", "https://x.example/v1"))
        assertTrue(refused("X", "http://x.example/v1"))
        assertFalse(refused("X", "https://x.example/v1"))
    }
}
