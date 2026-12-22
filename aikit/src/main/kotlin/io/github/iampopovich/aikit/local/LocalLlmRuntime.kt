package io.github.iampopovich.aikit.local

import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import io.github.iampopovich.aikit.core.EngineLimits
import io.github.iampopovich.aikit.core.LlmChunk
import io.github.iampopovich.aikit.core.LlmEngine
import io.github.iampopovich.aikit.core.LlmException
import io.github.iampopovich.aikit.core.LlmProblem
import io.github.iampopovich.aikit.core.LlmRequest
import io.github.iampopovich.aikit.core.LlmTurn
import io.github.iampopovich.aikit.core.ProviderInfo
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Runs the selected model with LiteRT-LM for the assistant, which talks to it like to a cloud provider, only without
 * tools. LiteRT-LM is used directly: Koog's client on top of it neither streams nor stops, so after "Stop" the phone
 * went on computing the whole answer. The engine (gigabytes of weights) lives between questions and is recreated only
 * when the model or backend changes or a cloud provider is selected.
 */
internal class LocalLlmRuntime(
    private val store: LocalModelStore,
    private val models: LocalModels,
    private val cacheDir: File,
    /** The app's native library directory, for the NPU backend (vendor dispatchers). */
    private val nativeLibDir: String? = null,
) {
    /** Held for the whole answer: one question at a time, and the engine is not closed under it. */
    private val lock = Mutex()
    private var engine: Engine? = null
    private val fit = ContextFit(CONTEXT_TOKENS)

    /** The answer being generated, so that [release] does not wait for its end. */
    @Volatile private var running: LocalChat? = null
    private var key: Pair<String, BackendKind>? = null

    val selected: Flow<LocalModelInfo?> = combine(store.active, store.reports, models.models) { active, reports, list ->
        val model = active?.let { a -> list.firstOrNull { it.packId == a.packId } } ?: return@combine null
        val run = reports[active.packId]?.runs?.firstOrNull { it.backend == active.backend && it.ok }
        LocalModelInfo(model.title, active.backend.label, run?.decodeTokensPerSecond)
    }

    /** The chosen model; null = none. Cheap: the weights load with the first question. */
    suspend fun engine(): LlmEngine? {
        val active = store.active.first() ?: return null
        val model = models.models.first().firstOrNull { it.packId == active.packId } ?: return null
        return LocalEngine(active, model)
    }

    /** The selected model as the assistant sees it. The weights load with the first question, not here. */
    private inner class LocalEngine(private val active: ActiveModel, private val model: LocalModel) : LlmEngine {
        override suspend fun provider() = provider(LocalModelInfo(model.title, active.backend.label))

        // Even Gemma 4 does not call tools on LiteRT-LM 0.11 (measured), so the data go into the prompt.
        override suspend fun limits() = EngineLimits(toolCalls = false, contextTokens = fit.contextTokens(active.packId))

        override fun stream(request: LlmRequest): Flow<LlmChunk> = flow {
            fit.check(active.packId, texts(request))?.let { throw it }
            lock.withLock {
                val chat = open(request)
                running = chat
                try {
                    emitAll(chat.answer().map { LlmChunk.Text(it) })
                } finally {
                    running = null
                }
            }
        }.catch { e ->
            if (e is CancellationException || e is LlmException) throw e
            fit.refused(active.packId, texts(request), e.message.orEmpty())?.let { throw it }
            throw LlmException(LlmProblem.OnDevice(e.message ?: e::class.simpleName.orEmpty()), cause = e)
        }.flowOn(Dispatchers.IO)

        private fun texts(request: LlmRequest) = listOf(request.system) + request.turns.map { turn ->
            when (turn) {
                is LlmTurn.User -> turn.text
                is LlmTurn.Assistant -> turn.text
                is LlmTurn.ToolResults -> ""
            }
        }

        /** The data in the system prompt differ from question to question, so every question is a new conversation. */
        private fun open(request: LlmRequest): LocalChat {
            // Tool results never come: the model declares no tools.
            val turns = request.turns.filter { it !is LlmTurn.ToolResults }
            val question = (turns.lastOrNull() as? LlmTurn.User)?.text ?: error("no question to answer")
            val conversation = load(active, model).createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(request.system),
                    initialMessages = turns.dropLast(1).map { turn ->
                        if (turn is LlmTurn.Assistant) Message.model(turn.text) else Message.user((turn as LlmTurn.User).text)
                    },
                    samplerConfig = SamplerConfig(topK = 10, topP = 0.95, temperature = 0.8),
                    automaticToolCalling = false,
                ),
            )
            return LiteRtChat(conversation, question)
        }
    }

    /** Call under [lock]. */
    private fun load(active: ActiveModel, model: LocalModel): Engine {
        val file = models.files.file(model.packId, model.fileName) ?: error("model file of '${model.title}' was deleted — download it again or pick another model")
        val wanted = active.packId to active.backend
        engine?.takeIf { key == wanted }?.let { return it }
        closeLocked()
        val created = Engine(
            EngineConfig(
                modelPath = file.absolutePath,
                backend = backend(active.backend),
                cacheDir = File(cacheDir, "litert").apply { mkdirs() }.absolutePath,
            ),
        )
        try {
            created.initialize()
        } catch (e: Throwable) {
            runCatching { created.close() }
            throw e
        }
        engine = created
        key = wanted
        Log.i(BenchService.TAG, "engine for ${file.name} on ${active.backend}")
        return created
    }

    suspend fun deactivate() {
        store.deactivate()
        release()
    }

    /** Release the engine (model/backend change, file deletion, cloud selected); an answer in progress is interrupted. */
    suspend fun release() = withContext(Dispatchers.IO) {
        runCatching { running?.cancel() }
        lock.withLock { closeLocked() }
    }

    private fun closeLocked() {
        runCatching { engine?.close() }
        engine = null
        key = null
    }

    private fun backend(kind: BackendKind): Backend = when (kind) {
        BackendKind.CPU -> Backend.CPU()
        BackendKind.GPU -> Backend.GPU()
        BackendKind.NPU -> if (nativeLibDir != null) Backend.NPU(nativeLibDir) else Backend.NPU()
    }

    companion object {
        const val PROVIDER_KEY = "on-device"
        const val CONTEXT_TOKENS = 4_096

        fun provider(model: LocalModelInfo) = ProviderInfo(PROVIDER_KEY, "On device", "${model.title} (${model.backend})", onDevice = true)
    }
}
