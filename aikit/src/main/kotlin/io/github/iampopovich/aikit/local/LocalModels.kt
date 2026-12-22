package io.github.iampopovich.aikit.local

import io.github.iampopovich.aikit.R
import android.content.Context
import android.net.Uri
import io.github.iampopovich.aikit.ui.UiText
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

/** Link checked: the model can be added; or a clear reason why not. */
internal sealed interface LinkCheck {
    data class Ok(val model: LocalModel) : LinkCheck
    data class Failed(val message: UiText) : LinkCheck
}

/** The model list: the catalog and the user's own models (by link or from a file), and their files. */
internal class LocalModels(
    private val context: Context,
    private val store: LocalModelStore,
    val files: ModelFiles,
    /** The refreshed catalog. */
    private val catalogDir: File,
    owner: String,
    scope: CoroutineScope,
    private val http: ModelHttp = ModelHttp(),
) {
    val downloads = ModelDownloads(context, files, owner)
    val installer = ModelInstaller(files, http, ::headersFor)
    private val customState: StateFlow<List<LocalModel>> = store.custom.stateIn(scope, SharingStarted.Eagerly, emptyList())
    private val galleryState = MutableStateFlow(loadGallery())

    val models: Flow<List<LocalModel>> = combine(store.custom, galleryState) { custom, gallery -> LocalModelCatalog.merge(LocalModelCatalog.pinned(), gallery, custom) }

    fun all(): List<LocalModel> = LocalModelCatalog.merge(LocalModelCatalog.pinned(), galleryState.value, customState.value)

    /** Gallery allowlist version the catalog was built from («1_0_23»). */
    val catalogVersion: String get() = cachedVersion() ?: GalleryAllowlist.BUNDLED_VERSION

    private fun cachedVersion(): String? = File(catalogDir, "allowlist.version").takeIf { it.exists() }?.readText()?.trim()?.ifBlank { null }

    /** Downloaded allowlist copy (if present and readable), otherwise the bundled one; gated — from the HF API response or a known list. */
    private fun loadGallery(): List<LocalModel> {
        val text = File(catalogDir, "allowlist.json").takeIf { it.exists() }?.let { f -> runCatching { f.readText().also { GalleryAllowlist.parse(it) } }.getOrNull() }
        val models = runCatching { GalleryAllowlist.parse(text ?: GalleryAllowlist.bundledText()) }.getOrElse { GalleryAllowlist.bundled() }
        return GalleryAllowlist.toLocalModels(models, loadGated())
    }

    private fun loadGated(): Map<String, Boolean> = File(catalogDir, "gated.txt").takeIf { it.exists() }?.readLines()
        ?.mapNotNull { line -> line.split('\t').takeIf { it.size == 2 }?.let { it[0] to (it[1] == "1") } }?.toMap().orEmpty()

    /**
     * Refresh the catalog on request: Gallery allowlist — upward from the known version while the next number exists
     * (new files get a higher number), then the gated status of each repository from the Hugging Face API. Offline —
     * the previous (bundled) catalog stays. Returns the version or null if the refresh failed.
     */
    suspend fun refreshCatalog(): String? = withContext(Dispatchers.IO) {
        var version = catalogVersion
        var text: String? = null
        runCatching { text = http.text(GalleryAllowlist.url(version)) }
        repeat(MAX_VERSION_PROBES) {
            val next = GalleryAllowlist.next(version)
            val t = runCatching { http.text(GalleryAllowlist.url(next)) }.getOrNull() ?: return@repeat
            version = next
            text = t
        }
        val body = text ?: return@withContext null
        val parsed = runCatching { GalleryAllowlist.parse(body) }.getOrNull() ?: return@withContext null
        val repos = GalleryAllowlist.toLocalModels(parsed).mapNotNull { it.repo }.distinct()
        val gated = repos.mapNotNull { repo -> runCatching { HfApi.gated(http.text(HfApi.modelUrl(repo))) }.getOrNull()?.let { repo to it } }.toMap()
        catalogDir.mkdirs()
        File(catalogDir, "allowlist.json").writeText(body)
        File(catalogDir, "allowlist.version").writeText(version)
        File(catalogDir, "gated.txt").writeText(gated.entries.joinToString("\n") { "${it.key}\t${if (it.value) 1 else 0}" })
        galleryState.value = GalleryAllowlist.toLocalModels(parsed, gated)
        downloads.changed()
        version
    }

    /**
     * Search of litert-community on Hugging Face. Files come with size and sha256, the link is pinned to
     * a commit. Anything already in the catalog is not repeated. The models are unvetted — at the user's own risk.
     */
    suspend fun search(query: String): List<LocalModel> = withContext(Dispatchers.IO) {
        val known = all().map { it.key }.toSet()
        val repos = HfApi.searchRepos(http.text(HfApi.searchUrl(query))).take(MAX_SEARCH_REPOS)
        coroutineScope {
            repos.map { repo -> async { runCatching { HfApi.repoModels(http.text(HfApi.repoBlobsUrl(repo))) }.getOrDefault(emptyList()) } }.awaitAll()
        }.flatten().filter { it.key !in known }.sortedBy { it.sizeBytes ?: Long.MAX_VALUE }
    }

    fun find(packId: String): LocalModel? = all().firstOrNull { it.packId == packId }

    /** File of the downloaded/imported model, or null. */
    fun file(packId: String): File? = find(packId)?.let { files.file(packId, it.fileName) }

    private suspend fun headersFor(url: String): Map<String, String> =
        if (HfAuth.isHfHost(url)) HfAuth.headers(url, store.token()) else emptyMap()

    /**
     * Custom model via HF link: HEAD without following the redirect — size and sha256 of the LFS file (`x-linked-size`,
     * `x-linked-etag`), revision (`x-repo-commit`, the link is pinned to it), 401/403 — gated model.
     */
    suspend fun checkLink(raw: String): LinkCheck = withContext(Dispatchers.IO) {
        HfLink.check(raw)?.let { return@withContext LinkCheck.Failed(UiText.Res(it.messageRes)) }
        val link = HfLink.parse(raw)!!
        val head = try {
            http.head(link.resolveUrl, headersFor(link.resolveUrl))
        } catch (e: IOException) {
            return@withContext LinkCheck.Failed(UiText.Res(R.string.aikit_local_link_no_connection, listOf(e.message.orEmpty())))
        }
        when (head.code) {
            in 200..399 -> {
                val size = head.headers["x-linked-size"]?.toLongOrNull() ?: head.headers["content-length"]?.toLongOrNull()?.takeIf { head.code == 200 }
                val sha = head.headers["x-linked-etag"]?.trim('"')?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
                val revision = head.headers["x-repo-commit"]?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: link.revision
                val pinned = link.copy(revision = revision)
                LinkCheck.Ok(
                    LocalModel(
                        packId = LocalModelCatalog.customId(link.repo, link.fileName),
                        fileName = link.fileName,
                        title = link.fileName.removeSuffix(".litertlm"),
                        description = "Custom model: ${link.repo}",
                        url = pinned.resolveUrl,
                        sizeBytes = size,
                        sha256 = sha,
                        gated = false,
                        origin = ModelOrigin.CUSTOM_LINK,
                        license = "",
                        sourceUrl = link.repoUrl,
                        version = revision.take(12),
                    ),
                )
            }
            401, 403 -> LinkCheck.Failed(
                if (store.token() == null) UiText.Res(R.string.aikit_local_link_gated)
                else UiText.Res(R.string.aikit_local_link_denied, listOf(head.code)),
            )
            404 -> LinkCheck.Failed(UiText.Res(R.string.aikit_local_link_not_found))
            else -> LinkCheck.Failed(UiText.Res(R.string.aikit_local_link_status, listOf(head.code)))
        }
    }

    suspend fun add(model: LocalModel) {
        store.addCustom(model)
        downloads.changed()
    }

    /** Delete the file (and the custom model entry); the test and selection of this model are forgotten. */
    suspend fun delete(packId: String) {
        downloads.delete(packId)
        store.forget(packId)
        if (find(packId)?.origin in CUSTOM_ORIGINS) store.removeCustom(packId)
        downloads.changed()
    }

    private companion object {
        val CUSTOM_ORIGINS = setOf(ModelOrigin.CUSTOM_LINK, ModelOrigin.CUSTOM_FILE, ModelOrigin.HF)
        const val MAX_VERSION_PROBES = 5
        const val MAX_SEARCH_REPOS = 12
    }

    /** A file from the phone: copy into model storage (atomically, through staging). */
    suspend fun importFile(uri: Uri, displayName: String, sizeBytes: Long?, progress: (Long) -> Unit): LocalModel = withContext(Dispatchers.IO) {
        require(displayName.endsWith(".litertlm")) { "not a .litertlm file: $displayName" }
        val model = LocalModel(
            packId = LocalModelCatalog.customId("file", displayName),
            fileName = displayName,
            title = displayName.removeSuffix(".litertlm"),
            description = "Custom model from a file on the phone",
            url = null,
            sizeBytes = sizeBytes,
            sha256 = null,
            gated = false,
            origin = ModelOrigin.CUSTOM_FILE,
            license = "",
            sourceUrl = "",
            version = "file",
        )
        val staging = files.staging(model.packId, model.version)
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("cannot open the file")
            input.use { src ->
                File(staging, displayName).outputStream().buffered(1 shl 20).use { out ->
                    var done = 0L
                    ModelInstaller.copy(src) { buf, n ->
                        out.write(buf, 0, n)
                        done += n
                        progress(done)
                    }
                }
            }
            files.commit(model.packId, model.version, staging)
        } catch (e: Throwable) {
            staging.deleteRecursively()
            throw e
        }
        store.addCustom(model)
        downloads.changed()
        model
    }
}
