package io.github.iampopovich.aikit.core

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import io.github.iampopovich.aikit.agent.Agent
import io.github.iampopovich.aikit.agent.ArtifactLibrary
import io.github.iampopovich.aikit.agent.DomainPack
import io.github.iampopovich.aikit.agent.LearningOptions
import io.github.iampopovich.aikit.agent.Route
import io.github.iampopovich.aikit.agent.SkillLibrary
import io.github.iampopovich.aikit.context.ContextPlanner
import io.github.iampopovich.aikit.context.ContextSource
import io.github.iampopovich.aikit.context.FileProfileStore
import io.github.iampopovich.aikit.context.ProfileField
import io.github.iampopovich.aikit.context.ProfileStore
import io.github.iampopovich.aikit.local.LocalAi
import io.github.iampopovich.aikit.local.LocalLlmRuntime
import io.github.iampopovich.aikit.local.SwitchingEngine
import io.github.iampopovich.aikit.memory.AssembledContext
import io.github.iampopovich.aikit.memory.FileMemoryStore
import io.github.iampopovich.aikit.memory.MemoryConsentGate
import io.github.iampopovich.aikit.memory.MemoryStore
import io.github.iampopovich.aikit.memory.MemoryUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.io.File
import java.security.MessageDigest

/** Timeouts of the provider clients. */
public data class AiTimeouts(
    val connectMillis: Long = 15_000,
    val socketMillis: Long = 90_000,
    val requestMillis: Long = 180_000,
)

/** On-disk names. They are user data: renaming one in an update loses what is stored under it. */
public data class AiStorage(
    val settingsDataStore: String = "llm_settings",
    val chatPrefsDataStore: String = "ai_chat",
    /** Directory under filesDir for chat dialogs. */
    val chatDirectory: String = "ai_chat",
    val keystoreAlias: String = "aikit_llm_keys",
    /** Directory under filesDir for the assistant memory. */
    val memoryDirectory: String = "ai_memory",
    /** Directory under filesDir for the user's profile. */
    val profileDirectory: String = "ai_profile",
    /** Directory under filesDir for learned skills and artifacts. */
    val agentDirectory: String = "ai_agent",
    /**
     * Encrypt dialogs, memory and profile with a Keystore key. Files written before are still read. Such files
     * are useless in a system backup: the key stays on the phone. For a move use [AiKit.exportUserData].
     */
    val encryptFiles: Boolean = false,
    /** Choice, tests and token of the models on the phone; also the directory of their refreshed catalog. */
    val localDataStore: String = "ai_local",
    /** Directory under filesDir for downloaded models. Gigabytes: shared by all users of [forUser]. */
    val modelsDirectory: String = "ai_models",
) {
    /** Separate settings, key and data for one account of an app with several users. */
    public fun forUser(userId: String): AiStorage {
        // Ids are often e-mails: a hash keeps them out of file names and has no characters to escape.
        val suffix = "_" + MessageDigest.getInstance("SHA-256").digest(userId.encodeToByteArray()).take(8).joinToString("") { "%02x".format(it) }
        return copy(
            settingsDataStore = settingsDataStore + suffix,
            chatPrefsDataStore = chatPrefsDataStore + suffix,
            chatDirectory = chatDirectory + suffix,
            keystoreAlias = keystoreAlias + suffix,
            memoryDirectory = memoryDirectory + suffix,
            profileDirectory = profileDirectory + suffix,
            agentDirectory = agentDirectory + suffix,
            localDataStore = localDataStore + suffix,
        )
    }
}

/** The host's own storage (Room, a synced database) instead of the files of the kit; null = the default. */
public data class AiStores(
    val history: ChatHistoryStore? = null,
    val memory: MemoryStore? = null,
    val profile: ProfileStore? = null,
    /** Versioned texts like the memory, one document per skill or artifact. */
    val skills: MemoryStore? = null,
    val artifacts: MemoryStore? = null,
    /** Encrypts the API key (and the files with [AiStorage.encryptFiles]); null = AES-GCM with a Keystore key. */
    val cipher: SecretCipher? = null,
    /** For an app that had its own assistant: bring its saved connection and chat settings to the names of the kit. */
    val settingsMigrations: List<DataMigration<Preferences>> = emptyList(),
    val chatPrefsMigrations: List<DataMigration<Preferences>> = emptyList(),
)

public data class AiKitConfig(
    /** Providers shown in the wizard, in this order; add your own with [LlmProviderKind.openAiCompatible]. */
    val providers: List<LlmProviderKind> = LlmProviderKind.entries,
    val storage: AiStorage = AiStorage(),
    /** BCP-47 tag of the current app language; read on every request. */
    val languageTag: () -> String = { "en" },
    val timeouts: AiTimeouts = AiTimeouts(),
    val stores: AiStores = AiStores(),
    /** Defaults for every request; a [TurnPlan] may replace them. */
    val options: GenerationOptions = GenerationOptions(),
    val toolLimits: ToolLimits = ToolLimits(),
    /** How many recent messages of a dialog go to the model. */
    val historyWindow: Int = ChatHistoryStore.WINDOW,
)

/**
 * Entry point of the library: build it once (Application or a DI singleton) and share it. No DI framework inside.
 * Two live kits must not use the same [AiStorage]; [close] the old one first (e.g. on an account switch).
 */
public class AiKit private constructor(
    public val config: AiKitConfig,
    public val settings: LlmSettingsStore,
    public val checker: ConnectionChecker,
    public val chatPrefs: ChatPrefs,
    public val history: ChatHistoryStore,
    /** What the assistant remembers: written by the model, visible to and editable by the user. */
    public val memory: MemoryStore,
    /** What the user told about themselves: written only by the user. */
    public val profile: ProfileStore,
    /** Skills an [Agent] learned on this device. */
    public val skills: SkillLibrary,
    /** Results an [Agent] saved for the user. */
    public val artifacts: ArtifactLibrary,
    /** Answers since the last review; on disk, because a phone app rarely lives for ten answers. */
    internal val answersFile: TextFile,
    /** Models that run on the phone, without a provider and without internet. */
    public val local: LocalAi,
    private val scope: CoroutineScope,
) : AutoCloseable {
    /** What the user chose in the settings: a model on the phone or a connected provider. The choice may change between questions. */
    public val engine: LlmEngine = SwitchingEngine(KoogEngine(settings, config.timeouts), local::engine)

    /** Who answers now, for the host's own screens; null = nothing is set up yet. */
    public val connection: Flow<ProviderInfo?> = combine(local.selected, settings.settings) { model, cloud ->
        model?.let(LocalLlmRuntime::provider) ?: cloud?.takeIf { it.model.isNotBlank() }?.let { ProviderInfo(it.provider.name, it.provider.title, it.model) }
    }

    /** The memory goes only to a provider with the user's data consent. */
    public val memoryGate: MemoryConsentGate = MemoryConsentGate(chatPrefs)

    /** Background memory update after each answer (one per host process, e.g. a DI singleton). */
    public fun memoryUpdater(gateway: LlmGateway, scope: CoroutineScope): MemoryUpdater = MemoryUpdater(gateway, memory, memoryGate, scope)

    /** Every memory document and version. */
    public suspend fun clearMemory() {
        memory.clearAll()
    }

    /**
     * Gateway for chat and one-shot requests. [planner] decides the system prompt, data and tools of each chat
     * turn: [contextPlanner] fits most apps. [engine] = null: what the user chose in the settings.
     */
    public fun gateway(
        planner: TurnPlanner = TurnPlanner { TurnPlan.Direct(genericSystemPrompt(it.languageTag)) },
        engine: LlmEngine? = null,
    ): LlmGateway = DefaultLlmGateway(
        engine ?: this.engine, history, planner, config.languageTag, config.options, config.toolLimits, config.historyWindow,
    )

    /**
     * Planner that puts together [instructions] (who the assistant is in this app), the profile, the memory and
     * [sources]. [tools] are chosen per turn. [note] = a line the chat shows above the answer, e.g. when
     * [AssembledContext.dropped] is not empty.
     */
    public fun contextPlanner(
        instructions: suspend (TurnInput) -> String,
        sources: List<ContextSource> = emptyList(),
        profileFields: List<ProfileField> = emptyList(),
        tools: suspend (TurnInput) -> List<AiTool> = { emptyList() },
        budgetTokens: Int = 32_000,
        sourceTimeoutMillis: Long = 10_000,
        options: GenerationOptions? = null,
        note: (AssembledContext) -> String? = { null },
    ): ContextPlanner = ContextPlanner(
        profile, memory, chatPrefs, instructions, profileFields, sources, tools, budgetTokens, sourceTimeoutMillis, options, note,
    )

    /**
     * An assistant with experts, knowledge and skills of [pack] that learns from use. [route] = the app's own decision
     * about a question, null = the model chooses the experts. With an engine that cannot call tools
     * ([EngineLimits.toolCalls]) the data, passages of the knowledge and the views of the experts go into the prompt,
     * and nothing is learned. The other parameters are those of [contextPlanner].
     */
    public fun agent(
        pack: DomainPack,
        scope: CoroutineScope,
        sources: List<ContextSource> = emptyList(),
        profileFields: List<ProfileField> = emptyList(),
        learning: LearningOptions = LearningOptions(),
        engine: LlmEngine? = null,
        budgetTokens: Int = 32_000,
        options: GenerationOptions? = null,
        note: (AssembledContext) -> String? = { null },
        route: suspend (TurnInput) -> Route? = { null },
    ): Agent = agent({ pack }, scope, sources, profileFields, learning, engine, budgetTokens, options, note, route)

    /** [pack] is asked again on every use: for an app whose language changes while it runs. Keep the ids the same. */
    public fun agent(
        pack: () -> DomainPack,
        scope: CoroutineScope,
        sources: List<ContextSource> = emptyList(),
        profileFields: List<ProfileField> = emptyList(),
        learning: LearningOptions = LearningOptions(),
        engine: LlmEngine? = null,
        budgetTokens: Int = 32_000,
        options: GenerationOptions? = null,
        note: (AssembledContext) -> String? = { null },
        route: suspend (TurnInput) -> Route? = { null },
    ): Agent = Agent(this, pack, engine ?: this.engine, scope, learning, options ?: config.options, route) { instructions, own, tools, contextTokens ->
        ContextPlanner(
            profile, memory, chatPrefs, instructions, profileFields, own + sources, tools,
            // A quarter of a small context is left for the answer.
            budgetTokens = contextTokens?.let { minOf(budgetTokens, it * 3 / 4) } ?: budgetTokens,
            sourceTimeoutMillis = 10_000, options = options, note = note, small = contextTokens != null,
        )
    }

    /** A running review would write again what [deleteUserData] has just deleted. */
    @Volatile private var review: Job? = null

    internal fun track(job: Job) {
        review = job
    }

    /** The library's own system prompt without host data. */
    public fun genericSystemPrompt(tag: String = config.languageTag()): String =
        PromptLanguage.answerLine(tag) + "\nYou are a helpful assistant. Answer briefly and to the point; use Markdown for structure when it helps."

    /** Current language tag (for host-built prompts). */
    public fun languageTag(): String = config.languageTag()

    /** Profile, memory, dialogs, skills and artifacts; never the API key. Write [UserData.toJson] where the user chooses. */
    public suspend fun exportUserData(): UserData = UserData(profile.current(), memory.all(), history.all(), skills.store.all(), artifacts.store.all())

    /** Replaces everything [exportUserData] returns. Parse with [UserData.fromJson] first: a bad file changes nothing. */
    public suspend fun importUserData(data: UserData) {
        review?.cancelAndJoin()
        skills.store.replaceAll(data.skills)
        artifacts.store.replaceAll(data.artifacts)
        history.replaceAll(data.conversations)
        memory.replaceAll(data.memory)
        profile.replaceAll(data.profile)
    }

    /** "Forget me": dialogs, memory, profile, skills, artifacts, consents and chat preferences. The connection stays ([LlmSettingsStore.clear]). */
    public suspend fun deleteUserData() {
        review?.cancelAndJoin()
        skills.store.clearAll()
        artifacts.store.clearAll()
        history.deleteAll()
        memory.clearAll()
        profile.clear()
        chatPrefs.clear()
    }

    /** Releases the settings files, so that another kit may open them. This one must not be used afterwards. */
    override fun close() {
        local.close()
        scope.cancel()
    }

    public companion object {
        public fun create(context: Context, config: AiKitConfig = AiKitConfig()): AiKit {
            require(config.providers.map { it.name }.toSet().size == config.providers.size) { "providers must have different names" }
            val app = context.applicationContext
            val s = config.storage
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            fun preferences(name: String, migrations: List<DataMigration<Preferences>>) = PreferenceDataStoreFactory.create(migrations = migrations, scope = scope) { app.preferencesDataStoreFile(name) }
            val cipher = config.stores.cipher ?: KeystoreSecretCipher(s.keystoreAlias)
            val files = cipher.takeIf { s.encryptFiles }
            return AiKit(
                config = config,
                settings = LlmSettingsStore(preferences(s.settingsDataStore, config.stores.settingsMigrations), cipher, config.providers),
                checker = KoogConnectionChecker { kind, url, key -> KoogClients.client(kind, key, otherBaseUrl = url, timeouts = config.timeouts) },
                chatPrefs = DataStoreChatPrefs(preferences(s.chatPrefsDataStore, config.stores.chatPrefsMigrations)),
                history = config.stores.history ?: FileChatHistory(File(app.filesDir, s.chatDirectory), files),
                memory = config.stores.memory ?: FileMemoryStore(File(File(app.filesDir, s.memoryDirectory), "memory.json"), cipher = files),
                profile = config.stores.profile ?: FileProfileStore(File(File(app.filesDir, s.profileDirectory), "profile.json"), files),
                skills = SkillLibrary(config.stores.skills ?: FileMemoryStore(File(File(app.filesDir, s.agentDirectory), "skills.json"), cipher = files)),
                artifacts = ArtifactLibrary(config.stores.artifacts ?: FileMemoryStore(File(File(app.filesDir, s.agentDirectory), "artifacts.json"), cipher = files)),
                answersFile = TextFile(File(File(app.filesDir, s.agentDirectory), "answers.txt")),
                local = LocalAi(app, { preferences(s.localDataStore, emptyList()) }, cipher, s.modelsDirectory, owner = s.localDataStore, scope),
                scope = scope,
            )
        }
    }
}
