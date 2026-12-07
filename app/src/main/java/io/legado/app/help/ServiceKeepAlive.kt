package io.legado.app.help

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import io.legado.app.utils.LogUtils

/**
 * 最近任务被划掉后的一次性「补一脚」。
 *
 * 为什么需要：MIUI / ColorOS 会把 START_STICKY 的重启压住（实测划卡后
 * restartCount=1、重启时间过期 30 秒仍不补启），前台服务通知也挡不住。
 * AlarmManager 的 PendingIntent 由系统持有，进程被杀后依然能触发，
 * 是这类 OEM 上唯一还能指望的后台重启途径。
 *
 * 边界（别把它当保活黑科技）：
 * - 只用非精确 `set()`，不申请 SCHEDULE_EXACT_ALARM / USE_EXACT_ALARM；
 * - Android 12+ 从后台启动前台服务仍可能被系统拒绝，那时这两脚会落空，
 *   真正兜底的是 App 回前台时按真实端口（`WebService.isServing()`）做的自愈；
 * - 用户主动关服务 [cancel] 必须被调用，否则会把用户关掉的东西又拉起来。
 */
object ServiceKeepAlive {

    private const val TAG = "ServiceKeepAlive"
    private const val DELAY_NEAR_MS = 2_000L
    private const val DELAY_FAR_MS = 10_000L

    /** 近档 + 远档各一脚：近档抢速度，远档防近档被 Doze 推迟。 */
    fun schedule(context: Context, service: Class<*>, action: String, seed: Int) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        listOf(DELAY_NEAR_MS to seed, DELAY_FAR_MS to seed + 1).forEach { (delay, requestCode) ->
            runCatching {
                manager.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + delay,
                    pendingIntent(context, service, action, requestCode)
                )
            }.onFailure {
                LogUtils.d(TAG, "schedule 失败(${service.simpleName}/$requestCode): ${it.message}")
            }
        }
    }

    fun cancel(context: Context, service: Class<*>, action: String, seed: Int) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        listOf(seed, seed + 1).forEach { requestCode ->
            runCatching {
                manager.cancel(pendingIntent(context, service, action, requestCode))
            }.onFailure {
                LogUtils.d(TAG, "cancel 失败(${service.simpleName}/$requestCode): ${it.message}")
            }
        }
    }

    private fun pendingIntent(
        context: Context,
        service: Class<*>,
        action: String,
        requestCode: Int
    ): PendingIntent {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getService(
            context,
            requestCode,
            Intent(context, service).setAction(action),
            flags
        )
    }
}
