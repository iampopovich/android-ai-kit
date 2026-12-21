package io.github.iampopovich.aikit.agent

import kotlin.math.ln

/**
 * Keyword search over small texts, on the device and without a model. Two words count as the same when they begin
 * alike and differ only in the ending, which covers the word forms of English and Russian well enough.
 */
internal object TextSearch {
    private val word = Regex("[\\p{L}\\p{N}]{2,}")

    private fun words(text: String): List<String> = word.findAll(text.lowercase()).map { it.value }.toList()

    fun same(a: String, b: String): Boolean {
        val shorter = minOf(a.length, b.length)
        if (shorter <= 3) return a == b
        return a.commonPrefixWith(b).length >= minOf(shorter - 1, 5)
    }

    /** The best [limit] of [items]; rare words weigh more, items without a common word are left out. */
    fun <T> best(query: String, items: List<T>, limit: Int, text: (T) -> String): List<T> {
        val wanted = words(query).distinct()
        val counts = items.map { item -> words(text(item)).let { all -> wanted.map { w -> all.count { same(w, it) } } } }
        val spread = wanted.indices.map { i -> counts.count { it[i] > 0 } }
        return items.zip(counts)
            .map { (item, found) -> item to found.withIndex().filter { it.value > 0 }.sumOf { (i, n) -> ln(1.0 + items.size.toDouble() / spread[i]) * (1 + ln(n.toDouble())) } }
            .filter { it.second > 0 }.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    /** Paragraphs of a Markdown text joined up to about [size] characters; every piece starts with its heading. */
    fun pieces(markdown: String, size: Int = 1_200): List<String> {
        val out = mutableListOf<String>()
        var heading = ""
        val body = StringBuilder()
        fun flush() {
            if (body.isNotBlank()) out += (if (heading.isEmpty()) "" else heading + "\n") + body.toString().trim()
            body.clear()
        }
        markdown.split(Regex("\n\\s*\n|\n(?=#)")).map { it.trim() }.filter { it.isNotEmpty() }.forEach { block ->
            var rest = block
            if (block.startsWith("#")) {
                flush()
                heading = block.lineSequence().first()
                rest = block.substringAfter('\n', "").trim()
            }
            if (body.isNotEmpty() && body.length + rest.length > size) flush()
            rest.chunked(size * 2).forEach { part ->
                if (body.length > size) flush()
                body.append(part).append("\n\n")
            }
        }
        flush()
        return out
    }
}
