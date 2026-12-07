package io.legado.app.help.sourceapi

import com.google.gson.JsonObject
import com.script.rhino.RhinoAsyncRuntime
import com.script.rhino.RhinoModernCompiler
import com.script.rhino.RhinoScriptEngine
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.Function
import org.htmlunit.corejs.javascript.LambdaFunction
import org.htmlunit.corejs.javascript.ScriptRuntime
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.TopLevel
import org.htmlunit.corejs.javascript.Undefined
import io.legado.app.utils.GSON
import kotlin.coroutines.CoroutineContext

/** Opt-in mainJs runtime. Local ES modules are lowered to CommonJS, cached per invocation. */
internal class ModernSourceSession(
    private val scope: TopLevel,
    private val context: CoroutineContext?,
    private val compiled: JsonObject,
    private val loadModule: (String) -> String?,
) : AutoCloseable {
    private val runtime = RhinoAsyncRuntime.install(scope, context)
    private val modules = linkedMapOf<String, ScriptableObject>()
    private val embedded = linkedMapOf<String, String>()
    private var sourceChars = 0
    private val maps = ModernSourceMaps()
    private val evaluating = linkedSetOf<String>()
    private val asyncModules = mutableSetOf<String>()
    private val failures = mutableMapOf<String, Throwable>()
    private var manifest = ModuleManifest()


    init {
        try {
            val bridge = scope.globalThis.getAssociatedValue(webBridgeToken) as? SourceBridge
            if (bridge != null) ModernWebApi.install(scope, runtime, bridge, maps::stack)
            val config = compiled.getAsJsonObject("metadata")?.get("config")
            if (config?.isJsonObject == true) {
                manifest = (if (config.asJsonObject.get("moduleBundle")?.asBoolean == true) bridge?.moduleManifest() ?: ModuleManifest() else ModuleManifest())
                    .merge(ModuleManifest.parse(config.asJsonObject.get("moduleManifest")))
                val libs = config.asJsonObject.get("modules")
                if (libs != null) {
                    require(libs.isJsonObject) { "config.modules must be an object of JS source strings" }
                    libs.asJsonObject.entrySet().forEach { (id, value) ->
                        require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Module $id must be JS source text" }
                        val path = resolve(id, "/main.js")
                        require(path !in embedded && path != "/main.js") { "Duplicate or reserved module $path" }
                        embedded[path] = value.asString
                    }
                }
            }
            require(embedded.size <= MAX_MODULES) { "At most $MAX_MODULES embedded modules" }
            require(embedded.values.sumOf { it.length } <= MAX_MODULE_CHARS) { "Embedded modules exceed 1 Mi characters" }
        } catch (e: Throwable) {
            runtime.close()
            throw e
        }
    }

    fun evaluateMain() = runtime.enter {
        val entry = newModule()
        modules["/main.js"] = entry
        scope.defineProperty("module", entry, ScriptableObject.DONTENUM)
        scope.defineProperty("exports", entry.get("exports", entry), ScriptableObject.DONTENUM)
        scope.defineProperty("require", requireFunction("/main.js"), ScriptableObject.DONTENUM)
        evaluate("/main.js", compiled) {
            RhinoScriptEngine.evalNamed(compiled.get("code").asString, scope, "/main.js", context)
        }
        val exports = entry.get("exports", entry) as? Scriptable
        exports?.ids?.forEach { id ->
            if (id is String && id != "__esModule") {
                val value = ScriptableObject.getProperty(exports, id)
                if (value is Function || id == "config") scope.put(id, scope, value)
            }
        }
    }

    fun execute(block: () -> Any?): Any? = try { await(block()) } catch (e: Exception) { throw mappedError(e) }

    fun await(value: Any?): Any? = try {
        runtime.await(value).also { runtime.flushRejections() }
    } catch (e: Exception) { throw mappedError(e) }

    private fun evaluate(id: String, code: JsonObject, offset: Int = 0, body: () -> Any?): Any? {
        maps.add(id, code, offset)
        if (code.getAsJsonObject("metadata").get("topLevelAwait")?.asBoolean == true) asyncModules.add(id)
        // Validate imports even when their declarations are not reached at runtime.
        code.getAsJsonObject("metadata").getAsJsonArray("imports")?.forEach { resolveImport(it.asString, id) }
        evaluating.add(id)
        return try {
            val value = body()
            if (id in asyncModules) runtime.await(value) else value
        } catch (e: Exception) { throw mappedError(e) }
        finally { evaluating.remove(id) }
    }

    private fun mappedError(e: Exception): Exception {
        if (e is kotlinx.coroutines.CancellationException || e is ModernSourceException) return e
        val rhino = (e as? org.htmlunit.corejs.javascript.RhinoException)
            ?: (e.cause as? org.htmlunit.corejs.javascript.RhinoException)
        val stack = if (rhino is org.htmlunit.corejs.javascript.JavaScriptException) runtime.enter {
            val value = rhino.value as? Scriptable
            value?.let { ScriptableObject.getProperty(it, "stack") }?.takeUnless { it === Scriptable.NOT_FOUND }?.toString()
        } else rhino?.scriptStackTrace
        fun position(file: String, line: Int, column: Int) = "$file:$line" + if (column > 0) ":$column" else ""
        val location = when (e) {
            is com.script.ScriptException -> e.fileName?.let { position(it, e.lineNumber, e.columnNumber) }
            is org.htmlunit.corejs.javascript.RhinoException -> e.sourceName()?.let { position(it, e.lineNumber(), e.columnNumber()) }
            else -> null
        }
        return ModernSourceException(maps.stack(listOfNotNull(e.message, location, stack).joinToString("\n")), e)
    }

    private fun resolveImport(specifier: String, parent: String): String {
        val id = resolve(manifest.aliases[specifier] ?: specifier, parent)
        manifest.check(parent, id)
        return id
    }

    private fun newModule() = jsObject().apply { field("exports", jsObject()) }

    private fun requireFunction(parent: String): Function = LambdaFunction(scope, "require", 1) { _, _, _, args ->
        runtime.checkOwner()
        val id = resolveImport(args.getOrNull(0).string("module specifier"), parent)
        requireModule(id)
    }

    private fun requireModule(id: String): Any? {
        failures[id]?.let { throw it }
        modules[id]?.let {
            if (id in evaluating && evaluating.dropWhile { path -> path != id }.any { path -> path in asyncModules })
                throw ScriptRuntime.typeError("Async module cycle: " + (evaluating.toList() + id).joinToString(" -> "))
            return it.get("exports", it)
        }
        if (modules.size > MAX_MODULES) throw ScriptRuntime.rangeError("Module graph exceeds $MAX_MODULES dependencies")
        val source = embedded[id] ?: loadModule(id) ?: throw ScriptRuntime.typeError("Local module not found: $id")
        sourceChars += source.length
        if (sourceChars > MAX_MODULE_CHARS) throw ScriptRuntime.rangeError("Module graph exceeds 1 Mi characters")
        val module = newModule()
        modules[id] = module // Publish before evaluation, so cyclic imports share the same exports object.
        try {
            val compiledModule = compilation(source, id, context)
            val code = compiledModule.get("code").asString
            evaluate(id, compiledModule, 1) {
                if (id in asyncModules) {
                    val fn = RhinoScriptEngine.evalNamed("(function(require,module,exports){\n$code\nreturn module.__legadoEvaluation;\n})", scope, id, context) as Function
                    fn.call(Context.getCurrentContext(), scope, Undefined.SCRIPTABLE_UNDEFINED,
                        arrayOf(requireFunction(id), module, module.get("exports", module)))
                } else {
                    val sync = RhinoScriptEngine.evalNamed("(function(require,module,exports){\n$code\n})", scope, id, context) as Function
                    sync.call(Context.getCurrentContext(), scope, Undefined.SCRIPTABLE_UNDEFINED,
                        arrayOf(requireFunction(id), module, module.get("exports", module)))
                }
            }
            return module.get("exports", module)
        } catch (e: Throwable) {
            modules.remove(id)
            failures[id] = e
            throw e
        }
    }

    override fun close() = runtime.close()

    companion object {
        internal val webBridgeToken = Any()
        const val MAX_MODULES = 32
        const val MAX_MODULE_CHARS = 1024 * 1024
        fun compilation(source: String, filename: String = "/main.js", context: CoroutineContext? = null): JsonObject =
            GSON.fromJson(RhinoModernCompiler.transform(source, filename, context), JsonObject::class.java)

        internal fun resolve(specifier: String, parent: String): String {
            require(specifier.isNotEmpty() && specifier.length <= 256 &&
                specifier.all { it.isLetterOrDigit() || it in "_./@-" }) { "Expected a local JS module path" }
            val path = if (specifier.startsWith(".")) parent.substringBeforeLast('/') + "/" + specifier else "/${specifier.trimStart('/')}"
            val parts = arrayListOf<String>()
            path.split('/').forEach { part -> when (part) {
                "", "." -> Unit
                ".." -> { require(parts.isNotEmpty()) { "Module path escapes source root" }; parts.removeAt(parts.lastIndex) }
                else -> parts.add(part)
            } }
            require(parts.isNotEmpty() && parts.last().endsWith(".js")) { "Module paths must end in .js" }
            return "/" + parts.joinToString("/")
        }
    }
}

internal class ModernSourceException(message: String, cause: Throwable) : IllegalStateException(message, cause)
