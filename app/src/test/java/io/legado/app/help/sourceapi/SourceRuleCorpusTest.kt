package io.legado.app.help.sourceapi

import com.google.gson.JsonParser
import io.legado.app.data.entities.BookSource
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.jsSource.JsSourceEngine
import io.legado.app.utils.GSON
import org.junit.Assert.assertEquals
import org.junit.Test

/** Complete hook sequence over frozen HTML; independent of live sites, cookies and credentials. */
class SourceRuleCorpusTest {
    private fun fixture(name: String): String = requireNotNull(javaClass.getResource("/sourceapi/corpus/$name"))
        .readText(Charsets.UTF_8)
    private val pages: Map<String, String> = JsonParser.parseString(fixture("pages.json")).asJsonObject
        .entrySet().associate { it.key to it.value.asString }
    private fun source(main: Boolean) = BookSource(bookSourceUrl = "https://corpus.invalid", bookSourceName = "corpus",
        jsLib = fixture("helpers.js"), mainJs = if (main) fixture("main.js") else null)

    @Test fun mainJsRunsSearchDetailsChaptersAndContentWithSharedLibraryAndSetup() {
        val engine = JsSourceEngine(source(true))
        fun call(name: String, vararg args: Pair<String, Any?>): String = requireNotNull(
            engine.callFunction(name, args.toList() + ("fixturePages" to pages)))
        val search = JsonParser.parseString(call("search", "key" to "阅读", "page" to 1)).asJsonArray
        assertEquals(1, search.size())
        val book = GSON.fromJson(search[0], Map::class.java)
        val info = JsonParser.parseString(call("getBookInfo", "book" to book)).asJsonObject
        assertEquals("阅读样例", info["name"].asString)
        assertEquals("测试作者", info["author"].asString)
        assertEquals("https://corpus.invalid/book/1/toc", info["tocUrl"].asString)
        val fullBook = GSON.fromJson(info, Map::class.java)
        val chapters = JsonParser.parseString(call("getChapters", "book" to fullBook)).asJsonArray
        assertEquals(2, chapters.size())
        assertEquals("第一章", chapters[0].asJsonObject["title"].asString)
        assertEquals("https://corpus.invalid/chapter/1", chapters[0].asJsonObject["url"].asString)
        assertEquals("第一段阅读。\n第二段。", call("getContent", "chapter" to GSON.fromJson(chapters[0], Map::class.java),
            "book" to fullBook, "nextChapterUrl" to chapters[1].asJsonObject["url"].asString))
        assertEquals("下一章。", call("getContent", "chapter" to GSON.fromJson(chapters[1], Map::class.java),
            "book" to fullBook, "nextChapterUrl" to null))
    }

    @Test fun declarativeRulesProduceTheSameResultsFromTheSameFrozenPages() {
        val rule = AnalyzeRule(source = source(false))
        val search = JsonParser.parseString(rule.getString(
            "@js:JSON.stringify(corpusSearch(java,result,'https://corpus.invalid'))", pages.getValue("/search?key=%E9%98%85%E8%AF%BB&page=1"))).asJsonArray
        assertEquals("https://corpus.invalid/book/1", search[0].asJsonObject["bookUrl"].asString)
        val bookJson = search[0].toString()
        val info = JsonParser.parseString(rule.getString("@js:JSON.stringify(corpusInfo(java,result,$bookJson))",
            pages.getValue("https://corpus.invalid/book/1"))).asJsonObject
        assertEquals("阅读样例", info["name"].asString)
        assertEquals("测试作者", info["author"].asString)
        val chapters = JsonParser.parseString(rule.getString("@js:JSON.stringify(corpusChapters(java,result,$info))",
            pages.getValue(info["tocUrl"].asString))).asJsonArray
        assertEquals(2, chapters.size())
        assertEquals("第一章", chapters[0].asJsonObject["title"].asString)
        val contentRule = "@js:java.font.register('corpus',function(s){return s.replace(/\\uE001/g,'阅')});corpusContent(java,result)"
        assertEquals("第一段阅读。\n第二段。", rule.getString(contentRule, pages.getValue(chapters[0].asJsonObject["url"].asString)))
        assertEquals("下一章。", rule.getString(contentRule, pages.getValue(chapters[1].asJsonObject["url"].asString)))
    }
}
