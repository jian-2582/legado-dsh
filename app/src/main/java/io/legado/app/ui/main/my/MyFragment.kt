package io.legado.app.ui.main.my

import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceGroup
import androidx.preference.Preference
import io.legado.app.R
import io.legado.app.base.BaseFragment
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.databinding.FragmentMyConfigBinding
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.config.ThemeConfig
import io.legado.app.lib.dialogs.selector
import io.legado.app.lib.prefs.NameListPreference
import io.legado.app.lib.prefs.SwitchPreference
import io.legado.app.lib.prefs.fragment.PreferenceFragment
import io.legado.app.lib.theme.primaryColor
import io.legado.app.service.McpService
import io.legado.app.service.AutoTaskScheduler
import io.legado.app.service.WebService
import io.legado.app.ui.about.checkAppUpdate
import io.legado.app.ui.about.AboutActivity
import io.legado.app.ui.about.ReadRecordActivity
import io.legado.app.ui.autoTask.AutoTaskActivity
import io.legado.app.ui.book.bookmark.AllBookmarkActivity
import io.legado.app.ui.book.source.manage.BookSourceActivity
import io.legado.app.ui.book.toc.rule.TxtTocRuleActivity
import io.legado.app.ui.config.ConfigActivity
import io.legado.app.ui.config.ConfigTag
import io.legado.app.ui.dict.rule.DictRuleActivity
import io.legado.app.ui.file.FileManageActivity
import io.legado.app.ui.main.MainFragmentInterface
import io.legado.app.ui.replace.ReplaceRuleActivity
import io.legado.app.utils.LogUtils
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.observeEventSticky
import io.legado.app.utils.openUrl
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.sendToClip
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.showHelp
import io.legado.app.utils.startActivity
import io.legado.app.utils.viewbindingdelegate.viewBinding

class MyFragment() : BaseFragment(R.layout.fragment_my_config), MainFragmentInterface {

    constructor(position: Int) : this() {
        val bundle = Bundle()
        bundle.putInt("position", position)
        arguments = bundle
    }

    override val position: Int? get() = arguments?.getInt("position")

    private val binding by viewBinding(FragmentMyConfigBinding::bind)

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        setSupportToolbar(binding.titleBar.toolbar)
        val fragmentTag = "prefFragment"
        var preferenceFragment = childFragmentManager.findFragmentByTag(fragmentTag)
        if (preferenceFragment == null) preferenceFragment = MyPreferenceFragment()
        childFragmentManager.beginTransaction()
            .replace(R.id.pre_fragment, preferenceFragment, fragmentTag).commit()
    }

    override fun onCompatCreateOptionsMenu(menu: Menu) {
        menuInflater.inflate(R.menu.main_my, menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem) {
        when (item.itemId) {
            R.id.menu_help -> showHelp("appHelp")
            R.id.menu_customize_my -> (childFragmentManager.findFragmentByTag("prefFragment")
                as? MyPreferenceFragment)?.showCustomization()
        }
    }

    /**
     * 配置
     */
    class MyPreferenceFragment : PreferenceFragment(),
        SharedPreferences.OnSharedPreferenceChangeListener {

        private val isMore: Boolean
            get() = activity?.intent?.getStringExtra("configTag") == ConfigTag.MY_MORE
        private lateinit var customization: MultiSelectListPreference

        fun showCustomization() = onDisplayPreferenceDialog(customization)

        private fun applyVisibility(group: PreferenceGroup = preferenceScreen) {
            val moreItems = customization.values
            repeat(group.preferenceCount) { index ->
                val preference = group.getPreference(index)
                if (preference is PreferenceGroup) {
                    applyVisibility(preference)
                    preference.isVisible = (0 until preference.preferenceCount)
                        .any { preference.getPreference(it).isVisible }
                } else {
                    preference.isVisible = when (preference.key) {
                        PreferKey.myMoreItems -> false
                        "myMore", "exit" -> !isMore
                        // 服务开关始终显示在「我的」页，不受自定义更多项影响。
                        // 否则读者会找不到入口，服务也就永远开不起来。
                        "webService", "mcpService", "dshAssistant" -> !isMore
                        else -> (preference.key in moreItems) == isMore
                    }
                }
            }
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            // 不要再拿 isRun / isServing 回写偏好：webService/mcpService 代表的是
            // 「用户要不要这个服务」，而不是「此刻进程里它在不在跑」。
            // 回写会把进程重启后的自动恢复意图抹掉——服务没起时进一次设置页，
            // 用户的「开」就被改成「关」，之后再也不自恢复（这是老坑，v22f 前一直存在）。
            // 现在：开关只按偏好显示；真实运行状态只体现在 summary 的地址/描述上。
            addPreferencesFromResource(R.xml.pref_main)
            if (isMore) activity?.setTitle(R.string.reader_menu_more)
            val available = mutableListOf<Preference>()
            fun collect(group: PreferenceGroup) {
                repeat(group.preferenceCount) { index ->
                    val preference = group.getPreference(index)
                    if (preference is PreferenceGroup) collect(preference)
                    else if (preference.key !in setOf("exit", "myMore")) available.add(preference)
                }
            }
            collect(preferenceScreen)
            customization = MultiSelectListPreference(requireContext()).apply {
                key = PreferKey.myMoreItems
                title = getString(R.string.customize_my)
                dialogTitle = getString(R.string.my_more_items)
                entries = available.map { it.title }.toTypedArray()
                entryValues = available.map { it.key }.toTypedArray()
                setDefaultValue(setOf("check_update", "check_beta_update"))
                isVisible = false
            }
            preferenceScreen.addPreference(customization)
            applyVisibility()
            // 偏好不再被 isRun 回写，这里显式把开关校准成服务的真实状态。
            findPreference<SwitchPreference>(PreferKey.webService)?.let {
                // 不写 isChecked：TwoStatePreference.setChecked 会 persistBoolean，
                // 探活只要有一次 false 就把用户的「开」永久改成「关」。
                // 开关显示交给偏好本身，真实运行状态只体现在 summary。
                it.summary = if (WebService.isServing(it.context)) {
                    WebService.hostAddress
                } else {
                    getString(R.string.web_service_desc)
                }
            }
            findPreference<SwitchPreference>("webService")?.onLongClick {
                if (!WebService.isServing(requireContext())) {
                    return@onLongClick false
                }
                context?.selector(arrayListOf("复制地址", "浏览器打开")) { _, i ->
                    when (i) {
                        0 -> context?.sendToClip(it.summary.toString())
                        1 -> context?.openUrl(it.summary.toString())
                    }
                }
                true
            }
            observeEventSticky<String>(EventBus.WEB_SERVICE) {
                findPreference<SwitchPreference>(PreferKey.webService)?.let {
                    it.summary = if (WebService.isServing(it.context)) {
                        WebService.hostAddress
                    } else {
                        getString(R.string.web_service_desc)
                    }
                }
            }
            findPreference<SwitchPreference>(PreferKey.mcpService)?.let {
                // 同上：不写 isChecked，避免把探活结果持久化回偏好。
                it.summary = if (McpService.isServing()) {
                    McpService.hostAddress
                } else {
                    getString(R.string.mcp_service_desc)
                }
                it.onLongClick {
                    if (!McpService.isServing()) return@onLongClick false
                    context?.sendToClip(it.summary.toString())
                    true
                }
            }
            observeEventSticky<String>(EventBus.MCP_SERVICE) {
                findPreference<SwitchPreference>(PreferKey.mcpService)?.let {
                    it.summary = if (McpService.isServing()) {
                        McpService.hostAddress
                    } else {
                        getString(R.string.mcp_service_desc)
                    }
                }
            }
            // 自动恢复服务：应用被重装或进程重启后，服务不会自己回来。
            // 只要偏好里是「开」，进到这一页就把服务拉起来，省得读者每次手动点。
            if (isAdded && !isMore) {
                if (!WebService.isServing(requireContext())
                    && requireContext().getPrefBoolean(PreferKey.webService)
                ) {
                    WebService.restart(requireContext())
                }
                if (!McpService.isServing() && requireContext().getPrefBoolean(PreferKey.mcpService)) {
                    runCatching { McpService.start(requireContext()) }
                }
            }
            findPreference<NameListPreference>(PreferKey.themeMode)?.let {
                it.setOnPreferenceChangeListener { _, _ ->
                    view?.post { ThemeConfig.applyDayNight(requireContext()) }
                    true
                }
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            listView.setEdgeEffectColor(primaryColor)
        }

        override fun onResume() {
            super.onResume()
            preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
            customization.values = preferenceManager.sharedPreferences?.getStringSet(PreferKey.myMoreItems,
                setOf("check_update", "check_beta_update")).orEmpty()
            applyVisibility()
        }

        override fun onPause() {
            preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
            super.onPause()
        }

        override fun onSharedPreferenceChanged(
            sharedPreferences: SharedPreferences?,
            key: String?
        ) {
            when (key) {
                PreferKey.myMoreItems -> {
                    customization.values = sharedPreferences?.getStringSet(key,
                        setOf("check_update", "check_beta_update")).orEmpty()
                    applyVisibility()
                }
                PreferKey.webService -> {
                    if (requireContext().getPrefBoolean("webService")) {
                        WebService.start(requireContext())
                    } else {
                        WebService.stop(requireContext())
                    }
                }

                PreferKey.mcpService -> {
                    if (requireContext().getPrefBoolean(PreferKey.mcpService)) {
                        McpService.start(requireContext())
                    } else {
                        McpService.stop(requireContext())
                    }
                }

                PreferKey.autoTaskService -> {
                    val appContext = requireContext().applicationContext
                    if (appContext.getPrefBoolean(PreferKey.autoTaskService)) {
                        Coroutine.async { AutoTaskScheduler.refresh(appContext) }
                    } else {
                        AutoTaskScheduler.cancelAll(appContext)
                    }
                }

                "recordLog" -> LogUtils.upLevel()
            }
        }

        override fun onPreferenceTreeClick(preference: Preference): Boolean {
            when (preference.key) {
                "myMore" -> startActivity<ConfigActivity> { putExtra("configTag", ConfigTag.MY_MORE) }
                "check_update" -> checkAppUpdate()
                "check_beta_update" -> checkAppUpdate(beta = true)
                "bookSourceManage" -> startActivity<BookSourceActivity>()
                "autoTaskManage" -> startActivity<AutoTaskActivity>()
                "replaceManage" -> startActivity<ReplaceRuleActivity>()
                "dictRuleManage" -> startActivity<DictRuleActivity>()
                "txtTocRuleManage" -> startActivity<TxtTocRuleActivity>()
                "bookmark" -> startActivity<AllBookmarkActivity>()
                "setting" -> startActivity<ConfigActivity> {
                    putExtra("configTag", ConfigTag.OTHER_CONFIG)
                }

                "web_dav_setting" -> startActivity<ConfigActivity> {
                    putExtra("configTag", ConfigTag.BACKUP_CONFIG)
                }

                "theme_setting" -> startActivity<ConfigActivity> {
                    putExtra("configTag", ConfigTag.THEME_CONFIG)
                }

                "fileManage" -> startActivity<FileManageActivity>()
                "readRecord" -> startActivity<ReadRecordActivity>()
                "about" -> startActivity<AboutActivity>()
                // 内嵌 DSH Go：同一个 APK 里的 Flutter 界面。agent 通过
                // 本机 1122/1236 端口拿到书架、目录、正文并写回章节。
                "dshAssistant" -> startActivity(
                    Intent(requireContext(), io.github.ccch1mneyyy.dsh_app.MainActivity::class.java)
                )
                "exit" -> activity?.finish()
            }
            return super.onPreferenceTreeClick(preference)
        }


    }
}
