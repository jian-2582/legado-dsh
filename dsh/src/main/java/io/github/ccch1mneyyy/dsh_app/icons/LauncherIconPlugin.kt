package io.github.ccch1mneyyy.dsh_app.icons

import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.github.ccch1mneyyy.dsh_app.MainActivity
import io.github.ccch1mneyyy.dsh_app.launch.LaunchThemeSync
import io.github.ccch1mneyyy.dsh_app.shortcuts.SharedShortcuts
import io.github.ccch1mneyyy.dsh_app.shortcuts.ShortcutsPlugin

/** DSH's picker uses the reading host's launcher transaction and actual component state. */
class LauncherIconPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    interface Host : SharedShortcuts.Host {
        fun launcherIconId(): String
        fun launcherIconResource(): Int
        fun launcherComponents(): List<ComponentName>
        fun setLauncherIcon(id: String): Boolean
    }

    private lateinit var context: Context
    private lateinit var methods: MethodChannel
    private val main = Handler(Looper.getMainLooper())
    private var probe: LauncherIconProbe? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, CHANNEL).also { it.setMethodCallHandler(this) }
        probe = LauncherIconProbe.register(context, this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods.setMethodCallHandler(null)
        probe?.unregister()
        probe = null
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (call.method != "state" && call.method != "set") {
            result.notImplemented()
            return
        }
        val id = (call.arguments as? Map<*, *>)?.get("id") as? String
        if (call.method == "set" && id !in LauncherIcons.variants) {
            result.error("unknown", null, null)
            return
        }
        ShortcutsPlugin.worker.execute {
            try {
                val host = host(context)
                if (call.method == "set") check(host.setLauncherIcon(requireNotNull(id)))
                val current = host.launcherIconId()
                if (call.method == "set") check(current == id)
                val state = mapOf(
                    "current" to current.takeIf { it in LauncherIcons.variants },
                    "hostIcon" to (current !in LauncherIcons.variants),
                    "mask" to maskOutline(),
                )
                main.post {
                    MainActivity.current?.get()?.let(LaunchThemeSync::sync)
                    result.success(state)
                }
            } catch (_: Exception) {
                main.post { result.error("failed", null, null) }
            }
        }
    }

    companion object {
        const val CHANNEL = "dsh/launcher_icon"
        private const val MASK_POINTS = 240
        private const val MASK_SIZE = 100f

        internal fun host(context: Context): Host = context.applicationContext as Host
        fun current(context: Context): String = host(context).launcherIconId()
        internal fun iconResource(context: Context): Int = host(context).launcherIconResource()
        fun entry(context: Context): ComponentName? = SharedShortcuts.entry(context)

        private fun maskOutline(): List<Double>? = try {
            val mask: Path = AdaptiveIconDrawable(ColorDrawable(0), ColorDrawable(0)).iconMask
            val measure = PathMeasure(mask, true)
            val length = measure.length
            if (length <= 0f) null else {
                val pos = FloatArray(2)
                val points = ArrayList<Double>(MASK_POINTS * 2)
                for (i in 0 until MASK_POINTS) {
                    measure.getPosTan(length * i / MASK_POINTS, pos, null)
                    points += (pos[0] / MASK_SIZE).toDouble()
                    points += (pos[1] / MASK_SIZE).toDouble()
                }
                points
            }
        } catch (_: Exception) {
            null
        }
    }
}
