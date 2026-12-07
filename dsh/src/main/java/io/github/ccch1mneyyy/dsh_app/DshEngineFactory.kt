package io.github.ccch1mneyyy.dsh_app

import android.content.Context
import io.flutter.embedding.engine.FlutterEngine

/** Shared lazy engine entry point used by the reader host. */
object DshEngineFactory {
    const val ENGINE_ID = DshFlutterEngine.ENGINE_ID
    fun obtain(context: Context): FlutterEngine = DshFlutterEngine.getOrCreate(context)
}
