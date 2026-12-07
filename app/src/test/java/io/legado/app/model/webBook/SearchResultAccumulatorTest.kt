package io.legado.app.model.webBook

import io.legado.app.data.entities.SearchBook
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchResultAccumulatorTest {

    @Test
    fun `merges origins per category and ranks groups`() {
        val accumulator = SearchResultAccumulator()
        accumulator.add(SearchBook(name = "Exact", author = "A", origin = "one"), false, "Exact")
        accumulator.add(SearchBook(name = "Exact", author = "A", origin = "two"), false, "Exact")
        accumulator.add(SearchBook(name = "Exact", author = "B", origin = "three"), false, "Exact")
        accumulator.add(SearchBook(name = "Other", author = "C", kind = "Exact", origin = "four"), false, "Exact")
        accumulator.add(SearchBook(name = "Exact match", author = "D", origin = "five"), false, "Exact")
        accumulator.add(SearchBook(name = "Unrelated", author = "E", origin = "six"), false, "Exact")

        val results = accumulator.snapshot(precision = false)

        assertEquals(listOf("A", "B", "C", "D", "E"), results.map { it.author })
        assertEquals(listOf("one", "two"), results.first().origins.toList())
    }

    @Test
    fun `precision mode drops unrelated results and clear resets all categories`() {
        val accumulator = SearchResultAccumulator()
        accumulator.add(SearchBook(name = "Exact", author = "A", origin = "one"), true, "Exact")
        accumulator.add(SearchBook(name = "Unrelated", author = "B", origin = "two"), true, "Exact")

        assertEquals(listOf("A"), accumulator.snapshot(precision = true).map { it.author })

        accumulator.clear()
        assertEquals(emptyList<SearchBook>(), accumulator.snapshot(precision = false))
    }
}
