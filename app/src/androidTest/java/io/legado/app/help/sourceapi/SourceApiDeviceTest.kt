package io.legado.app.help.sourceapi

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.data.entities.BookSource
import io.legado.app.model.jsSource.JsSourceEngine
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.util.Locale
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SourceApiDeviceTest {
    private fun eval(id: String, script: String, args: List<Pair<String, Any?>> = emptyList()): String? {
        val params = args.joinToString(",") { it.first }
        val src = BookSource(bookSourceUrl = id, bookSourceName = "fixture", mainJs = "function run($params){$script}")
        return JsSourceEngine(src).callFunction("run", args)
    }

    @Test fun realRecognizerReadsSuppliedPngAndRejectsMalformedData() {
        val image = Bitmap.createBitmap(640, 160, Bitmap.Config.ARGB_8888)
        val png = try {
            Canvas(image).apply {
                drawColor(Color.WHITE)
                drawText("BOOK 2026", 32f, 108f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    typeface = Typeface.DEFAULT_BOLD; textSize = 72f; color = Color.BLACK
                })
            }
            ByteArrayOutputStream().use { out -> assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, out)); out.toByteArray() }
        } finally { image.recycle() }
        val id = "https://fixture.invalid/ocr"
        val text = eval(id, "return java.image.ocr(png)", listOf("png" to png)).orEmpty().uppercase(Locale.ROOT)
        assertTrue("Unexpected recognition: $text", text.filterNot { it.isWhitespace() }.contains("BOOK2026"))
        assertEquals("invalid", eval(id, "try {java.image.ocr(new Uint8Array([0,1,2]))} catch(e){return 'invalid'}"))
    }

    @Test fun storeSurvivesNewEnginesOnAndroidAndIsolatesSources() {
        val a = "https://fixture.invalid/${UUID.randomUUID()}"
        val b = "https://fixture.invalid/${UUID.randomUUID()}"
        try {
            val source = BookSource(bookSourceUrl = a, bookSourceName = "fixture")
            source.evalJS("java.store.set('test',{title:'阅读'},120)")
            assertEquals("阅读", eval(a, "return java.store.get('test').title"))
            assertNull(eval(b, "return java.store.get('test')"))
        } finally { eval(a, "java.store.remove('test')") }
    }

    @Test fun nonExportableKeyPersistsAndIsDifferentPerSource() {
        val ids = List(2) { "https://fixture.invalid/${UUID.randomUUID()}" }
        try {
            val x = eval(ids[0], "return java.crypto.aesEncrypt('阅读');")!!
            assertEquals("阅读", eval(ids[0], "return java.crypto.aesDecrypt('$x',{output:'text'});"))
            assertNull(SourceKeys.aes(ids[0]).encoded)
            assertNotEquals(eval(ids[0], "return java.crypto.aesEncrypt('test',{mode:'ECB'});"), eval(ids[1], "return java.crypto.aesEncrypt('test',{mode:'ECB'});"))
        } finally {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            ids.forEach { store.deleteEntry("legado.source.aes." + it.toByteArray().digest("SHA-256").hex()) }
        }
    }
}
