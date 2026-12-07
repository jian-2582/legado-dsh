package io.github.ccch1mneyyy.dsh_app.mlkit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** Local recognition of supplied image data. No screen capture, service, URI or device-control dependency. */
object EncodedImageOcr {
    private val slots = Semaphore(2)
    private val direct = Executor { it.run() }

    fun recognize(context: Context, bytes: ByteArray, active: () -> Boolean, done: (Result<String>) -> Unit) {
        require(bytes.size in 1..8 * 1024 * 1024) { "Invalid OCR image size" }
        check(slots.tryAcquire()) { "OCR busy" }
        var bitmap: Bitmap? = null
        var engine: TextRecognizer? = null
        val finished = AtomicBoolean()
        fun finish(result: Result<String>) {
            if (!finished.compareAndSet(false, true)) return
            val cleanup = try {
                try { engine?.close() } finally { bitmap?.recycle() }
                result
            } catch (e: Exception) { Result.failure(e) } finally { slots.release() }
            done(cleanup)
        }
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= 4_000_000) { "Invalid OCR image or exceeds 4 MP" }
            if (!active()) throw CancellationException("OCR cancelled")
            val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "Invalid OCR image" }
            bitmap = image
            MlKitRuntime.initialize(context)
            val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            engine = recognizer
            if (!active()) throw CancellationException("OCR cancelled")
            recognizer.process(InputImage.fromBitmap(image, 0)).addOnCompleteListener(direct) { task ->
                // The SDK has no task cancellation. Keep the bitmap/permit until the original task terminates.
                val result = try {
                    if (!active() || task.isCanceled) throw CancellationException("OCR cancelled")
                    if (!task.isSuccessful) throw (task.exception ?: IllegalStateException("OCR failed"))
                    Result.success(task.result.text.also { require(it.length <= 65536) { "OCR text too long" } })
                } catch (e: Exception) { Result.failure(e) }
                finish(result)
            }
        } catch (e: Exception) { finish(Result.failure(e)) }
    }
}
