package io.legado.app.help.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class JsSourceApiTokenTest {

    @Test
    fun `token storage trims outer whitespace and rejects blank values`() {
        assertNull(normalizeJsSourceApiToken(null))
        assertNull(normalizeJsSourceApiToken("  \t\n"))
        assertEquals("secret token", normalizeJsSourceApiToken("  secret token  "))
        assertEquals("Az09 !~\"'\\", normalizeJsSourceApiToken("Az09 !~\"'\\"))
    }

    @Test
    fun `token storage rejects values that cannot cross all supported HTTP clients`() {
        for (token in listOf("line\rbreak", "line\nbreak", "tab\tinside", "null\u0000byte",
            "del\u007f", "caf\u00e9", "令牌", "key\ud83d\udd11")) {
            assertThrows(IllegalArgumentException::class.java) { normalizeJsSourceApiToken(token) }
        }
    }
}
