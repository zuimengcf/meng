/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.smart

import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceScreen
import androidx.preference.Preference
import androidx.recyclerview.widget.SimpleItemAnimator
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.data.smart.SmartInputApi
import org.fcitx.fcitx5.android.data.smart.SmartInputBundle
import org.fcitx.fcitx5.android.data.stats.InputStatsManager
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import org.fcitx.fcitx5.android.utils.RedDotPreference
import org.fcitx.fcitx5.android.utils.setup
import org.fcitx.fcitx5.android.utils.toast
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 「梦」智能输入设置页：智能统计 / 智能联想 / 智能纠错三组（由 Smart.createUi 渲染）。
 * - 「智能统计」分组内追加「查看统计」「清空统计」入口；
 * - 跳转统计展示页（日/周/月/全部 + 字数 + TOP 常用词 + 连续性联想数据）。
 */
class SmartSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().smart) {

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null || !isAdded) return@registerForActivityResult
        lifecycleScope.launch {
            runCatching { SmartInputBundle.export(requireContext()) }
                .mapCatching { json -> withContext(Dispatchers.IO) {
                    requireContext().contentResolver.openOutputStream(uri)?.use {
                        val bytes = json.toByteArray(Charsets.UTF_8)
                        require(bytes.size <= SmartInputBundle.MAX_BYTES) { "backup is too large" }
                        it.write(bytes)
                    } ?: error("cannot open export destination")
                } }
                .onSuccess { requireContext().toast(R.string.smart_bundle_exported) }
                .onFailure { requireContext().toast(R.string.smart_bundle_failed) }
        }
    }
    // GetContent（ACTION_GET_CONTENT）：OpenDocument 只开系统文档界面，第三方文件管理器
    // 不会出现在选择列表里。MIME 给 "*/*" 免得 .json 被过滤掉。
    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null || !isAdded) return@registerForActivityResult
        lifecycleScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) {
                requireContext().contentResolver.openInputStream(uri)?.use { input ->
                    val limit = SmartInputBundle.MAX_BYTES
                    val bytes = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= limit) { "backup is too large" }
                        bytes.write(buffer, 0, read)
                    }
                    bytes.toString(Charsets.UTF_8.name())
                } ?: error("cannot open import source")
            } }.mapCatching { SmartInputBundle.validate(it) }
            result.onSuccess { payload ->
                val p = payload.preview
                android.app.AlertDialog.Builder(requireContext())
                    .setTitle(R.string.smart_bundle_import_preview)
                    .setMessage(getString(R.string.smart_bundle_import_preview_body, p.formatVersion,
                        p.configCount, p.correctionCount, p.learningCount, p.learningParams,
                        p.manualRuleCount, p.enabledManualRuleCount,
                        if (p.preservesManualRules) "旧版 v2 备份没有手动规则：保留现有手动规则。"
                        else "以文件中的手动规则替换现有规则（含停用项）；空列表会清空手动规则。"))
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        lifecycleScope.launch {
                            runCatching { SmartInputBundle.apply(requireContext(), payload) }
                                .onSuccess { requireContext().toast(R.string.smart_bundle_imported) }
                                .onFailure { requireContext().toast(R.string.smart_bundle_failed) }
                        }
                    }.setNegativeButton(android.R.string.cancel, null).show()
            }.onFailure { requireContext().toast(R.string.smart_bundle_invalid) }
        }
    }

    private var suggestionLimitPreference: Preference? = null
    private var spaceCommitPreference: Preference? = null
    private val smart = AppPrefs.getInstance().smart
    private val suggestionEnabledListener = ManagedPreference.OnChangeListener<Boolean> { _, enabled ->
        suggestionLimitPreference?.isEnabled = enabled
        spaceCommitPreference?.isEnabled = enabled
    }
    private val correctionEnabledListener = ManagedPreference.OnChangeListener<Boolean> { _, enabled ->
        listOf(
            smart.correctNeighbor.key,
            smart.correctFuzzy.key,
            smart.correctHabit.key,
        ).forEach { findPreference<Preference>(it)?.isEnabled = enabled }
    }

    private fun installExtras() {
        // 必须在 createUi 之前设置：createUi 在 onCreatePreferences 里先于 onPreferenceUiCreated 调用。
        // 置顶区：年度报告，只在 12/28 – 次年 1/5 期间出现（时间窗见 AnnualReport.visibleYear）。
        // 其余日子整条不生成，用户看不到一个点进去说「未开放」的死入口。
        // 有未读时标题后面带一个小红点（见 RedDotPreference）。
        smart.topExtra = { screen ->
            val reportYear = AnnualReport.visibleYear(java.time.LocalDate.now())
            if (reportYear != null) {
                // 直接挂在屏幕最上面（说明文字之后、三大分组之前），中间不套分类标题。
                screen.addPreference(RedDotPreference(requireContext()).apply {
                    key = "annual_report_entry"
                    setup(
                        "$reportYear 年度输入报告",
                        "这一年你写下的字，回头看看（1 月 5 日 24:00 后关闭）",
                        null
                    ) { navigateWithAnim(SettingsRoute.AnnualReport) }
                    setDotVisible(AnnualReport.isUnread(requireContext()))
                })
            }
        }
        smart.statsGroupExtra = { category ->
            category.addPreference(
                R.string.smart_bundle_export,
                R.string.smart_bundle_export_hint,
                onClick = { exportLauncher.launch("meng-smart-input.json") }
            )
            category.addPreference(
                R.string.smart_bundle_import,
                R.string.smart_bundle_import_hint,
                onClick = { importLauncher.launch("*/*") }
            )
            category.addPreference(
                R.string.smart_stats_view,
                R.string.smart_stats_view_hint,
                onClick = { navigateWithAnim(SettingsRoute.InputStats) }
            )
            category.addPreference(
                R.string.manual_correction_rules,
                R.string.manual_correction_rules_hint,
                onClick = { navigateWithAnim(SettingsRoute.ManualCorrectionRules) }
            )
            category.addPreference(
                R.string.smart_stats_clear,
                R.string.smart_stats_clear_hint,
                onClick = {
                    android.app.AlertDialog.Builder(requireContext())
                        .setTitle(R.string.smart_stats_clear)
                        .setMessage(R.string.smart_stats_clear_confirm)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            lifecycleScope.launch {
                                runCatching { InputStatsManager.clearStatsAndAssoc() }
                                    .onSuccess { if (isAdded) requireContext().toast(R.string.smart_stats_cleared) }
                                    .onFailure { if (isAdded) requireContext().toast("清空未完全完成，请刷新检查") }
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            )
        }
        smart.suggestionGroupExtra = { category ->
            val values = intArrayOf(5, 10, 15, 20, 30, 50)
            lateinit var preference: Preference
            preference = Preference(requireContext()).apply {
                key = "smart_suggestion_limit_ui"
                isIconSpaceReserved = false
                isSingleLineTitle = false
                title = getString(R.string.smart_suggestion_limit)
                summary = getString(R.string.smart_suggestion_limit_advanced_summary, 15)
                setOnPreferenceClickListener {
                    if (!isAdded) return@setOnPreferenceClickListener true
                    SmartInputApi.getConfig(object : SmartInputApi.Callback<Map<String, String>> {
                        override fun onSuccess(config: Map<String, String>) {
                            if (!isAdded) return
                            val current = config["suggestion_limit"]?.toIntOrNull()?.coerceIn(0, 50) ?: 15
                            showSuggestionLimitDialog(preference, values, current)
                        }
                        override fun onError(error: Throwable) {
                            if (isAdded) requireContext().toast(R.string.smart_suggestion_limit_failed)
                        }
                    })
                    true
                }
            }
            suggestionLimitPreference = preference
            preference.isEnabled = AppPrefs.getInstance().smart.suggestEnabled.getValue()
            category.addPreference(preference)
            SmartInputApi.getConfig(object : SmartInputApi.Callback<Map<String, String>> {
                override fun onSuccess(config: Map<String, String>) {
                    if (isAdded) preference.summary = getString(
                        R.string.smart_suggestion_limit_advanced_summary,
                        config["suggestion_limit"]?.toIntOrNull()?.coerceIn(0, 50) ?: 15
                    )
                }
                override fun onError(error: Throwable) = Unit
            })
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        // Fragment 可能复用并重新创建 view；闭包只在该 view 的生命周期内挂到 Smart。
        installExtras()
        super.onCreatePreferences(savedInstanceState, rootKey)
    }

    private fun showSuggestionLimitDialog(preference: Preference, values: IntArray, current: Int) {
        val labels = values.map(Int::toString).toTypedArray()
        val checked = values.indexOf(current)
        android.app.AlertDialog.Builder(requireContext())
            .setTitle(R.string.smart_suggestion_limit)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val selected = values[which]
                SmartInputApi.configure(
                    mapOf("suggestion_limit" to selected.toString()),
                    object : SmartInputApi.Callback<Map<String, String>> {
                        override fun onSuccess(config: Map<String, String>) {
                            if (isAdded) preference.summary = getString(
                                R.string.smart_suggestion_limit_advanced_summary,
                                config["suggestion_limit"]?.toIntOrNull() ?: selected
                            )
                        }
                        override fun onError(error: Throwable) {
                            if (isAdded) requireContext().toast(R.string.smart_suggestion_limit_failed)
                        }
                    }
                )
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        // 从年度报告页退回来时，置顶条目的红点要跟着熄掉（屏幕不会自动重建）。
        findPreference<androidx.preference.Preference>("annual_report_entry")?.let { p ->
            (p as? RedDotPreference)?.setDotVisible(AnnualReport.isUnread(requireContext()))
        }
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Preference changes rebind the row. Avoid RecyclerView cross-fading the entire
        // statistics row; the switch's own checked-state animation remains intact.
        (listView.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        smart.suggestEnabled.registerOnChangeListener(suggestionEnabledListener)
        smart.pinyinCorrectEnabled.registerOnChangeListener(correctionEnabledListener)
        suggestionEnabledListener.onChange(smart.suggestEnabled.key, smart.suggestEnabled.getValue())
        correctionEnabledListener.onChange(smart.pinyinCorrectEnabled.key, smart.pinyinCorrectEnabled.getValue())
        suggestionLimitPreference = findPreference("smart_suggestion_limit_ui")
        suggestionLimitPreference?.isEnabled = smart.suggestEnabled.getValue()
        spaceCommitPreference = findPreference(smart.suggestOnSpace.key)
        spaceCommitPreference?.isEnabled = smart.suggestEnabled.getValue()
    }

    override fun onDestroyView() {
        smart.suggestEnabled.unregisterOnChangeListener(suggestionEnabledListener)
        smart.pinyinCorrectEnabled.unregisterOnChangeListener(correctionEnabledListener)
        smart.statsGroupExtra = null
        smart.suggestionGroupExtra = null
        smart.topExtra = null
        suggestionLimitPreference = null
        spaceCommitPreference = null
        super.onDestroyView()
    }

}
