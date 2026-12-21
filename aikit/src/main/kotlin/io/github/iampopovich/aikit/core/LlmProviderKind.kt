package io.github.iampopovich.aikit.core

/** Whether a provider needs an API key. */
public enum class KeyUse { REQUIRED, OPTIONAL, NONE }

/** Wire protocol of a provider (which client talks to it). */
internal enum class ProviderApi { OPENROUTER, OPENAI, ANTHROPIC, GOOGLE, DEEPSEEK, MISTRAL, OLLAMA, OPENAI_COMPATIBLE }

/**
 * A provider of the connection wizard. The built-in ones are in [entries]; a host adds its own with
 * [openAiCompatible] and lists what it wants, in its own order, in [AiKitConfig.providers].
 *
 * Built-in providers take the address and paths from the client library defaults, so the UI has no address
 * field for them. Only [OTHER] asks the user for a URL. [name] is stored on disk and identifies the provider
 * for the data consent: never rename it. Two kinds with the same [name] are equal.
 */
public class LlmProviderKind private constructor(
    public val name: String,
    /** Brand name shown to the user. */
    public val title: String,
    internal val api: ProviderApi,
    private val key: KeyUse,
    /** Curated model ids shown first in the live catalog (only those the server really returns). */
    public val recommended: List<String> = emptyList(),
    /** Page where the user creates a key; the wizard shows a "Get a key" link. null = no link. */
    public val keyUrl: String? = null,
    internal val fixedBaseUrl: String? = null,
    internal val headers: Map<String, String> = emptyMap(),
) {
    /** The provider does not work without a key. */
    public val needsKey: Boolean get() = key == KeyUse.REQUIRED

    /** Whether to show the key field at all. */
    public val usesKey: Boolean get() = key != KeyUse.NONE

    /** The user types the server address (only [OTHER]). */
    public val hasUserUrl: Boolean get() = api == ProviderApi.OPENAI_COMPATIBLE && fixedBaseUrl == null

    /** Address for display: the host's one, the client library default, or empty for [OTHER]. */
    public val defaultBaseUrl: String get() = fixedBaseUrl ?: KoogClients.defaultBaseUrl(api)

    /** The same provider with other presentation or extra HTTP [headers] (e.g. OpenRouter app attribution). */
    public fun customized(
        title: String = this.title,
        recommended: List<String> = this.recommended,
        keyUrl: String? = this.keyUrl,
        headers: Map<String, String> = this.headers,
    ): LlmProviderKind = LlmProviderKind(name, title, api, key, recommended, keyUrl, fixedBaseUrl, headers)

    override fun equals(other: Any?): Boolean = other is LlmProviderKind && other.name == name
    override fun hashCode(): Int = name.hashCode()
    override fun toString(): String = name

    public companion object {
        public val OPENROUTER: LlmProviderKind = LlmProviderKind(
            "OPENROUTER", "OpenRouter", ProviderApi.OPENROUTER, KeyUse.REQUIRED,
            listOf("openai/gpt-4.1-mini", "google/gemini-2.5-flash", "anthropic/claude-sonnet-4.5", "deepseek/deepseek-chat-v3.1", "openai/gpt-4.1"),
            "https://openrouter.ai/keys",
        )
        public val OPENAI: LlmProviderKind = LlmProviderKind(
            "OPENAI", "OpenAI", ProviderApi.OPENAI, KeyUse.REQUIRED,
            listOf("gpt-4.1-mini", "gpt-4.1", "gpt-4o-mini"), "https://platform.openai.com/api-keys",
        )
        public val ANTHROPIC: LlmProviderKind = LlmProviderKind(
            "ANTHROPIC", "Anthropic", ProviderApi.ANTHROPIC, KeyUse.REQUIRED,
            listOf("claude-sonnet-4-5", "claude-haiku-4-5"), "https://console.anthropic.com/settings/keys",
        )
        public val GOOGLE: LlmProviderKind = LlmProviderKind(
            "GOOGLE", "Google Gemini", ProviderApi.GOOGLE, KeyUse.REQUIRED,
            listOf("gemini-2.5-flash", "gemini-2.5-pro"), "https://aistudio.google.com/apikey",
        )
        public val DEEPSEEK: LlmProviderKind = LlmProviderKind(
            "DEEPSEEK", "DeepSeek", ProviderApi.DEEPSEEK, KeyUse.REQUIRED,
            listOf("deepseek-chat", "deepseek-reasoner"), "https://platform.deepseek.com/api_keys",
        )
        public val MISTRAL: LlmProviderKind = LlmProviderKind(
            "MISTRAL", "Mistral", ProviderApi.MISTRAL, KeyUse.REQUIRED,
            listOf("mistral-small-latest", "mistral-medium-latest", "mistral-large-latest"), "https://console.mistral.ai/api-keys",
        )

        /** Ollama at the client's default address (localhost:11434). Ollama on another PC: [OTHER]. */
        public val OLLAMA: LlmProviderKind = LlmProviderKind("OLLAMA", "Ollama", ProviderApi.OLLAMA, KeyUse.NONE)

        /** LM Studio, vLLM, llama.cpp server, proxies: the user types a full OpenAI-compatible address (…/v1). */
        public val OTHER: LlmProviderKind = LlmProviderKind("OTHER", "Other (custom server)", ProviderApi.OPENAI_COMPATIBLE, KeyUse.OPTIONAL)

        /** Built-in providers in the default wizard order. */
        public val entries: List<LlmProviderKind> = listOf(OPENROUTER, OPENAI, ANTHROPIC, GOOGLE, DEEPSEEK, MISTRAL, OLLAMA, OTHER)

        public val DEFAULT: LlmProviderKind = OPENROUTER

        /**
         * The host's own preset for a server with the OpenAI chat API (Groq, a company gateway, your backend).
         * [baseUrl] is the full address with the version (…/v1); plain http only for the local network.
         * [headers] go with every request; do not put secrets there, they can be read from the APK.
         */
        public fun openAiCompatible(
            name: String,
            title: String,
            baseUrl: String,
            key: KeyUse = KeyUse.REQUIRED,
            recommended: List<String> = emptyList(),
            keyUrl: String? = null,
            headers: Map<String, String> = emptyMap(),
        ): LlmProviderKind {
            require(name.isNotBlank() && entries.none { it.name == name }) { "provider name '$name' is blank or taken by a built-in provider" }
            val url = when (val v = EndpointUrl.validate(baseUrl)) {
                is EndpointUrl.Result.Valid -> v.url
                is EndpointUrl.Result.Invalid -> throw IllegalArgumentException("provider '$name': ${v.problem.message}")
            }
            return LlmProviderKind(name, title, ProviderApi.OPENAI_COMPATIBLE, key, recommended, keyUrl, url, headers)
        }
    }
}
