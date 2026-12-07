package io.legado.app.service

import android.content.Context
import android.content.Intent
import android.os.StrictMode
import io.github.ccch1mneyyy.dsh_app.runtime.LegadoMcpGuest
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.constant.PreferKey
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.ServiceKeepAlive
import io.legado.app.help.config.AppConfig
import io.legado.app.receiver.NetworkChangedListener
import io.legado.app.utils.LogUtils
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.applyPromotedProgress
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.postEvent
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.sendToClip
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.startService
import io.legado.app.utils.stopService
import io.legado.app.utils.toastOnUi
import io.legado.app.web.mcp.McpAccess
import io.legado.app.web.mcp.McpToolServer
import io.legado.app.web.mcp.configureMcp
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import splitties.systemservices.notificationManager

class McpService : BaseService() {

    // MCP is also started by DSH and process recovery. Notification denial does not prevent a
    // local transport; explain permissions only in user-facing notification settings.
    override val permissionRationaleAllowed: Boolean = false

    companion object {
        private const val TERMINAL_NOTIFICATION_DURATION = 4_500L

        @Volatile
        var isRun = false

        @Volatile
        var hostAddress = ""

        /**
         * 与 WebService 对齐：带 action 的 startService 一定走 onStartCommand，
         * 即使 Service 实例还在、isRun 仍是 true。
         */
        const val ACTION_RESTART = "restartMcpService"

        /** Alarm 的 requestCode 种子，与 WebService 的 7101 区分开。 */
        const val KEEP_ALIVE_SEED = 7102

        /** 健康看门狗间隔。20 秒足够快，又不至于把 CPU 唤醒得太勤。 */
        private const val HEALTH_INTERVAL_MS = 20_000L

        /** MCP 端口，与实例方法 getPort() 同源。 */
        fun portOf(): Int = AppConfig.mcpPort.takeIf { it in 1024..65530 } ?: 1236

        /**
         * 真实 TCP 探活：本地回环连得上才算 1236 活着。
         *
         * 之前只有静态 [isRun]：服务实例还在、端口却没起时它仍是 true，
         * LifecycleHelp 会以为「在跑」而永不重试，端口就永久哑了
         * （与 v22b 修掉的 WebService D1 同源）。判断一律用本方法。
         */
        fun isServing(): Boolean = runCatching {
            // 主线程调用（设置页「我的」）会被 StrictMode 拦下，见 WebService 同款注释。
            val oldPolicy = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder(oldPolicy).permitNetwork().build()
            )
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", portOf()), 250)
                    true
                }
            } finally {
                StrictMode.setThreadPolicy(oldPolicy)
            }
        }.getOrDefault(false)

        /**
         * 应用层探活：真发一条 MCP initialize，要求 2 秒内有 HTTP 2xx 应答。
         *
         * 为什么不继续只看 isServing 的 TCP connect：进程被系统冻结、或协程卡死时，
         * 内核照样会完成三次握手，connect 成功但请求永远没有应答。界面上写着「运行中」，
         * AI 侧却一个工具都拿不到——这正是「MCP 掉了、必须重启 DSH」最难查的一种形态。
         * 判健康必须看应用层。
         */
        fun isResponding(timeoutMs: Int = 2_000): Boolean = runCatching {
            val oldPolicy = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder(oldPolicy).permitNetwork().build()
            )
            try {
                val port = portOf()
                // 故意发一个不合法的最小请求：只要引擎能回一行 HTTP 状态行就说明它活着。
                // 不用 initialize —— 那样每探一次就在 SDK 里留一个会话，20 秒一个会越积越多。
                val payload = "{}".toByteArray(Charsets.UTF_8)
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                    socket.soTimeout = timeoutMs
                    val head = buildString {
                        append("POST ${McpAccess.PATH} HTTP/1.1\r\n")
                        append("Host: 127.0.0.1:$port\r\n")
                        append("Content-Type: application/json\r\n")
                        append("Accept: application/json, text/event-stream\r\n")
                        append("Content-Length: ${payload.size}\r\n")
                        append("Connection: close\r\n\r\n")
                    }.toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().apply {
                        write(head)
                        write(payload)
                        flush()
                    }
                    val buf = ByteArray(64)
                    val n = socket.getInputStream().read(buf)
                    // 任何状态码都算活（400/404 也证明路由在应答），只排除"连上但没响应"。
                    n > 0 && String(buf, 0, n, Charsets.ISO_8859_1).startsWith("HTTP/1.")
                }
            } finally {
                StrictMode.setThreadPolicy(oldPolicy)
            }
        }.getOrDefault(false)

        fun start(context: Context) {
            context.startService<McpService>()
        }

        fun restart(context: Context) {
            runCatching { context.startService<McpService> { action = ACTION_RESTART } }
                .onFailure { it.printOnDebug() }
        }

        fun stop(context: Context) {
            if (isRun) {
                context.startService<McpService> {
                    action = IntentAction.stop
                }
            } else {
                context.stopService<McpService>()
            }
        }
    }

    private var engine: EmbeddedServer<*, *>? = null
    private var activeAddressKeys: List<String> = emptyList()
    @Volatile
    private var destroyed = false
    @Volatile
    private var stopping = false
    private var terminalStopJob: Job? = null

    /** 健康看门狗。只测 TCP 会「假活」，必须走应用层探活。 */
    private var healthJob: Job? = null

    @Volatile
    private var healthFailCount = 0

    /** 启动失败提示次数。看门狗会反复重试，不能每次都弹 toast。 */
    @Volatile
    private var startFailCount = 0
    private var notificationList = mutableListOf(appCtx.getString(R.string.service_starting))
    private val networkChangedListener by lazy {
        NetworkChangedListener(this, includeDetailedChanges = true)
    }

    /**
     * MCP 是给外部 AI 用的长驻端口，不跟界面同生共死。
     * 用户从最近任务划掉应用时，若跟着停，端口立刻消失、AI 侧工具全丢，
     * 表现为"必须重启应用才能连上"。所以这里坚持不停，由用户在开关里主动关。
     */
    override val stopOnTaskRemoved: Boolean = false

    /**
     * 划掉最近任务：MIUI / ColorOS 会压住 START_STICKY 的重启，这里与 WebService
     * 一致补两脚一次性 Alarm（2 s / 10 s）。用户主动关服务时
     * [stopServiceWithNotification] 会把这两脚撤掉，不会自己又爬起来。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (stopping) return
        if (!getPrefBoolean(PreferKey.mcpService)) return
        ServiceKeepAlive.schedule(this, McpService::class.java, ACTION_RESTART, KEEP_ALIVE_SEED)
    }

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        stopping = false
        networkChangedListener.onNetworkChanged = {
            synchronized(this) {
                if (!destroyed && !stopping) {
                    val addresses = NetworkUtils.getLocalIPAddress()
                    if (isRun) {
                        val addressKeys = addresses.mapNotNull { it.hostAddress }.sorted()
                        // 网络切换（WiFi↔移动数据、IP 变化）才需要重启引擎；
                        // 仅"地址列表为空/短暂抖动"时重启反而会把正常的连接掐断，
                        // 而引擎本身是绑 0.0.0.0 的，换 IP 并不影响它监听，
                        // 只影响白名单里的 host 校验 —— 所以只在确实不空且变了时重建。
                        if (addressKeys.isNotEmpty() && addressKeys != activeAddressKeys) {
                            isRun = false
                            upMcpServer()
                        }
                    } else {
                        updateAddresses(addresses)
                    }
                }
            }
        }
        networkChangedListener.register()
        startHealthWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IntentAction.stop -> stopServiceWithNotification()
            "copyHostAddress" -> sendToClip(hostAddress)
            ACTION_RESTART -> {
                terminalStopJob?.cancel()
                terminalStopJob = null
                stopping = false
                // 重建引擎前先把 isRun 置 false：否则中途失败时它仍是 true，
                // 监听器会以为"还在跑"，之后再也不重试，端口就永久哑了。
                isRun = false
                upMcpServer(force = true)
            }
            else -> {
                terminalStopJob?.cancel()
                terminalStopJob = null
                stopping = false
                upMcpServer()
            }
        }
        val started = super.onStartCommand(intent, flags, startId)
        // 系统因内存压力杀掉进程后，用 START_STICKY 让它自动重建本服务。
        // 基类在"前台通知起不来"时会返回 START_NOT_STICKY，那种情况原样透传即可。
        if (started == START_NOT_STICKY) return started
        return START_STICKY
    }

    @Synchronized
    override fun onDestroy() {
        // 先记下"这次销毁是不是用户主动关的"。stopServiceWithNotification 会把
        // stopping 置 true；系统回收、进程被杀、异常崩溃都走不到那里，
        // 那种情况才需要事后自愈。
        val userStopped = stopping
        if (userStopped) {
            ServiceKeepAlive.cancel(this, McpService::class.java, ACTION_RESTART, KEEP_ALIVE_SEED)
        }
        terminalStopJob?.cancel()
        terminalStopJob = null
        healthJob?.cancel()
        healthJob = null
        destroyed = true
        stopping = true
        isRun = false
        networkChangedListener.unRegister()
        stopEngine()
        hostAddress = ""
        activeAddressKeys = emptyList()
        postEvent(EventBus.MCP_SERVICE, "")
        super.onDestroy()
        // 非用户主动关闭 → 尝试重新拉起。
        // 不能在本进程内直接再 start：Service 正在销毁，立即 start 会被系统忽略。
        // 抛到主线程消息队列下一轮，让销毁先完成。
        if (!userStopped) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { LifecycleHelp.ensureLocalServices(appCtx) }
            }
        }
    }

    @Synchronized
    private fun stopServiceWithNotification() {
        if (stopping) return
        stopping = true
        // 用户主动关：先撤掉划卡兜底，否则 2/10 秒后又被拉起来。
        ServiceKeepAlive.cancel(this, McpService::class.java, ACTION_RESTART, KEEP_ALIVE_SEED)
        isRun = false
        stopEngine()
        hostAddress = ""
        activeAddressKeys = emptyList()
        postEvent(EventBus.MCP_SERVICE, "")
        val (builder, promoted) = createNotification(terminal = true)
        if (!promoted) {
            stopSelf()
            return
        }
        startForeground(NotificationId.McpService, builder.build())
        terminalStopJob?.cancel()
        terminalStopJob = lifecycleScope.launch {
            delay(TERMINAL_NOTIFICATION_DURATION)
            notificationManager.cancel(NotificationId.McpService)
            stopSelf()
        }
    }

    @Synchronized
    private fun upMcpServer(force: Boolean = false) {
        if (destroyed) return
        if (stopping) return
        // 已经在跑就别折腾。以前每次 startService 都 stopEngine 再重建，
        // 所有 MCP session 会瞬间失效；而客户端不一定重新 initialize，
        // 于是「引擎重启一次 = AI 那边工具全丢一次」。
        if (!force && isRun && engine != null) return
        val token = AppConfig.jsSourceApiToken
        if (AppConfig.jsSourceApiTokenRequired && token.isNullOrBlank()) {
            stopWithError(getString(R.string.mcp_service_token_required))
            return
        }
        if (AppConfig.jsSourceApiTokenRequired && token != null && !LegadoMcpGuest.isValidToken(token)) {
            stopWithError(getString(R.string.js_source_api_token_invalid_format))
            return
        }

        stopEngine()
        val addresses = NetworkUtils.getLocalIPAddress()
        val port = getPort()
        val allowedHosts = McpAccess.allowedHosts(addresses)
        val allowedOrigins = McpAccess.allowedOrigins(allowedHosts)
        try {
            val listenPort = port
            val nextEngine = embeddedServer(
                CIO,
                configure = {
                    // Ktor 3.6 里端口用 connector 扩展声明，configure 与该重载配套。
                    connector {
                        host = "0.0.0.0"
                        this.port = listenPort
                    }
                    // Ktor CIO 默认 45 秒就掐掉空闲连接。DSH 侧客户端会复用长连接，
                    // 服务端一关它并不知情，下次调用拿着死连接直接失败——表现就是
                    // 「MCP 掉了、工具找不到」，必须重启 DSH 重建连接池才好。
                    // 这里放到 1 小时，等同于不主动掐。
                    connectionIdleTimeoutSeconds = 3600
                    // 默认 false：重建引擎时旧端口还在 TIME_WAIT，bind 会失败，
                    // 接着 stopWithError -> stopSelf，整个服务就没了。必须允许复用。
                    reuseAddress = true
                }
            ) {
                configureMcp(
                    tokenRequiredProvider = { AppConfig.jsSourceApiTokenRequired },
                    tokenProvider = { AppConfig.jsSourceApiToken },
                    unauthorizedMessage = {
                        this@McpService.getString(R.string.mcp_service_token_invalid)
                    },
                    allowedHosts = allowedHosts,
                    allowedOrigins = allowedOrigins,
                ) {
                    McpToolServer.create()
                }
            }
            nextEngine.start(wait = false)
            engine = nextEngine
            isRun = true
            healthFailCount = 0
            startFailCount = 0
            activeAddressKeys = addresses.mapNotNull { it.hostAddress }.sorted()
            updateAddresses(addresses, port)
            val refreshed = try {
                val endpoint = LegadoMcpGuest.Endpoint(port, token.takeIf { AppConfig.jsSourceApiTokenRequired })
                LegadoMcpGuest.refreshEndpoint(this, endpoint)
            } catch (_: Exception) {
                false
            }
            if (!refreshed) LogUtils.e("McpService", "Unable to refresh DSH reading MCP endpoint")
        } catch (error: Exception) {
            error.printOnDebug()
            // 先把状态落回"未运行"，否则监听器以为还在跑，永远不会重试
            isRun = false
            engine = null
            stopWithError(error.localizedMessage ?: getString(R.string.mcp_service_start_failed))
        }
    }

    private fun stopEngine() {
        engine?.stop(500, 1_000)
        engine = null
    }

    /**
     * 健康看门狗：每 20 秒做一次应用层探活，连续两次无应答就重建引擎。
     *
     * 这是「不必重启应用」的关键。引擎僵死时进程还在、服务实例还在、
     * 端口也还在听，只有真发一次请求才知道它已经不应答了；
     * 而 isServing() 的 TCP connect 在这种状态下会返回 true，永远不去救。
     */
    private fun startHealthWatchdog() {
        healthJob?.cancel()
        healthJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(HEALTH_INTERVAL_MS)
                if (destroyed || stopping) break
                if (!isRun) {
                    // 引擎没起来（启动失败或被系统停过），直接尝试重建。
                    withContext(Dispatchers.Main) {
                        if (!destroyed && !stopping) upMcpServer(force = true)
                    }
                    continue
                }
                if (isResponding()) {
                    healthFailCount = 0
                    continue
                }
                healthFailCount++
                LogUtils.d("McpService", "应用层探活无应答 $healthFailCount 次")
                if (healthFailCount >= 2) {
                    healthFailCount = 0
                    LogUtils.d("McpService", "判定引擎僵死，重建")
                    isRun = false
                    withContext(Dispatchers.Main) {
                        if (!destroyed && !stopping) upMcpServer(force = true)
                    }
                }
            }
        }
    }

    /**
     * 启动失败时的收尾。
     *
     * 关键：**不要**在这里把 mcpService 偏好写成 false。
     * 之前就是这么写的——一次临时失败（token 未填、端口被占、网络未就绪）
     * 就把"用户想让服务开着"这个意图抹掉，之后进应用也不再自动拉起，
     * 表现就是"必须重启应用（甚至重开开关）才能连上"。
     * 偏好只应由用户手动开关来改；失败只提示，留着意图让下次自愈。
     */
    private fun stopWithError(message: String) {
        isRun = false
        engine = null
        startFailCount++
        if (startFailCount <= 2) toastOnUi(message)
        // 不再 stopSelf()：一次启动失败（端口尚未释放、网络未就绪、token 未填）
        // 不该让整个服务消失。以前一停就再没有任何路径能把它拉回来，
        // 表现正是「必须重启阅读 / 重启 DSH」。现在保留服务，交给看门狗重试。
        LogUtils.d("McpService", "引擎启动失败：$message（服务保留，等待看门狗重试）")
    }

    private fun updateAddresses(
        addresses: List<java.net.InetAddress> = NetworkUtils.getLocalIPAddress(),
        port: Int = getPort(),
    ) {
        if (stopping) return
        notificationList = McpAccess.endpointUrls(addresses, port).toMutableList()
        hostAddress = notificationList.first()
        startForegroundNotification()
        postEvent(EventBus.MCP_SERVICE, hostAddress)
    }

    private fun getPort(): Int {
        return AppConfig.mcpPort.takeIf { it in 1024..65530 } ?: 1236
    }

    override fun startForegroundNotification() {
        val (builder, _) = createNotification(terminal = stopping)
        startForeground(NotificationId.McpService, builder.build())
    }

    private fun createNotification(terminal: Boolean = false): Pair<NotificationCompat.Builder, Boolean> {
        val statusText = getString(
            if (terminal) R.string.mcp_service_live_stopped else R.string.mcp_service_live_started
        )
        val builder = NotificationCompat.Builder(this, AppConst.channelIdWeb)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSmallIcon(R.drawable.ic_web_service_noti)
            .setOngoing(!terminal)
            .setContentTitle(statusText)
            .setContentText(notificationList.joinToString("\n"))
            .setContentIntent(servicePendingIntent<McpService>("copyHostAddress"))
        val promoted = builder.applyPromotedProgress(
            this,
            AppConst.channelIdWeb,
            eligible = terminal || isRun,
            ongoing = true,
            max = 0,
            progress = 0,
            criticalText = statusText,
            terminal = terminal
        )
        if (!promoted) {
            builder.setContentTitle(getString(R.string.mcp_service))
        }
        if (!terminal) {
            builder.addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.cancel),
                servicePendingIntent<McpService>(IntentAction.stop),
            )
        } else if (promoted) {
            builder.setTimeoutAfter(TERMINAL_NOTIFICATION_DURATION)
        }
        return builder to promoted
    }
}
