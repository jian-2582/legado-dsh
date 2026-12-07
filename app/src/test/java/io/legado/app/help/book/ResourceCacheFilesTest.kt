package io.legado.app.help.book

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class ResourceCacheFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun chapterRenameKeepsBytesAndMarkersAndRollsBackIfMetadataFails() {
        val dir = temp.newFolder("editor")
        fun file(name: String) = File(dir, name)
        val bytes = "\uFEFF原文\r\n下一段😀".toByteArray()
        file("a.nb").writeBytes(bytes)
        file("a.nb.reversed").writeText("original order")
        file("a.nb.resources").writeText("42")
        assertThrows(IOException::class.java) {
            replaceChapterEditFiles(dir, "a.nb", "b.nb", "uncommitted") { throw IOException("title conflict") }
        }
        assertEquals(setOf("a.nb", "a.nb.reversed", "a.nb.resources"), dir.list()!!.toSet())
        assertArrayEquals(bytes, file("a.nb").readBytes())
        replaceChapterEditFiles(dir, "a.nb", "b.nb", null) {}
        assertEquals(setOf("b.nb", "b.nb.reversed", "b.nb.resources"), dir.list()!!.toSet())
        assertArrayEquals(bytes, file("b.nb").readBytes())
        assertEquals("original order", file("b.nb.reversed").readText())
        assertEquals("42", file("b.nb.resources").readText())
        replaceChapterEditFiles(dir, "b.nb", "b.nb", "edited") {}
        assertEquals("edited", file("b.nb").readText())
        assertEquals(setOf("b.nb", "b.nb.resources"), dir.list()!!.toSet())
    }

    @Test fun failedReplacementAndMetadataRestoreOldTextImagesAndMarkers() {
        val root = Files.createTempDirectory("resource-cache-files").toFile()
        try {
            val body = File(root, "body.nb").apply { writeText("old body") }
            val image = File(root, "image.png").apply { writeText("old image") }
            val marker = File(root, "body.nb.reversed").apply { writeText("reversed") }
            val added = File(root, "new.png")
            fun staged(value: String) = File.createTempFile("staged-", ".tmp", root).apply { writeText(value) }
            val replacements = linkedMapOf(body to staged("new body"), image to staged("new image"),
                marker to null, added to staged("added image"))
            assertThrows(IOException::class.java) {
                replaceResourceFiles(replacements) { throw IOException("metadata write failed") }
            }
            assertEquals("old body", body.readText())
            assertEquals("old image", image.readText())
            assertEquals("reversed", marker.readText())
            assertFalse(added.exists())
            assertThrows(IOException::class.java) {
                replaceResourceFiles(linkedMapOf(body to staged("replacement"),
                    image to File(root, "missing-stage"))) { fail("Metadata must not run") }
            }
            assertEquals("old body", body.readText())
            assertEquals("old image", image.readText())
            replaceResourceFiles(linkedMapOf(body to staged("new body"),
                image to staged("new image"), marker to null, added to staged("added image"))) {}
            assertEquals("new body", body.readText())
            assertEquals("new image", image.readText())
            assertFalse(marker.exists())
            assertEquals("added image", added.readText())
            assertFalse(root.listFiles()!!.any { it.name.startsWith(".resource-backup-") })
        } finally { root.deleteRecursively() }
    }
}
