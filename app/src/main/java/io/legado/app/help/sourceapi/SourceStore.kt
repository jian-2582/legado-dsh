package io.legado.app.help.sourceapi

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** One bounded, atomic snapshot per origin. The stable lock file also serializes other app processes. */
internal class SourceStore(private val dir: File, private val quota: Int = 1024 * 1024,
                           private val clock: () -> Long = System::currentTimeMillis) {
    fun get(source: String, key: String): String? = transaction(source, key) { data, _ ->
        data.getAsJsonArray(key)?.get(1)?.asString to false
    }
    fun set(source: String, key: String, json: String, ttl: Long) {
        require(json.length <= quota) { "Source store quota exceeded" }
        require(ttl in 0..Int.MAX_VALUE.toLong()) { "Invalid TTL" }
        transaction(source, key) { data, now ->
            data.add(key, JsonArray().apply { add(if (ttl == 0L) 0L else now + ttl * 1000); add(json) })
            Unit to true
        }
    }
    fun remove(source: String, key: String): Boolean = transaction(source, key) { data, _ ->
        val removed = data.remove(key) != null
        removed to removed
    }
    private fun <T> transaction(source: String, key: String, block: (JsonObject, Long) -> Pair<T, Boolean>): T {
        require(source.isNotBlank()) { "Source identity required" }
        require(key.isNotEmpty() && key.toByteArray().size <= 1024) { "Invalid store key" }
        val id = source.toByteArray().digest("SHA-256").hex()
        val shard = id.take(2).toInt(16) % locks.size
        synchronized(locks[shard]) {
            Files.createDirectories(dir.toPath())
            RandomAccessFile(File(dir, "lock-$shard"), "rw").use { lock -> lock.channel.lock().use {
                val file = File(dir, "$id.json")
                val data = if (file.exists()) JsonParser.parseString(file.readText()).asJsonObject else JsonObject()
                val now = clock()
                val expired = data.entrySet().removeAll { (_, row) -> row.asJsonArray[0].asLong.let { it != 0L && it <= now } }
                val (result, changed) = block(data, now)
                if (changed || expired) {
                    if (data.size() == 0) Files.deleteIfExists(file.toPath()) else {
                        val bytes = data.toString().toByteArray()
                        require(bytes.size <= quota) { "Source store quota exceeded" }
                        val temp = File(dir, "$id.tmp")
                        try {
                            temp.outputStream().use { it.write(bytes); it.fd.sync() }
                            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                        } finally { temp.delete() }
                    }
                }
                return result
            } }
        }
    }
    private companion object { val locks = Array(32) { Any() } }
}
