package io.github.iampopovich.aikit.local

import io.github.iampopovich.aikit.R
import androidx.annotation.StringRes
import io.github.iampopovich.aikit.ui.UiText
import kotlinx.serialization.Serializable
import java.net.URI
import java.security.MessageDigest

@Serializable
internal enum class ModelOrigin(@param:StringRes val badgeRes: Int?) {
    /** Pinned in this library. */
    PINNED(null),
    GALLERY(R.string.aikit_local_origin_gallery),
    HF(R.string.aikit_local_origin_hf),
    CUSTOM_LINK(R.string.aikit_local_origin_custom_link),
    CUSTOM_FILE(R.string.aikit_local_origin_custom_file),
}

/**
 * A model file and where it comes from. [packId] = its directory in [ModelFiles]; [repo] = the Hugging Face repository
 * (with [fileName] the key against duplicates); [minRamGb] and [accelerators] come from the catalog of Google AI Edge
 * Gallery; [actionsOnly] = it calls functions and does not talk.
 */
@Serializable
internal data class LocalModel(
    val packId: String,
    val fileName: String,
    val title: String,
    val description: String,
    val url: String?,
    val sizeBytes: Long?,
    val sha256: String?,
    val gated: Boolean,
    val origin: ModelOrigin,
    val license: String,
    val sourceUrl: String,
    val version: String,
    val repo: String? = null,
    val minRamGb: Int? = null,
    val accelerators: List<String> = emptyList(),
    val actionsOnly: Boolean = false,
    val supportsImage: Boolean = false,
) {
    val key: Pair<String?, String> get() = repo to fileName

    /**
     * Text for the screen. Gallery descriptions come from Google's catalog and stay in its language; our own
     * descriptions are resources, so models stored by older versions also show in the app language.
     */
    val descriptionText: UiText
        get() = when (origin) {
            ModelOrigin.GALLERY -> UiText.Raw(description)
            ModelOrigin.HF -> UiText.Res(R.string.aikit_local_desc_hf, listOf(repo ?: sourceUrl.removePrefix(HF_URL)))
            ModelOrigin.CUSTOM_LINK -> UiText.Res(R.string.aikit_local_desc_custom_link, listOf(sourceUrl.removePrefix(HF_URL)))
            ModelOrigin.CUSTOM_FILE -> UiText.Res(R.string.aikit_local_desc_custom_file)
            ModelOrigin.PINNED -> LocalModelCatalog.descriptionRes(fileName)?.let { UiText.Res(it) } ?: UiText.Raw(description)
        }
}

/**
 * Models tried with the LiteRT-LM version of this library, pinned to a revision, size and hash (2026-11-18), merged
 * with the catalog of Google AI Edge Gallery and the user's own models.
 */
internal object LocalModelCatalog {
    private data class HfSource(
        val repo: String,
        val revision: String,
        val title: String,
        val description: String,
        @param:StringRes val descriptionRes: Int,
        val sizeBytes: Long,
        val sha256: String?,
        val gated: Boolean,
        val license: String,
    )

    private const val FUNCTION_GEMMA = "mobile_actions_q8_ekv1024.litertlm"

    private val sources: Map<String, HfSource> = mapOf(
        FUNCTION_GEMMA to HfSource(
            repo = "litert-community/functiongemma-270m-ft-mobile-actions",
            revision = "322205aa5b7b724bd3afa025a760a7577078ac6a",
            title = "FunctionGemma 270M",
            description = "Tiny Google model for function calling (trained on phone actions). Needs a Hugging Face token and the accepted Gemma license.",
            descriptionRes = R.string.aikit_local_desc_functiongemma,
            sizeBytes = 288_964_608L,
            sha256 = null, // the file is gated without a token — hash not published; size is checked
            gated = true,
            license = "Gemma Terms of Use",
        ),
        "gemma-4-E2B-it.litertlm" to HfSource(
            repo = "litert-community/gemma-4-E2B-it-litert-lm",
            revision = "2d74ac41a33d7da82f39f7d5720a04c68514a103",
            title = "Gemma 4 E2B",
            description = "Google Gemma 4, ≈2B effective parameters, understands tools. Open, no token needed.",
            descriptionRes = R.string.aikit_local_desc_gemma4_e2b,
            sizeBytes = 2_588_147_712L,
            sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
            gated = false,
            license = "Apache-2.0",
        ),
        "gemma-4-E4B-it.litertlm" to HfSource(
            repo = "litert-community/gemma-4-E4B-it-litert-lm",
            revision = "f254b5ba6e36f7d89cc7892e268e9877bc20f0a0",
            title = "Gemma 4 E4B",
            description = "The larger Gemma 4 (≈4B effective parameters): more accurate than E2B, but slower and heavier. Open, no token needed.",
            descriptionRes = R.string.aikit_local_desc_gemma4_e4b,
            sizeBytes = 3_659_530_240L,
            sha256 = "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
            gated = false,
            license = "Apache-2.0",
        ),
    )

    fun pinned(): List<LocalModel> = sources.map { (file, s) ->
        LocalModel(
            packId = catalogId(file),
            fileName = file,
            title = s.title,
            description = s.description,
            url = "$HF_URL${s.repo}/resolve/${s.revision}/$file",
            sizeBytes = s.sizeBytes,
            sha256 = s.sha256,
            gated = s.gated,
            origin = ModelOrigin.PINNED,
            license = s.license,
            sourceUrl = HF_URL + s.repo,
            version = s.revision.take(12),
            repo = s.repo,
            actionsOnly = file == FUNCTION_GEMMA,
        )
    }

    /** Our own description of a pinned model, by its file name. */
    @StringRes
    fun descriptionRes(fileName: String): Int? = sources[fileName]?.descriptionRes

    /** Directory of a catalog model, made from the file name. User data: never change how. */
    fun catalogId(fileName: String): String = "model-" + slug(fileName.removeSuffix(".litertlm"))

    /**
     * One list without duplicates by (repository, file). A model that is both pinned and in the Gallery has the name and
     * hints of the Gallery and our revision, hash and directory, so a started download continues. Smallest first.
     */
    fun merge(pinned: List<LocalModel>, gallery: List<LocalModel>, custom: List<LocalModel>): List<LocalModel> {
        val byKey = LinkedHashMap<Pair<String?, String>, LocalModel>()
        gallery.forEach { byKey.putIfAbsent(it.key, it) }
        pinned.forEach { p ->
            val g = byKey[p.key]
            byKey[p.key] = g?.copy(
                packId = p.packId, url = p.url, sizeBytes = p.sizeBytes, sha256 = p.sha256, version = p.version, license = p.license, gated = g.gated || p.gated, actionsOnly = p.actionsOnly,
            ) ?: p
        }
        val catalogIds = byKey.values.map { it.packId }.toSet()
        custom.forEach { c -> if (c.packId !in catalogIds) byKey.putIfAbsent(c.key, c) }
        return byKey.values.sortedWith(compareBy<LocalModel> { it.sizeBytes ?: Long.MAX_VALUE }.thenBy { it.title.lowercase() })
    }

    /** Pack id of a custom model: stable for the same link, safe for paths. */
    fun customId(repo: String, fileName: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest("$repo/$fileName".toByteArray()).take(4).joinToString("") { "%02x".format(it) }
        return "model-custom-" + slug(fileName.removeSuffix(".litertlm")).take(40).trim('-') + "-" + hash
    }

    internal fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
}

internal const val HF_URL = "https://huggingface.co/"

/** Link to a `.litertlm` file on Hugging Face (resolve/blob, with revision). */
internal data class HfLink(val repo: String, val revision: String, val path: String) {
    val fileName: String get() = path.substringAfterLast('/')
    val resolveUrl: String get() = "https://huggingface.co/$repo/resolve/$revision/$path"
    val repoUrl: String get() = "https://huggingface.co/$repo"

    enum class Problem(@param:StringRes val messageRes: Int) {
        NOT_HF(R.string.aikit_local_link_not_hf),
        NOT_LITERTLM(R.string.aikit_local_link_not_litertlm),
    }

    companion object {
        private val pattern = Regex("""^https://huggingface\.co/([^/]+/[^/]+)/(?:resolve|blob)/([^/]+)/(.+)$""")

        fun parse(raw: String): HfLink? {
            val trimmed = raw.trim().let { if (it.startsWith("huggingface.co/")) "https://$it" else it }
            val noQuery = trimmed.substringBefore('?').substringBefore('#')
            val m = pattern.find(noQuery) ?: return null
            val path = runCatching { URI("http://x/" + m.groupValues[3]).path.removePrefix("/") }.getOrNull() ?: return null
            if (!path.endsWith(".litertlm")) return null
            return HfLink(m.groupValues[1], m.groupValues[2], path)
        }

        fun check(raw: String): Problem? {
            val t = raw.trim()
            if (!(t.startsWith("https://huggingface.co/") || t.startsWith("huggingface.co/"))) return Problem.NOT_HF
            if (!t.substringBefore('?').endsWith(".litertlm")) return Problem.NOT_LITERTLM
            return if (parse(t) == null) Problem.NOT_HF else null
        }
    }
}
