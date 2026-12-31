/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.preference.PreferenceCategory
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.Const
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.RedDotPreference
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import splitties.resources.drawable
import splitties.resources.styledColor

class MainFragment : PaddingPreferenceFragment() {

    override fun onViewCreated(
        view: View, savedInstanceState: Bundle?
    ) {
        super.onViewCreated(view, savedInstanceState)
        // AboutMenuProvider is tied to viewLifecycleOwner, so the about menu items
        // are automatically shown when this Fragment is visible and removed when it's not
        requireActivity().addMenuProvider(
            AboutMenuProvider(), viewLifecycleOwner, Lifecycle.State.STARTED
        )
    }

    /**
     * 从「智能输入」看完年度报告退回来时，首页这条的红点要跟着熄掉 ——
     * PreferenceScreen 不会自动重建，所以在这里主动刷新一次可见性。
     */
    override fun onResume() {
        super.onResume()
        findPreference<RedDotPreference>("smart_input_entry")?.let { p ->
            p.setDotVisible(
                org.fcitx.fcitx5.android.ui.main.settings.smart.AnnualReport.isUnread(requireContext())
            )
        }
    }

    private inner class AboutMenuProvider : MenuProvider {
        override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
            menu.item(R.string.faq) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Const.faqUrl)))
            }
            menu.item(R.string.developer) {
                navigateWithAnim(SettingsRoute.Developer)
            }
            menu.item(R.string.about) {
                navigateWithAnim(SettingsRoute.About)
            }
        }

        override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
    }

    private fun PreferenceCategory.addDestinationPreference(
        @StringRes title: Int,
        @DrawableRes icon: Int,
        route: SettingsRoute
    ) {
        addPreference(title, icon = icon) {
            navigateWithAnim(route)
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            addCategory("Fcitx") {
                addDestinationPreference(
                    R.string.global_options,
                    R.drawable.ic_baseline_tune_24,
                    SettingsRoute.GlobalConfig
                )
                addDestinationPreference(
                    R.string.input_methods,
                    R.drawable.ic_baseline_language_24,
                    SettingsRoute.InputMethodList
                )
                addDestinationPreference(
                    R.string.addons,
                    R.drawable.ic_baseline_extension_24,
                    SettingsRoute.AddonList
                )
                addDestinationPreference(
                    R.string.schema_market,
                    R.drawable.ic_baseline_language_24,
                    SettingsRoute.SchemaMarket
                )
            }
            addCategory("Android") {
                addDestinationPreference(
                    R.string.theme,
                    R.drawable.ic_baseline_palette_24,
                    SettingsRoute.Theme
                )
                addDestinationPreference(
                    R.string.theme_market,
                    R.drawable.ic_baseline_shopping_cart_24,
                    SettingsRoute.ThemeMarket
                )
                addDestinationPreference(
                    R.string.virtual_keyboard,
                    R.drawable.ic_baseline_keyboard_24,
                    SettingsRoute.VirtualKeyboard
                )
                addDestinationPreference(
                    R.string.candidates_window,
                    R.drawable.ic_baseline_list_alt_24,
                    SettingsRoute.CandidatesWindow
                )
                addDestinationPreference(
                    R.string.clipboard,
                    R.drawable.ic_clipboard,
                    SettingsRoute.Clipboard
                )
                addPreference(
                    R.string.password_vault,
                    null, // 无副标题；占位防错位到 summary 重载
                    R.drawable.ic_baseline_fingerprint_24
                ) {
                    startActivity(
                        Intent(requireContext(), org.fcitx.fcitx5.android.autofill.PasswordVaultActivity::class.java)
                    )
                }
                addDestinationPreference(
                    R.string.emoji_and_symbols,
                    R.drawable.ic_baseline_emoji_symbols_24,
                    SettingsRoute.Symbol
                )
                // 智能输入入口：年度报告有未读时，标题后面带一个小红点。
                addPreference(RedDotPreference(requireContext()).apply {
                    key = "smart_input_entry"
                    setTitle(R.string.smart_input)
                    isSingleLineTitle = false
                    isIconSpaceReserved = true
                    setIcon(requireContext().drawable(R.drawable.ic_baseline_emoji_objects_24)?.mutate()?.apply {
                        setTint(requireContext().styledColor(android.R.attr.colorControlNormal))
                    })
                    setOnPreferenceClickListener {
                        navigateWithAnim(SettingsRoute.Smart)
                        true
                    }
                    setDotVisible(
                        org.fcitx.fcitx5.android.ui.main.settings.smart.AnnualReport
                            .isUnread(requireContext())
                    )
                })
                addDestinationPreference(
                    R.string.plugins,
                    R.drawable.ic_baseline_android_24,
                    SettingsRoute.Plugin
                )
                // 梦 · 同步与备份：独立入口（WebDAV 云备份 + 局域网对等同步）
                addPreference(
                    "同步备份",
                    icon = R.drawable.ic_baseline_settings_backup_restore_24
                ) {
                    startActivity(
                        Intent(requireContext(), org.fcitx.fcitx5.android.ui.main.SyncBackupActivity::class.java)
                    )
                }
                addDestinationPreference(
                    R.string.advanced,
                    R.drawable.ic_baseline_more_horiz_24,
                    SettingsRoute.Advanced
                )
            }
        }
    }
}