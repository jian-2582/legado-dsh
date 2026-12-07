package io.github.ccch1mneyyy.dsh_app.shortcuts

import android.content.ComponentName
import android.content.Context
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager

/** Reading and DSH share one package's shortcut quota, including when either starts first. */
object SharedShortcuts {
    interface Host {
        fun launcherEntry(): ComponentName
    }

    private val readingIds = setOf("lastRead", "readAloud", "bookshelf")

    /** Resolve the enabled reading entry for this build's actual applicationId. */
    fun entry(context: Context): ComponentName? =
        (context.applicationContext as? Host)?.launcherEntry()
            ?: context.packageManager.getLaunchIntentForPackage(context.packageName)?.component

    @Synchronized
    fun publishReading(context: Context, shortcuts: List<ShortcutInfo>): Boolean {
        require(shortcuts.all { it.id in readingIds })
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        val entry = entry(context) ?: return false
        val current = manager.dynamicShortcuts
        val unrelated = current.count { it.activity == entry && it.id !in readingIds && !isConversation(it) }
        val available = (manager.maxShortcutCountPerActivity - staticCount(manager, entry) - unrelated).coerceAtLeast(0)
        val desired = shortcuts.take(available)
        val conversations = current.filter { it.activity == entry && isConversation(it) }.sortedBy { it.rank }
        val stale = conversations.drop((available - desired.size).coerceAtLeast(0)).map { it.id } +
            current.filter { it.id in readingIds && it.id !in desired.map { item -> item.id } }.map { it.id }
        if (stale.isNotEmpty()) manager.removeDynamicShortcuts(stale)
        return desired.isEmpty() || manager.addDynamicShortcuts(desired)
    }

    @Synchronized
    fun publishConversations(context: Context, shortcuts: List<ShortcutInfo>): Boolean {
        require(shortcuts.all(::isConversation))
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        val entry = entry(context) ?: return false
        val current = manager.dynamicShortcuts
        val unrelated = current.count { it.activity == entry && it.id !in readingIds && !isConversation(it) }
        // Reserve the reading entries even if its provider has not published them yet.
        val available = (manager.maxShortcutCountPerActivity - staticCount(manager, entry) - unrelated - readingIds.size)
            .coerceIn(0, ShortcutsPlugin.MAX_RECENT)
        val desired = shortcuts.take(available)
        val ids = desired.map { it.id }.toSet()
        val stale = current.filter { isConversation(it) && it.id !in ids }.map { it.id }
        if (stale.isNotEmpty()) manager.removeDynamicShortcuts(stale)
        return desired.isEmpty() || manager.addDynamicShortcuts(desired)
    }

    /** Move dynamic and pinned entries before disabling their old launcher activity. */
    @Synchronized
    fun rebind(context: Context, entry: ComponentName): Boolean {
        require(entry.packageName == context.packageName)
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
        val shortcuts = (manager.dynamicShortcuts + manager.pinnedShortcuts)
            .distinctBy { it.id }
            .filter { it.activity != entry && (it.id in readingIds || isConversation(it)) }
            .map { ShortcutInfo.Builder(context, it.id).setActivity(entry).build() }
        // updateShortcuts leaves the stored icon, intent stack and labels untouched.
        return shortcuts.isEmpty() || manager.updateShortcuts(shortcuts)
    }

    private fun isConversation(shortcut: ShortcutInfo) = shortcut.id.startsWith(ShortcutsPlugin.RECENT_PREFIX)

    private fun staticCount(manager: ShortcutManager, entry: ComponentName) =
        manager.manifestShortcuts.count { it.activity == entry }
}
