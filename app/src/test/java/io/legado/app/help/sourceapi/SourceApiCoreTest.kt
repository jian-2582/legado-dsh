package io.legado.app.help.sourceapi

import com.script.buildScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.data.entities.BookSource
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.jsSource.JsSourceEngine
import java.security.KeyPairGenerator
import kotlin.coroutines.CoroutineContext
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun evalApi(script: String, services: SourceServices = SourceServices(), origin: String = "https://fixture.invalid", vars: Map<String, Any?> = emptyMap(), context: CoroutineContext? = null, concurrentRate: String? = null): Any? {
    val host = AnalyzeRule(source = BookSource(bookSourceUrl = origin, bookSourceName = "fixture", concurrentRate = concurrentRate))
    val bindings = RhinoScriptEngine.getRuntimeScope(buildScriptBindings { b -> b["java"] = host; vars.forEach { (k, v) -> b[k] = v } })
    SourceBridge.bind(bindings, host, origin, services)
    return RhinoScriptEngine.eval(script, bindings, context)
}

class SourceApiCoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun realMainJsAndDeclarativeRuleExposeTheSameApi() {
        val src = BookSource(bookSourceUrl = "https://fixture.invalid", bookSourceName = "test", mainJs = "function search() {return java.crypto.base64Encode('阅读')}")
        assertEquals("6ZiF6K+7", JsSourceEngine(src).callFunction("search", emptyList()))
        assertEquals("6ZiF6K+7", AnalyzeRule(source = src).getString("@js:java.crypto.base64Encode(result)", "阅读"))
    }
    @Test fun batchRequestIsAvailableFromMainJsAndDeclarativeRules() {
        val script = "Array.isArray(java.requestAll([])) ? 'ready' : 'missing'"
        val src = BookSource(bookSourceUrl = "https://fixture.invalid", bookSourceName = "test", mainJs = "function search() {return $script;}")
        assertEquals("ready", JsSourceEngine(src).callFunction("search", emptyList()))
        assertEquals("ready", AnalyzeRule(source = src).getString("@js:$script", ""))
    }
    @Test fun headerAndActionRulesUseTheirConfiguredJavaHost() {
        val src = BookSource(bookSourceUrl = "https://fixture.invalid", bookSourceName = "test")
        val script = "java.font.register('d',function(s){return '['+s+']'});java.font.decode('读','d')"
        assertEquals("[读]", src.evalJS(script))
        assertEquals("[读]", src.evalJS(script) { put("java", AnalyzeRule(source = src)) })
    }
    @Test fun nestedMainJsUsesItsOwnPluginsAndRestoresTheOuterRuleAfterAnError() {
        val inner = JsSourceEngine(BookSource(bookSourceUrl = "https://inner.invalid", bookSourceName = "nested", mainJs = """
            function search(mode) {
                java.font.register('tag', function(s){ return 'inner:' + s });
                if (mode === 'fail') throw Error('inner fixture');
                return {toJSON:function(){ return java.font.decode('book','tag') }};
            }
        """.trimIndent()))
        val modes = mutableListOf<String>()
        val services = SourceServices(log = { _, _, mode ->
            modes += mode
            val call = runCatching { inner.callFunction("search", listOf("mode" to mode)) }
            if (mode == "fail") assertTrue(call.exceptionOrNull()?.message.orEmpty().contains("inner fixture"))
            else assertEquals("\"inner:book\"", call.getOrThrow())
        })
        assertEquals("outer:book", evalApi("""
            var f = java.font;
            f.register('tag', function(s){ return 'outer:' + s });
            java.log('info','ok'); java.log('info','fail');
            f.decode('book','tag')
        """, services))
        assertEquals(listOf("ok", "fail"), modes)
    }
    @Test fun digestsHmacAndTypedArrayOffsetsMatchVectors() {
        assertEquals(true, evalApi("""
            var c=java.crypto, b=new Uint8Array([9,0,255,128,65,9]);
            c.md5('abc')==='900150983cd24fb0d6963f7d28e17f72' &&
            c.sha1('abc')==='a9993e364706816aba3e25717850c26c9cd0d89d' &&
            c.sha256('abc')==='ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad' &&
            c.hmac('sha256','key','The quick brown fox jumps over the lazy dog')==='f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8' &&
            c.base64Encode(b.subarray(1,5))==='AP+AQQ==' && c.base64Decode('AP+AQQ==') instanceof Uint8Array && c.base64Decode('AP+AQQ==')[2]===128
        """))
    }
    @Test fun nistAesEcbAndCbcKnownCiphertextsInBothDirections() {
        assertEquals(true, evalApi("""
            function hex(s){return new Uint8Array(s.match(/../g).map(function(x){return parseInt(x,16)}))}
            var c=java.crypto,k=hex('2b7e151628aed2a6abf7158809cf4f3c'),p=hex('6bc1bee22e409f96e93d7e117393172a');
            var e={mode:'ECB',key:k,padding:'none',output:'bytes'}, b={mode:'CBC',key:k,iv:hex('000102030405060708090a0b0c0d0e0f'),padding:'none',output:'bytes'};
            function check(o,expected){var v=c.aesEncrypt(p,o); return v.toString()===hex(expected).toString() && c.aesDecrypt(v,o).toString()===p.toString()}
            check(e,'3ad77bb40d7a3660a89ecaf32466ef97') && check(b,'7649abac8119b246cee98e9b12e9197d')
        """))
    }
    @Test fun defaultKeyIsBoundToSourceAndCbcIvIsRandom() {
        val seen = mutableListOf<String>()
        val services = SourceServices(aes = { seen.add(it); SecretKeySpec(ByteArray(32), "AES") })
        assertEquals(true, evalApi("var c=java.crypto,x=c.aesEncrypt('书'); x!==c.aesEncrypt('书') && c.aesDecrypt(x,{output:'text'})==='书'", services))
        assertEquals(List(3) { "https://fixture.invalid" }, seen)
    }
    @Test fun rsaOaepAndPkcs1UseStandardDerKeys() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val b64 = Base64.getEncoder()
        assertEquals(true, evalApi("""
            ['oaep-sha256','pkcs1'].every(function(p){var c=java.crypto, x=c.rsaEncrypt('章节',pub,{padding:p});
            return c.rsaDecrypt(x,priv,{padding:p,output:'text'})==='章节';})
        """, vars = mapOf("pub" to b64.encodeToString(kp.public.encoded), "priv" to b64.encodeToString(kp.private.encoded))))
    }
    @Test fun protobufWireVectorPackedRepeatedAndUnsigned64() {
        assertEquals(true, evalApi("""
            var p=java.crypto.protobuf, s={n:{id:1,type:'varint'},w:{id:2,type:'fixed32'},big:{id:3,type:'fixed64'},tags:{id:4,type:'string',repeated:true},raw:{id:5,type:'bytes'}};
            var n='18446744073709551615', v={n:n,w:4294967295,big:n,tags:['书','源'],raw:[0,255]};
            var out=p.decode(s,p.encode(s,v));
            var known=p.encode({v:{id:1,type:'varint'}},{v:150});
            var rep=p.decode({v:{id:1,type:'varint',repeated:true}},new Uint8Array([10,3,1,150,1,16,0]));
            known.toString()==='8,150,1' && out.n===n && out.w===4294967295 && out.big===n && out.tags.join('')==='书源' && out.raw.toString()==='0,255' && rep.v.join(',')==='1,150'
        """))
    }
    @Test fun protobufRejectsUnsafeJsNumbersAndTruncatedInput() {
        assertEquals("ab", evalApi("""
            var p=java.crypto.protobuf,s={v:{id:1,type:'varint'}},r='';
            try{p.encode(s,{v:9007199254740992})}catch(e){r+='a'} try{p.decode(s,[8,128])}catch(e){r+='b'} r
        """))
    }
    @Test fun persistentStoreThroughRhinoUsesJsonAndIsolatesSources() {
        val dir = temp.newFolder(); var now = 12L
        val services = SourceServices(store = { SourceStore(dir, clock = { now }) })
        evalApi("java.store.set('x',{nested:['n'+2,null]},1); java.store.set('z',false)", services)
        assertNull(evalApi("java.store.get('x')", services, "other"))
        assertEquals("n2", evalApi("java.store.get('x').nested[0]", services)); now += 1000
        assertNull(evalApi("java.store.get('x')", services))
        assertEquals(true, evalApi("java.store.get('z')===false && java.store.remove('z') && !java.store.remove('z')", services))
    }
    @Test fun levelsAndIndependentMonotonicTimers() {
        val logs = mutableListOf<String>(); var ns = 0L
        val svc = SourceServices(log = { _, l, msg -> logs.add("$l $msg") }, nanos = { ns.also { ns += 1_000_000 } })
        assertEquals(true, evalApi("""
            var obj={k:1}; var ok=['debug','info','warn','error'].every(function(l){return java.log(l,obj)===obj});
            var a=java.perf('same'), b=java.perf('same'); ok && b.end()===1 && a.end()===3 && a.end()===3
        """,svc)); assertEquals(listOf("DEBUG","INFO","WARN","ERROR","DEBUG","DEBUG"), logs.map { it.substringBefore(' ') })
    }
}
