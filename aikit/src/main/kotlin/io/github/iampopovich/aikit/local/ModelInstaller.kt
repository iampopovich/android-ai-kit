package io.github.iampopovich.aikit.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** A wrong file arrived: too long or with another hash. There is nothing to continue. */
internal class ModelIntegrityException(message: String) : IOException(message)

/** Downloads a model with resume, checks its size and hash and puts it in place in one step. */
internal class ModelInstaller(private val files: ModelFiles, private val http: ModelHttp, private val headers: suspend (url: String) -> Map<String, String>) {
    /** Stopped or cut off: the part stays for the next attempt. A wrong file is deleted. */
    suspend fun install(model: LocalModel, progress: (done: Long, total: Long?) -> Unit = { _, _ -> }): Unit = withContext(Dispatchers.IO) {
        val url = requireNotNull(model.url) { "no link for ${model.title}" }
        val staging = files.staging(model.packId, model.version, keep = true)
        try {
            val dest = File(staging, model.fileName)
            if (!dest.isFile || dest.length() != model.sizeBytes) download(model, url, dest, progress)
            files.commit(model.packId, model.version, staging)
        } catch (e: Throwable) {
            if (!keepsPartial(e)) staging.deleteRecursively()
            throw e
        }
    }

    private suspend fun download(model: LocalModel, url: String, dest: File, progress: (Long, Long?) -> Unit) {
        val part = File(dest.parentFile, dest.name + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        val auth = headers(url)
        var offset = if (part.isFile) part.length() else 0L
        if (model.sizeBytes != null && offset > model.sizeBytes) offset = 0
        val response = try {
            http.get(url, auth, offset)
        } catch (e: HttpStatusException) {
            // 416: the part is already past the end, start over.
            if (e.code != 416 || offset == 0L) throw e
            http.get(url, auth, 0)
        }
        var done = 0L
        response.use { r ->
            // The server sent the file from the start: the part is of no use.
            offset = r.rangeStart ?: 0
            if (offset > 0) part.inputStream().use { input -> copy(input) { buf, n -> digest.update(buf, 0, n) } }
            done = offset
            val total = model.sizeBytes ?: r.contentLength.takeIf { it > 0 }?.let { it + offset }
            var reported = 0L
            FileOutputStream(part, offset > 0).buffered(256 * 1024).use { out ->
                copy(r.body) { buf, n ->
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    done += n
                    if (done - reported >= 256 * 1024) {
                        reported = done
                        progress(done, total)
                    }
                }
            }
            progress(done, total)
            if (total != null && done > total) throw ModelIntegrityException("${model.fileName}: expected $total bytes, got $done")
            if (total != null && done < total) throw IOException("${model.fileName}: expected $total bytes, got $done")
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (model.sha256 != null && !model.sha256.equals(sha, ignoreCase = true)) throw ModelIntegrityException("${model.fileName}: checksum mismatch")
        if (!part.renameTo(dest)) throw IOException("could not save ${model.fileName}")
    }

    companion object {
        fun keepsPartial(e: Throwable): Boolean = e !is ModelIntegrityException && (e is CancellationException || e is IOException)

        /** Copies until the end; a cancellation stops it between two blocks. */
        suspend fun copy(input: java.io.InputStream, block: (ByteArray, Int) -> Unit) {
            val buf = ByteArray(256 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n < 0) return
                block(buf, n)
            }
        }
    }
}
