package io.legado.app.api.controller

import java.net.URI
import java.net.URLEncoder

internal fun readerMediaKind(type: Int): String = when {
    type and 4 != 0 -> "video"
    type and 64 != 0 -> "manga"
    type and 32 != 0 -> "audio"
    else -> "text"
}

internal fun requireMediaUrl(value: String): String {
    require(value.length <= 16384) { "媒体地址过长" }
    val uri = URI(value)
    require(uri.scheme?.lowercase() in setOf("http", "https") &&
        !uri.host.isNullOrBlank() && uri.rawUserInfo == null) { "不支持此媒体地址" }
    return uri.toASCIIString()
}

internal fun mediaProxyPath(token: String, url: String): String =
    "/readerMedia?token=$token&src=" + URLEncoder.encode(url, "UTF-8")

/** Includes variant playlists, keys, init maps, subtitles and low-latency HLS parts. */
internal fun rewriteReaderHls(text: String, baseUrl: String, token: String): String {
    val base = URI(baseUrl)
    fun proxy(value: String): String {
        if (value.startsWith("data:", true) || value.startsWith("skd:", true)) return value
        return mediaProxyPath(token, requireMediaUrl(base.resolve(value).toString()))
    }
    val uriAttribute = Regex("""(URI\s*=\s*")([^"]+)(")""")
    return text.lineSequence().joinToString("\n") { line ->
        when {
            line.isBlank() -> line
            line.trimStart().startsWith("#") -> uriAttribute.replace(line) {
                it.groupValues[1] + proxy(it.groupValues[2]) + it.groupValues[3]
            }
            else -> proxy(line.trim())
        }
    }
}

internal fun readerMediaMime(url: String, header: String?): String? {
    val path = runCatching { URI(url).path.lowercase() }.getOrDefault("")
    return when {
        path.endsWith(".m3u8") -> "application/x-mpegurl"
        path.endsWith(".mpd") -> "application/dash+xml"
        header?.substringBefore(';')?.lowercase() in setOf(
            "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl",
            "audio/x-mpegurl", "application/dash+xml", "video/mp4", "video/webm",
            "audio/mpeg", "audio/mp4", "audio/aac", "audio/ogg", "audio/opus",
            "audio/wav", "audio/x-wav", "audio/wave", "audio/vnd.wave", "audio/flac", "audio/x-flac", "audio/webm"
        ) -> header?.substringBefore(';')
        path.endsWith(".mp3") -> "audio/mpeg"
        path.endsWith(".m4a") || path.endsWith(".m4b") -> "audio/mp4"
        path.endsWith(".aac") -> "audio/aac"
        path.endsWith(".ogg") || path.endsWith(".oga") -> "audio/ogg"
        path.endsWith(".opus") -> "audio/ogg"
        path.endsWith(".wav") -> "audio/wav"
        path.endsWith(".flac") -> "audio/flac"
        path.endsWith(".mp4") -> "video/mp4"
        path.endsWith(".webm") -> "video/webm"
        else -> null
    }
}

/** Probe a small prefix only; never buffer an entire media file to determine its format. */
internal fun sniffReaderMediaMime(sample: ByteArray): String? {
    val prefix = sample.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
    return when {
        prefix.startsWith("#EXTM3U") -> "application/x-mpegurl"
        Regex("<(?:[A-Za-z]+:)?MPD(?:\\s|>)").containsMatchIn(prefix) -> "application/dash+xml"
        sample.size >= 12 && String(sample, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(sample, 8, 4, Charsets.US_ASCII) == "WAVE" -> "audio/wav"
        sample.size >= 4 && String(sample, 0, 4, Charsets.US_ASCII) == "OggS" -> "audio/ogg"
        sample.size >= 4 && String(sample, 0, 4, Charsets.US_ASCII) == "fLaC" -> "audio/flac"
        sample.size >= 3 && String(sample, 0, 3, Charsets.US_ASCII) == "ID3" -> "audio/mpeg"
        sample.size >= 4 && sample[0].toInt() and 255 == 255 &&
            sample[1].toInt() and 246 == 240 -> "audio/aac"
        sample.size >= 4 && sample[0].toInt() and 255 == 255 &&
            sample[1].toInt() and 224 == 224 && sample[1].toInt() and 24 != 8 &&
            sample[1].toInt() and 6 != 0 && sample[2].toInt() and 240 !in setOf(0, 240) -> "audio/mpeg"
        sample.size >= 12 && String(sample, 4, 4, Charsets.US_ASCII) == "ftyp" &&
            String(sample, 8, 3, Charsets.US_ASCII) in setOf("M4A", "M4B") -> "audio/mp4"
        sample.size >= 8 && String(sample, 4, 4, Charsets.US_ASCII) == "ftyp" -> "video/mp4"
        sample.size >= 4 && sample.take(4).map { it.toInt() and 255 } == listOf(0x1a, 0x45, 0xdf, 0xa3) -> "video/webm"
        else -> null
    }
}
