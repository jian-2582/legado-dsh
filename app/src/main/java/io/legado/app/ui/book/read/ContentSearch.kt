package io.legado.app.ui.book.read

import java.util.regex.Pattern

internal fun findContentMatches(
    text: String,
    query: String,
    regex: Boolean,
    matchCase: Boolean,
    checkActive: () -> Unit = {},
): List<IntRange> {
    if (query.isEmpty()) return emptyList()
    val flags = (if (regex) 0 else Pattern.LITERAL) or
        (if (matchCase) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
    val matcher = Pattern.compile(query, flags).matcher(text)
    return buildList {
        checkActive()
        while (matcher.find()) {
            checkActive()
            add(matcher.start() until matcher.end())
        }
    }
}

internal fun cycleContentMatchIndex(index: Int, direction: Int, count: Int): Int {
    if (count == 0) return -1
    return ((index + direction) % count + count) % count
}

internal fun replaceRawMatches(raw: String, ranges: List<IntRange>, replacement: String): Pair<String, Int> {
    var caret = 0
    var copied = 0
    val result = buildString {
        for (range in ranges) {
            append(raw, copied, range.first)
            append(replacement)
            caret = length
            copied = range.last + 1
        }
        append(raw, copied, raw.length)
    }
    return result to caret
}

/** Reader positions may include an image placeholder instead of its much longer markup. */
internal fun resolveEditorPosition(text: String, estimate: Int, anchor: String?): Int {
    val offset = estimate.coerceIn(0, text.length)
    if (anchor.isNullOrBlank()) return offset
    val before = text.lastIndexOf(anchor, offset)
    val after = text.indexOf(anchor, offset)
    return when {
        before < 0 -> if (after >= 0) after else offset
        after < 0 || offset - before <= after - offset -> before
        else -> after
    }
}
