package io.github.ccch1mneyyy.dsh_app.update.privileged

import android.os.Build
import android.system.OsConstants

/** Keep descriptors out of child processes, including on Android 8.0. */
internal object SelfUpdateFileFlags {
    // Android's Linux ABI has always defined O_CLOEXEC as octal 02000000.
    // The Java OsConstants field was only exposed in API 27.
    val closeOnExec: Int
        get() = if (Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0x80000
}
