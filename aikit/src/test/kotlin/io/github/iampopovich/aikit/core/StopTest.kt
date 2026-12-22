package io.github.iampopovich.aikit.core

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** "Stop" must reach the server: a request that only disappears from the screen goes on and is billed. */
class StopTest {
    @get:Rule val tmp = TemporaryFolder()
    private val piece = """data: {"id":"m","object":"chat.completion.chunk","created":1,"model":"m","system_fingerprint":"f","choices":[{"index":0,"delta":{"role":"assistant","content":"hi"},"finish_reason":null}]}"""

    @Test fun `stop in the middle of an answer closes the connection`() = stop(answering = true)

    @Test fun `stop before the first word closes the connection`() = stop(answering = false)

    private fun stop(answering: Boolean) = runBlocking {
        val started = CompletableDeferred<Unit>()
        val hungUp = CompletableDeferred<Unit>()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            server.accept().use { c ->
                val buf = ByteArray(65_536)
                c.getInputStream().read(buf)
                val out = c.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray())
                if (answering) out.write((piece + "\n\n").toByteArray())
                out.flush()
                if (!answering) started.complete(Unit)
                runCatching { while (c.getInputStream().read(buf) >= 0) Unit }
                hungUp.complete(Unit)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = LlmSettingsStore(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }, ReversingCipher)
        store.save(LlmProviderKind.OTHER, "m", "http://127.0.0.1:${server.localPort}/v1", null)
        val job = launch(Dispatchers.IO) { KoogEngine(store).stream(LlmRequest("s", listOf(LlmTurn.User("q")))).collect { started.complete(Unit) } }
        withTimeout(10_000) { started.await() }
        delay(300)
        assertFalse(hungUp.isCompleted)
        job.cancel()
        withTimeout(5_000) { hungUp.await() }
        server.close()
    }
}
