package io.legado.app.help.sourceapi

import android.util.Log
import kotlinx.coroutines.sync.Semaphore
import io.legado.app.constant.AppLog
import io.legado.app.model.Debug
import com.script.rhino.RhinoAsyncRuntime
import com.script.rhino.rhinoContext
import io.legado.app.help.JsExtensions
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.TopLevel
import org.htmlunit.corejs.javascript.Undefined
import splitties.init.appCtx
import javax.crypto.SecretKey

internal class SourceServices(
    val store: () -> SourceStore = { SourceStore(appCtx.noBackupFilesDir.resolve("source-kv-v1")) },
    val aes: (String) -> SecretKey = SourceKeys::aes,
    val http: SourceHttp = SourceHttp(),
    val log: (JsExtensions, String, String) -> Unit = { host, level, msg ->
        val priority = when (level) { "ERROR" -> Log.ERROR; "WARN" -> Log.WARN; "INFO" -> Log.INFO; else -> Log.DEBUG }
        Debug.logWithPriority(host.getSource()?.getKey(), "[$level] $msg", priority)
        AppLog.putDebug("${host.getTag().orEmpty()} [$level] $msg")
    },
    val nanos: () -> Long = System::nanoTime,
    val ocr: suspend (ByteArray) -> String = ::recognizeImage,
)

/** Stored on the invocation's own global object, never on jsLib/globalThis shared by a source. */
internal class SourceBridge private constructor(
    private val host: JsExtensions, private val key: String?, private val services: SourceServices,
) {
    private fun sourceKey() = requireNotNull(key?.takeIf(String::isNotBlank)) { "Source identity required" }
    private val plugins by lazy { RulePlugins { name -> services.store().get(sourceKey(), name) } }
    private val moduleManager by lazy { SourceModules(services.store, ::sourceKey) }
    val modules get() = moduleManager.namespace
    fun moduleManifest() = moduleManager.manifest()
    val font get() = plugins.font
    val sign get() = plugins.sign
    val image by lazy { imageNamespace(services.ocr) }
    val dom by lazy { domNamespace() }
    val crypto by lazy { cryptoNamespace { services.aes(sourceKey()) } }
    val store by lazy { jsObject().apply {
        method("get", 1) { a ->
            val name = a.arg(0).string("key")
            val source = sourceKey()
            services.store().get(source, name)?.let(::parseJson)
        }
        method("set", 2) { a ->
            val name = a.arg(0).string("key")
            val ttl = a.arg(2)?.integer(0L..Int.MAX_VALUE, "TTL") ?: 0
            val value = json(a.getOrElse(1) { Undefined.instance })
            val source = sourceKey()
            services.store().set(source, name, value, ttl)
            Undefined.instance
        }
        method("remove", 1) { a ->
            val name = a.arg(0).string("key")
            val source = sourceKey()
            services.store().remove(source, name)
        }
    } }
    fun capabilities(): ScriptableObject = SourceCapabilities.snapshot()
    fun request(method: String, url: String, headers: Any?, body: Any?, opts: Any?) = sourceApiParameters {
        services.http.request(host.getSource(), key, method, url, headers, body, opts)
    }
    private val asyncBudget = BatchResponseBudget(MAX_BATCH_BYTES)
    private val asyncGate by lazy { Semaphore(services.http.threadLimit().coerceIn(1, MAX_CONCURRENCY)) }
    private var asyncUploadBytes = 0L
    fun moduleSource(id: String): String? = services.store().get(sourceKey(), "module:$id")?.let {
        parseJson(it).string("module source")
    } ?: moduleManager.source(id)
    fun requestAsync(method: String, url: String, headers: Any?, body: Any?, opts: Any?) = sourceApiParameters {
        val runtime = RhinoAsyncRuntime.current(scope)
            ?: throw IllegalArgumentException("requestAsync requires // @legado-js: modern in mainJs")
        runtime.checkOwner()
        // Headers/getters/body are snapshotted on the JS thread before launching transport.
        val plan = services.http.prepare(host.getSource(), key, method, url, headers, body, HttpOptions.parse(opts.fields()))
        asyncUploadBytes += plan.uploadBytes
        require(asyncUploadBytes <= MAX_BATCH_BYTES) { "Async request bodies exceed 16 MiB" }
        runtime.submit({ plan.execute(gate = asyncGate, budget = asyncBudget) }, HttpResult::toJs)
    }
    fun webRequest(method: String, url: String, headers: Any?, body: Any?, opts: Any?): ScriptableObject {
        val runtime = requireNotNull(RhinoAsyncRuntime.current(scope)) { "Modern runtime required" }
        val plan = services.http.prepare(host.getSource(), key, method, url, headers, body, HttpOptions.parse(opts.fields()))
        asyncUploadBytes += plan.uploadBytes
        require(asyncUploadBytes <= MAX_BATCH_BYTES) { "Async request bodies exceed 16 MiB" }
        return runtime.submit({ plan.openStream(asyncGate, asyncBudget).also(runtime::own) }, { stream ->
            jsObject().apply {
                field("status", stream.status); field("statusText", stream.statusText)
                field("url", stream.url); field("redirected", stream.redirected)
                field("headers", jsObject().apply {
                    stream.headers.names().forEach { field(it.lowercase(), jsArray(stream.headers.values(it))) }
                })
                var reading = false
                method("read", 0) {
                    check(!reading) { "A stream read is already pending" }
                    reading = true
                    runtime.submit({ stream.read() }, { bytes ->
                        reading = false
                        if (bytes == null) { runtime.release(stream); null } else bytes.jsBytes()
                    }, request = false, cancelTask = { stream.close(); runtime.release(stream) })
                }
                method("close", 0) { stream.close(); runtime.release(stream); Undefined.instance }
            }
        }, discard = { it.close(); runtime.release(it) }) as ScriptableObject
    }
    fun requestAll(requests: Any?, opts: Any?) = sourceApiParameters {
        services.http.requestAll(host.getSource(), key, requests, opts)
    }
    fun log(level: String, msg: Any?): Any? = sourceApiParameters {
        val severity = level.uppercase()
        require(severity in setOf("DEBUG", "INFO", "WARN", "ERROR")) { "Unknown log level: $level" }
        services.log(host, severity, msg.toString()); msg
    }
    fun perf(name: String): ScriptableObject {
        val start = services.nanos()
        var elapsed: Double? = null
        return jsObject().apply { method("end", 0) {
            elapsed ?: ((services.nanos() - start) / 1e6).also { elapsed = it; log("debug", "$name: $it ms") }
        } }
    }
    companion object {
        private val token = Any()
        private val defaults = SourceServices()
        fun bind(scope: TopLevel, host: JsExtensions, key: String?, services: SourceServices = defaults): SourceBridge =
            (scope.globalThis.associateValue(token, SourceBridge(host, key, services)) as SourceBridge).also {
                scope.globalThis.associateValue(ModernSourceSession.webBridgeToken, it)
            }
        /** Login/header/action scopes may replace java with a UI-specific host before evaluation. */
        fun bindConfiguredHost(scope: TopLevel, key: String) {
            val host = scope.get("java", scope).plain() as? JsExtensions ?: return
            bind(scope, host, key)
        }
        fun current(host: JsExtensions): SourceBridge {
            rhinoContext.ensureActive()
            val top = scope
            val api = top.globalThis.getAssociatedValue(token) as? SourceBridge ?: bind(top, host, null)
            require(api.host === host) { "Source API belongs to another rule invocation" }
            return api
        }
    }
}
