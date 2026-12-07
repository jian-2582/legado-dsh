package io.legado.app.help

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import io.legado.app.base.BaseService
import io.legado.app.constant.PreferKey
import io.legado.app.service.McpService
import io.legado.app.service.WebService
import io.legado.app.utils.LogUtils
import io.legado.app.utils.getPrefBoolean
import java.lang.ref.WeakReference

/**
 * Activity管理器,管理项目中Activity的状态
 */
@Suppress("unused")
object LifecycleHelp : Application.ActivityLifecycleCallbacks {

    private const val TAG = "LifecycleHelp"

    private val activities: MutableList<WeakReference<Activity>> = arrayListOf()
    private val resumedActivities: MutableList<WeakReference<Activity>> = arrayListOf()
    private val services: MutableList<WeakReference<BaseService>> = arrayListOf()
    private var appFinishedListener: (() -> Unit)? = null
    private var localServicesRestored = false

    /**
     * 手动触发一次本地服务自愈。
     *
     * 为什么要单独暴露：`restoreLocalServices` 原来只在"首次有 Activity 恢复"
     * 时跑一次（`localServicesRestored` 一次性开关）。而 MCP 这种长驻服务
     * 会在进程被系统回收后重建，那时没有新的 Activity 生命周期事件，
     * 自愈逻辑就不会再跑，端口再也不回来 —— 表现为"必须重新打开应用"。
     *
     * 调用方：McpService 在意外销毁时、Application 在前台无常驻服务时。
     * 内部仍带节流，避免短时间内反复拉起。
     */
    fun ensureLocalServices(context: Context) {
        val appContext = context.applicationContext
        if (!appContext.getPrefBoolean(PreferKey.mcpService)) return
        // 只认真实端口：isRun 在服务实例还在、端口没起时会假活（与 WebService 同源）。
        if (McpService.isServing()) return
        val now = System.currentTimeMillis()
        if (now - lastEnsureAt < ENSURE_THROTTLE_MS) return
        lastEnsureAt = now
        runCatching { McpService.start(appContext) }
            .onFailure { LogUtils.d(TAG, "ensureLocalServices 拉起 MCP 失败: ${it.message}") }
    }

    private const val ENSURE_THROTTLE_MS = 3_000L
    private var lastEnsureAt = 0L

    fun activitySize(): Int {
        return activities.size
    }

    /**
     * 判断指定Activity是否存在
     */
    fun isExistActivity(activityClass: Class<*>): Boolean {
        activities.forEach { item ->
            if (item.get()?.javaClass == activityClass) {
                return true
            }
        }
        return false
    }

    /**
     * 关闭指定 activity(class)
     */
    fun finishActivity(vararg activityClasses: Class<*>) {
        val waitFinish = ArrayList<WeakReference<Activity>>()
        for (temp in activities) {
            for (activityClass in activityClasses) {
                if (temp.get()?.javaClass == activityClass) {
                    waitFinish.add(temp)
                    break
                }
            }
        }
        waitFinish.forEach {
            it.get()?.finish()
        }
    }

    @MainThread
    fun recreateActivities() {
        activities.mapNotNull { it.get() }
            .filterNot { it.isFinishing || it.isDestroyed }
            .forEach(Activity::recreate)
    }

    fun setOnAppFinishedListener(appFinishedListener: (() -> Unit)) {
        this.appFinishedListener = appFinishedListener
    }

    @Synchronized
    fun getTopActivity(): Activity? {
        resumedActivities.removeAll {
            val resumedActivity = it.get()
            resumedActivity == null || resumedActivity.isFinishing || resumedActivity.isDestroyed
        }
        return resumedActivities.lastOrNull()?.get()
    }

    /**
     * 找**仍然存活**的某个 Activity，允许它已 paused / stopped。
     *
     * 为什么需要它：读者从阅读页点进 AI 界面时，阅读页会 onPause 并被
     * [getTopActivity] 从 resumed 栈里剔除，于是「栈顶」变成了 AI 界面。
     * 但阅读页并没有销毁，它的 View 树、页面内容都还在内存里，
     * 完全可以据此取排版度量、截出「离开时最后一帧」。
     * 截图这类能力必须能拿到它，否则一进 AI 界面就失效。
     */
    @Synchronized
    fun findActivity(activityClass: Class<out Activity>): Activity? {
        activities.removeAll {
            val activity = it.get()
            activity == null || activity.isFinishing || activity.isDestroyed
        }
        return activities.lastOrNull { it.get()?.javaClass == activityClass }?.get()
    }

    @Synchronized
    override fun onActivityPaused(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onPause")
        resumedActivities.removeAll { it.get() == null || it.get() === activity }
    }

    @Synchronized
    override fun onActivityResumed(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onResume")
        resumedActivities.removeAll { it.get() == null || it.get() === activity }
        resumedActivities.add(WeakReference(activity))
        LauncherIconHelp.onActivityChanged()
        if (!localServicesRestored) {
            localServicesRestored = true
            // 等 Activity 真正进入前台再启动服务：Android 8+ 禁止后台应用直接 startService。
            Handler(Looper.getMainLooper()).post {
                restoreLocalServices(activity.applicationContext)
            }
        }
    }

    /**
     * 进程重启后按用户偏好自动恢复本机的 Web / MCP 服务。
     * 偏好代表「用户要不要这个服务」，只在本次进程生命周期里跑一次；
     * 用户当次手动关掉服务后不会被反复拉起。
     */
    private fun restoreLocalServices(context: Context) {
        // 判断只看真实端口：WebService.isRun 在 MIUI 重建 Service 时会「假活」，
        // 拿它判断就会让服务永远起不来（v22b D1）。
        if (context.getPrefBoolean(PreferKey.webService)
            && !WebService.isServing(context)
        ) {
            WebService.restart(context)
        }
        if (context.getPrefBoolean(PreferKey.mcpService) && !McpService.isServing()) {
            runCatching { McpService.start(context) }
                .onFailure { LogUtils.d(TAG, "自动恢复 MCP 服务失败: ${it.message}") }
        }
    }

    override fun onActivityStarted(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onStart")
    }

    @Synchronized
    override fun onActivityDestroyed(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onDestroy")
        LauncherIconHelp.onActivityChanged()
        resumedActivities.removeAll { it.get() == null || it.get() === activity }
        for (temp in activities) {
            if (temp.get() != null && temp.get() === activity) {
                activities.remove(temp)
                if (services.isEmpty() && activities.isEmpty()) {
                    onAppFinished()
                }
                break
            }
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
        LogUtils.d(TAG, "${activity::class.simpleName} onSaveInstanceState")
    }

    override fun onActivityStopped(activity: Activity) {
        LogUtils.d(TAG, "${activity::class.simpleName} onStop")
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        LogUtils.d(TAG, "${activity::class.simpleName} onCreate")
        activities.add(WeakReference(activity))
    }

    @Synchronized
    fun onServiceCreate(service: BaseService) {
        LogUtils.d(TAG, "${service::class.simpleName} onCreate")
        services.add(WeakReference(service))
    }

    @Synchronized
    fun onServiceDestroy(service: BaseService) {
        LogUtils.d(TAG, "${service::class.simpleName} onDestroy")
        for (temp in services) {
            if (temp.get() != null && temp.get() === service) {
                services.remove(temp)
                if (services.isEmpty() && activities.isEmpty()) {
                    onAppFinished()
                }
                break
            }
        }
    }

    private fun onAppFinished() {
        appFinishedListener?.invoke()
    }
}
