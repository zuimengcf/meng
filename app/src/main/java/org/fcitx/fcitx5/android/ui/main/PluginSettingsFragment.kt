/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.os.Bundle
import androidx.preference.isEmpty
import androidx.preference.PreferenceScreen
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginInfo
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.lazyRoute

/**
 * 插件设置的分组子页（二级菜单）：详情页设置太多时，每组折叠成一行入口，
 * 点按进入本页只看这一组。设置项本身的渲染与详情页共用 [PluginSettingPrefs]，
 * 保证两个入口看到的值与摘要完全一致。
 */
class PluginSettingsFragment : PaddingPreferenceFragment() {

    private val args: SettingsRoute.PluginSettings by lazyRoute()
    private val prefs by lazy { PluginSettingPrefs(this, args.pluginId) { preferenceScreen = createPreferenceScreen() } }

    private fun currentPlugin(): PluginInfo? =
        PluginHost.snapshot().firstOrNull { it.manifest.id == args.pluginId }
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        // 有意留空，理由同 PluginDetailFragment：MainActivity 重建时这里读不到路由参数。
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // onViewCreated 每次回到前台都会调用，已经建过就别重建（重建会丢滚动位置和展开状态）
        if (preferenceScreen?.isEmpty() == false) return
        preferenceScreen = createPreferenceScreen()
    }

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
            // 只渲染路由指定的这一组；group 为「基础设置」的项 manifest 里 group 留空
            val basicLabel = getString(R.string.plugin_settings_basic)
            val items = m.settings.filter { st ->
                (st.group.ifBlank { basicLabel }) == args.group
            }
            if (items.isEmpty()) {
                addPreference(args.group, getString(R.string.plugin_detail_missing_hint)) {
                    activity?.onBackPressedDispatcher?.onBackPressed()
                }
                return@apply
            }
            // 组名做标题，页面自己就是一个分组，不再嵌一层 category。
            //
            // 【必须用 addCategory 而不是自己 new + addPreference】PreferenceCategory 只有在
            // 被 addPreference 挂到屏幕上之后才拿到 PreferenceManager；在那之前往它里面
            // addPreference，内部 getNextId() 就是对 null 调方法 → 直接 NPE 闪退。
            // addCategory 的实现是「先 addPreference(category) 再执行 block」，顺序天然正确。
            addCategory(args.group) {
                isIconSpaceReserved = false
                items.forEach { st -> prefs.addSettingItem(this, m, st) }
            }
        }
}