package io.github.iampopovich.aikit.local

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * GET response. [contentLength] = -1 if the server did not report it. [rangeStart] = the byte of the file the body
 * starts at (206 Partial Content), null = the body is the whole file.
 */
internal class HttpResponse(val contentLength: Long, val body: InputStream, val rangeStart: Long? = null, private val onClose: () -> Unit = {}) : Closeable {
    override fun close() {
        runCatching { body.close() }
        onClose()
    }
}

/** HEAD response without following redirects; header names in lower case. */
internal class HttpHead(val code: Int, val headers: Map<String, String>)

/** 401/403 = a token is needed, 404 = no file, 416 = the range is outside the file. */
internal class HttpStatusException(val code: Int, url: String) : IOException("HTTP $code: $url")

internal class ModelHttp(private val connectTimeoutMs: Int = 15_000, private val readTimeoutMs: Int = 30_000) {
    private fun connect(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = connectTimeoutMs
        readTimeout = readTimeoutMs
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", "android-ai-kit")
    }

    /**
     * GET from byte [offset]. Redirects are followed by hand: [headers] (the token) go only to the host of [url], never
     * to the CDN it redirects to. A server may ignore the range and send the whole file.
     */
    fun get(url: String, headers: Map<String, String> = emptyMap(), offset: Long = 0): HttpResponse {
        var current = url
        repeat(MAX_REDIRECTS) {
            val c = connect(current)
            if (sameOrigin(current, url)) headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (offset > 0) c.setRequestProperty("Range", "bytes=$offset-")
            val code = c.responseCode
            when {
                code in 300..399 -> {
                    val location = c.getHeaderField("Location")
                    c.disconnect()
                    current = URL(URL(current), location ?: throw IOException("HTTP $code without Location")).toString()
                }
                code == 206 -> {
                    val range = c.getHeaderField("Content-Range")
                    val start = range?.let { parseRangeStart(it) }
                    if (start != offset) {
                        c.disconnect()
                        throw IOException("server returned a wrong range: $range")
                    }
                    return HttpResponse(c.contentLengthLong, c.inputStream, start) { c.disconnect() }
                }
                code in 200..299 -> return HttpResponse(c.contentLengthLong, c.inputStream) { c.disconnect() }
                else -> {
                    c.disconnect()
                    // Only the original address: the signed CDN link is long and temporary.
                    throw HttpStatusException(code, url)
                }
            }
        }
        throw IOException("too many redirects: $url")
    }

    fun text(url: String): String = get(url).use { it.body.readBytes().decodeToString() }

    fun head(url: String, headers: Map<String, String> = emptyMap()): HttpHead {
        val c = connect(url)
        c.requestMethod = "HEAD"
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        return try {
            val code = c.responseCode
            HttpHead(code, c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.firstOrNull().orEmpty() })
        } finally {
            c.disconnect()
        }
    }

    companion object {
        private const val MAX_REDIRECTS = 8

        fun sameOrigin(a: String, b: String): Boolean {
            val x = URL(a)
            val y = URL(b)
            return x.protocol == y.protocol && x.host.equals(y.host, ignoreCase = true) && x.port == y.port
        }

        /** `bytes 100-199/2588147712` -> 100. */
        fun parseRangeStart(header: String): Long? = Regex("""bytes\s+(\d+)-\d+/(\d+|\*)""").find(header)?.groupValues?.get(1)?.toLongOrNull()
    }
}
