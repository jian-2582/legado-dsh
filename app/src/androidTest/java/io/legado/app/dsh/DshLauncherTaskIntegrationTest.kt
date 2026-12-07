package io.legado.app.dsh

import android.app.ActivityManager
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ccch1mneyyy.dsh_app.shortcuts.SharedShortcuts
import io.legado.app.api.ShortCuts
import io.legado.app.help.LauncherIconHelp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** PackageManager broadcasts must not close the reading task that selected a new icon. */
@RunWith(AndroidJUnit4::class)
class DshLauncherTaskIntegrationTest {
    @Test(timeout = 120_000)
    fun defaultReadingTaskSurvivesAndItsEntryRetiresAfterTheTaskFinishes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activities = requireNotNull(context.getSystemService(ActivityManager::class.java))
        val shortcuts = requireNotNull(context.getSystemService(ShortcutManager::class.java))
        val pm = context.packageManager
        val launchers = LauncherIconHelp.launcherComponents()
        val originalEntry = requireNotNull(SharedShortcuts.entry(context))
        val originalStates = launchers.associateWith(pm::getComponentEnabledSetting)
        @Suppress("DEPRECATION")
        val existingTasks = activities.appTasks.map { it.taskInfo.id }.toSet()
        val defaultEntry = launchers.first { it.className.endsWith("WelcomeActivity") }
        var createdTask: ActivityManager.AppTask? = null
        fun await(description: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (!condition()) {
                check(SystemClock.uptimeMillis() < deadline) { "Timed out: $description" }
                Thread.sleep(100)
            }
        }
        try {
            assertTrue(LauncherIconHelp.changeIcon("ic_launcher"))
            instrumentation.uiAutomation.executeShellCommand(
                "am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${defaultEntry.flattenToString()}"
            ).use { descriptor ->
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use {
                    check(!it.readText().contains("Error:")) { "Could not open reading launcher" }
                }
            }
            await("default reading task") {
                activities.appTasks.any { it.taskInfo.let { info ->
                    info.baseIntent.component == defaultEntry && info.numActivities > 0 &&
                        info.topActivity?.className != defaultEntry.className
                } }
            }
            val task = activities.appTasks.first { it.taskInfo.baseIntent.component == defaultEntry }
            @Suppress("DEPRECATION")
            val taskId = task.taskInfo.id
            if (taskId !in existingTasks) createdTask = task
            assertTrue(LauncherIconHelp.changeIcon("night"))
            val selected = requireNotNull(SharedShortcuts.entry(context))
            assertEquals("night", LauncherIconHelp.launcherIconId())
            assertNotEquals(defaultEntry, selected)
            ShortCuts.buildShortCuts(context)
            assertTrue(shortcuts.dynamicShortcuts.all { it.activity == selected })
            // Component-change broadcasts arrive after setComponentEnabledSetting returns.
            val settled = CountDownLatch(1)
            Handler(Looper.getMainLooper()).postDelayed({ settled.countDown() }, 6_000)
            assertTrue(settled.await(10, TimeUnit.SECONDS))
            @Suppress("DEPRECATION")
            assertTrue("Changing icons destroyed the open reading task",
                activities.appTasks.any { it.taskInfo.let { info -> info.id == taskId && info.numActivities > 0 } })
            assertNotEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(defaultEntry))
            if (createdTask != null) {
                task.finishAndRemoveTask()
                createdTask = null
                await("old entry retirement") {
                    pm.getComponentEnabledSetting(defaultEntry) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                }
                assertEquals(selected, SharedShortcuts.entry(context))
            }
        } finally {
            createdTask?.finishAndRemoveTask()
            synchronized(SharedShortcuts) {
                pm.setComponentEnabledSetting(originalEntry, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                assertTrue(SharedShortcuts.rebind(context, originalEntry))
                originalStates.forEach { (component, state) ->
                    pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                }
                LauncherIconHelp.syncPreference()
            }
            ShortCuts.buildShortCuts(context)
        }
    }
}
