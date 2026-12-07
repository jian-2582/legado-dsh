package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.*
import org.junit.Test

class LegadoMcpGuestTest {
    @Test fun `overlay uses the reloadable reading bridge without persisting credentials twice`() {
        val patch = LegadoMcpGuest.patchYaml()
        assertTrue(patch.contains("name: '${LegadoMcpGuest.CLIENT}'"))
        assertTrue(patch.contains("\n        toolCallTimeoutMs: 120000\n"))
        assertFalse(patch.contains("headers:"))
        assertFalse(patch.contains("url:"))
    }

    @Test fun `invalid header values and unsupported ports are rejected`() {
        for (token in listOf("", " ", "value\nnext", "value\rnext", "value\u0000", "value\u007f", "令牌", "caf\u00e9", "value\ud83d\udd11")) {
            assertThrows(IllegalArgumentException::class.java) { LegadoMcpGuest.Endpoint(1236, token) }
        }
        for (port in listOf(-1, 0, 1023, 65531, 65535, 65536)) {
            assertThrows(IllegalArgumentException::class.java) { LegadoMcpGuest.Endpoint(port, "token") }
        }
        LegadoMcpGuest.Endpoint(1024, "token")
        LegadoMcpGuest.Endpoint(65530, "token")
    }

    @Test fun `reading patch follows the web patch without changing safe mode launches`() {
        val command = "/usr/local/bin/dsh web --patch /etc/dsh-app/dsh-web.patch.yml --port 8080"
        assertEquals("/usr/local/bin/dsh web --patch /etc/dsh-app/dsh-web.patch.yml --patch ${LegadoMcpGuest.PATCH} --port 8080",
            LegadoMcpGuest.launchArg(command))
        assertNull(LegadoMcpGuest.launchArg("/usr/local/bin/dsh web --profile safe"))
        assertNull(LegadoMcpGuest.launchArg("/usr/local/bin/dsh chat"))
    }
}
