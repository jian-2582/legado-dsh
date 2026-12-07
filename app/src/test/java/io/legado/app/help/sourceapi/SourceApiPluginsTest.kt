package io.legado.app.help.sourceapi

import io.legado.app.model.jsSource.JsSourceConfig
import io.legado.app.model.jsSource.JsSourceEngine
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceApiPluginsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun fontUsesSourceTableAndUnicodeCodePointsOrRegisteredDecoder() {
        val dir = temp.newFolder(); val services = SourceServices(store = { SourceStore(dir) })
        evalApi("java.store.set('font:test',{'🟦':'阅读','␣':''})",services)
        assertEquals(true, evalApi("""
            var f=java.font, v=f.decode('x🟦␣🙂','test'); f.register('test',function(s,id){return id+':'+s});
            v==='x阅读🙂' && f.decode('字','test')==='test:字'
        """,services)); assertEquals("unknown",evalApi("try{java.font.decode('🟦','test')}catch(e){'unknown'}",services,"other"))
    }
    @Test fun signerGetsIndependentDeepCopiesAndOnlyLivesInThisScope() {
        assertEquals(true,evalApi("""
            var s=java.sign,h={a:'h'},p={k:{x:1}};
            s.register('demo',function(headers,params){headers.a='v';params.k.x++; return {headers:headers,params:params}});
            var o=s.apply('demo',h,p); o.headers.a==='v' && o.params.k.x===2 && h.a==='h' && p.k.x===1
        """)); assertEquals("absent",evalApi("try{java.sign.apply('demo',{},{});}catch(e){'absent'}"))
    }
    @Test fun retainedNamespaceCannotBeUsedFromAnotherInvocation() {
        val leaked = evalApi("java.sign")
        assertEquals("isolated",evalApi("try{old.register('bad',function(){});'bad'}catch(e){'isolated'}",vars=mapOf("old" to leaked)))
    }
    @Test fun mainJsSetupIsOptInRuntimeOnlyAndHandlesConcurrentInvocations() {
        val src = JsSourceConfig.extract("""
            var config={bookSourceUrl:'https://fixture.invalid',bookSourceName:'fixture',sourceApiVersion:1};
            function setup(api){api.font.register('d',function(s){return key+':'+s})}
            function search(key){return java.font.decode('书','d')}
            function getChapters(){return []} function getContent(){return ''}
        """.trimIndent())
        val pool = Executors.newFixedThreadPool(3)
        try {
            val results = pool.invokeAll((1..6).map { n -> Callable { JsSourceEngine(src).callFunction("search",listOf("key" to "$n")) } }).map { it.get() }
            assertEquals((1..6).map { "$it:书" },results)
        } finally { pool.shutdownNow() }
        src.mainJs = "function setup(){throw Error('old helper')} function search(){return 'ok'}"
        assertEquals("ok",JsSourceEngine(src).callFunction("search",emptyList()))
    }
    @Test fun domQueriesTraversalAndAttributesAreReadOnlyViews() {
        assertEquals(true,evalApi("""
            var d=java.dom.parse('<ul><li><a href="/a">一</a></li><li>二</li></ul>','https://fixture.invalid/base');
            var a=d.first('li a'); d.first('.absent')===null && d.select('li').length===2 && d.xpath('//li')[1].text()==='二' &&
            a.attr('abs:href')==='https://fixture.invalid/a' && a.parent().tag()==='li' && a.parent().children()[0].html()==='一' && typeof a.connect==='undefined'
        """))
    }
    @Test fun imageHashAndEncodedBytesReachOnlyTheOcrAdapter() {
        var count = 0
        val services=SourceServices(ocr={ b -> assertArrayEquals(byteArrayOf(0,-1), b); count++; "识别" })
        assertEquals(true,evalApi("""
            var i=java.image; var bad=false; try{i.ocr('file:///not-an-input')}catch(e){bad=true}
            bad && i.ocr(new Uint8Array([0,255]))==='识别' && i.hash(new Uint8Array([97,98,99]))==='ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad'
        """,services)); assertEquals(1,count)
    }
}
