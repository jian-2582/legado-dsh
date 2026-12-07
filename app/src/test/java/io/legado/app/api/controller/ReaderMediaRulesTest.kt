package io.legado.app.api.controller

import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder

class ReaderMediaRulesTest {
    @Test fun `media type uses bit flags including local and mixed books`() {
        assertEquals("manga", readerMediaKind(64))
        assertEquals("manga", readerMediaKind(64 or 256))
        assertEquals("video", readerMediaKind(4 or 256))
        assertEquals("text", readerMediaKind(8))
        assertEquals("audio", readerMediaKind(32))
        assertEquals("audio", readerMediaKind(32 or 256 or 1024))
        assertEquals("video", readerMediaKind(4 or 32))
        assertEquals("manga", readerMediaKind(64 or 32))
    }
    @Test fun `rejects non-http URLs and embedded credentials`() {
        listOf("file:///a", "javascript:alert(1)", "http://u:p@example.org/v", "https:/a").forEach {
            assertTrue(runCatching { requireMediaUrl(it) }.isFailure)
        }
        assertEquals("https://cdn.test/a?sig=a+b%2Fc", requireMediaUrl("https://cdn.test/a?sig=a+b%2Fc"))
    }
    @Test fun `HLS rewrites master variants segment paths keys maps and subtitles`() {
        val input = """#EXTM3U
#EXT-X-KEY:METHOD=AES-128,URI="../keys/key.bin?sign=a+b"
#EXT-X-MAP:URI="init.mp4",BYTERANGE="20@0"
#EXT-X-MEDIA:TYPE=SUBTITLES,URI="/sub/zh.m3u8"
#EXT-X-PART:DURATION=1,URI="part.m4s"
child/720.m3u8
https://cdn2.test/seg.ts?sig=x%2Fy
#EXT-X-ENDLIST"""
        val output = rewriteReaderHls(input, "https://cdn.test/media/master.m3u8", "session")
        val decoded = URLDecoder.decode(output, "UTF-8")
        assertTrue(decoded.contains("src=https://cdn.test/keys/key.bin?sign=a+b"))
        assertTrue(decoded.contains("src=https://cdn.test/media/init.mp4"))
        assertTrue(decoded.contains("src=https://cdn.test/sub/zh.m3u8"))
        assertTrue(decoded.contains("src=https://cdn.test/media/part.m4s"))
        assertTrue(decoded.contains("src=https://cdn.test/media/child/720.m3u8"))
        assertTrue(decoded.contains("src=https://cdn2.test/seg.ts?sig=x%2Fy"))
        assertTrue(output.contains("BYTERANGE=\"20@0\""))
        assertTrue(output.endsWith("#EXT-X-ENDLIST"))
    }
    @Test fun `HLS keeps inline keys and FairPlay scheme intact`() {
        val input = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"data:text/plain;base64,YQ==\"\n#EXT-X-KEY:URI=\"skd://asset\""
        assertEquals(input, rewriteReaderHls(input, "https://cdn.test/a.m3u8", "session"))
    }
    @Test fun `mime recognizes DASH HLS and progressive videos including query strings`() {
        assertEquals("application/dash+xml", readerMediaMime("https://cdn.test/a.mpd?token=x", null))
        assertEquals("application/x-mpegurl", readerMediaMime("https://cdn.test/a.m3u8?token=x", "text/plain"))
        assertEquals("video/mp4", readerMediaMime("https://cdn.test/play?id=1", "video/mp4; charset=binary"))
        assertNull(readerMediaMime("https://cdn.test/play", "application/octet-stream"))
    }
    @Test fun `extensionless manifests and videos are sniffed without full downloads`() {
        assertEquals("application/x-mpegurl", sniffReaderMediaMime("\uFEFF#EXTM3U\n".toByteArray()))
        assertEquals("application/dash+xml", sniffReaderMediaMime("<?xml version=\"1.0\"?><MPD xmlns=\"x\">".toByteArray()))
        assertEquals("video/mp4", sniffReaderMediaMime("0000ftypisom".toByteArray()))
        assertEquals("video/webm", sniffReaderMediaMime(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte())))
        assertNull(sniffReaderMediaMime("<html>not a manifest</html>".toByteArray()))
    }
    @Test fun `audio mime handles signed paths and trusted response types`() {
        mapOf("mp3" to "audio/mpeg", "m4a" to "audio/mp4", "m4b" to "audio/mp4",
            "aac" to "audio/aac", "ogg" to "audio/ogg", "opus" to "audio/ogg",
            "wav" to "audio/wav", "flac" to "audio/flac").forEach { (extension, mime) ->
            assertEquals(mime, readerMediaMime("https://cdn.test/a.$extension?sig=a+b", "application/octet-stream"))
        }
        assertEquals("audio/mpeg", readerMediaMime("https://cdn.test/play", "audio/mpeg; charset=binary"))
        assertEquals("audio/ogg", readerMediaMime("https://cdn.test/a.mp3", "audio/ogg"))
        assertEquals("application/x-mpegurl", readerMediaMime("https://cdn.test/a.m3u8", "audio/mpeg"))
    }
    @Test fun `extensionless audio is sniffed from a bounded prefix`() {
        mapOf("ID3tag" to "audio/mpeg", "RIFF0000WAVE" to "audio/wav", "OggS0000" to "audio/ogg",
            "fLaC0000" to "audio/flac", "0000ftypM4A " to "audio/mp4", "0000ftypM4B " to "audio/mp4").forEach { (prefix, mime) ->
            assertEquals(mime, sniffReaderMediaMime(prefix.toByteArray()))
        }
        assertEquals("audio/aac", sniffReaderMediaMime(byteArrayOf(-1, -15, 0x50, 0x40)))
        assertEquals("audio/mpeg", sniffReaderMediaMime(byteArrayOf(-1, -5, -112, 0)))
        assertNull(sniffReaderMediaMime(byteArrayOf(-1, -1, -1, -1)))
        assertNull(sniffReaderMediaMime(byteArrayOf(-1)))
    }
    @Test fun `invalid chapter requests fail before database or network access`() {
        assertFalse(ReaderMediaController.chapter(emptyMap()).isSuccess)
        listOf("-1", "abc", "2147483648", "1.1").forEach {
            assertFalse(ReaderMediaController.chapter(mapOf("url" to listOf("fixture"), "index" to listOf(it))).isSuccess)
        }
    }
}
