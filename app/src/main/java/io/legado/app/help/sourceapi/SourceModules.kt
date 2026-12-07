package io.legado.app.help.sourceapi

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.script.rhino.RhinoModernCompiler
import org.htmlunit.corejs.javascript.Undefined
import io.legado.app.utils.GSON

/** Exact versions are intentional: imports are reproducible and never fetch executable remote code. */
internal data class ModuleManifest(
    val aliases: Map<String, String> = emptyMap(),
    val versions: Map<String, String> = emptyMap(),
    val dependencies: Map<String, Map<String, String>> = emptyMap(),
) {
    fun check(parent: String, id: String) {
        dependencies[parent]?.get(id)?.let { expected ->
            require(versions[id] == expected) { "Module $parent requires $id@$expected; installed ${versions[id] ?: "unversioned"}" }
        }
    }
    fun merge(other: ModuleManifest) = ModuleManifest(aliases + other.aliases, versions + other.versions, dependencies + other.dependencies)
    companion object {
        fun parse(value: JsonElement?): ModuleManifest {
            if (value == null || value.isJsonNull) return ModuleManifest()
            require(value.isJsonObject) { "moduleManifest must be an object" }
            val obj = value.asJsonObject
            fun strings(element: JsonElement?): Map<String, String> {
                if (element == null) return emptyMap()
                require(element.isJsonObject) { "Manifest entries must be objects" }
                require(element.asJsonObject.size() <= 64) { "Too many manifest entries" }
                return element.asJsonObject.entrySet().associate { (key, v) ->
                    require(v.isJsonPrimitive && v.asJsonPrimitive.isString && v.asString.length in 1..256) { "Expected manifest string" }
                    key to v.asString
                }
            }
            val aliases = strings(obj.get("aliases")).mapValues { ModernSourceSession.resolve(it.value, "/main.js") }
            aliases.keys.forEach { require(it.length in 1..256 && !it.startsWith(".") && !it.startsWith("/")) { "Aliases must be bare specifiers" } }
            val versions = strings(obj.get("versions")).mapKeys { ModernSourceSession.resolve(it.key, "/main.js") }
            val deps = obj.get("dependencies")?.let { element ->
                require(element.isJsonObject && element.asJsonObject.size() <= 33) { "Invalid module dependencies" }
                element.asJsonObject.entrySet().associate { (parent, values) ->
                    ModernSourceSession.resolve(parent, "/main.js") to strings(values).mapKeys { ModernSourceSession.resolve(it.key, "/main.js") }
                }
            }.orEmpty()
            return ModuleManifest(aliases, versions, deps)
        }
    }
}

internal class SourceModules(private val store: () -> SourceStore, private val key: () -> String) {
    private var cached: JsonObject? = null
    private var loaded = false
    private fun bundle(): JsonObject? {
        if (!loaded) { cached = store().get(key(), STORE_KEY)?.let { GSON.fromJson(it, JsonObject::class.java) }; loaded = true }
        return cached
    }
    fun source(id: String): String? = bundle()?.getAsJsonObject("modules")?.get(id)?.asString
    fun manifest(): ModuleManifest = ModuleManifest.parse(bundle()?.get("manifest"))
    val namespace get() = jsObject().apply {
        method("validate", 1) { a -> val value = validate(a.arg(0)); jsObject().apply { field("valid", true); field("moduleCount", value.getAsJsonObject("modules").size()) } }
        method("importBundle", 1) { a ->
            val value = validate(a.arg(0))
            store().set(key(), STORE_KEY, value.toString(), 0)
            cached = value; loaded = true
            value.getAsJsonObject("modules").size()
        }
        method("exportBundle", 0) { bundle()?.let { parseJson(it.toString()) } }
        method("removeBundle", 0) { val removed = store().remove(key(), STORE_KEY); cached = null; loaded = true; removed }
        method("compilerStats", 0) { jsObject().apply { RhinoModernCompiler.stats().forEach { (k,v) -> field(k, v.toDouble()) } } }
        method("clearCompilerCache", 1) { a -> RhinoModernCompiler.clearCache(a.arg(0) == true); Undefined.instance }
    }

    private fun validate(value: Any?): JsonObject {
        val obj = GSON.fromJson(json(value), JsonObject::class.java)
        require(obj.get("formatVersion")?.asInt == 1) { "Module bundle requires formatVersion: 1" }
        val modules = obj.get("modules")
        require(modules?.isJsonObject == true && modules.asJsonObject.size() <= ModernSourceSession.MAX_MODULES) { "Expected <=32 module source strings" }
        val normalized = JsonObject()
        var chars = 0
        modules.asJsonObject.entrySet().forEach { (id, code) ->
            val path = ModernSourceSession.resolve(id, "/main.js")
            require(path != "/main.js" && !normalized.has(path)) { "Duplicate or reserved module $path" }
            require(code.isJsonPrimitive && code.asJsonPrimitive.isString) { "Expected module source text" }
            chars += code.asString.length
            require(chars <= ModernSourceSession.MAX_MODULE_CHARS) { "Module bundle exceeds 1 Mi characters" }
            normalized.add(path, code)
        }
        val manifest = ModuleManifest.parse(obj.get("manifest"))
        manifest.aliases.values.forEach { require(normalized.has(it)) { "Alias target missing: $it" } }
        manifest.versions.keys.forEach { require(normalized.has(it)) { "Version target missing: $it" } }
        manifest.dependencies.forEach { (parent, deps) -> deps.keys.forEach { id -> require(normalized.has(id)) { "Dependency missing: $id" }; manifest.check(parent, id) } }
        normalized.entrySet().forEach { (id, code) ->
            val compiled = ModernSourceSession.compilation(code.asString, id)
            compiled.getAsJsonObject("metadata").getAsJsonArray("imports").forEach { importId ->
                val dependency = ModernSourceSession.resolve(manifest.aliases[importId.asString] ?: importId.asString, id)
                require(normalized.has(dependency)) { "Module $id imports missing $dependency" }
                manifest.check(id, dependency)
            }
        }
        obj.add("modules", normalized)
        return obj
    }
    companion object { private const val STORE_KEY = "moduleBundle:v1" }
}
