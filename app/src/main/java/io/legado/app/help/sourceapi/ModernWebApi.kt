package io.legado.app.help.sourceapi

import com.script.rhino.RhinoAsyncRuntime
import com.script.rhino.RhinoScriptEngine
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.TopLevel
import org.htmlunit.corejs.javascript.Undefined

/** The transport and codec boundary is native; the familiar JS interfaces stay in the source realm. */
internal object ModernWebApi {
    fun install(scope: TopLevel, runtime: RhinoAsyncRuntime, bridge: SourceBridge, mapStack: (String) -> String = { it }) = runtime.enter {
        val host = jsObject().apply {
            method("request", 5) { a -> bridge.webRequest(a.arg(0).string("method"), a.arg(1).string("url"), a.arg(2), a.arg(3), a.arg(4)) }
            method("url", 2) { a ->
                val input = a.arg(0).string("url")
                val base = a.arg(1)?.string("base")?.toHttpUrlOrNull()
                val url = (base?.resolve(input) ?: input.toHttpUrlOrNull())
                    ?: throw IllegalArgumentException("URL requires an absolute HTTP(S) URL or valid base")
                jsObject().apply {
                    field("href", url.toString()); field("protocol", url.scheme + ":")
                    field("hostname", url.host); field("port", if (url.port == (if (url.isHttps) 443 else 80)) "" else url.port.toString())
                    field("host", (if (':' in url.host) "[${url.host}]" else url.host) +
                        (if (url.port == (if (url.isHttps) 443 else 80)) "" else ":${url.port}"))
                    field("origin", url.newBuilder().username("").password("").encodedPath("/").query(null).fragment(null).build().toString().removeSuffix("/"))
                    field("pathname", url.encodedPath); field("search", url.encodedQuery?.let { "?$it" } ?: "")
                    field("hash", url.encodedFragment?.let { "#$it" } ?: "")
                    field("username", url.encodedUsername); field("password", url.encodedPassword)
                }
            }
            method("urlSet", 3) { a ->
                val url = requireNotNull(a.arg(0).string("url").toHttpUrlOrNull())
                val value = a.arg(2).string("value")
                val builder = url.newBuilder()
                when (a.arg(1).string("property")) {
                    "protocol" -> builder.scheme(value.removeSuffix(":"))
                    "hostname" -> builder.host(value.removeSurrounding("[", "]"))
                    "host" -> {
                        val parsed = requireNotNull((url.scheme + "://" + value + "/").toHttpUrlOrNull())
                        builder.host(parsed.host).port(parsed.port)
                    }
                    "port" -> builder.port(if (value.isEmpty()) (if (url.isHttps) 443 else 80) else value.toInt())
                    "pathname" -> builder.encodedPath(if (value.startsWith("/")) value else "/$value")
                    "search" -> builder.encodedQuery(value.removePrefix("?").takeIf { it.isNotEmpty() })
                    "hash" -> builder.encodedFragment(value.removePrefix("#").takeIf { it.isNotEmpty() })
                    "username" -> builder.encodedUsername(value)
                    "password" -> builder.encodedPassword(value)
                    else -> throw IllegalArgumentException("Unsupported URL property")
                }
                builder.build().toString()
            }
            method("formEncode", 1) { a -> URLEncoder.encode(a.arg(0).string("value"), "UTF-8") }
            method("formDecode", 1) { a ->
                val raw = a.arg(0).string("value").replace(Regex("%(?![0-9a-fA-F]{2})"), "%25")
                URLDecoder.decode(raw, "UTF-8")
            }
            method("encode", 1) { a ->
                val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPLACE)
                    .replaceWith(byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte()))
                val text = a.arg(0).string("text")
                require(text.length <= MAX_BYTES) { "Text exceeds 8 Mi characters" }
                val buffer = encoder.encode(CharBuffer.wrap(text))
                require(buffer.remaining() <= MAX_BYTES) { "Encoded text exceeds 8 MiB" }
                ByteArray(buffer.remaining()).also { buffer.get(it) }.jsBytes()
            }
            method("decoder", 2) { a -> decoder(a.arg(0)?.string("encoding") ?: "utf-8", a.arg(1).fields()) }
            method("unhandled", 1) { a -> bridge.log("ERROR", "Unhandled Promise rejection: " + mapStack(a.arg(0).toString())); Undefined.instance }
        }
        scope.defineProperty("__legadoWeb", host, ScriptableObject.DONTENUM or ScriptableObject.READONLY)
        RhinoScriptEngine.eval(script, scope)
    }

    private val script by lazy {
        requireNotNull(ModernWebApi::class.java.getResourceAsStream("/sourceapi/modern-web.js"))
            .bufferedReader().use { it.readText() }
    }

    private fun decoder(label: String, options: Map<String, Any?>): ScriptableObject {
        val name = when (label.trim().lowercase()) {
            "utf8", "utf-8", "unicode-1-1-utf-8" -> "UTF-8"
            "utf-16", "utf-16le" -> "UTF-16LE"
            "utf-16be" -> "UTF-16BE"
            "ascii", "us-ascii", "iso-8859-1", "latin1", "windows-1252" -> "windows-1252"
            "gbk", "gb2312", "gb18030" -> "GB18030"
            "big5" -> "Big5"
            else -> throw IllegalArgumentException("Unsupported TextDecoder encoding: $label")
        }
        val fatal = options["fatal"] == true
        val ignoreBom = options["ignoreBOM"] == true
        val decoder = Charset.forName(name).newDecoder().onMalformedInput(if (fatal) CodingErrorAction.REPORT else CodingErrorAction.REPLACE)
            .onUnmappableCharacter(if (fatal) CodingErrorAction.REPORT else CodingErrorAction.REPLACE)
        var carry = byteArrayOf()
        var atStart = true
        return jsObject().apply {
            field("encoding", if (name == "GB18030") "gb18030" else name.lowercase())
            method("decode", 2) { a ->
                val stream = a.arg(1) == true
                val bytes = a.arg(0)?.bytes() ?: byteArrayOf()
                val input = ByteBuffer.wrap(carry + bytes)
                val output = CharBuffer.allocate(input.remaining() + 2)
                try {
                    val result = decoder.decode(input, output, !stream)
                    if (result.isError) result.throwException()
                    if (!stream) { val end = decoder.flush(output); if (end.isError) end.throwException() }
                    carry = ByteArray(input.remaining()).also { input.get(it) }
                    output.flip()
                    var text = output.toString()
                    if (atStart && text.isNotEmpty()) {
                        atStart = false
                        if (!ignoreBom && text[0] == '\uFEFF' && name.startsWith("UTF-")) text = text.substring(1)
                    }
                    if (!stream) { decoder.reset(); carry = byteArrayOf(); atStart = true }
                    text
                } catch (e: Exception) {
                    decoder.reset(); carry = byteArrayOf(); atStart = true
                    throw e
                }
            }
        }
    }
}
