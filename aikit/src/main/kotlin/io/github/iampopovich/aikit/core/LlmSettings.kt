package io.github.iampopovich.aikit.core

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** [baseUrl] = effective address: the user's one for OTHER, else the Koog client default. */
public data class LlmSettings(
    val provider: LlmProviderKind,
    val model: String,
    val baseUrl: String,
    val hasKey: Boolean,
)

public class LlmSettingsStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher,
    /** Providers the host offers; a saved one that is not listed counts as not configured. */
    private val providers: List<LlmProviderKind> = LlmProviderKind.entries,
) {
    /** null = AI is not configured (or a provider that no longer exists is saved). */
    public val settings: Flow<LlmSettings?> = dataStore.data.map { p ->
        val name = p[PROVIDER] ?: return@map null
        val provider = providers.firstOrNull { it.name == name } ?: return@map null
        val url = if (provider.hasUserUrl) p[BASE_URL].orEmpty() else provider.defaultBaseUrl
        LlmSettings(provider, p[MODEL].orEmpty(), url, hasKey = p[API_KEY] != null)
    }

    /**
     * Empty [apiKey] = keep the saved one (same provider only). [baseUrl] is stored only for
     * [LlmProviderKind.OTHER]; presets never store an address.
     */
    public suspend fun save(provider: LlmProviderKind, model: String, baseUrl: String?, apiKey: String?) {
        dataStore.edit { p ->
            val previous = p[PROVIDER]
            p[PROVIDER] = provider.name
            p[MODEL] = model.trim()
            val url = baseUrl?.trim()?.trimEnd('/')
            if (!provider.hasUserUrl || url.isNullOrBlank()) p.remove(BASE_URL) else p[BASE_URL] = url
            when {
                !provider.usesKey -> p.remove(API_KEY)
                !apiKey.isNullOrBlank() -> p[API_KEY] = cipher.encrypt(apiKey.trim())
                // One provider's key is no good for another.
                previous != null && previous != provider.name -> p.remove(API_KEY)
            }
        }
    }

    /** Delete the saved key (provider and model remain). */
    public suspend fun clearKey() {
        dataStore.edit { it.remove(API_KEY) }
    }

    /** Forget everything: provider, address, model and key. */
    public suspend fun clear() {
        dataStore.edit { it.clear() }
    }

    /** Plaintext key, for the gateway and the checker only: there is no public way to read it back. */
    internal suspend fun apiKey(): String? = dataStore.data.first()[API_KEY]?.let { runCatching { cipher.decrypt(it) }.getOrNull() }

    private companion object {
        val PROVIDER = stringPreferencesKey("provider")
        val MODEL = stringPreferencesKey("model")
        val BASE_URL = stringPreferencesKey("base_url")
        val API_KEY = stringPreferencesKey("api_key")
    }
}
