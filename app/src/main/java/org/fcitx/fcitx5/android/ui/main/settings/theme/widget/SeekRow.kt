/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme.widget

import android.content.Context
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** 滑块行：左侧标签实时显示当前值，拖动即回调。 */
class SeekRow(
    ctx: Context,
    label: String,
    min: Int,
    max: Int,
    value: Int,
    onChange: (Int) -> Unit,
) : LinearLayout(ctx) {

    init {
        orientation = LinearLayout.VERTICAL
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val tv = TextView(ctx).apply {
            text = "$label：$value"
            textSize = 15f
            setPadding(dp(16), dp(12), dp(16), 0)
        }
        val sb = SeekBar(ctx).apply {
            this.max = max - min
            progress = (value - min).coerceIn(0, max - min)
        }
        addView(tv)
        addView(sb)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                val v = p + min
                tv.text = "$label：$v"
                if (fromUser) onChange(v)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }
}