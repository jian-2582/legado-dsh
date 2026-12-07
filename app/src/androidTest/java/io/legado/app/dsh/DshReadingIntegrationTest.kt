package io.legado.app.dsh

import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ccch1mneyyy.dsh_app.runtime.RuntimeManifest
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import io.github.ccch1mneyyy.dsh_app.MainActivity
import io.github.ccch1mneyyy.dsh_app.runtime.LegadoMcpGuest
import io.github.ccch1mneyyy.dsh_app.runtime.RuntimeController
import io.legado.app.App
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfig
import io.legado.app.service.McpService
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.putPrefBoolean
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.web.mcp.McpBackup
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.ServerSocket
import java.net.Socket
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real device coverage: packaged PRoot/Flutter plus authenticated reading transport and writes. */
@RunWith(AndroidJUnit4::class)
class DshReadingIntegrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun taskReorderingPermissionIsGrantedInMergedApplication() {
        assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(android.Manifest.permission.REORDER_TASKS))
    }

    @Test
    fun dshServiceResourcesKeepTheirMeaningInMergedApplication() {
        val dshStarting = io.github.ccch1mneyyy.dsh_app.R.string.dsh_service_starting
        val dshStop = io.github.ccch1mneyyy.dsh_app.R.string.dsh_service_stop
        assertNotEquals(io.legado.app.R.string.service_starting, dshStarting)
        assertNotEquals(io.legado.app.R.string.service_stop, dshStop)
        for ((language, starting, stop) in listOf(
            Triple("en", "Starting local DSH…", "Stop engine"),
            Triple("zh", "正在启动本地 DSH…", "停止引擎")
        )) {
            val configuration = android.content.res.Configuration(context.resources.configuration).apply {
                setLocale(java.util.Locale.forLanguageTag(language))
            }
            val localized = context.createConfigurationContext(configuration)
            assertEquals(starting, localized.getString(dshStarting))
            assertEquals(stop, localized.getString(dshStop))
        }
    }

    @Test
    fun invalidAccessTokensPreserveConfiguredCredential() {
        val preferences = context.getSharedPreferences("js_source_api_credentials", android.content.Context.MODE_PRIVATE)
        val originalToken = AppConfig.jsSourceApiToken
        val originalRequired = AppConfig.jsSourceApiTokenRequired
        val originalEnabled = context.getPrefBoolean(PreferKey.mcpService)
        val baseline = "DSH-health-${UUID.randomUUID()} ~!\"'"
        try {
            AppConfig.jsSourceApiToken = baseline
            for (invalid in listOf("line\nbreak", "null\u0000byte", "tab\tinside", "令牌", "caf\u00e9", "key🔑")) {
                assertThrows(IllegalArgumentException::class.java) { AppConfig.jsSourceApiToken = invalid }
                assertEquals("Rejected input changed the configured credential", baseline, AppConfig.jsSourceApiToken)
            }
            // Simulate an old installation's value. Reading it must not overwrite the user's secret,
            // and starting the guest must reject it before enabling the reading service.
            assertTrue(preferences.edit().putString("token", "legacy令牌").commit())
            context.putPrefBoolean(PreferKey.jsSourceApiTokenRequired, true)
            assertThrows(IllegalArgumentException::class.java) {
                (context.applicationContext as App).prepareReadingMcp()
            }
            assertEquals("legacy令牌", AppConfig.jsSourceApiToken)
            assertEquals(originalEnabled, context.getPrefBoolean(PreferKey.mcpService))
        } finally {
            assertTrue(preferences.edit().apply {
                if (originalToken == null) remove("token") else putString("token", originalToken)
            }.commit())
            context.putPrefBoolean(PreferKey.jsSourceApiTokenRequired, originalRequired)
        }
    }

    @Test(timeout = 120_000)
    fun readingMcpReadsPatchesRejectsStaleWritesAndReverts() = exerciseReadingTools(false)

    @Test(timeout = 1_000_000)
    fun packagedMcpPluginReadsPatchesRejectsStaleWritesAndReverts() = withPackagedMcpRuntime {
        exerciseReadingTools(true)
    }

    @Test(timeout = 1_000_000)
    fun packagedMcpPluginTracksPortAndCredentialChanges() = withPackagedMcpRuntime {
        val originalPort = AppConfig.mcpPort
        val originalToken = AppConfig.jsSourceApiToken
        val originalRequired = AppConfig.jsSourceApiTokenRequired
        val originalEnabled = context.getPrefBoolean(PreferKey.mcpService)
        val wasRunning = McpService.isRun
        val rootfs = File(context.filesDir, "runtime/rootfs")
        val id = UUID.randomUUID().toString()
        val book = Book(bookUrl = "https://example.invalid/dsh-endpoint/$id",
            origin = "https://example.invalid/dsh-endpoint-source", name = "DSH endpoint $id",
            author = "Fixture", totalChapterNum = 1, canUpdate = false)
        val chapter = BookChapter(bookUrl = book.bookUrl, index = 0,
            url = "${book.bookUrl}/0", title = "Endpoint fixture")
        val text = "Endpoint recovery fixture $id"
        fun restartAndAwait(): LegadoMcpGuest.Endpoint {
            val endpoint = LegadoMcpGuest.Endpoint(McpService.portOf(),
                AppConfig.jsSourceApiToken.takeIf { AppConfig.jsSourceApiTokenRequired })
            instrumentation.runOnMainSync { McpService.restart(context) }
            await(15_000, "reading endpoint publication") {
                runCatching {
                    val saved = JSONObject(File(rootfs, LegadoMcpGuest.ENDPOINT.removePrefix("/")).readText())
                    saved.getInt("port") == endpoint.port &&
                        (if (saved.isNull("token")) null else saved.getString("token")) == endpoint.token &&
                        McpService.isServing()
                }.getOrDefault(false)
            }
            return endpoint
        }
        fun assertReadable(client: GuestMcpClient) {
            val result = client.call("get_book_content", JSONObject().put("bookUrl", book.bookUrl)
                .put("index", 0), retryUntilReady = true)
            assertFalse("Reading tool did not recover after an endpoint change", result.optBoolean("isError"))
            assertTrue("Recovered tool returned different fixture content",
                result.getJSONArray("content").toString().contains(text))
        }
        try {
            appDb.bookDao.insert(book)
            appDb.bookChapterDao.insert(chapter)
            BookHelp.saveText(book, chapter, text)
            (context.applicationContext as App).prepareReadingMcp()
            AppConfig.jsSourceApiToken = "DSH-health-${UUID.randomUUID()}'"
            context.putPrefBoolean(PreferKey.jsSourceApiTokenRequired, true)
            val initial = restartAndAwait()
            GuestMcpClient().use { client ->
                assertReadable(client)
                AppConfig.jsSourceApiToken = "DSH-health-${UUID.randomUUID()}'"
                restartAndAwait()
                val rejected = connection(initial)
                try { assertEquals(401, rejected.responseCode) } finally { rejected.disconnect() }
                assertReadable(client)

                var nextPort: Int
                do { nextPort = ServerSocket(0).use { it.localPort } }
                while (nextPort == initial.port || nextPort !in 1024..65530)
                AppConfig.mcpPort = nextPort
                restartAndAwait()
                await(5_000, "old reading port closure") {
                    runCatching {
                        Socket().use { it.connect(InetSocketAddress("127.0.0.1", initial.port), 250) }
                    }.isFailure
                }
                assertReadable(client)

                context.putPrefBoolean(PreferKey.jsSourceApiTokenRequired, false)
                val unprotected = restartAndAwait()
                assertNull(unprotected.token)
                assertReadable(client)
            }
        } finally {
            try {
                AppConfig.jsSourceApiToken = originalToken
                AppConfig.mcpPort = originalPort
                context.putPrefBoolean(PreferKey.jsSourceApiTokenRequired, originalRequired)
                context.putPrefBoolean(PreferKey.mcpService, originalEnabled)
                val endpointRestored = LegadoMcpGuest.refreshEndpoint(context,
                    LegadoMcpGuest.Endpoint(McpService.portOf(), originalToken.takeIf { originalRequired }))
                instrumentation.runOnMainSync {
                    if (wasRunning) McpService.restart(context) else McpService.stop(context)
                }
                assertTrue("Could not restore the reading bridge endpoint", endpointRestored)
            } finally {
                BookHelp.delContent(book, chapter)
                File(BookHelp.cachePath, book.getFolderName()).delete()
                appDb.bookChapterDao.delByBook(book.bookUrl)
                appDb.bookDao.delete(book)
            }
        }
    }

    private fun exerciseReadingTools(guest: Boolean) {
        val id = UUID.randomUUID().toString()
        val book = Book(bookUrl = "https://example.invalid/dsh-device/$id",
            origin = "https://example.invalid/dsh-device-source", name = "DSH integration $id",
            author = "Fixture", totalChapterNum = 1, canUpdate = false)
        val chapter = BookChapter(bookUrl = book.bookUrl, index = 0,
            url = "${book.bookUrl}/0", title = "Integration fixture")
        val original = "第一段：阅读与助手通过鉴权连接。\n第二段：只改动测试书的缓存正文。\n第三段：陈旧写入必须拒绝，原稿必须可以恢复。"
        val replacement = original.replace("鉴权连接", "安全连接")
        val endpoint = (context.applicationContext as App).prepareReadingMcp()
        await(15_000, "reading MCP startup") { runCatching { connection(endpoint).let { c ->
            try { c.responseCode in 200..499 } finally { c.disconnect() }
        } }.getOrDefault(false) }
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(chapter)
        BookHelp.saveText(book, chapter, original)
        var session: String? = null
        var serial = 0
        var client: GuestMcpClient? = null
        fun rpc(method: String, params: JSONObject = JSONObject(), notification: Boolean = false): JSONObject {
            val request = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)
            val requestId = if (notification) null else ++serial
            requestId?.let { request.put("id", it) }
            val c = connection(endpoint)
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Accept", "application/json, text/event-stream")
            c.setRequestProperty("MCP-Protocol-Version", "2025-03-26")
            session?.let { c.setRequestProperty("Mcp-Session-Id", it) }
            try {
                c.outputStream.use { it.write(request.toString().toByteArray(Charsets.UTF_8)) }
                assertTrue("MCP HTTP status ${c.responseCode}", c.responseCode in 200..299)
                c.getHeaderField("Mcp-Session-Id")?.let { session = it }
                if (notification) return JSONObject()
                val response = if (c.contentType.orEmpty().contains("text/event-stream")) {
                    c.inputStream.bufferedReader().use { reader ->
                        generateSequence { reader.readLine() }
                            .filter { it.startsWith("data:") }
                            .mapNotNull { runCatching { JSONObject(it.substringAfter(':').trim()) }.getOrNull() }
                            .first { it.optInt("id", -1) == requestId }
                    }
                } else c.inputStream.bufferedReader().use { JSONObject(it.readText()) }
                assertFalse("MCP returned a JSON-RPC error", response.has("error"))
                return response.getJSONObject("result")
            } finally { c.disconnect() }
        }
        fun call(name: String, arguments: JSONObject) = client?.call(name, arguments)
            ?: rpc("tools/call", JSONObject().put("name", name).put("arguments", arguments))
        fun arguments() = JSONObject().put("bookUrl", book.bookUrl).put("index", 0)
        try {
            if (endpoint.token != null) {
                val unauthorized = connection(endpoint, authenticated = false)
                try { assertEquals(401, unauthorized.responseCode) } finally { unauthorized.disconnect() }
            }
            rpc("initialize", JSONObject().put("protocolVersion", "2025-03-26")
                .put("capabilities", JSONObject()).put("clientInfo", JSONObject()
                    .put("name", "legado-device-test").put("version", "1")))
            rpc("notifications/initialized", notification = true)
            val tools = rpc("tools/list").getJSONArray("tools")
            val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
            assertTrue(names.containsAll(listOf("get_reading_context", "get_book_content", "patch_chapter", "revert_chapter",
                "js_runtime_capabilities", "call_js_source_function")))
            if (guest) {
                client = GuestMcpClient()
                assertTrue(client.tools.containsAll(names.map { "mcp__legado__$it" }))
            }
            val read = call("get_book_content", arguments())
            assertFalse(read.optBoolean("isError"))
            val text = read.getJSONArray("content").getJSONObject(0).getString("text")
            assertTrue(text.contains(original))
            val fingerprint = Regex("expectedHash：([a-f0-9]{16})").find(text)?.groupValues?.get(1)
            assertNotNull("Reading response must include an optimistic write fingerprint", fingerprint)
            fun patch() = arguments().put("expectedHash", fingerprint).put("patches", JSONArray()
                .put(JSONObject().put("op", "replace").put("from", "鉴权连接").put("to", "安全连接")).toString())
            assertFalse(call("patch_chapter", patch().put("dryRun", "true")).optBoolean("isError"))
            assertEquals(original, BookHelp.getContent(book, chapter))
            assertFalse(call("patch_chapter", patch()).optBoolean("isError"))
            assertEquals(replacement, BookHelp.getContent(book, chapter))
            assertTrue(call("patch_chapter", patch()).optBoolean("isError"))
            assertEquals(replacement, BookHelp.getContent(book, chapter))
            assertFalse(call("revert_chapter", arguments().put("to", "original")).optBoolean("isError"))
            assertEquals(original, BookHelp.getContent(book, chapter))
        } finally {
            try {
                client?.close()
            } finally {
                session?.let { value ->
                    runCatching {
                        val c = connection(endpoint)
                        c.requestMethod = "DELETE"
                        c.setRequestProperty("Mcp-Session-Id", value)
                        try { c.responseCode } finally { c.disconnect() }
                    }
                }
                BookHelp.delContent(book, chapter)
                McpBackup.listSteps(book, chapter).forEach { File(it.path).delete() }
                McpBackup.fileFor(book, chapter, McpBackup.ORIGINAL_SUFFIX).delete()
                McpBackup.fileFor(book, chapter, McpBackup.PREVIOUS_SUFFIX).delete()
                McpBackup.dirFor(book).delete()
                File(BookHelp.cachePath, book.getFolderName()).delete()
                appDb.bookChapterDao.delByBook(book.bookUrl)
                appDb.bookDao.delete(book)
            }
        }
    }

    @Test(timeout = 1_200_000)
    fun packagedRuntimeInstallsStartsAndInjectsReadingCredentials() = withPackagedMcpRuntime {
        val controller = RuntimeController.get(context)
        val status = controller.status()
        assertEquals(status["bundledVersion"], status["installedVersion"])
        assertFalse("Reading tools require a normal-mode run", controller.safeRun)
        val endpoint = (context.applicationContext as App).prepareReadingMcp()
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            val foreground = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            assertFalse("Automatic reading transport interrupted DSH with a permission prompt",
                foreground.any { it is io.legado.app.lib.permission.PermissionActivity })
        }
        val rootfs = File(context.filesDir, "runtime/rootfs")
        val overlay = File(rootfs, LegadoMcpGuest.PATCH.removePrefix("/")).readText()
        assertTrue(overlay.contains(LegadoMcpGuest.CLIENT))
        val endpointFile = File(rootfs, LegadoMcpGuest.ENDPOINT.removePrefix("/"))
        assertEquals("Reading credential file must be private", 0x180, Os.stat(endpointFile.path).st_mode and 0x1ff)
        val saved = JSONObject(endpointFile.readText())
        assertEquals(endpoint.port, saved.getInt("port"))
        assertTrue("Reading credential mismatch", endpoint.token ==
            if (saved.isNull("token")) null else saved.getString("token"))
        val baseUrl = status["baseUrl"] as String
        val unauthenticated = URL(baseUrl).openConnection() as HttpURLConnection
        unauthenticated.connectTimeout = 10_000
        unauthenticated.readTimeout = 10_000
        try { assertEquals(401, unauthenticated.responseCode) } finally { unauthenticated.disconnect() }
    }

    @Test(timeout = 600_000)
    fun rejectedForegroundStartStopsWithoutCrashingTheHost() = withDshActivity {
        val controller = RuntimeController.get(context)
        val wasRunning = controller.phase in setOf(RuntimeController.Phase.RUNNING, RuntimeController.Phase.STARTING)
        instrumentation.runOnMainSync { controller.stop() }
        await(30_000, "stop before stale service request") {
            controller.phase !in setOf(RuntimeController.Phase.RUNNING, RuntimeController.Phase.STARTING, RuntimeController.Phase.STOPPING)
        }
        val stoppedPhase = controller.phase
        try {
            instrumentation.runOnMainSync {
                context.startForegroundService(android.content.Intent(context,
                    io.github.ccch1mneyyy.dsh_app.runtime.DshService::class.java)
                    .setAction(io.github.ccch1mneyyy.dsh_app.runtime.DshService.ACTION_START))
            }
            // No recovery options remain after STOP. Even this rejected START must satisfy
            // Android's foreground-service contract; the old path killed the whole host.
            val activitySettings = instrumentation.uiAutomation.executeShellCommand("dumpsys activity settings").use { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
            }
            fun timeout(name: String, fallback: Long) = Regex("(?m)^\\s*$name=(\\d+)\\s*$")
                .find(activitySettings)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it >= 0 } ?: fallback
            // Vendor builds can use a 30-second promotion timeout plus a delayed crash. Waiting
            // only six seconds would pass before the original bug could terminate this process.
            val survivalWindow = maxOf(45_000L, timeout("service_start_foreground_timeout_ms", 30_000) +
                timeout("service_start_foreground_anr_delay_ms", 10_000) + 5_000)
            val survived = CountDownLatch(1)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ survived.countDown() }, survivalWindow)
            assertTrue("Host did not survive a rejected foreground start",
                survived.await(survivalWindow + 10_000, TimeUnit.MILLISECONDS))
            assertEquals(stoppedPhase, controller.phase)
            assertFalse(io.github.ccch1mneyyy.dsh_app.runtime.DshService.isRunning)
        } finally {
            if (wasRunning) {
                instrumentation.runOnMainSync { controller.start(emptyMap(), phoneStorage = false, mode = "normal") }
                await(7 * 60_000, "restore engine after stale service request") {
                    controller.phase == RuntimeController.Phase.RUNNING
                }
            }
        }
    }

    @Test
    fun packagedPhoneSkillsPassPinnedHostRegressionsOnLinux() = withPackagedMcpRuntime {
        val rootfs = File(context.filesDir, "runtime/rootfs")
        val id = UUID.randomUUID().toString()
        val fixture = File(rootfs, "tmp/legado-phone-skills-$id")
        val temporary = File(context.cacheDir, "legado-phone-skills-$id")
        val output = File(context.cacheDir, "legado-phone-skills-$id.log")
        var process: Process? = null
        try {
            fun copyAsset(asset: String, destination: String, testAsset: Boolean = false) {
                val target = File(fixture, destination)
                check(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory)
                val assets = if (testAsset) instrumentation.context.assets else context.assets
                assets.open(asset).use { input -> target.outputStream().use { input.copyTo(it) } }
            }
            copyAsset("dsh-phone-skills-host.test.mjs", "runtime/tests/phone-skills-host.test.mjs", true)
            // Exercise the host APK's actual phone plugin and its installed Direct path mapper.
            copyAsset("phone/skills.mjs", "app/android/app/src/main/assets/phone/skills.mjs")
            val paths = File(fixture, "runtime/direct/paths.mjs")
            check(paths.parentFile!!.mkdirs() || paths.parentFile!!.isDirectory)
            File(rootfs, "opt/dsh-go/direct/paths.mjs").copyTo(paths)
            check(temporary.mkdirs())
            val manifest = RuntimeManifest.load(context)
            assertEquals(manifest.runtimeVersion, File(context.filesDir, "runtime/rootfs.version").readText().trim())
            val variables = mapOf("{NATIVE_LIB_DIR}" to context.applicationInfo.nativeLibraryDir,
                "{ROOTFS}" to rootfs.canonicalPath, "{TMP}" to temporary.absolutePath)
            fun expand(value: String) = variables.entries.fold(value) { text, (key, replacement) ->
                text.replace(key, replacement)
            }
            val prefix = manifest.launchArgv.takeWhile { it != "/bin/sh" }
            check("{GUEST_ENV}" in prefix && "--kill-on-exit" in prefix)
            val argv = prefix.map { if (it == "{GUEST_ENV}") "DSH_PREFIX=/opt/dsh" else expand(it) } +
                listOf("/opt/node/bin/node", "--test", "--test-reporter=tap", "--test-timeout=240000",
                    "/tmp/${fixture.name}/runtime/tests/phone-skills-host.test.mjs")
            val builder = ProcessBuilder(argv).directory(context.filesDir)
                .redirectErrorStream(true).redirectOutput(output)
            builder.environment().apply {
                clear()
                put("PATH", "/system/bin:/system/xbin")
                put("HOME", context.filesDir.absolutePath)
                put("TMPDIR", temporary.absolutePath)
                put("ANDROID_ROOT", System.getenv("ANDROID_ROOT") ?: "/system")
                put("ANDROID_DATA", System.getenv("ANDROID_DATA") ?: "/data")
                manifest.launchEnv.forEach { (key, value) -> put(key, expand(value)) }
            }
            val child = builder.start().also { process = it }
            val completed = child.waitFor(6, TimeUnit.MINUTES)
            val report = output.takeIf { it.isFile }?.readText().orEmpty()
            assertTrue("Packaged Node skill tests timed out: ${report.takeLast(12_000)}", completed)
            assertEquals("Packaged Node skill regressions failed: ${report.takeLast(12_000)}", 0, child.exitValue())
            assertTrue("No Node tests ran: ${report.takeLast(4_000)}", Regex("# tests [1-9][0-9]*").containsMatchIn(report))
            assertTrue(report, report.contains("# fail 0"))
            assertTrue(report, report.contains("# skipped 0"))
        } finally {
            process?.let { child ->
                if (child.isAlive) {
                    child.destroy()
                    if (!child.waitFor(10, TimeUnit.SECONDS)) {
                        child.destroyForcibly()
                        check(child.waitFor(10, TimeUnit.SECONDS)) { "Packaged Node test process did not exit" }
                    }
                }
            }
            fixture.deleteRecursively()
            temporary.deleteRecursively()
            output.delete()
        }
    }

    private fun installPackagedRuntime(controller: RuntimeController) {
        val installed = CountDownLatch(2)
        var failure: Throwable? = null
        instrumentation.runOnMainSync {
            repeat(2) {
                controller.install { error ->
                    if (error != null) failure = error
                    if (controller.phase == RuntimeController.Phase.INSTALLING) {
                        failure = AssertionError("Installation callback ran before runtime activation")
                    }
                    installed.countDown()
                }
            }
        }
        assertTrue("Runtime installation timed out", installed.await(12, TimeUnit.MINUTES))
        failure?.let { throw AssertionError("Packaged runtime installation failed", it) }
    }

    /** Engine startup reaps old rootfs processes; launch test clients only after that sweep. */
    private fun withPackagedMcpRuntime(block: () -> Unit) = withDshActivity {
        val controller = RuntimeController.get(context)
        val wasRunning = controller.phase in setOf(RuntimeController.Phase.RUNNING, RuntimeController.Phase.STARTING)
        installPackagedRuntime(controller)
        if (!wasRunning) instrumentation.runOnMainSync {
            controller.start(emptyMap(), phoneStorage = false, mode = "normal")
        }
        try {
            await(7 * 60_000, "packaged engine startup before MCP client") {
                check(controller.phase != RuntimeController.Phase.ERROR) { "Engine failed: ${controller.status()["error"]}" }
                controller.phase == RuntimeController.Phase.RUNNING
            }
            block()
        } finally {
            if (!wasRunning) {
                instrumentation.runOnMainSync { controller.stop() }
                await(30_000, "packaged engine cleanup") {
                    controller.phase !in setOf(RuntimeController.Phase.RUNNING, RuntimeController.Phase.STARTING, RuntimeController.Phase.STOPPING)
                }
            }
        }
    }

    /** Shell starts remain supported when an OEM blocks an instrumentation process's UI starts. */
    private fun withDshActivity(block: () -> Unit) {
        fun activeActivity(): MainActivity? {
            var activity: MainActivity? = null
            instrumentation.runOnMainSync {
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                activity = listOf(Stage.RESUMED, Stage.STARTED, Stage.CREATED)
                    .flatMap { monitor.getActivitiesInStage(it) }.filterIsInstance<MainActivity>()
                    .firstOrNull { !it.isFinishing && !it.isDestroyed }
            }
            return activity
        }
        val existing = activeActivity()
        var launched: MainActivity? = null
        try {
            if (existing == null) {
                instrumentation.uiAutomation.executeShellCommand(
                    "am start -W -n ${context.packageName}/${MainActivity::class.java.name}"
                ).use { descriptor ->
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { reader ->
                        val output = reader.readText()
                        check(!output.contains("Error:")) { "Could not open DSH activity" }
                    }
                }
                await(30_000, "DSH activity startup") {
                    activeActivity()?.also { launched = it } != null
                }
            }
            block()
        } finally {
            launched?.let { activity -> instrumentation.runOnMainSync { activity.finish() } }
        }
    }

    /** Executes the packaged Cordis MCP plugin using the phone's bundled Node and PRoot. */
    private inner class GuestMcpClient : AutoCloseable {
        private val id = UUID.randomUUID().toString()
        private val rootfs = File(context.filesDir, "runtime/rootfs")
        private val script = File(rootfs, "tmp/legado-mcp-$id.mjs")
        private val stderr = File(context.cacheDir, "legado-mcp-$id.stderr")
        private val messages = LinkedBlockingQueue<JSONObject>()
        private var process: Process? = null
        private var input: java.io.BufferedWriter? = null
        @Volatile private var lastPhase = "launch"
        val tools: Set<String>

        init {
            try {
                val manifest = RuntimeManifest.load(context)
                assertEquals("Install the packaged runtime before the plugin test", manifest.runtimeVersion,
                    File(context.filesDir, "runtime/rootfs.version").readText().trim())
                assertTrue(LegadoMcpGuest.writeFiles(context, rootfs))
                instrumentation.context.assets.open("dsh-reading-mcp-client.mjs").use { source ->
                    script.outputStream().use { source.copyTo(it) }
                }
                val tmp = File(context.cacheDir, "legado-mcp-$id").apply { mkdirs() }
                val variables = mapOf("{NATIVE_LIB_DIR}" to context.applicationInfo.nativeLibraryDir,
                    "{ROOTFS}" to rootfs.canonicalPath, "{TMP}" to tmp.absolutePath)
                fun expand(value: String) = variables.entries.fold(value) { text, (key, replacement) ->
                    text.replace(key, replacement)
                }
                val argv = manifest.launchArgv.takeWhile { it != "/bin/sh" }
                    .filter { it != "{GUEST_ENV}" }.map(::expand) +
                    listOf("/opt/node/bin/node", "/tmp/${script.name}")
                val builder = ProcessBuilder(argv).directory(context.filesDir).redirectError(stderr)
                builder.environment().apply {
                    clear()
                    put("PATH", "/system/bin:/system/xbin")
                    put("HOME", context.filesDir.absolutePath)
                    put("TMPDIR", tmp.absolutePath)
                    put("ANDROID_ROOT", System.getenv("ANDROID_ROOT") ?: "/system")
                    put("ANDROID_DATA", System.getenv("ANDROID_DATA") ?: "/data")
                    manifest.launchEnv.forEach { (key, value) -> put(key, expand(value)) }
                }
                val child = builder.start().also { process = it }
                input = child.outputStream.bufferedWriter(Charsets.UTF_8)
                thread(name = "dsh-reading-test-output", isDaemon = true) {
                    child.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            when {
                                line.startsWith("LEGADO_TEST_PHASE ") -> lastPhase = line.removePrefix("LEGADO_TEST_PHASE ")
                                line.startsWith("LEGADO_TEST ") -> runCatching {
                                    JSONObject(line.removePrefix("LEGADO_TEST "))
                                }.getOrNull()?.let(messages::offer)
                            }
                        }
                    }
                }
                val ready = receive()
                assertFalse("Packaged DSH MCP plugin failed: $ready", ready.has("error"))
                val list = ready.getJSONArray("tools")
                tools = (0 until list.length()).map { list.getString(it) }.toSet()
            } catch (error: Throwable) {
                try {
                    close()
                } catch (cleanupError: Throwable) {
                    error.addSuppressed(cleanupError)
                }
                throw error
            }
        }

        private fun receive(): JSONObject = messages.poll(40, TimeUnit.SECONDS)
            ?: throw AssertionError(buildString {
                append("Packaged DSH MCP client did not respond; alive=")
                append(process?.isAlive)
                append("; phase=")
                append(lastPhase)
            })

        fun call(name: String, arguments: JSONObject, retryUntilReady: Boolean = false): JSONObject {
            input!!.apply {
                write(JSONObject().put("name", "mcp__legado__$name").put("arguments", arguments)
                    .put("retryUntilReady", retryUntilReady).toString())
                newLine()
                flush()
            }
            val response = receive()
            assertFalse("Packaged DSH MCP tool call failed: $response", response.has("error"))
            return response.getJSONObject("result")
        }

        override fun close() {
            try {
                input?.close()
                process?.let { child ->
                    // The guest also has a 100s watchdog, including its plugin disposal.
                    check(child.waitFor(110, TimeUnit.SECONDS)) { "Packaged MCP guest did not exit" }
                    check(child.exitValue() == 0) { "Packaged MCP guest cleanup failed: ${child.exitValue()}" }
                }
            } finally {
                script.delete()
                stderr.delete()
                File(context.cacheDir, "legado-mcp-$id").deleteRecursively()
            }
        }
    }

    private fun connection(endpoint: LegadoMcpGuest.Endpoint, authenticated: Boolean = true) =
        (URL("http://127.0.0.1:${endpoint.port}/mcp").openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 15_000
            if (authenticated) endpoint.token?.let { setRequestProperty("X-Legado-Token", it) }
        }

    private fun await(timeoutMs: Long, label: String, predicate: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            check(android.os.SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            Thread.sleep(200)
        }
    }
}
