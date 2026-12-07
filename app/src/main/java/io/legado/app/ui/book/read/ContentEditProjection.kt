package io.legado.app.ui.book.read

import io.legado.app.constant.AppPattern

/** Keep image/review markup in the draft while editing the text around it. */
internal class ContentEditProjection(val raw: String) {
    private val images = buildList {
        val matcher = AppPattern.imgPattern.matcher(raw)
        while (matcher.find()) add(matcher.start() until matcher.end())
    }

    val text: String = if (images.isEmpty()) raw else buildString(raw.length - images.sumOf { it.last + 1 - it.first }) {
        var offset = 0
        images.forEach {
            append(raw, offset, it.first)
            offset = it.last + 1
        }
        append(raw, offset, raw.length)
    }

    fun displayOffset(rawOffset: Int): Int {
        val offset = rawOffset.coerceIn(0, raw.length)
        return offset - images.sumOf {
            (offset - it.first).coerceIn(0, it.last + 1 - it.first)
        }
    }

    fun rawOffset(displayOffset: Int, afterImages: Boolean = true): Int {
        var offset = displayOffset.coerceIn(0, text.length)
        for (image in images) {
            if (image.first > offset || (!afterImages && image.first == offset)) break
            offset += image.last + 1 - image.first
        }
        return offset
    }

    fun replace(start: Int, end: Int, replacement: String): String {
        return replaceMatches(listOf(start until end), replacement).first
    }

    /** Ranges are ordered offsets in visible text. Walk hidden markup only once for replace-all. */
    fun replaceMatches(ranges: List<IntRange>, replacement: String): Pair<String, Int> {
        var imageIndex = 0
        var hiddenLength = 0
        var copied = 0
        var caret = 0
        fun rawAt(offset: Int, includeBoundary: Boolean): Int {
            while (imageIndex < images.size) {
                val image = images[imageIndex]
                val visibleAt = image.first - hiddenLength
                if (visibleAt > offset || (visibleAt == offset && !includeBoundary)) break
                hiddenLength += image.last + 1 - image.first
                imageIndex++
            }
            return offset + hiddenLength
        }
        val result = buildString {
            ranges.forEach { range ->
                val start = rawAt(range.first, true)
                val firstInside = imageIndex
                val end = rawAt(range.last + 1, false)
                append(raw, copied, start)
                append(replacement)
                caret = length
                for (i in firstInside until imageIndex) append(raw, images[i].first, images[i].last + 1)
                copied = end
            }
            append(raw, copied, raw.length)
        }
        return result to caret
    }
}
