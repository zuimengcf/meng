/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import androidx.fragment.app.Fragment
import androidx.preference.PreferenceCategory
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.fcitx.fcitx5.android.plugin.PluginSetting
import org.fcitx.fcitx5.android.utils.addPreferenceEx

/**
 * 插件自定义设置的渲染（switch / select / profiles / 文本输入弹窗）。
 *
 * 【为什么从 PluginDetailFragment 抽出来】插件设置页现在有两个入口：
 * 详情页（小组件直出）和分组子页（设置太多时每组一屏）。两处各写一份渲染
 * 必然漂移——一处加了遮罩另一处没加，用户在不同入口看到的值就不一致。
 * 逻辑只有一份，两个壳共用。
 */
class PluginSettingPrefs(
    private val fragment: Fragment,
    private val pluginId: String,
    /** 保存设置后的整屏重建（就地刷新不可用时的兜底） */
    private val rebuild: () -> Unit,
) {
    /** 密钥类设置：摘要只露末四位（完整值绝不写进 summary） */
    private fun maskSecret(raw: String): String = when {
        raw.isBlank() -> "未填"
        raw.length <= 4 -> "已填（…" + raw.takeLast(2) + "）"
        else -> "已填（…" + raw.takeLast(4) + "）"
    }

    /**
     * 一条设置的摘要：密钥遮罩 / 多行显字数 / 普通文本原样。
     * profiles 类显示「几套、当前用哪套」，绝不把底层 JSON 摊给用户看。
     */
    fun summaryOf(st: PluginSetting): String {
        val raw = PluginHost.settingOf(pluginId, st.key, st.defaultValue)
        val valuePart = when {
            st.type == "profiles" -> ProfilesEditor.briefOf(st, raw)
            st.secret -> maskSecret(raw)
            st.multiline -> if (raw.isBlank()) "未填（用内置默认）" else "${raw.length} 字，点此编辑"
            raw.isBlank() -> "未填"
            raw.length > 60 -> raw.take(60) + "…"
            else -> raw
        }
        // hint 是「什么时候该改它」，与当前值一起显示：两者都要，缺一个都得靠猜
        return if (st.hint.isNotBlank()) "$valuePart\n${st.hint}" else valuePart
    }

    /**
     * 按类型把一条设置渲染进分组（switch / select / profiles / text）。
     */
    fun addSettingItem(
        category: PreferenceCategory,
        m: PluginManifest,
        st: PluginSetting,
    ) {
        val ctx = fragment.requireContext()
        when (st.type) {
            "switch" -> {
                val sp = androidx.preference.SwitchPreferenceCompat(ctx).apply {
                    isSingleLineTitle = false
                    title = st.label
                    summary = st.hint.ifBlank { null }
                    isChecked = PluginHost.settingOf(m.id, st.key, st.defaultValue) == "true"
                    setOnPreferenceChangeListener { _, nv ->
                        val checked = nv as Boolean
                        PluginHost.setSetting(m.id, st.key, checked.toString())
                        if (checked && PluginHost.isOnceMode(m.id, st.key)) {
                            PluginHost.clearOnceMode(m.id, st.key, st.defaultValue)
                        }
                        true
                    }
                }
                category.addPreference(sp)
                // ⚡单次（quick 开关专属）：只对「关闭」的功能生效
                if (st.quick) {
                    val funcOn = PluginHost.settingOf(m.id, st.key, st.defaultValue) == "true"
                    val onceChecked = PluginHost.isOnceMode(m.id, st.key)
                    val op = androidx.preference.SwitchPreferenceCompat(ctx).apply {
                        isSingleLineTitle = false
                        title = "⚡仅下一次：${st.label}"
                        summary = when {
                            funcOn -> "功能已开启，单次不生效（仅对关闭的功能有效）"
                            onceChecked -> "已授权，下一次粘贴生效一次后自动关闭"
                            else -> "功能关闭时勾选 = 下一次粘贴临时开启一次"
                        }
                        isChecked = onceChecked
                        isEnabled = !funcOn
                        setOnPreferenceChangeListener { _, nv ->
                            if (nv as Boolean) {
                                PluginHost.enableOnceMode(m.id, st.key, st.defaultValue)
                            } else {
                                PluginHost.clearOnceMode(m.id, st.key, st.defaultValue)
                            }
                            true
                        }
                    }
                    category.addPreference(op)
                }
            }
            // 多条目配置：插件声明字段，宿主出原生列表+编辑界面
            "profiles" -> {
                lateinit var prPref: androidx.preference.Preference
                prPref = category.addPreferenceEx(st.label, summaryOf(st)) {
                    ProfilesEditor.open(ctx, m, st) {
                        prPref.summary = summaryOf(st)
                    }
                }
            }
            "select" -> {
                lateinit var selPref: androidx.preference.Preference
                selPref = category.addPreferenceEx(st.label, summaryOf(st)) {
                    showSelectSetting(m, st, selPref)
                }
            }
            "number" -> {
                lateinit var numPref: androidx.preference.Preference
                numPref = category.addPreferenceEx(st.label, summaryOf(st)) {
                    showNumberSetting(m, st, numPref)
                }
            }
            else -> {
                lateinit var txtPref: androidx.preference.Preference
                txtPref = category.addPreferenceEx(st.label, summaryOf(st)) {
                    showTextSetting(m, st, txtPref)
                }
            }
        }
    }

    /** select 设置：当前值对应的显示标签（支持 "值|标签" 格式，否则显示原值） */
    private fun selectDisplayLabel(st: PluginSetting): String {
        val current = PluginHost.settingOf(pluginId, st.key, st.defaultValue)
        return st.options.firstOrNull { it.substringBefore('|') == current }
            ?.substringAfter('|', missingDelimiterValue = current) ?: current
    }

    /** 单选设置：弹窗选择（选项支持 "值|标签" 格式） */
    private fun showSelectSetting(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference? = null,
    ) {
        val ctx = fragment.requireContext()
        val current = PluginHost.settingOf(m.id, st.key, st.defaultValue)
        val labels = st.options.map { it.substringAfter('|', missingDelimiterValue = it) }.toTypedArray()
        val curIdx = st.options.indexOfFirst { it.substringBefore('|') == current }.let { if (it < 0) 0 else it }
        android.app.AlertDialog.Builder(ctx)
            .setTitle(st.label)
            .setSingleChoiceItems(labels, curIdx) { dialog, which ->
                PluginHost.setSetting(m.id, st.key, st.options[which].substringBefore('|'))
                dialog.dismiss()
                // 有本行引用就就地刷新摘要，没有就整屏重建（兜底）
                if (pref != null) pref.summary = summaryOf(st) else rebuild()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 数值设置：数字键盘输入，越界自动夹取并提示区间 */
    private fun showNumberSetting(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference? = null,
    ) {
        val ctx = fragment.requireContext()
        val cur = PluginHost.settingOf(m.id, st.key, st.defaultValue)
        // 区间文案：只写了上下限中的一个时也要正确表达
        val rangeText = when {
            st.min != null && st.max != null -> "${fmtNum(st.min!!)} ~ ${fmtNum(st.max!!)}"
            st.min != null -> "不小于 ${fmtNum(st.min!!)}"
            st.max != null -> "不大于 ${fmtNum(st.max!!)}"
            else -> ""
        }
        val input = android.widget.EditText(ctx).apply {
            setText(cur)
            // 数字键盘：用户不必在字母键盘上找小数点，也不会误输中文
            inputType = if (st.float) {
                android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                android.text.InputType.TYPE_CLASS_NUMBER
            }
            setSelectAllOnFocus(true)
            hint = rangeText.ifBlank { null }
        }
        val dialog = android.app.AlertDialog.Builder(ctx)
            .setTitle(st.label)
            .setMessage(rangeText.ifBlank { null })
            .setView(input)
            .setPositiveButton(android.R.string.ok, null) // 校验不通过时不关闭，先占位
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text.toString().trim()
                val v = raw.toDoubleOrNull()
                if (v == null) {
                    // 空或非数字：不保存、不回退，让用户改——静默存 ""
                    // 会让插件拿到一个非法值，比明确报错糟得多
                    input.error = "请填数字"
                    return@setOnClickListener
                }
                // 宿主侧夹取：存下来的一定落在区间内，插件不必再猜用户填了什么
                var clamped = v
                if (st.min != null && clamped < st.min) clamped = st.min
                if (st.max != null && clamped > st.max) clamped = st.max
                val out = if (st.float) fmtNum(clamped) else clamped.toLong().toString()
                PluginHost.setSetting(m.id, st.key, out)
                // 夹取过就说明用户填超了，明确告知改成了什么，别让他以为原值生效了
                if (clamped != v) {
                    android.widget.Toast.makeText(
                        ctx, "超出范围，已改为 $out", android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
                dialog.dismiss()
                if (pref != null) pref.summary = summaryOf(st) else rebuild()
            }
        }
        dialog.show()
    }

    /** 数字格式化：整数去掉小数点，小数保留原样（1.5 不显示成 1.5000001） */
    private fun fmtNum(d: Double): String =
        if (d == Math.floor(d) && !d.isInfinite()) d.toLong().toString() else d.toString()

    /** 文本设置：弹窗输入 */
    private fun showTextSetting(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference? = null,
    ) {
        val ctx = fragment.requireContext()
        val input = android.widget.EditText(ctx).apply {
            setText(PluginHost.settingOf(m.id, st.key, st.defaultValue))
            if (st.multiline) {
                // 提示词这类几百字的段落，单行 EditText 改起来是酷刑
                setSingleLine(false)
                minLines = 6
                gravity = android.view.Gravity.TOP or android.view.Gravity.START
            }
            if (st.secret) {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }
        android.app.AlertDialog.Builder(ctx)
            .setTitle(st.label)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                PluginHost.setSetting(m.id, st.key, input.text.toString())
                if (pref != null) pref.summary = summaryOf(st) else rebuild()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
