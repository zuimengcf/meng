/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.preference.isEmpty
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.plugin.NetForwarder
import org.fcitx.fcitx5.android.plugin.NetPermissionPrompt
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginInfo
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.lazyRoute
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import org.fcitx.fcitx5.android.utils.toast

/**
 * 插件详情页：开关 / 运行统计 / 插件注册菜单（自定义规则等）/ 更新 / 卸载（带确认）。
 */
class PluginDetailFragment : PaddingPreferenceFragment() {

    private val args: SettingsRoute.PluginDetail by lazyRoute()

    // 安装/更新插件：选择 .meng 独立安装包。必须是 GetContent（ACTION_GET_CONTENT），
    // 不能用 OpenDocument——后者只唤起系统文档界面，第三方文件管理器不会出现在
    // 选择列表里（用户反馈「不能从其他文件管理器选择了」）。MIME 给 "*/*"，避免
    // 具体类型严格匹配把 .meng / .zip 置灰。
    private val installPluginLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) installUpdate(uri)
    }

    private fun installUpdate(uri: android.net.Uri) {
        val r = PluginHost.installMeng(uri)
        if (r.success) {
            requireContext().toast("${getString(R.string.plugin_install_ok_upgrade)} ${r.pluginId} v${r.version}")
            preferenceScreen = createPreferenceScreen()
        } else {
            requireContext().toast(getString(R.string.plugin_install_invalid) + (r.error?.let { ": $it" } ?: ""))
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        // 有意留空：这里读不到路由参数。
        //
        // MainActivity 重建（进程被回收、改语言、深色模式切换等）时，
        // super.onCreate 会先 restoreChildFragmentState 把 NavHostFragment 的子页恢复出来，
        // 那时 MainActivity.onCreate 还没跑到 `navController.graph = ...`。
        // 一旦在这里碰 args（lazyRoute 会调 getBackStackEntry），就是
        // IllegalStateException: You must call setGraph() before calling getGraph()，
        // 整个应用起不来。同类问题 FcitxPreferenceFragment 已有先例，照它的做法挪到
        // onViewCreated——那时 graph 一定已就位。
        //
        // 代价是 onViewCreated 每次回到前台都会被调用，所以下面要判一次「已经建过就跳过」。
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (preferenceScreen?.isEmpty() == false) return
        preferenceScreen = createPreferenceScreen()
    }

    private fun currentPlugin(): PluginInfo? =
        PluginHost.snapshot().firstOrNull { it.manifest.id == args.pluginId }

    private fun createPreferenceScreen(): PreferenceScreen =
        preferenceManager.createPreferenceScreen(requireContext()).apply {
            val info = currentPlugin()
            if (info == null) {
                addPreference(getString(R.string.plugin_detail_missing), getString(R.string.plugin_detail_missing_hint)) {
                    activity?.onBackPressedDispatcher?.onBackPressed()
                }
                return@apply
            }
            val m = info.manifest

            // ===== 状态 / 开关 =====
            addCategory(R.string.plugins_app) {
                isIconSpaceReserved = false
                val stateText = when (info.state) {
                    org.fcitx.fcitx5.android.plugin.PluginState.Enabled -> getString(R.string.plugin_state_enabled)
                    org.fcitx.fcitx5.android.plugin.PluginState.Disabled -> getString(R.string.plugin_state_disabled)
                    org.fcitx.fcitx5.android.plugin.PluginState.Tripped -> getString(R.string.plugin_state_tripped)
                    org.fcitx.fcitx5.android.plugin.PluginState.Incompatible -> getString(R.string.plugin_state_incompatible)
                }
                val pref = SwitchPreferenceCompat(requireContext()).apply {
                    isSingleLineTitle = false
                    title = "${m.name}  v${m.versionText.ifEmpty { m.version.toString() }}"
                    summary = stateText
                    // 插件自带 icon.xml 优先，没有则用内置名解析；两者都没有才落兜底图
                    setIcon(m.iconDrawable(requireContext()))
                    isChecked = info.state == org.fcitx.fcitx5.android.plugin.PluginState.Enabled
                    isEnabled = info.state != org.fcitx.fcitx5.android.plugin.PluginState.Incompatible
                    setOnPreferenceChangeListener { _, newValue ->
                        val checked = newValue as Boolean
                        if (info.state == org.fcitx.fcitx5.android.plugin.PluginState.Tripped && checked) {
                            PluginHost.resetBreaker(m.id)
                        }
                        PluginHost.setEnabled(m.id, checked)
                        // 状态摘要（已启用/已停用）跟着开关一起变：
                        // SwitchPreferenceCompat 只会自己更新勾选，summary 不会重算，
                        // 不重算的话这里一直是进页面时的旧文案。
                        summary = when {
                            !checked -> getString(R.string.plugin_state_disabled)
                            info.state == org.fcitx.fcitx5.android.plugin.PluginState.Tripped ->
                                getString(R.string.plugin_state_tripped)
                            else -> getString(R.string.plugin_state_enabled)
                        }
                        true
                    }
                }
                addPreference(pref)

                // ===== 联网权限（仅对声明了 net 的插件显示）=====
                //
                // 【为什么放在插件自己的详情页】用户的因果链是「这个插件要联网 ← 我在这
                // 个插件上做决定」，而不是「我去一个叫『插件联网』的总表里找它」。
                // 总表留着做审计台（看请求日志、关总闸），但授权动作要落在插件身边。
                //
                // 【判据为什么是 netEnabled】`net` 声明是插件的**申请**：它主动告诉宿主
                // 「我可能需要网络」。宿主不需要、也不应该去猜别的能力要不要网络——
                // 那是把插件的责任揽到宿主身上。短链展开要让宿主代为发请求时，
                // 插件就得在 manifest 里声明 net（link-tools v1.10 起已声明）。
                if (m.netEnabled) {
                    val allowed = NetForwarder.pluginEnabled(requireContext(), m.id)
                    val globalOn = NetForwarder.globalEnabled(requireContext())
                    val netPref = SwitchPreferenceCompat(requireContext()).apply {
                        isSingleLineTitle = false
                        title = getString(R.string.plugin_allow_network)
                        // 摘要要能解释「为什么开了还不生效」：总闸关着时插件开关
                        // 是无意义的，但直接禁用开关会让用户不知道去哪开总闸。
                        summary = when {
                            !globalOn -> getString(R.string.plugin_allow_network_global_off)
                            else -> getString(R.string.plugin_allow_network_hint)
                        }
                        isChecked = allowed
                        setOnPreferenceChangeListener { _, newValue ->
                            val on2 = newValue as Boolean
                            if (on2 && !globalOn) {
                                // 用户在这里想允许，但总闸关着——先问要不要一起开。
                                // 否则会出现「我明明打开了，怎么还是不能用」。
                                android.app.AlertDialog.Builder(requireContext())
                                    .setTitle(R.string.plugin_allow_network_global_off_title)
                                    .setMessage(R.string.plugin_allow_network_global_off_message)
                                    .setPositiveButton(R.string.plugin_allow_network_global_off_open) { _, _ ->
                                        NetForwarder.setGlobalEnabled(requireContext(), true)
                                        NetForwarder.setPluginEnabled(requireContext(), m.id, true)
                                        preferenceScreen = createPreferenceScreen()
                                    }
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .show()
                                return@setOnPreferenceChangeListener false
                            }
                            NetForwarder.setPluginEnabled(requireContext(), m.id, on2)
                            // 手动允许后清掉「不再询问」：否则用户哪天关掉再想开，
                            // 就再也等不到那次自动申请，只能自己记得来这儿点。
                            if (on2) NetPermissionPrompt.clearDontAsk(requireContext(), m.id)
                            true
                        }
                    }
                    addPreference(netPref)
                }
            }

            // ===== 插件注册菜单 =====
            // 语言包+编辑语义全由插件注册（menu.editType/title/editorTitle/hint），宿主零特判
            if (m.menus.isNotEmpty()) {
                addCategory(R.string.plugin_menus) {
                    isIconSpaceReserved = false
                    m.menus.forEach { menu ->
                        when (menu.type) {
                            "toggle" -> {
                                val tp = SwitchPreferenceCompat(requireContext()).apply {
                                    isSingleLineTitle = false
                                    title = menu.title
                                    isChecked = PluginHost.menuSwitchValue(m.id, menu)
                                    setOnPreferenceChangeListener { _, newValue ->
                                        PluginHost.setMenuSwitchValue(m.id, menu, newValue as Boolean)
                                        true
                                    }
                                }
                                addPreference(tp)
                            }
                            // text + editType 表示可编辑（行列表/键值映射）
                            "probe" -> {
                                // 连通性测试：点一下跑插件自己的 probe，把报告弹出来。
                                //
                                // 【为什么要接上这一段】`PluginMenu.type` 的文档早就写着
                                // 「probe=连通性测试（点击后调插件 probe()）」，[PluginHost.probeOf]
                                // 也实现了——但这里只有 toggle 和 else 两个分支，probe 落进
                                // else 的 editType 判断（它是 null），于是用户看到的是一句
                                // 「当前版本暂不支持」。三段（manifest 语义、host 实现、UI 分派）
                                // 各写各的，中间断了两处，症状就是「功能明明做了却没有入口」。
                                addPreference(menu.title) {
                                    // 【为什么挂点击而不是做成开关】它是一次性动作，
                                    // 不是状态。做成开关会让用户以为它"开着"就在持续检测。
                                    setOnPreferenceClickListener {
                                        requireContext().toast(getString(R.string.plugin_probe_running))
                                        // 后台线程：probe 会真的发 HTTP（脚本版还要跑
                                        // 整个 net 指令循环），在主线程跑一次超时就是明显卡顿。
                                        Thread {
                                            val report = runCatching {
                                                PluginHost.probeOf(m.id)
                                            }.getOrElse { e ->
                                                getString(
                                                    R.string.plugin_probe_failed,
                                                    e.message ?: e.javaClass.simpleName,
                                                )
                                            }
                                            // 回到主线程弹结果：Toast/Dialog 都必须在主线程。
                                            // 【为什么要判 isAdded】用户很可能在等结果时切走了
                                            // 页面，那时 activity 已 detach，直接 show 会崩。
                                            requireActivity().runOnUiThread {
                                                if (!isAdded) return@runOnUiThread
                                                showProbeResult(menu, report)
                                            }
                                        }.start()
                                        true
                                    }
                                }
                            }
                            else -> addPreference(menu.title) {
                                when (menu.editType) {
                                    "lines" -> openLineEditor(m, menu)
                                    "kv" -> openKvEditor(m, menu)
                                    else -> requireContext().toast(getString(R.string.plugin_menu_unimplemented))
                                }
                            }
                        }
                    }
                }
            }

            // ===== 快捷命令（manifest.commands）=====
            //
            // 【为什么要在详情页列出来】命令是敲在输入框里的，用户平时看不到
            // 「这个插件占了哪些名字」。等到他敲 `.c` 被 Toast 通知「撞名了」才知道，
            // 那时他已经记住了这条命令、也已经在用了——代价是「以前好用的命令突然坏了」。
            // 在这里提前摊开，撞名在装/启用插件的那一刻就能看见。
            //
            // 【为什么冲突挂在具体某一条命令下，而不是整个分类报一句】一个插件可能
            // 有三十条命令，撞的通常只有一两条。整块报警会让用户以为整个插件都废了，
            // 于是去关掉它——连带那些好用的命令一起没了。
            if (m.commands.isNotEmpty()) {
                // 【折叠成二级页】命令是插件作者声明的一整批，动辄十几条；
                // 详情页还有开关/联网/设置/统计/操作要放，命令全平铺时页面被顶得老长。
                // 命令 ≥6 条时折叠成一行入口，进二级页逐条管理（改名/停用）；
                // 少于 6 条保持平铺——两三条命令还要多跳一页，反而更烦。
                if (m.commands.size >= 6) {
                    // 撞名按**命令**计数，不按写法计数：同一命令的三个别名撞了，
                    // 那是一件事（用户只要改一次名），不是三件。
                    val eff = PluginHost.effectiveCommands(m)
                    val conflictCount = m.commands.count { c ->
                        val probe = eff.firstOrNull { n ->
                            c.allNames.any { it.equals(n, ignoreCase = true) }
                        } ?: return@count false
                        org.fcitx.fcitx5.android.plugin.CommandRouter.ownersOf(probe)
                            .any { it != m.id }
                    }
                    // 【分母为什么是命令条数而不是写法数】别名不是独立命令。
                    // 33 个写法其实只有 11 条命令，拿 33 当分母会让「生效 33/33」
                    // 显得这插件有三十多个功能，与它实际能做十一件事对不上。
                    val total = m.commands.size
                    val alive = m.commands.count { !PluginHost.commandDisabled(m.id, it.name) }
                    val aliasCount = m.commands.sumOf { it.aliases.size }
                    val summary = buildString {
                        append("$alive/$total 条生效")
                        if (aliasCount > 0) append(" · $aliasCount 个别名")
                        if (conflictCount > 0) append(" · $conflictCount 条撞名")
                    }
                    addPreference(getString(R.string.plugin_commands), summary) {
                        navigateWithAnim(SettingsRoute.PluginCommands(m.id))
                    }
                } else {
                    addCategory(R.string.plugin_commands) {
                        isIconSpaceReserved = false
                        // 判定与真正路由共用 ownersOf，避免「详情页说没冲突、真敲却说冲突」
                        m.commands.forEach { c ->
                            // 别名全部摊在标题里：`.汇率 / .rate / .fx`。用户要能一眼
                            // 看到「这几个都是同一个东西」，而不是以为它占了三行。
                            val names = c.allNames.joinToString(" / ") { ".$it" }
                            // 冲突按「这条命令当前生效的写法」判——别名是一体的，
                            // 拿任意一个去查结果相同。
                            val probe = PluginHost.effectiveCommands(m).firstOrNull { n ->
                                c.allNames.any { it.equals(n, ignoreCase = true) }
                            }
                            val others = probe?.let {
                                org.fcitx.fcitx5.android.plugin.CommandRouter.ownersOf(it)
                                    .filter { id -> id != m.id }
                            } ?: emptyList()
                            addPreference(
                                names,
                                when {
                                    probe == null -> getString(R.string.plugin_commands_disabled)
                                    others.isNotEmpty() ->
                                        getString(R.string.plugin_commands_conflict, others.joinToString("、"))
                                    c.hint.isNotEmpty() -> c.hint
                                    c.label.isNotEmpty() -> c.label
                                    else -> getString(R.string.plugin_commands_ok)
                                },
                            )
                        }
                        // 说明放在最后一行：先看到自己有哪些命令，再读规则
                        addPreference(getString(R.string.plugin_commands), getString(R.string.plugin_commands_hint))
                    }
                }
            }

            // ===== 插件自定义设置（插件 manifest 声明，宿主存储）=====
            //
            // 【为什么不只是一个 flat 列表】AI 助手有 50 项设置分 8 组，全平铺时：
            //  - 找「最大 token」要滚几十行，且看不出哪些项相互关联；
            //  - 密钥明文写在摘要里，投屏/借人时直接泄漏；
            //  - 提示词是几百字长段落，塞进单行 EditText 根本没法改。
            // 所以按 manifest 的 group 分块渲染，并给 secret/multiline 各自的呈现方式。
            //
            // 【二级菜单：设置多的插件折叠成组入口】组数 ≥3 且设置项 ≥12 时，
            // 每组一行入口（显示组名+条数），点按进入 PluginSettingsFragment 只看这一组。
            // 小插件（不到阈值）保持原样直出——两三个开关还要多跳一页，比平铺更烦。
            if (m.settings.isNotEmpty()) {
                // 按 group 聚合，保持 manifest 声明顺序（LinkedHashMap）。
                // group 留空的（旧插件没写）→ 归入「基础设置」，和原来一个分类时一样。
                val basicLabel = getString(R.string.plugin_settings_basic)
                val grouped = LinkedHashMap<String, MutableList<org.fcitx.fcitx5.android.plugin.PluginSetting>>()
                m.settings.forEach { st ->
                    val g = st.group.ifBlank { basicLabel }
                    grouped.getOrPut(g) { mutableListOf() }.add(st)
                }
                if (grouped.size >= 3 && m.settings.size >= 12) {
                    // 折叠模式：每组一行入口。摘要显示「几项」+ 该组前两项的标签，
                    // 让用户不进子页也能大概知道这组管什么。
                    grouped.forEach { (groupName, items) ->
                        val summary = "${items.size} 项 · " + items.take(2).map { it.label }.joinToString(" / ")
                        addPreference(groupName, summary) {
                            navigateWithAnim(SettingsRoute.PluginSettings(m.id, groupName))
                        }
                    }
                } else {
                    grouped.forEach { (groupName, items) ->
                        addCategory(groupName) {
                            isIconSpaceReserved = false
                            items.forEach { st -> settingPrefs.addSettingItem(this, m, st) }
                        }
                    }
                }
            }

            // ===== 运行统计 =====
            addCategory(R.string.plugin_stats) {
                isIconSpaceReserved = false
                val s = info.stats
                addPreference(getString(R.string.plugin_stat_calls), s.calls.toString())
                addPreference(getString(R.string.plugin_stat_failures), s.failures.toString())
                addPreference(getString(R.string.plugin_stat_avg_ms),
                    if (s.calls > 0) "%.1f ms".format(s.totalMillis.toDouble() / s.calls) else "-")
            }

            // ===== 操作 =====
            val builtin = PluginHost.isNative(m.id)
            addCategory(R.string.plugin_operations) {
                isIconSpaceReserved = false
                // 【关于「转正」】它不再是用户能点的一个动作。
                //
                // 转正的实质是「把插件的行为从 plugin.js 改成 Kotlin 代码」，
                // 那是编译期的事——一个人没法在运行时把一段脚本变成一段原生代码，
                // 那需要一个写代码的人。所以这里不给按钮，只把事实说清楚：
                // 内置插件从哪来、为什么删不掉、想要第三方版本该怎么办。
                if (builtin) {
                    addPreference(
                        "内置插件（随应用提供）",
                        "实现编在应用里，随安装自动加载。不可卸载、不会被外部同名包覆盖"
                    ) {
                        android.app.AlertDialog.Builder(requireContext())
                            .setTitle("关于内置插件")
                            .setMessage(
                                "《${m.name}》是随应用提供的内置插件，它的行为由应用自身的代码实现，" +
                                    "不依赖脚本引擎。\n\n" +
                                    "因此：\n" +
                                    "· 它随应用安装就存在，不需要单独安装\n" +
                                    "· 不可卸载（删掉等于删掉应用自身的一段功能）\n" +
                                    "· 外部打包的同 id 插件无法覆盖它\n\n" +
                                    "如果不想用它，可以在插件列表里停用它——停用后它的所有能力" +
                                    "（粘贴处理、面板、按键行为）都立即停止，效果与卸载其他插件一致。"
                            )
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                }
                addPreference(R.string.plugin_update) {
                    if (builtin) {
                        // 内置插件的「更新」就是装新版本应用——它的代码在 APK 里，
                        // 一个 .meng 包更新不了它。说清楚，别让用户白下一个包。
                        android.app.AlertDialog.Builder(requireContext())
                            .setTitle("内置插件随应用更新")
                            .setMessage(
                                "《${m.name}》的实现编在应用里，不能通过安装插件包更新。\n\n" +
                                    "它随输入法本身的版本一起升级：装上新版输入法，它自然就是新版。\n" +
                                    "现在去装一个 .meng 包，会因为 id 被内置插件占用而被拒绝。"
                            )
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                        return@addPreference
                    }
                    installPluginLauncher.launch("*/*")
                }
                addPreference(R.string.plugin_uninstall) {
                    if (builtin) {
                        // 内置插件拒绝卸载：它的实现是应用自身的一段代码，删不掉。
                        // 想让它不起作用，正确动作是「停用」——效果与卸载其他插件一致，
                        // 而且随时能恢复。这里直接说这一条，不提做不到的事。
                        android.app.AlertDialog.Builder(requireContext())
                            .setTitle("内置插件不可卸载")
                            .setMessage(
                                "《${m.name}》随应用提供，是应用自身功能的一部分，无法单独卸载。\n\n" +
                                    "如果不想用它，请回到插件列表把它「停用」——停用后它不再处理粘贴、" +
                                    "不会出现在面板里、按键也不会触发它的规则，与卸载其他插件效果相同。" +
                                    "想恢复时再启用即可。"
                            )
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                        return@addPreference
                    }
                    android.app.AlertDialog.Builder(requireContext())
                        .setTitle(getString(R.string.plugin_uninstall_confirm_title))
                        .setMessage(getString(R.string.plugin_uninstall_confirm_message, m.name))
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            if (PluginHost.uninstall(m.id)) {
                                requireContext().toast(R.string.plugin_uninstall_ok)
                                activity?.onBackPressedDispatcher?.onBackPressed()
                            } else {
                                requireContext().toast(R.string.plugin_uninstall_failed)
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
        }

    /** 设置项渲染与分组子页（PluginSettingsFragment）共用一份，保证两入口一致 */
    private val settingPrefs by lazy {
        PluginSettingPrefs(this, args.pluginId) { preferenceScreen = createPreferenceScreen() }
    }

    /**
     * 把连通性测试的报告弹给用户。
     *
     * 【为什么用对话框而不是 Toast】报告是多行文本（每个请求一行、带状态码与
     * 失败原因），Toast 会把换行压成一行、几秒后消失。用户恰恰需要**停下来读**
     * 到底哪一步没通，可滚动的对话框是唯一合适的形式。
     */
    private fun showProbeResult(menu: org.fcitx.fcitx5.android.plugin.PluginMenu, report: String?) {
        val ctx = context ?: return
        // null 是「这个插件不提供连通性测试」的正常返回，不是错误。
        // 区分开来，否则用户会以为插件坏了。
        val text = report?.takeIf { it.isNotBlank() }
            ?: getString(R.string.plugin_probe_unsupported)
        android.app.AlertDialog.Builder(ctx)
            .setTitle(menu.title)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** 通用行列表编辑器：每行一项（如自定义规则），存 customRules，语言包由插件注册 */
    private fun openLineEditor(m: org.fcitx.fcitx5.android.plugin.PluginManifest, menu: org.fcitx.fcitx5.android.plugin.PluginMenu) {
        val current = PluginHost.customRules(m.id).joinToString("\n")
        val input = android.widget.EditText(requireContext()).apply {
            setText(current)
            hint = menu.hint ?: "每行一项"
            gravity = android.view.Gravity.TOP
            setPadding(40, 40, 40, 40)
            textSize = 14f
        }
        val scroll = android.widget.ScrollView(requireContext()).apply { addView(input) }
        android.app.AlertDialog.Builder(requireContext())
            .setTitle(menu.editorTitle ?: menu.title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val lines = input.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                PluginHost.setCustomRules(m.id, lines)
                requireContext().toast(R.string.plugin_menu_custom_rules_saved)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 通用键值映射编辑器：每行 "key=value"（如自定义镜像 A→B），存 customMirror，语言包由插件注册 */
    private fun openKvEditor(m: org.fcitx.fcitx5.android.plugin.PluginManifest, menu: org.fcitx.fcitx5.android.plugin.PluginMenu) {
        val current = PluginHost.customMirror(m.id)
            .entries.joinToString("\n") { "${it.key.trim()}=${it.value.trim()}" }
        val input = android.widget.EditText(requireContext()).apply {
            setText(current)
            hint = menu.hint ?: "每行一条 key=value"
            gravity = android.view.Gravity.TOP
            setPadding(40, 40, 40, 40)
            textSize = 14f
            setSingleLine(false)
            minLines = 6
        }
        val scroll = android.widget.ScrollView(requireContext()).apply { addView(input) }
        android.app.AlertDialog.Builder(requireContext())
            .setTitle(menu.editorTitle ?: menu.title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val map = input.text.toString().lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .mapNotNull { line ->
                        val idx = line.indexOf('=')
                        if (idx <= 0) null
                        else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                    }
                    .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }
                    .toMap()
                PluginHost.setCustomMirror(m.id, map)
                requireContext().toast(getString(R.string.plugin_menu_custom_mirror_saved))
                preferenceScreen = createPreferenceScreen()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}