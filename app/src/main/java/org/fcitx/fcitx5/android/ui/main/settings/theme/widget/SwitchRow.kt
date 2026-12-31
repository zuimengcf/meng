/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme.widget

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference

/** 开关行：左侧标签 + 右侧 Switch。改动即写 pref 并回调。 */
class SwitchRow(
    ctx: Context,
    label: String,
    pref: ManagedPreference.PBool,
    onChanged: () -> Unit,
) : LinearLayout(ctx) {

    init {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        setPadding(dp(16), dp(10), dp(16), dp(10))
        val sw = Switch(ctx).apply {
            isChecked = pref.getValue()
            setOnCheckedChangeListener { _, checked ->
                pref.setValue(checked)
                onChanged()
            }
        }
        addView(
            TextView(ctx).apply {
                text = label
                textSize = 15f
            },
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        )
        addView(sw, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT
        ))
    }
}