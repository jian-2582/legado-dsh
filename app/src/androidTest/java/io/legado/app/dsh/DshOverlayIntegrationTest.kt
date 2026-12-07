package io.legado.app.dsh

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.AppCompatTextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise widgets with the platform theme used by service-hosted overlay windows. */
@RunWith(AndroidJUnit4::class)
class DshOverlayIntegrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun promptButtonsKeepTheirInputGuardsWithPlatformContext() = instrumentation.runOnMainSync {
        val platform = ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault)
        val type = Class.forName("io.github.ccch1mneyyy.dsh_app.phone.PhonePromptUi\$PromptButton")
        val constructor = type.getConstructor(Context::class.java, java.lang.Long.TYPE, kotlin.jvm.functions.Function0::class.java)
        var live = true
        val liveState: () -> Boolean = { live }
        val button = constructor.newInstance(platform, 0L, liveState) as View
        assertTrue(button is AppCompatTextView)
        assertTrue(button.filterTouchesWhenObscured)
        val clicks = AtomicInteger()
        button.setOnClickListener { clicks.incrementAndGet() }
        assertTrue(button.performClick())
        assertEquals(1, clicks.get())
        live = false
        assertFalse(button.performClick())
        assertEquals(1, clicks.get())
        val unarmed = constructor.newInstance(platform, SystemClock.elapsedRealtime() + 60_000, liveState) as View
        assertFalse(unarmed.performClick())

        val petType = Class.forName("io.github.ccch1mneyyy.dsh_app.pet.GuardedButton")
        val pet = petType.getConstructor(Context::class.java, java.lang.Long.TYPE)
            .newInstance(platform, SystemClock.uptimeMillis() + 60_000) as View
        assertTrue(pet is AppCompatTextView)
        assertTrue(pet.filterTouchesWhenObscured)
        pet.setOnClickListener { clicks.incrementAndGet() }
        assertFalse(pet.performClick())
        assertEquals(1, clicks.get())
    }

    @Test
    fun askInputAcceptsTextAndBackClosesWithPlatformContext() = instrumentation.runOnMainSync {
        val platform = ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault)
        val type = Class.forName("io.github.ccch1mneyyy.dsh_app.pet.AskBarView")
        val listenerType = Class.forName("io.github.ccch1mneyyy.dsh_app.pet.AskBarView\$Listener")
        val closes = AtomicInteger()
        val listener = Proxy.newProxyInstance(listenerType.classLoader, arrayOf(listenerType)) { _, method, _ ->
            if (method.name == "onClose") closes.incrementAndGet()
            null
        }
        val bar = type.getConstructor(Context::class.java, listenerType, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)
            .newInstance(platform, listener, false, false)
        val input = type.getMethod("getInput").invoke(bar) as EditText
        assertTrue(input is AppCompatEditText)
        input.setText("阅读与 DSH 输入验证")
        assertEquals("阅读与 DSH 输入验证", input.text.toString())
        assertTrue(input.onKeyPreIme(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)))
        assertEquals(1, closes.get())
    }

    @Test
    fun updaterDescriptorsKeepCloseOnExec() {
        val type = Class.forName("io.github.ccch1mneyyy.dsh_app.update.privileged.SelfUpdateFileFlags")
        val flags = type.getMethod("getCloseOnExec").invoke(type.getField("INSTANCE").get(null)) as Int
        val file = File.createTempFile("dsh-cloexec-", ".tmp", context.cacheDir)
        try {
            val fd = Os.open(file.path, OsConstants.O_RDONLY or flags, 0)
            try {
                assertEquals(OsConstants.FD_CLOEXEC, Os.fcntlInt(fd, OsConstants.F_GETFD, 0) and OsConstants.FD_CLOEXEC)
            } finally {
                Os.close(fd)
            }
        } finally {
            assertTrue(file.delete())
        }
    }
}
