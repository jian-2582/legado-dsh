@file:Suppress("unused")

package io.legado.app.utils

import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException

fun File.getFile(vararg subDirFiles: String): File {
    val path = FileUtils.getPath(this, *subDirFiles)
    return File(path)
}

fun File.exists(vararg subDirFiles: String): Boolean {
    return getFile(*subDirFiles).exists()
}

/** Follows links component by component, including before a parent traversal. */
internal fun File.realPathWithMissingTail(): File {
    val absolute = toPath().toAbsolutePath()
    var resolved = requireNotNull(absolute.root)
    for (component in absolute) {
        when (component.toString()) {
            "." -> continue
            ".." -> {
                resolved = resolved.parent ?: resolved
            }
            else -> {
                val candidate = resolved.resolve(component)
                resolved = try {
                    candidate.toRealPath()
                } catch (error: NoSuchFileException) {
                    if (Files.isSymbolicLink(candidate)) {
                        throw SecurityException("无法解析文件路径中的符号链接", error)
                    }
                    candidate
                }
            }
        }
    }
    return resolved.toFile()
}

internal fun File.isSameOrDescendantOf(parent: File): Boolean {
    val parentPath = parent.realPathWithMissingTail().toPath()
    return realPathWithMissingTail().toPath().startsWith(parentPath)
}

@Throws(Exception::class)
fun File.listFileDocs(filter: FileDocFilter? = null): ArrayList<FileDoc> {
    val docList = arrayListOf<FileDoc>()
    listFiles()?.forEach {
        val item = FileDoc(
            it.name,
            it.isDirectory,
            it.length(),
            it.lastModified(),
            Uri.fromFile(it)
        )
        if (filter == null || filter.invoke(item)) {
            docList.add(item)
        }
    }
    return docList
}

fun File.createFileIfNotExist(): File {
    if (!exists()) {
        parentFile?.createFolderIfNotExist()
        createNewFile()
    }
    return this
}

fun File.createFileReplace(): File {
    if (!exists()) {
        parent?.let {
            File(it).mkdirs()
        }
        createNewFile()
    } else {
        delete()
        createNewFile()
    }
    return this
}

fun File.createFolderIfNotExist(): File {
    if (!exists()) {
        mkdirs()
    }
    return this
}

fun File.createFolderReplace(): File {
    if (exists()) {
        FileUtils.delete(this, true)
    }
    mkdirs()
    return this
}

fun File.checkWrite(): Boolean {
    var file: File? = null
    return try {
        val filename = System.currentTimeMillis().toString()
        file = FileUtils.createFileIfNotExist(this, filename)
        file.outputStream().bufferedWriter().use { it.write(filename) }
        file.inputStream().bufferedReader().use { it.readText() == filename }
    } catch (e: Exception) {
        false
    } finally {
        file?.delete()
    }
}

fun File.outputStream(append: Boolean = false): FileOutputStream {
    return FileOutputStream(this, append)
}
