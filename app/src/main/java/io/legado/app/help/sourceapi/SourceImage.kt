package io.legado.app.help.sourceapi

import io.github.ccch1mneyyy.dsh_app.mlkit.EncodedImageOcr
import com.script.rhino.rhinoContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import splitties.init.appCtx
import kotlin.coroutines.EmptyCoroutineContext

internal suspend fun recognizeImage(bytes: ByteArray): String = suspendCancellableCoroutine { cont ->
    EncodedImageOcr.recognize(appCtx, bytes, { cont.isActive }) { if (cont.isActive) cont.resumeWith(it) }
}
internal fun imageNamespace(ocr: suspend (ByteArray) -> String) = jsObject().apply {
    method("hash", 1) { a -> a.arg(0).bytes().digest("SHA-256").hex() }
    method("ocr", 1) { a ->
        val input = a.arg(0)
        require(input !is CharSequence) { "OCR expects encoded image bytes, not a URL or path" }
        val bytes = input.bytes()
        runBlocking(rhinoContext.coroutineContext?.get(Job) ?: EmptyCoroutineContext) {
            withTimeoutOrNull(30000) { ocr(bytes) } ?: error("OCR timed out")
        }
    }
}
