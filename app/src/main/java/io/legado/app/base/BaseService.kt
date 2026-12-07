package io.legado.app.base

import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.annotation.CallSuper
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.lib.permission.Permissions
import io.legado.app.lib.permission.PermissionsCompat
import io.legado.app.utils.LogUtils
import io.legado.app.utils.isForegroundServiceStartDenied
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import android.provider.Settings
import androidx.annotation.RequiresApi

abstract class BaseService : LifecycleService() {

    companion object {
        private val permissionRationaleGate = PermissionRationaleGate()
    }

    private val simpleName = this::class.simpleName.toString()
    private var isForeground = false

    fun <T> execute(
        scope: CoroutineScope = lifecycleScope,
        context: CoroutineContext = Dispatchers.IO,
        start: CoroutineStart = CoroutineStart.DEFAULT,
        executeContext: CoroutineContext = Dispatchers.Main,
        semaphore: Semaphore? = null,
        block: suspend CoroutineScope.() -> T
    ) = Coroutine.async(scope, context, start, executeContext, semaphore, block)

    @CallSuper
    override fun onCreate() {
        super.onCreate()
        LifecycleHelp.onServiceCreate(this)
        checkPermission()
    }

    @CallSuper
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LogUtils.d(simpleName) {
            "onStartCommand $intent ${intent?.toUri(0)}"
        }
        if (!isForeground) {
            if (!tryStartForegroundNotification()) {
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            isForeground = true
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /**
     * 从最近任务里划掉应用时是否要一起结束本服务。
     *
     * 默认 true（阅读、朗读等随界面走的服务应当停）。
     * 长驻服务（如 MCP：AI 在后台连它）必须改成 false，否则用户划一下
     * 应用，端口就没了，AI 侧表现为"工具忽然消失"，只能重开应用——这正是
     * MCP 经常断线的第一个原因。
     */
    protected open val stopOnTaskRemoved: Boolean = true

    @CallSuper
    override fun onTaskRemoved(rootIntent: Intent?) {
        LogUtils.d(simpleName, "onTaskRemoved stopOnTaskRemoved=$stopOnTaskRemoved")
        super.onTaskRemoved(rootIntent)
        if (stopOnTaskRemoved) stopSelf()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    @CallSuper
    override fun onDestroy() {
        super.onDestroy()
        LifecycleHelp.onServiceDestroy(this)
    }

    @CallSuper
    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        LogUtils.d(simpleName, "onTimeout startId:$startId fgsType:$fgsType")
        stopSelf()
    }

    /**
     * 开启前台服务并发送通知
     */
    open fun startForegroundNotification() {

    }

    /** Automatically restored transports must not open permission UI over another feature. */
    protected open val permissionRationaleAllowed: Boolean = true

    /**
     * 检测通知权限和后台权限，同一进程内仅首次检查显示权限理由。
     */
    private fun checkPermission() {
        val showRationale = permissionRationaleGate.acquire(permissionRationaleAllowed)
        PermissionsCompat.Builder()
            .addPermissions(Permissions.POST_NOTIFICATIONS)
            .apply {
                if (showRationale) {
                    rationale(R.string.notification_permission_rationale)
                }
            }
            .onGranted {
                if (lifecycleScope.isActive && !isForeground) {
                    if (tryStartForegroundNotification()) {
                        isForeground = true
                    } else {
                        stopSelf()
                    }
                }
            }
            .request()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PermissionsCompat.Builder()
                .addPermissions(Permissions.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .apply {
                    if (showRationale) {
                        rationale(R.string.ignore_battery_permission_rationale)
                    }
                }
                .request()
        }
    }

    private fun tryStartForegroundNotification(): Boolean {
        return runCatching {
            startForegroundNotification()
        }.fold(
            onSuccess = { true },
            onFailure = { error ->
                if (!error.isForegroundServiceStartDenied()) throw error
                LogUtils.e(
                    simpleName,
                    "Foreground notification start denied: ${error.localizedMessage}"
                )
                false
            }
        )
    }

    /**
     * 检测悬浮窗权限
     */
    fun checkFloatPermission() {
        PermissionsCompat.Builder()
            .addPermissions(Permissions.SYSTEM_ALERT_WINDOW)
            .rationale(R.string.float_permission_rationale)
            .request()
    }
}

internal class PermissionRationaleGate {
    private val acquired = AtomicBoolean(false)

    fun acquire(allowPrompt: Boolean = true): Boolean = allowPrompt && acquired.compareAndSet(false, true)
}
