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
            addCategory(R.string.plugin_operations) {
                isIconSpaceReserved = false
                addPreference(R.string.plugin_update) {
                    installPluginLauncher.launch("application/octet-stream")
                }
                addPreference(R.string.plugin_uninstall) {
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