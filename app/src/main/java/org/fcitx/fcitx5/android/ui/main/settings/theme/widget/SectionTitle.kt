/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme.widget

import android.content.Context
import android.graphics.Color
import android.widget.TextView

/** 分区标题：灰色小字。 */
class SectionTitle(ctx: Context, text: String) : TextView(ctx) {
    init {
        this.text = text
        textSize = 13f
        setTextColor(Color.parseColor("#888888"))
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        setPadding(dp(16), dp(18), dp(16), dp(4))
    }
}