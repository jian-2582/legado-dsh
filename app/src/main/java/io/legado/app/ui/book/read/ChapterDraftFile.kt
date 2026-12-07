package io.legado.app.ui.book.read

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** Large dirty chapters are too big for Fragment saved state (a shared Binder transaction). */
internal class ChapterDraftFile(cacheDir: File, val id: UUID = UUID.randomUUID()) {
    private val dir = File(cacheDir, "chapter-editor")
    private val file = File(dir, id.toString())

    fun write(body: String) {
        dir.mkdirs()
        val temp = File.createTempFile("draft-", ".tmp", dir)
        try {
            temp.writeText(body)
            Files.move(temp.toPath(), file.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
        // Abandoned tasks have no final dismiss callback. Only prune this editor's private cache.
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        dir.listFiles()?.filter { it != file && it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    fun read(): String = file.readText()
    fun discard() { file.delete() }

    companion object {
        const val INLINE_LIMIT = 32 * 1024
    }
}
