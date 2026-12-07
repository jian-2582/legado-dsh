package io.legado.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeNoException
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class RealPathWithMissingTailTest {
    @Test fun `missing directory suffix is normalized after real ancestor`() = withDirectory { root ->
        assertEquals(root.resolve("book.txt").toFile(),
            root.resolve("missing/../book.txt").toFile().realPathWithMissingTail())
    }

    @Test fun `internal directory link remains usable for a new file`() = withDirectory { root ->
        val target = Files.createDirectory(root.resolve("books"))
        link(root.resolve("linked"), target)
        assertEquals(target.resolve("new/chapter.txt").toFile(),
            root.resolve("linked/new/chapter.txt").toFile().realPathWithMissingTail())
    }

    @Test fun `parent traversal is interpreted after following the link`() = withDirectory { root ->
        val books = Files.createDirectory(root.resolve("books"))
        val outside = Files.createDirectory(root.resolve("outside"))
        val nested = Files.createDirectory(outside.resolve("nested"))
        link(books.resolve("linked"), nested)
        assertFalse(books.resolve("linked/../new.txt").toFile().isSameOrDescendantOf(books.toFile()))
    }

    @Test fun `dangling links are rejected even with a missing suffix`() = withDirectory { root ->
        link(root.resolve("linked"), root.resolve("missing"))
        assertThrows(SecurityException::class.java) {
            root.resolve("linked/new.txt").toFile().realPathWithMissingTail()
        }
    }

    private fun link(path: Path, target: Path) {
        try {
            Files.createSymbolicLink(path, target)
        } catch (error: Exception) {
            assumeNoException("Symbolic links are unavailable", error)
        }
    }

    private fun withDirectory(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("real-path-test").toRealPath()
        try {
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
