package io.github.iampopovich.aikit.core

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.http.client.KoogHttpClient
import ai.koog.http.client.KoogHttpClientException
import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.ConnectionTimeoutConfig
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.anthropic.AnthropicClientSettings
import ai.koog.prompt.executor.clients.anthropic.AnthropicLLMClient
import ai.koog.prompt.executor.clients.deepseek.DeepSeekClientSettings
import ai.koog.prompt.executor.clients.deepseek.DeepSeekLLMClient
import ai.koog.prompt.executor.clients.google.GoogleClientSettings
import ai.koog.prompt.executor.clients.google.GoogleLLMClient
import ai.koog.prompt.executor.clients.mistralai.MistralAIClientSettings
import ai.koog.prompt.executor.clients.mistralai.MistralAILLMClient
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.clients.openrouter.OpenRouterClientSettings
import ai.koog.prompt.executor.clients.openrouter.OpenRouterLLMClient
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.executor.ollama.client.OllamaClient
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.util.UUID

/**
 * Koog clients per provider. Presets keep the Koog client defaults (base URL and paths); we only set
 * timeouts. OpenAI-compatible servers get a full URL (…/v1), paths relative to it.
 */
internal object KoogClients {
    /**
     * Koog 1.3.0: helpers like OpenAILLMClient(apiKey) look up the HTTP factory via ServiceLoader, but the
     * Android http-client-ktor artifact has no META-INF/services, so the factory is passed explicitly.
     */
    private val baseClient by lazy { HttpClient(OkHttp) }
    private val httpFactory: KoogHttpClient.Factory by lazy { KtorKoogHttpClient.Factory(baseClient) }

    /** Clients with extra headers share the engine (thread pool) of the base client. */
    private fun factoryFor(headers: Map<String, String>): KoogHttpClient.Factory =
        if (headers.isEmpty()) httpFactory
        else KtorKoogHttpClient.Factory(baseClient.config { defaultRequest { headers.forEach { (name, value) -> header(name, value) } } })

    private fun timeoutConfig(timeouts: AiTimeouts) = ConnectionTimeoutConfig(
        requestTimeoutMillis = timeouts.requestMillis,
        connectTimeoutMillis = timeouts.connectMillis,
        socketTimeoutMillis = timeouts.socketMillis,
    )

    private val defaults: Map<ProviderApi, String> by lazy {
        ProviderApi.entries.associateWith { kind ->
            when (kind) {
                ProviderApi.OPENROUTER -> OpenRouterClientSettings().baseUrl
                ProviderApi.OPENAI -> OpenAIClientSettings().baseUrl
                ProviderApi.ANTHROPIC -> AnthropicClientSettings().baseUrl
                ProviderApi.GOOGLE -> GoogleClientSettings().baseUrl
                ProviderApi.DEEPSEEK -> DeepSeekClientSettings().baseUrl
                ProviderApi.MISTRAL -> MistralAIClientSettings().baseUrl
                ProviderApi.OLLAMA -> OllamaClient.DEFAULT_BASE_URL
                ProviderApi.OPENAI_COMPATIBLE -> ""
            }
        }
    }

    fun defaultBaseUrl(api: ProviderApi): String = defaults.getValue(api)

    fun provider(kind: LlmProviderKind): LLMProvider = when (kind.api) {
        ProviderApi.OPENAI, ProviderApi.OPENAI_COMPATIBLE -> LLMProvider.OpenAI
        ProviderApi.ANTHROPIC -> LLMProvider.Anthropic
        ProviderApi.GOOGLE -> LLMProvider.Google
        ProviderApi.OPENROUTER -> LLMProvider.OpenRouter
        ProviderApi.DEEPSEEK -> LLMProvider.DeepSeek
        ProviderApi.MISTRAL -> LLMProvider.MistralAI
        ProviderApi.OLLAMA -> LLMProvider.Ollama
    }

    /** The model is a provider id string, so the LLModel is built here. */
    fun model(settings: LlmSettings, tools: Boolean = false): LLModel {
        val capabilities = buildList {
            add(LLMCapability.Completion)
            add(LLMCapability.Temperature)
            if (tools) {
                add(LLMCapability.Tools)
                add(LLMCapability.ToolChoice)
            }
            // OpenAILLMClient 1.3.0 picks the endpoint by capability; without it: "Cannot determine proper LLM params".
            if (provider(settings.provider) == LLMProvider.OpenAI) add(LLMCapability.OpenAIEndpoint.Completions)
        }
        return LLModel(provider = provider(settings.provider), id = settings.model, capabilities = capabilities, contextLength = 128_000)
    }

    /**
     * [otherBaseUrl] = the user's URL, only for a provider with [LlmProviderKind.hasUserUrl]. [model] is needed only for Anthropic (Koog sends
     * modelVersionsMap[model], not model.id). [presetBaseUrlForTests] only for JVM tests against a local server.
     */
    fun client(
        kind: LlmProviderKind,
        apiKey: String?,
        model: LLModel? = null,
        otherBaseUrl: String? = null,
        presetBaseUrlForTests: String? = null,
        timeouts: AiTimeouts = AiTimeouts(),
    ): LLMClient {
        val httpFactory = factoryFor(kind.headers)
        fun key() = apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: throw LlmException(LlmProblem.KeyMissing)
        val test = presetBaseUrlForTests
        val t = timeoutConfig(timeouts)
        return when (kind.api) {
            ProviderApi.OPENROUTER -> OpenRouterLLMClient(
                apiKey = key(),
                settings = if (test == null) OpenRouterClientSettings(timeoutConfig = t) else OpenRouterClientSettings(baseUrl = test, timeoutConfig = t),
                httpClientFactory = httpFactory,
            )
            ProviderApi.OPENAI -> OpenAILLMClient(
                apiKey = key(),
                settings = if (test == null) OpenAIClientSettings(timeoutConfig = t) else OpenAIClientSettings(baseUrl = test, timeoutConfig = t),
                httpClientFactory = httpFactory,
            )
            ProviderApi.ANTHROPIC -> {
                val versions = model?.let { mapOf(it to it.id) }
                AnthropicLLMClient(
                    apiKey = key(),
                    settings = when {
                        test != null && versions != null -> AnthropicClientSettings(modelVersionsMap = versions, baseUrl = test, timeoutConfig = t)
                        test != null -> AnthropicClientSettings(baseUrl = test, timeoutConfig = t)
                        versions != null -> AnthropicClientSettings(modelVersionsMap = versions, timeoutConfig = t)
                        else -> AnthropicClientSettings(timeoutConfig = t)
                    },
                    httpClientFactory = httpFactory,
                )
            }
            ProviderApi.GOOGLE -> GoogleLLMClient(
                apiKey = key(),
                settings = if (test == null) GoogleClientSettings(timeoutConfig = t) else GoogleClientSettings(baseUrl = test, timeoutConfig = t),
                httpClientFactory = httpFactory,
            )
            ProviderApi.DEEPSEEK -> DeepSeekLLMClient(
                apiKey = key(),
                settings = if (test == null) DeepSeekClientSettings(timeoutConfig = t) else DeepSeekClientSettings(baseUrl = test, timeoutConfig = t),
                httpClientFactory = httpFactory,
            )
            ProviderApi.MISTRAL -> MistralAILLMClient(
                apiKey = key(),
                settings = if (test == null) MistralAIClientSettings(timeoutConfig = t) else MistralAIClientSettings(baseUrl = test, timeoutConfig = t),
                httpClientFactory = httpFactory,
            )
            ProviderApi.OLLAMA ->
                if (test == null) OllamaClient(httpClientFactory = httpFactory, timeoutConfig = t)
                else OllamaClient(httpClientFactory = httpFactory, baseUrl = test, timeoutConfig = t)
            ProviderApi.OPENAI_COMPATIBLE -> OpenAILLMClient(
                // Local servers usually need no key, but Koog requires a non-empty string.
                apiKey = apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: "not-needed",
                // The user's URL already contains the API version (…/v1), so paths are relative to it.
                settings = OpenAIClientSettings(
                    baseUrl = (kind.fixedBaseUrl ?: otherBaseUrl)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
                        ?: throw LlmException(LlmProblem.UrlMissing),
                    timeoutConfig = t,
                    chatCompletionsPath = "chat/completions",
                    responsesAPIPath = "responses",
                    embeddingsPath = "embeddings",
                    moderationsPath = "moderations",
                    modelsPath = "models",
                ),
                httpClientFactory = httpFactory,
            )
        }
    }

    fun executor(settings: LlmSettings, apiKey: String?, timeouts: AiTimeouts = AiTimeouts(), tools: Boolean = false): PromptExecutor {
        val other = if (settings.provider.hasUserUrl) {
            when (val v = EndpointUrl.validate(settings.baseUrl)) {
                is EndpointUrl.Result.Invalid -> throw LlmException(LlmProblem.InvalidUrl(v.problem))
                is EndpointUrl.Result.Valid -> v.url
            }
        } else {
            null
        }
        val key = apiKey.takeIf { settings.provider.usesKey }
        if (settings.provider.needsKey && key.isNullOrBlank()) throw LlmException(LlmProblem.KeyMissing)
        return MultiLLMPromptExecutor(client(settings.provider, key, model(settings, tools), other, timeouts = timeouts))
    }
}

/** Translates Koog/network exceptions into a typed [LlmProblem]; the key is stripped from any server text. */
internal object LlmErrors {
    private val providerMessage = Regex("\"(?:message|error)\"\\s*:\\s*\"([^\"]{1,200})\"")

    fun describe(error: Throwable, apiKey: String?): LlmException {
        if (error is LlmException) return error
        val chain = generateSequence(error) { it.cause }.take(10).toList()
        chain.firstOrNull { it is LlmException }?.let { return it as LlmException }
        val http = chain.filterIsInstance<KoogHttpClientException>().firstOrNull { it.statusCode != null }
        val status = http?.statusCode
        fun redact(text: String) = apiKey?.takeIf { it.length >= 4 }?.let { text.replace(it, "***") } ?: text
        val problem = when {
            error is IllegalStateException && chain.none { it is KoogHttpClientException } ->
                LlmProblem.Other(redact(error.message ?: error::class.simpleName.orEmpty()))
            status == 401 -> LlmProblem.Unauthorized
            status == 403 -> LlmProblem.Forbidden
            status == 402 -> LlmProblem.PaymentRequired
            status == 404 -> LlmProblem.NotFound
            status == 429 -> LlmProblem.RateLimited
            status != null && status >= 500 -> LlmProblem.ServerDown(status)
            status != null -> LlmProblem.Rejected(status)
            chain.any { it is IOException } -> LlmProblem.Network
            else -> LlmProblem.Other(error::class.simpleName.orEmpty())
        }
        val detail = http?.errorBody?.let { providerMessage.find(it)?.groupValues?.get(1) }?.let(::redact)
        return LlmException(problem, detail, error)
    }
}

/** The default engine: the provider, model and key saved in [LlmSettingsStore], through Koog's LLM clients. */
internal class KoogEngine(
    private val store: LlmSettingsStore,
    private val timeouts: AiTimeouts = AiTimeouts(),
) : LlmEngine {

    override suspend fun provider(): ProviderInfo? =
        store.settings.first()?.takeIf { it.model.isNotBlank() }?.let { ProviderInfo(it.provider.name, it.provider.title, it.model) }

    override fun stream(request: LlmRequest): Flow<LlmChunk> = flow {
        val settings = store.settings.first()?.takeIf { it.model.isNotBlank() } ?: throw LlmException(LlmProblem.NotConfigured)
        val apiKey = store.apiKey()
        val withTools = request.tools.isNotEmpty()
        val params = LLMParams(
            temperature = request.options.temperature,
            maxTokens = request.options.maxTokens,
            toolChoice = if (withTools && !request.allowToolCalls) LLMParams.ToolChoice.None else null,
            additionalProperties = request.options.extra.takeIf { it.isNotEmpty() },
        )
        val chat = prompt("aikit", params = params) {
            system(request.system)
            request.turns.forEach { turn ->
                when (turn) {
                    is LlmTurn.User -> user(turn.text)
                    is LlmTurn.Assistant -> message(assistant(turn))
                    is LlmTurn.ToolResults -> user {
                        turn.results.forEach { toolResult(MessagePart.Tool.Result(id = it.callId, tool = it.toolName, output = it.text, isError = it.isError)) }
                    }
                }
            }
        }
        val executor = try {
            KoogClients.executor(settings, apiKey, timeouts, withTools)
        } catch (e: Exception) {
            throw LlmErrors.describe(e, apiKey)
        }
        val reasoning = mutableListOf<MessagePart.Reasoning>()
        try {
            // catch{} only sees upstream (Koog/network) errors; collector exceptions pass through unchanged.
            executor.executeStreaming(chat, KoogClients.model(settings, withTools), request.tools.map(KoogTools::descriptor))
                .catch { e -> throw if (e is CancellationException) e else LlmErrors.describe(e, apiKey) }
                .collect { frame ->
                    when (frame) {
                        is StreamFrame.TextDelta -> if (frame.text.isNotEmpty()) emit(LlmChunk.Text(frame.text))
                        is StreamFrame.ReasoningDelta -> (frame.text ?: frame.summary)?.takeIf { it.isNotEmpty() }?.let { emit(LlmChunk.Reasoning(it)) }
                        is StreamFrame.ReasoningComplete ->
                            reasoning += MessagePart.Reasoning(content = frame.content, summary = frame.summary, encrypted = frame.encrypted, id = frame.id)
                        is StreamFrame.ToolCallComplete -> emit(LlmChunk.ToolCall(call(frame)))
                        is StreamFrame.End -> emit(LlmChunk.Usage(frame.metaInfo.inputTokensCount, frame.metaInfo.outputTokensCount))
                        is StreamFrame.TextComplete, is StreamFrame.ToolCallDelta -> Unit
                    }
                }
            // Reasoning models refuse the next tool round without their own reasoning blocks.
            if (reasoning.isNotEmpty()) emit(LlmChunk.Carry(reasoning.toList()))
        } finally {
            runCatching { executor.close() }
        }
    }

    private fun assistant(turn: LlmTurn.Assistant): Message.Assistant {
        val parts = buildList {
            (turn.carry as? List<*>)?.filterIsInstance<MessagePart.Reasoning>()?.let { addAll(it) }
            if (turn.text.isNotEmpty()) add(MessagePart.Text(turn.text))
            turn.calls.forEach { add(MessagePart.Tool.Call(id = it.id, tool = it.toolName, args = it.args.toString())) }
        }
        return Message.Assistant(parts, ResponseMetaInfo.Empty)
    }

    /** Some servers send "" for a call without arguments, and Ollama sends no call id. */
    private fun call(frame: StreamFrame.ToolCallComplete): ToolCallRequest {
        val args = runCatching { lenientJson.parseToJsonElement(frame.content.ifBlank { "{}" }).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        return ToolCallRequest(frame.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(), frame.name, args)
    }
}

/** JSON schema of a tool -> Koog's own parameter model. */
internal object KoogTools {
    fun descriptor(tool: AiTool): ToolDescriptor {
        val (required, optional) = properties(tool.parameters).partition { it.name in required(tool.parameters) }
        return ToolDescriptor(tool.name, tool.description, required, optional)
    }

    private fun required(schema: JsonObject): Set<String> =
        (schema["required"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()

    private fun properties(schema: JsonObject): List<ToolParameterDescriptor> =
        (schema["properties"] as? JsonObject).orEmpty().map { (name, value) ->
            val property = value as? JsonObject ?: JsonObject(emptyMap())
            ToolParameterDescriptor(name, (property["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(), type(property))
        }

    private fun type(schema: JsonObject): ToolParameterType {
        val declared = when (val t = schema["type"]) {
            is JsonPrimitive -> listOf(t.content)
            is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> (schema["anyOf"] as? JsonArray)?.let { return anyOf(it.filterIsInstance<JsonObject>().map(::type)) } ?: listOf("string")
        }
        val types = declared.map { single(it, schema) }
        return types.singleOrNull() ?: anyOf(types)
    }

    private fun anyOf(types: List<ToolParameterType>) = ToolParameterType.AnyOf(types.map { ToolParameterDescriptor("", "", it) }.toTypedArray())

    private fun single(name: String, schema: JsonObject): ToolParameterType = when (name) {
        "integer" -> ToolParameterType.Integer
        "number" -> ToolParameterType.Float
        "boolean" -> ToolParameterType.Boolean
        "null" -> ToolParameterType.Null
        "array" -> ToolParameterType.List((schema["items"] as? JsonObject)?.let(::type) ?: ToolParameterType.String)
        "object" -> {
            val extra = schema["additionalProperties"] as? JsonObject
            ToolParameterType.Object(properties(schema), required(schema).toList(), extra?.let { true }, extra?.let(::type))
        }
        else -> (schema["enum"] as? JsonArray)?.let { values -> ToolParameterType.Enum(values.map { (it as JsonPrimitive).content }.toTypedArray()) }
            ?: ToolParameterType.String
    }
}
