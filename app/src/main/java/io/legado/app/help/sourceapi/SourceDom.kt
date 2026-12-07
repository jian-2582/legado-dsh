package io.legado.app.help.sourceapi

import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/** Read-only views: one JS prototype per invocation, no live Jsoup connection or Java node export. */
internal fun domNamespace(): ScriptableObject {
    val marker = Any()
    val proto = jsObject()
    fun node(el: Element?) = el?.let { jsObject().apply { prototype = proto; associateValue(marker, it) } }
    fun nodes(elements: List<Element>): Scriptable {
        require(elements.size <= 2048) { "DOM query exceeds 2048 elements" }
        return jsArray(elements.map(::node))
    }
    fun member(name: String, count: Int, run: (Element, Args) -> Any?) {
        proto.receiverMethod(name, count) { self, args ->
            val el = (self as? ScriptableObject)?.getAssociatedValue(marker) as? Element ?: error("Expected a DOM node")
            run(el, args)
        }
    }
    member("select", 1) { el, a -> nodes(el.select(a.arg(0).string("CSS"))) }
    member("first", 1) { el, a -> node(el.selectFirst(a.arg(0).string("CSS"))) }
    member("xpath", 1) { el, a -> nodes(el.selectXpath(a.arg(0).string("XPath"))) }
    member("children", 0) { el, _ -> nodes(el.children()) }
    member("parent", 0) { el, _ -> node(el.parent()) }
    member("attr", 1) { el, a -> el.attr(a.arg(0).string("attribute")) }
    member("tag", 0) { el, _ -> el.tagName() }
    member("text", 0) { el, _ -> el.text() }
    member("html", 0) { el, _ -> el.html() }
    return jsObject().apply {
        method("parse", 1) { a ->
            val html = a.arg(0).string("HTML"); require(html.length <= 2 * 1024 * 1024) { "HTML exceeds 2M characters" }
            node(Jsoup.parse(html, a.arg(1)?.string("base URI") ?: ""))
        }
    }
}
