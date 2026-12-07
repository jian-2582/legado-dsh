package io.legado.app.help.sourceapi

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceStoreTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun quotaIsAtomicAcrossWritersAndReopens() {
        val dir = folder.newFolder(); val pool = Executors.newFixedThreadPool(6)
        try {
            val results = pool.invokeAll((1..20).map { i -> Callable {
                try { SourceStore(dir, 150).set("source", "key-$i", "x".repeat(80), 0); i } catch (_: IllegalArgumentException) { null }
            } }).mapNotNull { it.get() }
            assertEquals(1, results.size)
            val kv = SourceStore(dir, 150); val key = "key-${results.single()}"
            assertThrows(IllegalArgumentException::class.java) { kv.set("source", key, "中".repeat(75), 0) }
            assertEquals("x".repeat(80), kv.get("source", key)); kv.set("other", key, "independent", 0)
            assertTrue(kv.remove("source", key)); assertEquals("independent", kv.get("other", key))
        } finally { pool.shutdownNow() }
    }
    @Test fun expiredEntriesReleaseQuotaBeforeWrite() {
        var now = 0L; val kv = SourceStore(folder.newFolder(), 100) { now }
        kv.set("s","a","x".repeat(70), 1); now = 1000; kv.set("s","b","y".repeat(70), 0)
        assertNull(kv.get("s","a")); assertEquals(70, kv.get("s","b")?.length)
    }
}
