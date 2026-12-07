package io.legado.app.help.sourceapi

import com.script.rhino.RhinoScriptEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Small, deterministic rules preserving the bundled fork's existing ES6 and legacy behavior. */
@RunWith(Parameterized::class)
class SourceRhinoSyntaxTest(private val name: String, private val script: String) {
    @Test fun evaluatesTheCompatibilitySample() {
        assertEquals(name, true, RhinoScriptEngine.eval(script))
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun samples(): List<Array<String>> = SourceCapabilities.syntaxProbes
            .filterKeys { it !in setOf("classes", "asyncAwait", "spread") }
            .map { (name, script) -> arrayOf(name, script) } + listOf(
                arrayOf("destructuringRest", "var [head,...tail]=[1,2,3]; head===1 && tail.length===2"),
                arrayOf("typedArraySubview", "var a=new Uint8Array([9,0,255,8]); var b=a.subarray(1,3); b.length===2 && b[1]===255 && b.byteOffset===1"),
                arrayOf("mapAndSet", "var m=new Map(); m.set('k',2); var s=new Set([1,1,2]); m.get('k')===2 && s.size===2"),
                arrayOf("legacyBlockVisibility", "if(true){let oldValue=3} oldValue===3"),
                arrayOf("legacyConstForIn", "var sum=0; for(const k in {a:1,b:2}) sum++; sum===2"),
                arrayOf("indirectEval", "var chapter=3; (0,eval)('chapter+1')===4"),
                arrayOf("functionConstructor", "var chapter=3; Function('return chapter+1')()===4"),
                arrayOf("e4x", "var xml=<book><title>阅读</title></book>; String(xml.title)==='阅读'"),
            )
    }
}
