package io.github.iampopovich.aikit.local

import java.io.File

/**
 * Model files: `<root>/<id>/<version>/<file>` and `<root>/<id>/current` with the active version. A download is put
 * together in `.staging-<version>` and then renamed, so a reader sees a whole model or none. The layout is user data
 * (gigabytes that were downloaded once): never change it.
 */
internal class ModelFiles(val root: File) {
    private fun dir(id: String) = File(root, id)
    private fun current(id: String) = File(dir(id), "current")

    fun isInstalled(id: String): Boolean = installedDir(id) != null

    private fun installedDir(id: String): File? =
        current(id).takeIf { it.isFile }?.readText()?.trim()?.ifBlank { null }?.let { File(dir(id), versionDir(it)) }?.takeIf { it.isDirectory }

    fun file(id: String, name: String): File? = installedDir(id)?.let { File(it, name) }?.takeIf { it.isFile }

    /** [keep] = continue the previous attempt with its `.part`. */
    fun staging(id: String, version: String, keep: Boolean = false): File = File(dir(id), STAGING + versionDir(version)).apply {
        if (!keep) deleteRecursively()
        mkdirs()
    }

    /** Bytes of an unfinished download; 0 = nothing to continue. */
    fun partialBytes(id: String): Long =
        dir(id).listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith(STAGING) }.sumOf { d -> d.walkTopDown().filter { it.isFile }.sumOf { it.length() } }

    @Synchronized
    fun commit(id: String, version: String, staged: File) {
        val target = File(dir(id), versionDir(version))
        if (target.exists()) {
            // The same version again: move the old directory aside first, so that the rename is atomic.
            check(target.renameTo(File(dir(id), ".old-${versionDir(version)}-${System.nanoTime()}"))) { "could not move the old version $target" }
        }
        check(staged.renameTo(target)) { "could not rename $staged" }
        val tmp = File(dir(id), "current.tmp")
        tmp.writeText(version)
        check(tmp.renameTo(current(id))) { "could not switch the version of $id" }
        dir(id).listFiles().orEmpty().filter { it.isDirectory && it != target }.forEach { it.deleteRecursively() }
    }

    @Synchronized
    fun delete(id: String) {
        dir(id).deleteRecursively()
    }

    private fun versionDir(version: String) = version.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private companion object {
        const val STAGING = ".staging-"
    }
}
