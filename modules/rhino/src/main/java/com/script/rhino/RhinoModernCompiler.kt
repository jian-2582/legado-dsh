package com.script.rhino

import androidx.collection.LruCache
import org.htmlunit.corejs.javascript.TopLevel
import kotlin.coroutines.CoroutineContext

/** Pinned, offline Babel compiler. Its globals are never shared with an executing source. */
object RhinoModernCompiler {
    private const val MAX_SOURCE_CHARS = 512 * 1024
    private val cache = object : LruCache<String, String>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: String) = key.length + value.length
    }
    private var compilerScope: TopLevel? = null
    private var hits = 0L
    private var misses = 0L
    private var compileNanos = 0L
    private var initializationNanos = 0L

    @Synchronized fun stats(): Map<String, Long> = linkedMapOf(
        "cacheHits" to hits, "cacheMisses" to misses, "cachedChars" to cache.size().toLong(),
        "compileMs" to compileNanos / 1_000_000, "initializationMs" to initializationNanos / 1_000_000,
        "compilerLoaded" to if (compilerScope == null) 0L else 1L,
    )
    @Synchronized fun clearCache(releaseCompiler: Boolean = false) {
        cache.evictAll()
        if (releaseCompiler) compilerScope = null
    }

    private val marker = Regex("\\A\\uFEFF?\\s*//[ \t]*@legado-js:[ \t]*modern(?:[ \t]*)(?:\\r?\\n|$)")
    fun isModern(source: String) = marker.containsMatchIn(source)

    /** JSON envelope contains transformed code and static import-time metadata. */
    @Synchronized fun transform(source: String, filename: String = "/main.js", context: CoroutineContext? = null): String {
        require(source.length <= MAX_SOURCE_CHARS) { "Modern JS source exceeds 512 Ki characters" }
        val key = "$filename\u0000$source"
        cache[key]?.let { hits++; return it }
        misses++
        val started = System.nanoTime()
        val realm = compilerScope ?: RhinoScriptEngine.newStandardTopLevel().also { scope ->
            RhinoScriptEngine.eval("var console={log:function(){},warn:function(){},error:function(){}};", scope, context)
            RhinoScriptEngine.eval(resource("babel.min.js"), scope, context)
            RhinoScriptEngine.eval(resource("transform.js"), scope, context)
            compilerScope = scope
            initializationNanos += System.nanoTime() - started
        }
        return RhinoScriptEngine.inScope(realm, context) {
            // Arguments are bindings, never interpolated into executable source.
            realm.put("__legadoSource", realm, source)
            realm.put("__legadoFilename", realm, filename)
            try {
                val result = RhinoScriptEngine.eval("legadoTransform(__legadoSource,__legadoFilename)", realm, context) as String
                cache.put(key, result)
                compileNanos += System.nanoTime() - started
                result
            } finally {
                realm.delete("__legadoSource")
                realm.delete("__legadoFilename")
            }
        }
    }

    private fun resource(name: String): String = requireNotNull(
        RhinoModernCompiler::class.java.getResourceAsStream("/com/script/rhino/modern/$name")
    ) { "Missing modern JS compiler resource: $name" }.bufferedReader().use { it.readText() }
}
