/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Context
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.ThemeBatchImport
import org.fcitx.fcitx5.android.utils.toast

/**
 * 主题批量导入的结果清单弹窗。
 *
 * 与插件页的「分段清单弹窗」同一口径：批量容器一装十几个主题，逐条列出来才能
 * 一眼确认装了哪些、哪些被同名覆盖了。分类：
 *   - 新装（绿色）
 *   - 覆盖更新（蓝色）
 *   - 失败（红色，带原因）
 *
 * 单次只装一个包且成功时用 toast 更轻，不必弹窗打扰。
 */
fun Context.showThemeBatchResult(result: ThemeBatchImport.Result, onDone: () -> Unit = {}) {
    val okItems = result.ok
    val failed = result.failed

    // 全失败：没有可列清单，弹一行错误即可
    if (okItems.isEmpty()) {
        val msg = failed.firstOrNull()?.let { it.error ?: it.sourceName } ?: "没有可导入的主题"
        AlertDialog.Builder(this)
            .setTitle(R.string.theme_market_install_fail)
            .setMessage(msg)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { onDone() }
            .show()
        return
    }

    // 只装了一个且成功、也没别的失败：toast 一行，不弹窗
    if (result.items.size == 1 && failed.isEmpty()) {
        val it = okItems.first()
        val label = it.themeName ?: it.sourceName
        toast(if (it.created) "已安装主题：$label" else "已更新主题：$label")
        onDone()
        return
    }

    val pad = (resources.displayMetrics.density * 8).toInt()
    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad * 2, pad, pad * 2, 0)
    }
    val colorNew = ContextCompat.getColor(this, android.R.color.holo_green_dark)
    val colorReplace = ContextCompat.getColor(this, android.R.color.holo_blue_dark)
    val colorBad = ContextCompat.getColor(this, android.R.color.holo_red_dark)
    val colorDim = 0xFF888888.toInt()

    fun header(text: String) {
        container.addView(TextView(this).apply {
            this.text = text
            textSize = 12.5f
            setTextColor(colorDim)
            setPadding(0, pad, 0, pad / 4)
        })
    }
    fun line(text: String, color: Int) {
        container.addView(TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(color)
            setPadding(0, pad / 2, 0, pad / 2)
        })
    }

    val newOnes = okItems.filter { it.created }
    val replaced = okItems.filter { !it.created }
    if (newOnes.isNotEmpty()) {
        header("新装 ${newOnes.size} 个")
        newOnes.forEach { line("+ ${it.themeName ?: it.sourceName}", colorNew) }
    }
    if (replaced.isNotEmpty()) {
        header("覆盖更新 ${replaced.size} 个")
        replaced.forEach { line("↻ ${it.themeName ?: it.sourceName}", colorReplace) }
    }
    if (failed.isNotEmpty()) {
        header("失败 ${failed.size} 个")
        failed.forEach { line("✗ ${it.sourceName}：${it.error ?: "导入失败"}", colorBad) }
    }

    val scroll = ScrollView(this).apply { addView(container) }
    val title = buildString {
        append("主题导入完成")
        if (okItems.size > 0) append(" · 成功 ${okItems.size}")
    }
    AlertDialog.Builder(this)
        .setTitle(title)
        .setView(scroll)
        .setPositiveButton(android.R.string.ok, null)
        .setOnDismissListener { onDone() }
        .show()
}
