package io.legado.app.web.dsh

import org.junit.Assert.*
import org.junit.Test

class DshWebAccessTest {
    @Test fun handoffIsSingleUseAndBoundToCurrentAccessPolicy() {
        val vault = DshWebAccess()
        val ticket = vault.issue("http://reader.test:1122", "token-A")
        assertNull(vault.redeem(ticket, "token-B"))
        assertNull(vault.redeem(ticket, "token-A"))
        val key = vault.redeem(vault.issue("http://reader.test:1122", "token-A"), "token-A")!!
        val cookie = "other=value; "+DshWebAccess.COOKIE+"="+key
        assertEquals("http://reader.test:1122", vault.find(cookie, "token-A")?.parentOrigin)
        assertNull(vault.find(cookie, "token-B"))
    }
    @Test fun expiredTicketsAndSessionsAreRejected() {
        var time = 1000L
        val vault = DshWebAccess { time }
        val ticket = vault.issue("http://reader.test", "policy")
        time += 60_000
        assertNull(vault.redeem(ticket, "policy"))
        val key = vault.redeem(vault.issue("http://reader.test", "policy"), "policy")!!
        val cookie = DshWebAccess.COOKIE+"="+key
        assertNotNull(vault.find(cookie, "policy"))
        time += DshWebAccess.SESSION_MILLIS
        assertNull(vault.find(cookie, "policy"))
    }
    @Test fun ticketQueueAndSessionCountAreBounded() {
        val vault = DshWebAccess()
        val oldest = vault.issue("http://reader.test", "policy")
        repeat(32) { vault.issue("http://reader.test", "policy") }
        assertNull(vault.redeem(oldest, "policy"))
        val first = vault.redeem(vault.issue("http://reader.test", "policy"), "policy")!!
        repeat(32) { assertNotNull(vault.redeem(vault.issue("http://reader.test", "policy"), "policy")) }
        assertNull(vault.find(DshWebAccess.COOKIE+"="+first, "policy"))
    }
    @Test fun originValidationRejectsNonOriginsAndUnsafeSchemes() {
        assertEquals("http://192.168.1.2:1122", DshWebAccess.origin("http://192.168.1.2:1122"))
        assertEquals("https://reader.test", DshWebAccess.origin("https://reader.test"))
        listOf("null", "file:///tmp", "http://user:pass@reader.test", "http://reader.test/path", "http://reader.test?x=1", "http://reader.test#x").forEach {
            assertNull(it, DshWebAccess.origin(it))
        }
    }
    @Test fun randomKeysAreOpaqueAndDoNotContainTheRuntimeTokenOrPolicy() {
        val vault = DshWebAccess()
        val a = vault.issue("http://reader.test", "secret-policy")
        val b = vault.issue("http://reader.test", "secret-policy")
        assertTrue(a.matches(Regex("[a-f0-9]{64}")))
        assertNotEquals(a, b)
        assertNull(vault.find(null, "secret-policy"))
        assertNull(vault.find("other="+a, "secret-policy"))
    }
}
