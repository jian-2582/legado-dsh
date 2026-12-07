package io.legado.app.help.sourceapi

import com.google.gson.JsonObject

/** Source-map v3 VLQ decoding. Source text is kept only for this invocation. */
internal class ModernSourceMaps {
    private data class Segment(val generated: Int, val source: Int, val line: Int, val column: Int)
    private data class MapEntry(val lines: List<List<Segment>>, val sources: List<String>, val offset: Int)
    private val maps = linkedMapOf<String, MapEntry>()

    fun add(filename: String, compiled: JsonObject, offset: Int = 0) {
        val map = compiled.getAsJsonObject("map") ?: return
        var source = 0; var line = 0; var column = 0
        val rows = map.get("mappings").asString.split(';').map { row ->
            var generated = 0
            row.split(',').filter { it.isNotEmpty() }.mapNotNull { encoded ->
                val values = decode(encoded)
                generated += values[0]
                if (values.size < 4) null else {
                    source += values[1]; line += values[2]; column += values[3]
                    Segment(generated, source, line + 1, column + 1)
                }
            }
        }
        maps[filename] = MapEntry(rows, map.getAsJsonArray("sources").map { it.asString }, offset)
    }

    fun location(filename: String, line: Int, column: Int = -1): String {
        val map = maps[filename] ?: return "$filename:$line"
        val row = map.lines.getOrNull(line - map.offset - 1).orEmpty()
        // Rhino stacks often omit columns. Babel can inherit a previous statement's
        // location at the start of a generated line, so use its last mapped token.
        val entry = if (column <= 0) row.lastOrNull() else row.lastOrNull { it.generated <= column - 1 }
        return if (entry == null) "$filename:$line (generated)" else
            "${map.sources.getOrNull(entry.source) ?: filename}:${entry.line}:${entry.column}"
    }

    fun stack(text: String): String {
        if (maps.isEmpty()) return text
        val files = maps.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        return Regex("(?<![\\w/.-])($files):(\\d+)(?::(\\d+))?").replace(text) { m ->
            location(m.groupValues[1], m.groupValues[2].toInt(), m.groupValues[3].toIntOrNull() ?: -1)
        }
    }

    private fun decode(text: String): List<Int> {
        val out = arrayListOf<Int>(); var value = 0; var shift = 0
        text.forEach { c ->
            val digit = ALPHABET.indexOf(c)
            require(digit >= 0 && shift <= 30) { "Invalid source map VLQ" }
            value = value or ((digit and 31) shl shift)
            if (digit and 32 == 0) {
                out.add(if (value and 1 != 0) -(value ushr 1) else value ushr 1)
                value = 0; shift = 0
            } else shift += 5
        }
        require(shift == 0) { "Truncated source map VLQ" }
        return out
    }
    companion object { private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/" }
}
