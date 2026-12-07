package io.legado.app.api.controller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContentSearchControllerTest {
    @Test
    fun `accepts bounded unique chapter indexes including sparse indexes`() {
        assertEquals(listOf(0, 2, 99, Int.MAX_VALUE),
            parseContentSearchIndexes("0,2,99,2147483647"))
    }

    @Test
    fun `rejects malformed duplicate overflowing and unbounded indexes`() {
        listOf(null, "", "-1", "1.5", "1,1", "1,", " 1", "1,2,3,4,5",
            "2147483648", "1;2", "0".repeat(44)).forEach {
            assertNull("Should reject $it", parseContentSearchIndexes(it))
        }
    }
}
