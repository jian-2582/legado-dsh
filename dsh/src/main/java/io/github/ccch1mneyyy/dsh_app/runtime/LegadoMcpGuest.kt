package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * The reading half of this app, made visible to the agent.
 *
 * Legado's MCP server (bookshelf / chapter list / chapter text / current reading context /
 * rewrite & revert / book sources / full app control) listens on the phone loopback. PRoot does
 * not isolate the network, so the engine can reach it at 127.0.0.1. Registering it with DSH's
 * built-in `dsh-mcp-client` makes every tool a first-class agent tool named `mcp__legado__*`:
 * a new user opens "AI 助手" and simply asks about the chapter they are reading, with no manual
 * MCP setup, no port numbers and no knowledge that two codebases exist.
 *
 * The overlay is written at every engine start (no rootfs rebuild) and passed with --patch on
 * normal launches only, never in safe mode, and only when the file is in place. The port follows
 * the host app's own `mcpPort` preference. The app-owned bridge reloads its endpoint after the
 * reading service changes its port or credentials, replacing just the MCP plugin instance.
 * A failed connection leaves DSH running with the rest of its tools intact.
 *
 * Tool restriction is DSH's own job (its preset / permission picker in the chat UI); this
 * overlay only contributes Legado's tools and never touches the agent's preset declarations.
 */
object LegadoMcpGuest {
    const val PATCH = "/opt/dsh-app/legado/reading.patch.yml"
    const val CLIENT = "/opt/dsh-app/legado/reading-client.mjs"
    const val ENDPOINT = "/opt/dsh-app/legado/reading.endpoint.json"

    /** Implemented by the reading host; keeps its service and credential policy in one place. */
    interface Host {
        fun prepareReadingMcp(): Endpoint
    }

    /** Printable ASCII survives Node Fetch, Android HTTP clients and browser header encoding alike. */
    fun isValidToken(token: String): Boolean = token.isNotBlank() && token.all { it in ' '..'~' }

    data class Endpoint(val port: Int, val token: String?) {
        init {
            require(port in 1024..65530) { "invalid reading MCP port" }
            require(token == null || isValidToken(token)) {
                "invalid reading MCP header value"
            }
        }
    }

    private const val WEB_PATCH_ARG = "--patch /etc/dsh-app/dsh-web.patch.yml"
    private const val DSH_WEB = "/usr/local/bin/dsh web"

    internal fun patchYaml() = """# dsh-app: reading tools, rewritten at every engine start (edits do not survive).
# The bridge reloads the app-private endpoint when the reading service changes configuration.
- insert:
    - id: mcp-legado-reading
      name: '$CLIENT'
      config:
        toolCallTimeoutMs: 120000
        failOnStartupError: false
        reconnect:
          enabled: true
          maxAttempts: 20
"""

    /** The launch shell command with the overlay after the app's own one; null on a non-web launch. */
    fun launchArg(arg: String): String? {
        val web = arg.indexOf("$DSH_WEB ")
        if (web < 0 || arg.indexOf("$DSH_WEB ", web + 1) >= 0 || arg.contains("--profile")) return null
        val patch = arg.indexOf(WEB_PATCH_ARG, web)
        val at = if (patch >= 0 && arg.indexOf(WEB_PATCH_ARG, patch + 1) < 0) patch + WEB_PATCH_ARG.length else web + DSH_WEB.length
        return arg.substring(0, at) + " --patch $PATCH" + arg.substring(at)
    }

    fun file(rootfs: File) = File(rootfs, PATCH.removePrefix("/"))

    /** Writes the overlay; false when it could not be written, so this launch leaves it out. */
    @Synchronized
    fun writeFiles(context: Context, rootfs: File): Boolean {
        val target = file(rootfs)
        return try {
            val dir = target.parentFile ?: throw IOException("no parent for ${target.path}")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create ${dir.path}")
            val host = context.applicationContext as? Host
                ?: throw IOException("reading MCP host is not configured")
            val endpoint = host.prepareReadingMcp()
            context.assets.open("legado/reading-client.mjs").use { source ->
                writeIfChanged(File(rootfs, CLIENT.removePrefix("/")), source.readBytes())
            }
            writeEndpoint(rootfs, endpoint)
            writeIfChanged(target, patchYaml().toByteArray(Charsets.UTF_8))
            true
        } catch (_: Exception) {
            target.delete()
            false
        }
    }

    /** Refresh a configured engine's connection without stopping its conversations or other tools. */
    @Synchronized
    fun refreshEndpoint(context: Context, endpoint: Endpoint): Boolean {
        val rootfs = File(context.filesDir, "runtime/rootfs")
        if (!file(rootfs).isFile) return true // No configured engine yet; writeFiles seeds its first launch.
        return try {
            writeEndpoint(rootfs, endpoint)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun writeEndpoint(rootfs: File, endpoint: Endpoint) {
        val json = JSONObject().put("port", endpoint.port).put("token", endpoint.token ?: JSONObject.NULL)
        writeIfChanged(File(rootfs, ENDPOINT.removePrefix("/")), json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun restrictAccess(file: File) {
        // One chmod applies exactly 0600 without briefly removing the owner's read access.
        Os.chmod(file.path, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
    }

    /** Sibling temp file renamed over [target]; only a regular file is compared (never a link). */
    private fun writeIfChanged(target: File, bytes: ByteArray) {
        if (Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS) && target.readBytes().contentEquals(bytes)) {
            restrictAccess(target)
            return
        }
        val tmp = File(target.parentFile, ".${target.name}.dsh-app-${System.nanoTime()}.tmp")
        try {
            tmp.writeBytes(bytes)
            restrictAccess(tmp)
            if (!tmp.renameTo(target)) throw IOException("could not replace ${target.path}")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
