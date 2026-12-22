package io.github.iampopovich.aikit.local

import io.github.iampopovich.aikit.core.LlmException
import io.github.iampopovich.aikit.core.LlmProblem
import io.github.iampopovich.aikit.core.TokenEstimate
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps a request inside the context of [max] tokens. LiteRT-LM has no public tokenizer, and [TokenEstimate] is far off
 * for some languages: a small English model spends one token per Cyrillic letter. So the real cost is learned per model
 * from refused requests, and [contextTokens] tells the planner the context in its own estimated tokens.
 */
internal class ContextFit(private val max: Int) {
    /** Real tokens per estimated token, only growing. */
    private val cost = ConcurrentHashMap<String, Double>()

    fun contextTokens(model: String): Int = (max / (cost[model] ?: 1.0)).toInt()

    /** Before the weights are loaded: null = send it. */
    fun check(model: String, texts: List<String>): LlmException? {
        val likely = texts.sumOf(::likely)
        return if (likely > max - ANSWER) tooLong(model, texts, likely) else null
    }

    /** The engine refused the request; null = for another reason. */
    fun refused(model: String, texts: List<String>, message: String): LlmException? =
        REFUSED.find(message)?.let { tooLong(model, texts, it.groupValues[1].toInt()) }

    private fun tooLong(model: String, texts: List<String>, tokens: Int): LlmException {
        cost.merge(model, tokens.toDouble() / TokenEstimate.of(texts).coerceAtLeast(1), ::maxOf)
        return LlmException(LlmProblem.TooLong(tokens, max))
    }

    private companion object {
        /** Room for a short answer. */
        const val ANSWER = 256
        val REFUSED = Regex("""(\d+) >= \d+""")

        /** Latin text: 4 characters per token. Digits, punctuation and other alphabets: about 2. */
        fun likely(text: String): Int = text.sumOf { c -> (if (c.isWhitespace() || c in 'a'..'z' || c in 'A'..'Z') 1 else 2).toInt() } / 4
    }
}
