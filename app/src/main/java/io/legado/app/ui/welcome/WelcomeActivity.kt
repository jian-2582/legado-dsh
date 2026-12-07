package io.legado.app.ui.welcome

import android.content.Intent
import android.os.Bundle
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.lifecycleScope
import io.legado.app.base.BaseActivity
import io.legado.app.constant.PreferKey
import io.legado.app.constant.Theme
import io.legado.app.data.appDb
import io.legado.app.databinding.ActivityWelcomeBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ThemeConfig
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.main.MainActivity
import io.legado.app.utils.BitmapUtils
import io.legado.app.utils.fullScreen
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.getPrefString
import io.legado.app.utils.setStatusBarColorAuto
import io.legado.app.utils.startActivity
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import io.legado.app.utils.windowSize
import io.github.ccch1mneyyy.dsh_app.runtime.LaunchStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

open class WelcomeActivity : BaseActivity<ActivityWelcomeBinding>() {

    override val binding by viewBinding(ActivityWelcomeBinding::inflate)
    private var startMainJob: Job? = null

    private val broughtToFront: Boolean
        get() = intent.flags and Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT != 0

    override fun shouldShowWindowBackground(): Boolean =
        getPrefInt(PreferKey.welcomeShowTime, 500) != 0 && !broughtToFront

    override fun shouldCreateContentView(): Boolean {
        if (broughtToFront || getPrefInt(PreferKey.welcomeShowTime, 500) == 0) {
            if (!broughtToFront) startMainActivity()
            finish()
            return false
        }
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 本地 AI 引擎随 App 一起起：不必先点进「AI 助手」页面。
        //
        // 为什么必须放在 super.onCreate() 之前：BaseActivity.onCreate 里
        // 「if (!shouldCreateContentView()) return」会直接跳过 onActivityCreated，
        // 欢迎页时长设为 0 或从桌面重新唤起时走的就是这条早退路径 ——
        // 若把启动挂在 onActivityCreated 里，这些情况引擎就不会起。
        //
        // 为什么原来不生效：融合后开机走的是阅读 App 的 WelcomeActivity，
        // DSH 自己的 MainActivity 不再被创建，挂在它上面的 LaunchStart 永远跑不到，
        // 于是引擎一直要等用户进对话界面才启动。
        //
        // LaunchStart 自带「每进程只试一次」与「设置关 / 未安装 / 连续失败两次」三道闸，
        // 重复调用无害；DSH 的 MainActivity 若日后被打开，它也不会二次启动。
        runCatching { LaunchStart.onActivityCreate(this) }
        super.onCreate(savedInstanceState)
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        if (broughtToFront) {
            // 避免从桌面启动程序后，会重新实例化入口类的activity
            finish()
        } else {
            val welcomeShowTime = getPrefInt(PreferKey.welcomeShowTime, 500)
            if (welcomeShowTime == 0) {
                startMainActivity()
            } else {
                startMainJob = lifecycleScope.launch {
                    delay(welcomeShowTime.toLong())
                    startMainActivity()
                }
            }
        }
        binding.ivBook.setColorFilter(accentColor)
        binding.vwTitleLine.setBackgroundColor(accentColor)
    }

    override fun setupSystemBar() {
        fullScreen()
        setStatusBarColorAuto(backgroundColor, true, fullScreen)
        upNavigationBarColor()
    }

    override fun finish() {
        startMainJob?.cancel()
        startMainJob = null
        super.finish()
    }

    override fun upBackgroundImage() {
        val isDarkTheme = ThemeConfig.getTheme() == Theme.Dark
        val showText = if (isDarkTheme) AppConfig.welcomeShowTextDark else AppConfig.welcomeShowText
        val showIcon = if (isDarkTheme) AppConfig.welcomeShowIconDark else AppConfig.welcomeShowIcon
        binding.tvLegado.visible(showText)
        binding.ivBook.visible(showIcon)
        binding.tvGzh.visible(showText)
        if (getPrefBoolean(PreferKey.customWelcome)) {
            kotlin.runCatching {
                when (ThemeConfig.getTheme()) {
                    Theme.Dark -> {
                        getPrefString(PreferKey.welcomeImageDark)?.let { path ->
                            if (path.endsWith(".9.png")) {
                                BitmapUtils.decodeNinePatchDrawable(path)?.let {
                                    window.decorView.background = it
                                }
                            } else {
                                val size = windowManager.windowSize
                                BitmapUtils.decodeBitmap(path, size.widthPixels, size.heightPixels)?.let {
                                    window.decorView.background = it.toDrawable(resources)
                                }
                            }
                        }
                        return
                    }
                    else -> {
                        getPrefString(PreferKey.welcomeImage)?.let { path ->
                            if (path.endsWith(".9.png")) {
                                BitmapUtils.decodeNinePatchDrawable(path)?.let {
                                    window.decorView.background = it
                                }
                            } else {
                                val size = windowManager.windowSize
                                BitmapUtils.decodeBitmap(path, size.widthPixels, size.heightPixels)?.let {
                                    window.decorView.background = it.toDrawable(resources)
                                }
                            }
                        }
                        return
                    }
                }
            }
        }
        super.upBackgroundImage()
    }

    private fun startMainActivity() {
        startActivity<MainActivity>()
        if (getPrefBoolean(PreferKey.defaultToRead) && appDb.bookDao.lastReadBook != null) {
            startActivity<ReadBookActivity>()
        }
        finish()
    }

}

class Launcher1 : WelcomeActivity()
class Launcher2 : WelcomeActivity()
class Launcher3 : WelcomeActivity()
class Launcher4 : WelcomeActivity()
class Launcher5 : WelcomeActivity()
class Launcher6 : WelcomeActivity()
