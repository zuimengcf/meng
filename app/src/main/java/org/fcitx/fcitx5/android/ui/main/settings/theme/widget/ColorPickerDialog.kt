/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme.widget

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * 颜色选择对话框：R / G / B 三个滑杆 + 实时预览色块。
 * 「跟随主题」= onPick(null)，「取消」= 不改。
 */
object ColorPickerDialog {

    fun show(ctx: Context, title: String, current: Int?, onPick: (Int?) -> Unit) {
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val layout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        val base = current ?: 0xFFFFFFFF.toInt()
        val sb = arrayOf(SeekBar(ctx), SeekBar(ctx), SeekBar(ctx))
        val colors = intArrayOf(Color.alpha(base), Color.red(base), Color.green(base), Color.blue(base))
        val preview = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
            )
            setBackgroundColor(base)
        }
        layout.addView(preview)
        val names = arrayOf("R", "G", "B")
        for (i in 0..2) {
            val label = TextView(ctx).apply { text = "${names[i]}: ${colors[i + 1]}" }
            sb[i].max = 255
            sb[i].progress = colors[i + 1]
            layout.addView(label)
            layout.addView(sb[i])
            sb[i].setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    colors[i + 1] = progress
                    label.text = "${names[i]}: $progress"
                    preview.setBackgroundColor(
                        Color.argb(255, colors[1], colors[2], colors[3])
                    )
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(layout)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onPick(Color.argb(255, colors[1], colors[2], colors[3]))
            }
            .setNeutralButton("跟随主题") { _, _ -> onPick(null) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}