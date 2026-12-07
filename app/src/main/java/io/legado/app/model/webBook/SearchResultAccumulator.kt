package io.legado.app.model.webBook

import io.legado.app.data.entities.SearchBook

/** Keeps search-result deduplication linear as sources complete. */
internal class SearchResultAccumulator {
    private val exact = linkedMapOf<Pair<String, String>, SearchBook>()
    private val tagged = linkedMapOf<Pair<String, String>, SearchBook>()
    private val partial = linkedMapOf<Pair<String, String>, SearchBook>()
    private val other = linkedMapOf<Pair<String, String>, SearchBook>()

    fun clear() {
        exact.clear()
        tagged.clear()
        partial.clear()
        other.clear()
    }

    fun add(book: SearchBook, precision: Boolean, key: String) {
        val target = when {
            book.name == key || book.author == key -> exact
            book.kind?.contains(key) == true -> tagged
            book.name.contains(key) || book.author.contains(key) -> partial
            !precision -> other
            else -> return
        }
        val identity = book.name to book.author
        val existing = target[identity]
        if (existing == null) {
            target[identity] = book
        } else {
            existing.addOrigin(book.origin)
        }
    }

    fun snapshot(precision: Boolean): List<SearchBook> = buildList {
        addAll(exact.values.sortedByDescending { it.origins.size })
        addAll(tagged.values.sortedByDescending { it.origins.size })
        addAll(partial.values.sortedByDescending { it.origins.size })
        if (!precision) addAll(other.values)
    }
}
