package io.legado.app.help.sourceapi

import com.script.rhino.rhinoContext
import org.htmlunit.corejs.javascript.Function as JsFunction
import org.htmlunit.corejs.javascript.NativeObject
import org.htmlunit.corejs.javascript.Undefined

/** Registrations live only as long as this rule invocation. No global table of Rhino functions. */
internal class RulePlugins(private val load: (String) -> String?) {
    private val decoders = HashMap<String, JsFunction>()
    private val signers = HashMap<String, JsFunction>()
    private fun register(table: MutableMap<String, JsFunction>, args: Args): Any {
        val name = args.arg(0).string("name")
        require(name.isNotBlank() && name.length <= 128) { "Invalid plugin name" }
        require(name in table || table.size < 64) { "Too many plugins" }
        table[name] = args.arg(1) as? JsFunction ?: throw IllegalArgumentException("Expected a JS function")
        return Undefined.instance
    }
    private fun JsFunction.invokeHere(vararg args: Any?): Any? = call(rhinoContext, scope, scope.globalThis, args)
    val font by lazy { jsObject().apply {
        method("register", 2) { register(decoders, it) }
        method("decode", 2) { a ->
            val text = a.arg(0).string("text")
            val id = a.arg(1).string("tableId")
            decoders[id]?.let { return@method it.invokeHere(text, id).string("decoder return value") }
            val stored = load("font:$id") ?: throw IllegalArgumentException("Unknown font table: $id")
            val table = parseJson(stored).fields().mapValues { it.value.string("font replacement") }
            buildString {
                var i = 0
                while (i < text.length) {
                    if (i % 1024 < 2) rhinoContext.ensureActive()
                    val end = i + Character.charCount(text.codePointAt(i))
                    val glyph = text.substring(i, end)
                    append(table[glyph] ?: glyph); i = end
                    require(length <= MAX_BYTES) { "Decoded text too long" }
                }
            }
        }
    } }
    val sign by lazy { jsObject().apply {
        method("register", 2) { register(signers, it) }
        method("apply", 3) { a ->
            val fn = signers[a.arg(0).string("name")] ?: throw IllegalArgumentException("Unknown signer")
            fun copied(value: Any?, label: String): Any {
                if (value == null) return jsObject()
                val copy = parseJson(json(value))
                require(copy is NativeObject) { "$label must be a JSON object" }; return copy
            }
            val result = fn.invokeHere(copied(a.arg(1), "headers"), copied(a.arg(2), "params")).fields()
            require(result["headers"] != null && result["params"] != null) { "Signer must return {headers,params}" }
            jsObject().apply { field("headers", copied(result["headers"], "headers")); field("params", copied(result["params"], "params")) }
        }
    } }
}
