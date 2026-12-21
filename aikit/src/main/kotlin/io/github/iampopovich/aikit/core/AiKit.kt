package io.github.iampopovich.aikit.core

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import io.github.iampopovich.aikit.context.ContextPlanner
import io.github.iampopovich.aikit.context.ContextSource
import io.github.iampopovich.aikit.context.FileProfileStore
import io.github.iampopovich.aikit.context.ProfileField
import io.github.iampopovich.aikit.context.ProfileStore
import io.github.iampopovich.aikit.memory.AssembledContext
import io.github.iampopovich.aikit.memory.FileMemoryStore
import io.github.iampopovich.aikit.memory.MemoryConsentGate
import io.github.iampopovich.aikit.memory.MemoryStore
import io.github.iampopovich.aikit.memory.MemoryUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    /**
     * Encrypt dialogs, memory and profile with a Keystore key. Files written before are still read. Such files
     * are useless in a system backup: the key stays on the phone. For a move use [AiKit.exportUserData].
     */
    val encryptFiles: Boolean = false,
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
        )
    }
}

/** The host's own storage (Room, a synced database) instead of the files of the kit; null = the default. */
public data class AiStores(
    val history: ChatHistoryStore? = null,
    val memory: MemoryStore? = null,
    val profile: ProfileStore? = null,
    /** Encrypts the API key (and the files with [AiStorage.encryptFiles]); null = AES-GCM with a Keystore key. */
    val cipher: SecretCipher? = null,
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
    private val scope: CoroutineScope,
) : AutoCloseable {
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
     * turn: [contextPlanner] fits most apps. [engine] = null: the provider the user connected in the wizard.
     */
    public fun gateway(
        planner: TurnPlanner = TurnPlanner { TurnPlan.Direct(genericSystemPrompt(it.languageTag)) },
        engine: LlmEngine? = null,
    ): LlmGateway = DefaultLlmGateway(
        engine ?: KoogEngine(settings, config.timeouts), history, planner, config.languageTag, config.options, config.toolLimits, config.historyWindow,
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

    /** The library's own system prompt without host data. */
    public fun genericSystemPrompt(tag: String = config.languageTag()): String =
        PromptLanguage.answerLine(tag) + "\nYou are a helpful assistant. Answer briefly and to the point; use Markdown for structure when it helps."

    /** Current language tag (for host-built prompts). */
    public fun languageTag(): String = config.languageTag()

    /** Profile, memory and dialogs; never the API key. Write [UserData.toJson] where the user chooses. */
    public suspend fun exportUserData(): UserData = UserData(profile.current(), memory.all(), history.all())

    /** Replaces the profile, the memory and all dialogs. Parse with [UserData.fromJson] first: a bad file changes nothing. */
    public suspend fun importUserData(data: UserData) {
        history.replaceAll(data.conversations)
        memory.replaceAll(data.memory)
        profile.replaceAll(data.profile)
    }

    /** "Forget me": dialogs, memory, profile, consents and chat preferences. The connection stays ([LlmSettingsStore.clear]). */
    public suspend fun deleteUserData() {
        history.deleteAll()
        memory.clearAll()
        profile.clear()
        chatPrefs.clear()
    }

    /** Releases the settings files, so that another kit may open them. This one must not be used afterwards. */
    override fun close() {
        scope.cancel()
    }

    public companion object {
        public fun create(context: Context, config: AiKitConfig = AiKitConfig()): AiKit {
            require(config.providers.map { it.name }.toSet().size == config.providers.size) { "providers must have different names" }
            val app = context.applicationContext
            val s = config.storage
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            fun preferences(name: String) = PreferenceDataStoreFactory.create(scope = scope) { app.preferencesDataStoreFile(name) }
            val cipher = config.stores.cipher ?: KeystoreSecretCipher(s.keystoreAlias)
            val files = cipher.takeIf { s.encryptFiles }
            return AiKit(
                config = config,
                settings = LlmSettingsStore(preferences(s.settingsDataStore), cipher, config.providers),
                checker = KoogConnectionChecker { kind, url, key -> KoogClients.client(kind, key, otherBaseUrl = url, timeouts = config.timeouts) },
                chatPrefs = DataStoreChatPrefs(preferences(s.chatPrefsDataStore)),
                history = config.stores.history ?: FileChatHistory(File(app.filesDir, s.chatDirectory), files),
                memory = config.stores.memory ?: FileMemoryStore(File(File(app.filesDir, s.memoryDirectory), "memory.json"), cipher = files),
                profile = config.stores.profile ?: FileProfileStore(File(File(app.filesDir, s.profileDirectory), "profile.json"), files),
                scope = scope,
            )
        }
    }
}
