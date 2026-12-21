package io.github.iampopovich.aikit.core

import java.io.File

/**
 * One text file of the kit: written through a temp file, so a crash leaves the old content, and encrypted when
 * [cipher] is given. A plain file from before encryption was switched on is still read.
 */
internal class TextFile(val file: File, private val cipher: SecretCipher? = null) {

    /** Parsed content, or null when there is no file. An unreadable one is kept aside as *.bad, never overwritten. */
    fun <T : Any> read(parse: (String) -> T): T? {
        if (!file.exists()) return null
        return try {
            val raw = file.readText()
            parse(if (raw.startsWith(MARK)) checkNotNull(cipher) { "encrypted file, no cipher" }.decrypt(raw.removePrefix(MARK)) else raw)
        } catch (_: Exception) {
            val aside = File(file.parentFile, file.name + ".bad")
            aside.delete()
            file.renameTo(aside)
            null
        }
    }

    fun write(text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(if (cipher == null) text else MARK + cipher.encrypt(text))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private companion object {
        const val MARK = "aikit-enc1:"
    }
}
