/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.os.Bundle
import androidx.preference.isEmpty
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginInfo
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.lazyRoute

/**
 * 快捷命令的二级页：详情页命令多时折叠成一行入口，点按进入这里逐条管理。
 *
 * 每条命令两行：
 *  - 开关行：停用/恢复。停用后这条命令不再响应 `.名字`，路由与冲突判定同步忽略。
 *  - 别名行：点开弹窗改名。空或与原名相同 = 清除覆盖，回到 manifest 声明。
 *
 * 改动即时生效（路由读的就是这份覆盖），无需重启。
 */
class PluginCommandsFragment : PaddingPreferenceFragment() {

    private val args: SettingsRoute.PluginCommands by lazyRoute()

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        // 有意留空，理由同 PluginDetailFragment：MainActivity 重建时这里读不到路由参数
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (preferenceScreen?.isEmpty() == false) return
        preferenceScreen = createPreferenceScreen()
    }

    private fun currentPlugin(): PluginInfo? =
        PluginHost.snapshot().firstOrNull { it.manifest.id == args.pluginId }

    private fun createPreferenceScreen(): androidx.preference.PreferenceScreen =
        preferenceManager.createPreferenceScreen(requireContext()).apply {
            val info = currentPlugin()
            if (info == null) {
                addPreference(getString(R.string.plugin_detail_missing), getString(R.string.plugin_detail_missing_hint)) {
                    activity?.onBackPressedDispatcher?.onBackPressed()
                }
                return@apply
            }
            val m = info.manifest
            if (m.commands.isEmpty()) {
                addPreference(getString(R.string.plugin_commands), getString(R.string.plugin_detail_missing_hint)) {
                    activity?.onBackPressedDispatcher?.onBackPressed()
                }
                return@apply
            }
            addCategory(getString(R.string.plugin_commands)) {
                isIconSpaceReserved = false
                m.commands.forEach { cmd ->
                    val orig = cmd.name
                    val alias = PluginHost.commandAlias(m.id, orig)
                    val disabled = PluginHost.commandDisabled(m.id, orig)
                    val effName = if (disabled) null else (alias ?: orig)
                    val conflict = effName?.let { n ->
                        org.fcitx.fcitx5.android.plugin.CommandRouter.ownersOf(n)
                            .filter { it != m.id }
                    } ?: emptyList()
                    // 全部写法一行摊开：`.汇率 / .rate / .fx`。
                    // 【为什么不是每行一个写法】别名是同一条命令的多个叫法，
                    // 分三行会让用户以为能分开停用——而停用本来就是作用于整条命令的。
                    val names = cmd.allNames.joinToString(" / ") { ".$it" }

                    // ── 开关行：停用/恢复（作用于整条命令，含全部别名）──
                    val sw = SwitchPreferenceCompat(requireContext()).apply {
                        isSingleLineTitle = false
                        title = names
                        // 摘要说清当前状态：有说明优先显示说明，再是改名/冲突
                        summary = when {
                            disabled -> getString(R.string.plugin_commands_disabled)
                            conflict.isNotEmpty() -> getString(
                                R.string.plugin_commands_conflict, conflict.joinToString("、")
                            )
                            alias != null -> getString(R.string.plugin_commands_alias, ".$alias")
                            cmd.hint.isNotEmpty() -> cmd.hint
                            cmd.label.isNotEmpty() -> cmd.label
                            else -> getString(R.string.plugin_commands_ok)
                        }
                        isChecked = !disabled
                        setOnPreferenceChangeListener { _, nv ->
                            PluginHost.setCommandDisabled(m.id, orig, !(nv as Boolean))
                            preferenceScreen = createPreferenceScreen()
                            true
                        }
                    }
                    addPreference(sw)

                    // ── 别名行：点开改名（停用时不可改，先恢复再改）──
                    if (!disabled) {
                        addPreference(
                            getString(R.string.plugin_commands_rename),
                            getString(R.string.plugin_commands_rename_hint, ".$orig", if (alias != null) ".$alias" else getString(R.string.plugin_commands_original)),
                        ) {
                            showRenameDialog(m, orig, alias)
                        }
                    }
                }
                // 说明放最后一行
                addPreference(getString(R.string.plugin_commands), getString(R.string.plugin_commands_hint))
            }
        }

    /** 改名弹窗：输入新名字（不带点），保存后路由立即用新名字 */
    private fun showRenameDialog(
        m: org.fcitx.fcitx5.android.plugin.PluginManifest,
        orig: String,
        alias: String?,
    ) {
        val ctx = requireContext()
        val input = android.widget.EditText(ctx).apply {
            setText(alias ?: orig)
            hint = getString(R.string.plugin_commands_rename_hint_input)
            setSingleLine(true)
            setSelectAllOnFocus(true)
        }
        android.app.AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.plugin_commands_rename_title, ".$orig"))
            .setMessage(getString(R.string.plugin_commands_rename_msg))
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                PluginHost.setCommandAlias(m.id, orig, input.text.toString())
                preferenceScreen = createPreferenceScreen()
            }
            .setNeutralButton(getString(R.string.plugin_commands_rename_reset)) { _, _ ->
                // 恢复原名：清掉别名（若同时被停用，停用标记保留）
                PluginHost.setCommandAlias(m.id, orig, "")
                preferenceScreen = createPreferenceScreen()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}