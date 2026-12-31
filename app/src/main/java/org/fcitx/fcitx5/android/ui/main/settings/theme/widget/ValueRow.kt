/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme.widget

import android.content.Context
import android.view.Gravity
import android.widget.TextView

/** 可点按的值行：`标签：当前值`，点按弹选择。 */
class ValueRow(
    ctx: Context,
    label: String,
    valueText: String,
    onClick: () -> Unit,
) : TextView(ctx) {

    init {
        text = "$label：$valueText"
        textSize = 15f
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        setPadding(dp(16), dp(14), dp(16), dp(14))
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundResource(android.R.drawable.list_selector_background)
        setOnClickListener { onClick() }
    }
}