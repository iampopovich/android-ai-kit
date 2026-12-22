package io.github.iampopovich.aikit.local

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory

/** Resuming downloads of gigabytes: Range, keeping `.part` between attempts, token only to its own host. */
class ModelInstallerTest {
    private lateinit var origin: HttpServer
    private lateinit var cdn: HttpServer
    private lateinit var originBase: String
    private lateinit var cdnBase: String
    private val root: File = createTempDirectory("models").toFile()
    private val store = ModelFiles(root)
    private val body = ByteArray(300_000) { (it % 251).toByte() }

    /** How many bytes the CDN serves before the connection drops (null: no drop). */
    private var cutAfter: Int? = null
    private var honourRange = true
    private val cdnRanges = mutableListOf<String?>()
    private val originAuth = mutableListOf<String?>()
    private val cdnAuth = mutableListOf<String?>()

    @Before
    fun start() {
        cdn = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        cdn.createContext("/blob") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            cdnRanges += range
            cdnAuth += ex.requestHeaders.getFirst("Authorization")
            val from = range?.takeIf { honourRange }?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
            val slice = body.copyOfRange(from, body.size)
            if (from > 0) {
                ex.responseHeaders.add("Content-Range", "bytes $from-${body.size - 1}/${body.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
            } else {
                ex.sendResponseHeaders(200, slice.size.toLong())
            }
            val cut = cutAfter
            try {
                if (cut != null && cut < slice.size) {
                    ex.responseBody.write(slice, 0, cut)
                    ex.responseBody.flush()
                    cutAfter = null
                    // drop mid-response: the connection closes before the declared length
                    throw IOException("cut")
                } else {
                    ex.responseBody.write(slice)
                }
            } catch (_: IOException) {
            } finally {
                ex.close()
            }
        }
        cdn.start()
        // Different hostname (localhost vs 127.0.0.1): the token must not go to the CDN.
        cdnBase = "http://localhost:${cdn.address.port}"
        origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        origin.createContext("/resolve") { ex ->
            originAuth += ex.requestHeaders.getFirst("Authorization")
            ex.responseHeaders.add("Location", "$cdnBase/blob")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        origin.start()
        originBase = "http://127.0.0.1:${origin.address.port}"
    }

    @After
    fun stop() {
        origin.stop(0)
        cdn.stop(0)
        root.deleteRecursively()
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun model(sha256: String? = sha(body)) = LocalModel(
        packId = "model-test", fileName = "test.litertlm", title = "Test", description = "", url = "$originBase/resolve", sizeBytes = body.size.toLong(), sha256 = sha256,
        gated = false, origin = ModelOrigin.HF, license = "", sourceUrl = "", version = "rev1",
    )

    private fun installer() = ModelInstaller(store, ModelHttp()) { url -> if (url.startsWith(originBase)) mapOf("Authorization" to "Bearer hf_test") else emptyMap() }

    private fun part() = root.resolve("model-test").walkTopDown().firstOrNull { it.name.endsWith(".part") }

    @Test
    fun `interrupted download keeps the part and the next attempt resumes with Range`() = runTest {
        cutAfter = 120_000
        assertTrue(runCatching { installer().install(model()) }.exceptionOrNull() is IOException)
        val kept = part()
        assertTrue("the part stays", kept != null && kept.length() > 0)
        val already = kept!!.length()

        installer().install(model())
        assertTrue(store.isInstalled("model-test"))
        assertTrue(body.contentEquals(store.file("model-test", "test.litertlm")!!.readBytes()))
        assertEquals("bytes=$already-", cdnRanges.last())
        assertNull(part())
    }

    @Test
    fun `server ignoring Range restarts from zero and still verifies`() = runTest {
        cutAfter = 50_000
        runCatching { installer().install(model()) }
        honourRange = false
        installer().install(model())
        assertTrue(body.contentEquals(store.file("model-test", "test.litertlm")!!.readBytes()))
    }

    @Test
    fun `checksum mismatch drops the part so the next attempt starts clean`() = runTest {
        assertTrue(runCatching { installer().install(model(sha256 = "00".repeat(32))) }.exceptionOrNull() is IOException)
        assertNull(part())
        assertFalse(store.isInstalled("model-test"))
    }

    @Test
    fun `token goes only to the origin host, never to the redirect target`() = runTest {
        installer().install(model())
        assertEquals("Bearer hf_test", originAuth.single())
        assertNull(cdnAuth.single())
    }

    @Test
    fun `cancel keeps the part, delete removes it and resets the item`() = runTest {
        val job = launch(Dispatchers.IO) {
            installer().install(model()) { done, _ -> if (done >= 100_000) throw CancellationException("user stop") }
        }
        job.join()
        assertTrue("stop keeps the downloaded part", store.partialBytes("model-test") > 0)
        assertFalse(store.isInstalled("model-test"))
        store.delete("model-test")
        assertEquals(0L, store.partialBytes("model-test"))
        assertFalse(root.resolve("model-test").exists())
    }

    @Test
    fun `a model and a part left by the first app of this code are found`() = runTest {
        val old = root.resolve("model-test").apply { mkdirs() }
        old.resolve("current").writeText("rev1")
        old.resolve("rev1").mkdirs()
        old.resolve("rev1/test.litertlm").writeBytes(body)
        assertEquals(body.size.toLong(), store.file("model-test", "test.litertlm")!!.length())
        root.resolve("model-b/.staging-rev1").mkdirs()
        root.resolve("model-b/.staging-rev1/test.litertlm.part").writeBytes(body.copyOf(1_000))
        assertEquals(1_000L, store.partialBytes("model-b"))
        installer().install(model().copy(packId = "model-b"))
        assertEquals("bytes=1000-", cdnRanges.last())
        assertTrue(store.isInstalled("model-b"))
    }

    @Test
    fun `a range that starts elsewhere is refused, a redirect loop ends`() {
        assertEquals(100L, ModelHttp.parseRangeStart("bytes 100-199/2588147712"))
        assertNull(ModelHttp.parseRangeStart("items 1-2/3"))
        assertFalse(ModelHttp.sameOrigin("https://huggingface.co/x", "https://cdn-lfs.huggingface.co/x"))
        origin.createContext("/loop") { ex ->
            ex.responseHeaders.add("Location", "/loop")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        assertTrue(runCatching { ModelHttp().get("$originBase/loop") }.exceptionOrNull()!!.message!!.startsWith("too many redirects"))
    }
}
