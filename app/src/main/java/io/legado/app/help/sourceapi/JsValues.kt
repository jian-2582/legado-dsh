package io.legado.app.help.sourceapi

import com.script.rhino.rhinoContext
import kotlinx.coroutines.CancellationException
import org.htmlunit.corejs.javascript.*
import org.htmlunit.corejs.javascript.json.JsonParser
import org.htmlunit.corejs.javascript.typedarrays.NativeArrayBuffer
import org.htmlunit.corejs.javascript.typedarrays.NativeArrayBufferView
import org.htmlunit.corejs.javascript.typedarrays.NativeUint8Array
import java.security.MessageDigest

internal val scope: TopLevel get() = rhinoContext.currentEvaluationScope
internal const val MAX_BYTES = 8 * 1024 * 1024
internal typealias Args = Array<out Any?>
internal fun Args.arg(i: Int): Any? = getOrNull(i).plain()
internal fun Any?.plain(): Any? = when (this) {
    null, Undefined.instance, Undefined.SCRIPTABLE_UNDEFINED -> null
    is Wrapper -> unwrap()
    is CharSequence -> toString()
    else -> this
}
internal fun Any?.string(label: String): String =
    (plain() as? CharSequence)?.toString() ?: throw IllegalArgumentException("$label must be a string")
internal fun Any?.integer(range: LongRange, label: String): Long {
    val n = (this as? Number)?.toDouble()
    require(n != null && n.isFinite() && n % 1 == 0.0 && n in range.first.toDouble()..range.last.toDouble()) { "Invalid $label" }
    return n.toLong()
}
internal fun Any?.fields(): Map<String, Any?> = when (val v = plain()) {
    null -> emptyMap()
    is NativeObject -> v.ids.associate { id -> id.toString() to (if (id is Number) v.get(id.toInt(), v) else v.get(id.toString(), v)).plain() }
    is Map<*, *> -> v.entries.associate { it.key.toString() to it.value.plain() }
    else -> throw IllegalArgumentException("Expected an object")
}
internal fun Any?.bytes(): ByteArray {
    val v = plain()
    val size = when (v) {
        is NativeArrayBufferView -> v.byteLength
        is NativeArrayBuffer -> v.length
        is ByteArray -> v.size
        is CharSequence -> v.length
        is List<*> -> v.size
        else -> throw IllegalArgumentException("Expected UTF-8 string, bytes or Uint8Array")
    }
    require(size <= MAX_BYTES) { "Input exceeds 8 MiB" }
    return when (v) {
        is NativeArrayBufferView -> v.buffer.buffer.copyOfRange(v.byteOffset, v.byteOffset + size)
        is NativeArrayBuffer -> v.buffer.copyOf()
        is ByteArray -> v
        is CharSequence -> v.toString().toByteArray().also { require(it.size <= MAX_BYTES) { "Input exceeds 8 MiB" } }
        is List<*> -> ByteArray(size) { v[it].integer(0L..255L, "byte").toByte() }
        else -> error("unreachable")
    }
}
internal fun ByteArray.jsBytes(): NativeUint8Array =
    (rhinoContext.newObject(scope, "Uint8Array", arrayOf(size)) as NativeUint8Array).also {
        require(it.byteLength == size)
        copyInto(it.buffer.buffer, it.byteOffset)
    }
internal fun ByteArray.digest(algorithm: String) = MessageDigest.getInstance(algorithm).digest(this)
internal fun ByteArray.hex(): String = joinToString("") { val n = it.toInt() and 255; "${HEX[n / 16]}${HEX[n % 16]}" }
private const val HEX = "0123456789abcdef"
internal fun jsObject() = rhinoContext.newObject(scope) as ScriptableObject
internal fun ScriptableObject.field(key: String, value: Any?) = defineProperty(key, value, 0)
internal fun jsArray(values: Collection<Any?>): Scriptable = rhinoContext.newArray(scope, values.toTypedArray())
internal fun parseJson(text: String): Any? = JsonParser(rhinoContext, scope).parseValue(text)
internal fun json(value: Any?): String {
    val result = NativeJSON.stringify(rhinoContext, scope, value, null, null)
    require(result is CharSequence) { "Expected a JSON value" }
    return result.toString()
}

/** Validation errors have the same JS type for reflected java methods and native namespaces. */
internal inline fun <T> sourceApiParameters(block: () -> T): T = try {
    block()
} catch (e: IllegalArgumentException) {
    throw ScriptRuntime.typeError(e.message ?: "Invalid source API argument")
}

/** Native methods get the calling rule's realm; no Kotlin implementation object is exposed via Packages. */
internal fun ScriptableObject.method(name: String, arity: Int, call: (Args) -> Any?) {
    receiverMethod(name, arity) { _, args -> call(args) }
}
internal fun ScriptableObject.receiverMethod(name: String, arity: Int, call: (Scriptable, Args) -> Any?) {
    val owner = scope
    val ownerThread = Thread.currentThread()
    val fn = LambdaFunction(owner, name, arity) { _, _, self, args ->
        try {
            require(scope === owner && Thread.currentThread() === ownerThread) { "Source API belongs to another rule invocation" }
            rhinoContext.ensureActive()
            call(self, args)
        } catch (e: CancellationException) {
            rhinoContext.ensureActive()
            throw e
        } catch (e: RhinoException) {
            throw e
        } catch (e: Exception) {
            throw ScriptRuntime.typeError(e.message ?: e.javaClass.simpleName)
        }
    }
    defineProperty(name, fn, ScriptableObject.READONLY or ScriptableObject.PERMANENT)
}
