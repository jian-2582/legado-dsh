package io.legado.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StrictMode
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.constant.PreferKey
import io.legado.app.help.ServiceKeepAlive
import io.legado.app.receiver.NetworkChangedListener
import io.legado.app.utils.LogUtils
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.applyPromotedProgress
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.postEvent
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.sendToClip
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.startForegroundServiceCompat
import io.legado.app.utils.startService
import io.legado.app.utils.stopService
import io.legado.app.utils.toastOnUi
import io.legado.app.web.HttpServer
import io.legado.app.web.WebSocketServer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import splitties.init.appCtx
import splitties.systemservices.powerManager
import splitties.systemservices.wifiManager
import splitties.systemservices.notificationManager
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

class WebService : BaseService() {

    /**
     * 开启 Web 皮后，1122 就是整个前台的唯一数据源。用户从最近任务划掉应用时
     * 若跟着停，回来就是整屏白；故与 McpService 对齐，长驻不随界面走。
     */
    override val stopOnTaskRemoved: Boolean = false

    companion object {
        private const val TERMINAL_NOTIFICATION_DURATION = 4_500L

        /** 强制重建 HTTP 端口，与「Service 组件是否还在」无关。 */
        const val ACTION_RESTART = "restartWebService"
        const val KEEP_ALIVE_SEED = 7101

        /**
         * 只代表「Service 组件还在」，**不代表 1122 能连**。
         * MIUI 划卡后重建 Service 时可能只走 onCreate（把这里置 true）、
         * 不送 onStartCommand，端口根本没起；谁再拿它判断「要不要拉起」，
         * 谁就会把界面永远卡在兜底页。判断一律用 [isServing]。
         */
        @Volatile
        var isRun = false
        var hostAddress = ""

        fun portOf(context: Context): Int {
            val value = context.getPrefInt(PreferKey.webPort, 1122)
            return if (value in 1024..65530) value else 1122
        }

        /**
         * 真实 TCP 探活：本地回环连得上才算后端活着，不读任何静态标志。
         *
         * 本方法会被设置页 / 磁贴等**主线程**调用，而 Android 的 StrictMode 默认禁止
         * 主线程网络：`Socket.connect` 会抛 NetworkOnMainThreadException，被
         * runCatching 吞掉后表现成「永远没在跑」。本地回环 250 ms，临时放行、用完还原。
         */
        fun isServing(context: Context): Boolean = runCatching {
            val oldPolicy = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder(oldPolicy).permitNetwork().build()
            )
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", portOf(context)), 250)
                    true
                }
            } finally {
                StrictMode.setThreadPolicy(oldPolicy)
            }
        }.getOrDefault(false)

        /**
         * 无条件重建端口：带 action 的 startService 一定走 onStartCommand，
         * 即使 Service 实例已经存在、isRun 还是 true。调用点都在前台。
         */
        fun restart(context: Context) {
            runCatching { context.startService<WebService> { action = ACTION_RESTART } }
                .onFailure { LogUtils.d("WebService", "restart 失败: ${it.message}") }
        }

        fun start(context: Context) {
            restart(context)
        }

        fun startForeground(context: Context) {
            val intent = Intent(context, WebService::class.java)
            context.startForegroundServiceCompat(intent)
        }

        fun stop(context: Context) {
            if (isRun) {
                context.startService<WebService> {
                    action = IntentAction.stop
                }
            } else {
                context.stopService<WebService>()
            }
        }

        fun serve() {
            appCtx.startService<WebService> {
                action = "serve"
            }
        }
    }

    private val useWakeLock = appCtx.getPrefBoolean(PreferKey.webServiceWakeLock, false)
    private val wakeLock: PowerManager.WakeLock by lazy {
        powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "legado:WebService")
            .apply {
                setReferenceCounted(false)
            }
    }
    private val wifiLock by lazy {
        @Suppress("DEPRECATION")
        wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "legado:WebService")
            ?.apply {
                setReferenceCounted(false)
            }
    }
    private var httpServer: HttpServer? = null
    private var webSocketServer: WebSocketServer? = null
    private var notificationList = mutableListOf(appCtx.getString(R.string.service_starting))
    @Volatile
    private var stopping = false
    private var terminalStopJob: Job? = null
    @Volatile
    private var destroyed = false
    private var selfHealAttempts = 0
    private val networkChangedListener by lazy {
        NetworkChangedListener(this)
    }

    /**
     * 系统重建 Service 却不送 onStartCommand 时的最后一道保险。
     * 只看 onCreate 里那个 isRun=true 会让端口永久哑掉（D1 的根因）。
     * 最多补两次，避免「端口被别的进程占住 → upWebServer 失败 → stopSelf
     * → 再重建 → 再失败」的循环。
     */
    private val selfHealRunnable = Runnable {
        if (destroyed || stopping) return@Runnable
        if (isServing(this)) return@Runnable
        if (selfHealAttempts >= 2) return@Runnable
        selfHealAttempts++
        upWebServer()
    }

    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        stopping = false
        if (useWakeLock) {
            wakeLock.acquire()
            wifiLock?.acquire()
        }
        isRun = true
        upTile(true)
        networkChangedListener.register()
        networkChangedListener.onNetworkChanged = {
            if (!stopping) {
                val addressList = NetworkUtils.getLocalIPAddress()
                notificationList.clear()
                if (addressList.any()) {
                    notificationList.addAll(addressList.map { address ->
                        getString(
                            R.string.http_ip,
                            address.hostAddress,
                            getPort()
                        )
                    })
                    hostAddress = notificationList.first()
                } else {
                    hostAddress = getString(R.string.network_connection_unavailable)
                    notificationList.add(hostAddress)
                }
                startForegroundNotification()
                postEvent(EventBus.WEB_SERVICE, hostAddress)
            }
        }
        destroyed = false
        selfHealAttempts = 0
        // 延后一点，让紧随其后的 onStartCommand 先起端口；真没起再补。
        Handler(Looper.getMainLooper()).postDelayed(selfHealRunnable, 800L)
    }

    @SuppressLint("WakelockTimeout")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IntentAction.stop -> stopServiceWithNotification()
            "copyHostAddress" -> sendToClip(hostAddress)
            "serve" -> if (useWakeLock) {
                wakeLock.acquire()
                wifiLock?.acquire()
            }

            // ACTION_RESTART 与普通 start（含 null action）都落到这里：
            // 一律重建端口，不做「isRun 为 true 就跳过」的静态短路。
            else -> {
                terminalStopJob?.cancel()
                terminalStopJob = null
                stopping = false
                // 重建前先置 false：中途失败时不会留下「假活」标志。
                isRun = false
                upWebServer()
            }
        }
        val started = super.onStartCommand(intent, flags, startId)
        // 与 McpService 对齐：进程被系统回收后自动重建；前台通知起不来时原样透传。
        if (started == START_NOT_STICKY) return started
        return START_STICKY
    }

    /**
     * 划掉最近任务：MIUI / ColorOS 会压住 START_STICKY 的重启，这里补两脚 Alarm。
     * 只在用户明确开了 Web 服务时补（1122 是 DSH 的数据通道），没开一律不打扰。
     * 用户主动关服务时 [stopServiceWithNotification] 会把这两脚撤掉。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (stopping) return
        if (!getPrefBoolean(PreferKey.webService)) return
        ServiceKeepAlive.schedule(this, WebService::class.java, ACTION_RESTART, KEEP_ALIVE_SEED)
    }

    override fun onDestroy() {
        destroyed = true
        Handler(Looper.getMainLooper()).removeCallbacks(selfHealRunnable)
        terminalStopJob?.cancel()
        terminalStopJob = null
        stopping = true
        super.onDestroy()
        if (useWakeLock) {
            wakeLock.release()
            wifiLock?.release()
        }
        networkChangedListener.unRegister()
        isRun = false
        stopServers()
        hostAddress = ""
        postEvent(EventBus.WEB_SERVICE, "")
        upTile(false)
    }

    private fun stopServiceWithNotification() {
        if (stopping) return
        stopping = true
        // 用户主动关：先把划卡兜底的两脚撤掉，否则 2/10 秒后又被拉起来。
        ServiceKeepAlive.cancel(this, WebService::class.java, ACTION_RESTART, KEEP_ALIVE_SEED)
        stopServers()
        isRun = false
        hostAddress = ""
        postEvent(EventBus.WEB_SERVICE, "")
        upTile(false)
        val (builder, promoted) = createNotification(terminal = true)
        if (!promoted) {
            stopSelf()
            return
        }
        startForeground(NotificationId.WebService, builder.build())
        terminalStopJob?.cancel()
        terminalStopJob = lifecycleScope.launch {
            delay(TERMINAL_NOTIFICATION_DURATION)
            notificationManager.cancel(NotificationId.WebService)
            stopSelf()
        }
    }

    private fun stopServers() {
        if (httpServer?.isAlive == true) {
            httpServer?.stop()
        }
        if (webSocketServer?.isAlive == true) {
            webSocketServer?.stop()
        }
        httpServer = null
        webSocketServer = null
    }

    private fun upWebServer() {
        if (stopping) return
        // 幂等：onCreate 自检与 onStartCommand 可能先后都调到这里，
        // 端口已正常在听且两个 server 都活着就直接返回，别把连接掐断重来。
        if (isServing(this) && httpServer?.isAlive == true && webSocketServer?.isAlive == true) {
            return
        }
        stopServers()
        val addressList = NetworkUtils.getLocalIPAddress()
        if (addressList.any()) {
            val port = getPort()
            httpServer = HttpServer(port)
            webSocketServer = WebSocketServer(port + 1)
            try {
                httpServer?.start()
                webSocketServer?.start(1000 * 30) // 通信超时设置
                notificationList.clear()
                notificationList.addAll(addressList.map { address ->
                    getString(
                        R.string.http_ip,
                        address.hostAddress,
                        getPort()
                    )
                })
                hostAddress = notificationList.first()
                isRun = true
                postEvent(EventBus.WEB_SERVICE, hostAddress)
                startForegroundNotification()
            } catch (e: IOException) {
                isRun = false
                toastOnUi(e.localizedMessage ?: "")
                e.printOnDebug()
                stopSelf()
            }
        } else {
            isRun = false
            toastOnUi("web service cant start, no ip address")
            stopSelf()
        }
    }

    private fun getPort(): Int {
        var port = getPrefInt(PreferKey.webPort, 1122)
        if (port !in 1024..65530) {
            port = 1122
        }
        return port
    }

    /**
     * 更新通知
     */
    override fun startForegroundNotification() {
        val (builder, _) = createNotification(terminal = stopping)
        startForeground(NotificationId.WebService, builder.build())
    }

    private fun createNotification(terminal: Boolean = false): Pair<NotificationCompat.Builder, Boolean> {
        val statusText = getString(
            if (terminal) R.string.web_service_live_stopped else R.string.web_service_live_started
        )
        val builder = NotificationCompat.Builder(this, AppConst.channelIdWeb)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSmallIcon(R.drawable.ic_web_service_noti)
            .setOngoing(!terminal)
            .setContentTitle(statusText)
            .setContentText(notificationList.joinToString("\n"))
            .setContentIntent(
                servicePendingIntent<WebService>("copyHostAddress")
            )
        val promoted = builder.applyPromotedProgress(
            this,
            AppConst.channelIdWeb,
            eligible = terminal || httpServer?.isAlive == true,
            ongoing = true,
            max = 0,
            progress = 0,
            criticalText = statusText,
            terminal = terminal
        )
        if (!promoted) {
            builder.setContentTitle(getString(R.string.web_service))
        }
        if (!terminal) {
            builder.addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.cancel),
                servicePendingIntent<WebService>(IntentAction.stop)
            )
        } else if (promoted) {
            builder.setTimeoutAfter(TERMINAL_NOTIFICATION_DURATION)
        }
        return builder to promoted
    }

    @SuppressLint("ObsoleteSdkInt")
    private fun upTile(active: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            kotlin.runCatching {
                startService<WebTileService> {
                    action = if (active) {
                        IntentAction.start
                    } else {
                        IntentAction.stop
                    }
                }
            }

        }
    }
}
