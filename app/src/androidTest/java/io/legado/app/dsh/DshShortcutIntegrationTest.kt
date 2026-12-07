package io.legado.app.dsh

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ccch1mneyyy.dsh_app.shortcuts.SharedShortcuts
import io.flutter.embedding.engine.FlutterEngine
import io.github.ccch1mneyyy.dsh_app.icons.LauncherIconPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.github.ccch1mneyyy.dsh_app.shortcuts.ShortcutsPlugin
import io.legado.app.api.ShortCuts
import io.legado.app.help.LauncherIconHelp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import io.github.ccch1mneyyy.dsh_app.R as DshR

/** Real package ownership and launcher quota; no mock ShortcutManager or duplicate launcher. */
@RunWith(AndroidJUnit4::class)
class DshShortcutIntegrationTest {
    @Test(timeout = 120_000)
    fun conversationsAndReadingKeepTheirEntriesWhenEitherPublishesOrClears() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = requireNotNull(context.getSystemService(ShortcutManager::class.java))
        val entry = requireNotNull(SharedShortcuts.entry(context))
        assertEquals(context.packageName, entry.packageName)
        val launchers = LauncherIconHelp.launcherComponents()
        val componentStates = launchers.associateWith { context.packageManager.getComponentEnabledSetting(it) }
        val readingIds = setOf("lastRead", "readAloud", "bookshelf")
        // DSH's conversation icons use this resource. Rebuild their complete published fields
        // for restoration; ShortcutManager's query intentionally omits the original Icon object.
        val original = manager.dynamicShortcuts.filter { it.id.startsWith(ShortcutsPlugin.RECENT_PREFIX) }
            .map { old ->
                ShortcutInfo.Builder(context, old.id).setShortLabel(requireNotNull(old.shortLabel))
                    .apply { old.longLabel?.let { setLongLabel(it) } }
                    .setIcon(Icon.createWithResource(context, DshR.drawable.ic_shortcut_chat))
                    .setIntents(requireNotNull(old.intents)).setRank(old.rank).setActivity(entry).build()
            }
        val prefix = "${ShortcutsPlugin.RECENT_PREFIX}health-${UUID.randomUUID()}-"
        val available = (manager.maxShortcutCountPerActivity - manager.manifestShortcuts.count { it.activity == entry }
            - readingIds.size).coerceIn(0, ShortcutsPlugin.MAX_RECENT)
        assertTrue("Device must support reading's three existing launcher actions", manager.maxShortcutCountPerActivity >= 3)
        var iconEngine: FlutterEngine? = null
        try {
            ShortCuts.buildShortCuts(context)
            val readingBefore = manager.dynamicShortcuts.filter { it.id in readingIds }
                .associate { it.id to it.intents!!.map { intent -> intent.toUri(0) } }
            assertEquals(readingIds, readingBefore.keys)
            val intent = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
            val fixtures = (0 until ShortcutsPlugin.MAX_RECENT).map { index ->
                ShortcutInfo.Builder(context, "$prefix$index").setShortLabel("DSH health $index")
                    .setIcon(Icon.createWithResource(context, DshR.drawable.ic_shortcut_chat))
                    .setIntent(intent).setActivity(entry).setRank(index).build()
            }
            assertTrue(SharedShortcuts.publishConversations(context, fixtures))
            val conversations = manager.dynamicShortcuts.filter { it.id.startsWith(prefix) }
            assertEquals(available, conversations.size)
            assertTrue(conversations.all { it.activity == entry })
            assertEquals(readingBefore, manager.dynamicShortcuts.filter { it.id in readingIds }
                .associate { it.id to it.intents!!.map { intent -> intent.toUri(0) } })

            ShortCuts.buildShortCuts(context)
            assertEquals(conversations.map { it.id }.toSet(), manager.dynamicShortcuts
                .filter { it.id.startsWith(prefix) }.map { it.id }.toSet())
            val beforeSwitch = manager.dynamicShortcuts.associate { it.id to it.intents!!.map { intent -> intent.toUri(0) } }
            val target = launchers.first { it != entry && it.className.endsWith(if (entry.className.endsWith("Launcher1")) "Launcher2" else "Launcher1") }
            LauncherIconHelp.changeIcon(target.className.substringAfterLast('.'))
            assertEquals(target, SharedShortcuts.entry(context))
            assertEquals(beforeSwitch, manager.dynamicShortcuts.associate { it.id to it.intents!!.map { intent -> intent.toUri(0) } })
            assertTrue(manager.dynamicShortcuts.all { it.activity == target })
            // Publishing either side after the switch must stay on the enabled entry.
            ShortCuts.buildShortCuts(context)
            assertTrue(manager.dynamicShortcuts.all { it.activity == target })
            LauncherIconHelp.changeIcon(entry.className.substringAfterLast('.'))
            assertEquals(entry, SharedShortcuts.entry(context))
            assertEquals(beforeSwitch, manager.dynamicShortcuts.associate { it.id to it.intents!!.map { intent -> intent.toUri(0) } })
            assertTrue(manager.dynamicShortcuts.all { it.activity == entry })

            // Exercise the very handler used by Flutter, with the real host, aliases and shortcuts.
            lateinit var plugin: LauncherIconPlugin
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync {
                // Bind the production plugin without starting Dart's recent-conversation publisher.
                val engine = FlutterEngine(context, null, false).also { iconEngine = it }
                engine.plugins.add(LauncherIconPlugin())
                plugin = engine.plugins.get(LauncherIconPlugin::class.java) as LauncherIconPlugin
            }
            fun invoke(method: String, id: String? = null): Map<*, *> {
                val finished = CountDownLatch(1)
                var response: Map<*, *>? = null
                var failure: String? = null
                instrumentation.runOnMainSync {
                    plugin.onMethodCall(MethodCall(method, mapOf("id" to id)), object : MethodChannel.Result {
                        override fun success(result: Any?) { response = result as? Map<*, *>; finished.countDown() }
                        override fun error(code: String, message: String?, details: Any?) { failure = code; finished.countDown() }
                        override fun notImplemented() { failure = "notImplemented"; finished.countDown() }
                    })
                }
                assertTrue("Icon handler did not respond", finished.await(15, TimeUnit.SECONDS))
                assertNull("Icon handler failed", failure)
                return requireNotNull(response)
            }
            assertTrue(LauncherIconHelp.changeIcon("launcher1"))
            assertEquals(true, invoke("state")["hostIcon"])
            assertNull(invoke("state")["current"])
            for (variant in listOf("mist", "night", "frost", "ink")) {
                val state = invoke("set", variant)
                assertEquals(variant, state["current"])
                assertEquals(false, state["hostIcon"])
                assertEquals(variant, LauncherIconHelp.launcherIconId())
                assertTrue(LauncherIconHelp.launcherIconResource() != 0)
                val active = requireNotNull(SharedShortcuts.entry(context))
                assertTrue(active.className.endsWith("LauncherDsh${variant.replaceFirstChar { it.uppercaseChar() }}"))
                // ActivityInfo.enabled with MATCH_DISABLED_COMPONENTS reports the manifest default.
                // Resolve the launcher intent to check the effective component overrides instead.
                @Suppress("DEPRECATION")
                val enabled = context.packageManager.queryIntentActivities(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName), 0
                ).map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
                assertEquals(listOf(active), enabled)
                assertEquals(beforeSwitch, manager.dynamicShortcuts.associate { it.id to it.intents!!.map { intent -> intent.toUri(0) } })
                assertTrue(manager.dynamicShortcuts.all { it.activity == active })
                ShortCuts.buildShortCuts(context)
                assertTrue(manager.dynamicShortcuts.all { it.activity == active })
                // Native settings and Flutter both observe the same current entry.
                assertEquals(variant, invoke("state")["current"])
            }
            // Simulate a process exit after enabling another entry but before withdrawing ink.
            val interrupted = launchers.first { it.className.endsWith("Launcher1") }
            context.packageManager.setComponentEnabledSetting(interrupted, PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP)
            LauncherIconHelp.recoverIcon()
            assertEquals("ink", LauncherIconHelp.launcherIconId())
            assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                context.packageManager.getComponentEnabledSetting(interrupted))
            assertTrue(manager.dynamicShortcuts.all { it.activity == SharedShortcuts.entry(context) })
            assertTrue(LauncherIconHelp.changeIcon(entry.className.substringAfterLast('.')))
            assertEquals(entry, SharedShortcuts.entry(context))
            assertTrue(manager.dynamicShortcuts.all { it.activity == entry })

            assertTrue(SharedShortcuts.publishConversations(context, emptyList()))
            assertEquals(readingIds, manager.dynamicShortcuts.map { it.id }.toSet().intersect(readingIds))
            assertFalse(manager.dynamicShortcuts.any { it.id.startsWith(prefix) })
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { iconEngine?.destroy() }
            // Enable the original entry and migrate before restoring disabled components.
            context.packageManager.setComponentEnabledSetting(entry, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            assertTrue(SharedShortcuts.rebind(context, entry))
            componentStates.forEach { (component, state) ->
                context.packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
            LauncherIconHelp.syncPreference()
            // Restore real recent conversations and reading entries, including after assertions.
            assertTrue(SharedShortcuts.publishConversations(context, original))
            ShortCuts.buildShortCuts(context)
        }
    }
}
