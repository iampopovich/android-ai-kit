package io.github.iampopovich.aikit.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import io.github.iampopovich.aikit.core.EngineLimits
import io.github.iampopovich.aikit.core.LlmChunk
import io.github.iampopovich.aikit.core.LlmEngine
import io.github.iampopovich.aikit.core.LlmRequest
import io.github.iampopovich.aikit.core.ProviderInfo
import io.github.iampopovich.aikit.core.SecretCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The model on the phone the user chose: "SmolLM2" on "CPU"; the speed is from the test, null = not tested. */
public data class LocalModelInfo(val title: String, val backend: String, val tokensPerSecond: Double? = null)

/**
 * Models that run on the phone. The user downloads, tests and chooses them in
 * [AiLocalModelsScreen][io.github.iampopovich.aikit.ui.AiLocalModelsScreen], which the connection settings open; while
 * one is chosen, [AiKit.engine][io.github.iampopovich.aikit.core.AiKit.engine] answers with it and the saved cloud
 * connection stays untouched.
 */
public class LocalAi internal constructor(context: Context, dataStore: () -> DataStore<Preferences>, cipher: SecretCipher, directory: String, owner: String, scope: CoroutineScope) {
    /** false = the host left the engine (LiteRT-LM) out of its build: nothing about models on the phone is shown. */
    public val available: Boolean = runCatching { Class.forName("com.google.ai.edge.litertlm.Engine", false, LocalAi::class.java.classLoader) }.isSuccess

    /** Only with the engine: its classes must not be touched without it. */
    private val created = lazy { if (available) Parts(context, dataStore(), cipher, directory, owner, scope) else null }
    internal val parts: Parts? by created

    internal class Parts(context: Context, dataStore: DataStore<Preferences>, cipher: SecretCipher, directory: String, val owner: String, scope: CoroutineScope) {
        private val cache = File(context.cacheDir, "llm")
        val store = LocalModelStore(dataStore, cipher)
        val models = LocalModels(context, store, ModelFiles(File(context.filesDir, directory)), File(context.filesDir, owner), owner, scope)
        val probe = DeviceProbe(context)
        val runtime = LocalLlmRuntime(store, models, cache, context.applicationInfo.nativeLibraryDir)
        val bench = LocalBench(BenchRunner(context), models, store, runtime, probe, cache, scope)

        init {
            ModelDownloads.hosts[owner] = models
        }
    }

    /** null = no model on the phone is in use. */
    public val selected: Flow<LocalModelInfo?> = flow { emitAll(parts?.runtime?.selected ?: flowOf(null)) }.flowOn(Dispatchers.IO)

    /** The chat goes back to the cloud provider; downloaded files stay. */
    public suspend fun stopUsing() {
        parts?.runtime?.deactivate()
    }

    internal suspend fun engine(): LlmEngine? = withContext(Dispatchers.IO) { parts?.runtime?.engine() }

    internal fun close() {
        val p = (if (created.isInitialized()) parts else null) ?: return
        ModelDownloads.hosts.remove(p.owner, p.models)
        // The scope of the kit is being cancelled, the native memory must be freed all the same.
        CoroutineScope(Dispatchers.IO).launch { p.runtime.release() }
    }
}

/** The model on the phone while one is chosen, otherwise the provider connected in the settings. */
internal class SwitchingEngine(private val cloud: LlmEngine, private val local: suspend () -> LlmEngine?) : LlmEngine {
    private suspend fun current(): LlmEngine = local() ?: cloud

    override suspend fun provider(): ProviderInfo? = current().provider()

    override suspend fun limits(): EngineLimits = current().limits()

    override fun stream(request: LlmRequest): Flow<LlmChunk> = flow { emitAll(current().stream(request)) }
}
