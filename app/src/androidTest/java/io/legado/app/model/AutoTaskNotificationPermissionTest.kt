package io.legado.app.model

import android.Manifest
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AutoTaskNotificationPermissionTest {
    @Test
    fun deniedPermissionSkipsNotificationWithoutFailingAutomaticTask() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        val existing = manager.activeNotifications.map { it.id }.toSet()
        val explicitId = (0 until 10_000).first {
            AutoTaskProtocol.taskNotificationId(it, "") !in existing
        }
        val notificationId = AutoTaskProtocol.taskNotificationId(explicitId, "")
        var permissionChecks = 0
        val denied = object : ContextWrapper(context) {
            override fun checkPermission(permission: String, pid: Int, uid: Int): Int {
                if (permission == Manifest.permission.POST_NOTIFICATIONS) {
                    permissionChecks++
                    return PackageManager.PERMISSION_DENIED
                }
                return super.checkPermission(permission, pid, uid)
            }
        }
        try {
            val summary = runBlocking {
                AutoTaskProtocol.handle(
                    mapOf("type" to "notify", "id" to explicitId,
                        "title" to "Permission regression", "content" to "Must be skipped"),
                    denied,
                    taskName = "Notification permission regression"
                )
            }
            assertEquals("Notification skipped: Permission regression", summary)
            assertTrue("The explicit permission check must run", permissionChecks > 0)
            assertFalse(manager.activeNotifications.any { it.id == notificationId })
        } finally {
            // This ID was unused before the test; remove a notification if a regression posted it.
            manager.cancel(notificationId)
        }
    }
}
