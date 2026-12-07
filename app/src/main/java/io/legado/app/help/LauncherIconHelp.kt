package io.legado.app.help

import android.app.ActivityManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.util.Log
import io.github.ccch1mneyyy.dsh_app.icons.LauncherIconPlugin
import io.github.ccch1mneyyy.dsh_app.shortcuts.SharedShortcuts
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.utils.getPrefString
import io.legado.app.utils.putPrefString
import io.legado.app.utils.toastOnUi
import splitties.init.appCtx
import io.github.ccch1mneyyy.dsh_app.R as DshR

/** One launcher transaction for reading settings, DSH settings and their shared shortcuts. */
object LauncherIconHelp : LauncherIconPlugin.Host {
    private data class Entry(val id: String, val name: String, val resource: Int, val preference: String = id) {
        val component get() = ComponentName(appCtx, "io.legado.app.ui.welcome.$name")
    }

    private val entries = listOf(
        Entry("ic_launcher", "WelcomeActivity", R.mipmap.ic_launcher),
        Entry("launcher1", "Launcher1", R.mipmap.launcher1),
        Entry("launcher2", "Launcher2", R.mipmap.launcher2),
        Entry("launcher3", "Launcher3", R.mipmap.launcher3),
        Entry("launcher4", "Launcher4", R.mipmap.launcher4),
        Entry("launcher5", "Launcher5", R.mipmap.launcher5),
        Entry("launcher6", "Launcher6", R.mipmap.launcher6),
        Entry("mist", "LauncherDshMist", DshR.mipmap.dsh_ic_launcher, "dsh_ic_launcher"),
        Entry("night", "LauncherDshNight", DshR.mipmap.ic_launcher_night, "ic_launcher_night"),
        Entry("frost", "LauncherDshFrost", DshR.mipmap.ic_launcher_frost, "ic_launcher_frost"),
        Entry("ink", "LauncherDshInk", DshR.mipmap.ic_launcher_ink, "ic_launcher_ink"),
    )

    private fun isEnabled(entry: Entry): Boolean = when (appCtx.packageManager.getComponentEnabledSetting(entry.component)) {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> entry == entries.first()
        else -> false
    }

    private fun current(): Entry = synchronized(SharedShortcuts) {
        val saved = appCtx.getPrefString(PreferKey.launcherIcon)
        entries.firstOrNull { it.preference == saved && isEnabled(it) }
            ?: entries.firstOrNull(::isEnabled)
            ?: error("No registered launcher entry is enabled")
    }

    // Explicitly disabling a manifest-enabled entry destroys every task opened through it.
    // Keep it until those tasks finish; the saved choice still owns new shortcuts and DSH state.
    private fun defaultEntryInUse(): Boolean = try {
        val original = entries.first().component
        appCtx.getSystemService(ActivityManager::class.java)?.appTasks?.any {
            val info = it.taskInfo
            info.numActivities > 0 && (info.baseIntent.component == original || info.baseActivity == original)
        } ?: true
    } catch (failure: Exception) {
        Log.w("LauncherIconHelp", "Could not inspect launcher tasks", failure)
        true
    }

    override fun launcherEntry(): ComponentName = current().component

    fun onActivityChanged() {
        Coroutine.async {
            runCatching { recoverIcon() }.onFailure { Log.w("LauncherIconHelp", "Launcher recovery failed", it) }
        }
    }

    override fun launcherIconId(): String = current().id
    override fun launcherIconResource(): Int = current().resource
    override fun launcherComponents(): List<ComponentName> = entries.map { it.component }
    override fun setLauncherIcon(id: String): Boolean = changeIcon(id)

    /** Also repairs a stale preference after component-state restoration or a DSH-side change. */
    fun syncPreference(): Unit = synchronized(SharedShortcuts) {
        val value = current().preference
        if (appCtx.getPrefString(PreferKey.launcherIcon) != value) {
            appCtx.putPrefString(PreferKey.launcherIcon, value)
        }
    }

    /** Recover a process exit between enabling the new entry and withdrawing the old one. */
    fun recoverIcon() {
        synchronized(SharedShortcuts) {
            val pm = appCtx.packageManager
            val enabled = entries.filter(::isEnabled)
            if (enabled.isEmpty()) {
                val target = entries.firstOrNull { it.preference == appCtx.getPrefString(PreferKey.launcherIcon) }
                    ?: entries.first()
                pm.setComponentEnabledSetting(target.component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP)
                syncPreference()
                return
            }
            val selected = current()
            if (enabled.size > 1 && enabled.any { it != selected && (it != entries.first() || !defaultEntryInUse()) }) {
                changeIcon(selected.id, notifyFailure = false)
            } else {
                syncPreference()
            }
        }
    }

    fun changeIcon(icon: String?, notifyFailure: Boolean = true): Boolean {
        val target = entries.firstOrNull {
            it.id.equals(icon, true) || it.name.equals(icon, true) || it.preference.equals(icon, true)
        } ?: return false
        val pm = appCtx.packageManager
        val succeeded = synchronized(SharedShortcuts) {
            val previous = current()
            val states = entries.associate { it.component to pm.getComponentEnabledSetting(it.component) }
            try {
                pm.setComponentEnabledSetting(target.component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP)
                check(SharedShortcuts.rebind(appCtx, target.component)) { "Shortcut migration failed" }
                val protectDefault = target != entries.first() && defaultEntryInUse()
                entries.filter { it != target && !(it == entries.first() && protectDefault) }.forEach {
                    // Non-default entries are disabled in the manifest; DEFAULT preserves their tasks.
                    val state = if (it == entries.first()) PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                        else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    pm.setComponentEnabledSetting(it.component, state, PackageManager.DONT_KILL_APP)
                }
                appCtx.putPrefString(PreferKey.launcherIcon, target.preference)
                true
            } catch (failure: Exception) {
                // Restore the old entry and shortcuts before withdrawing the new entry.
                runCatching {
                    pm.setComponentEnabledSetting(previous.component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP)
                    check(SharedShortcuts.rebind(appCtx, previous.component))
                    states.forEach { (component, state) ->
                        pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                    }
                }.exceptionOrNull()?.let(failure::addSuppressed)
                Log.w("LauncherIconHelp", "Launcher switch failed", failure)
                false
            }
        }
        syncPreference()
        if (!succeeded && notifyFailure) appCtx.toastOnUi(R.string.change_icon_error)
        return succeeded
    }
}
