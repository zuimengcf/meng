/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.utils

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder

/**
 * 行尾带一个未读红点的 Preference。
 *
 * 实现方式：在 [onBindViewHolder] 里拿 androidx.preference 的 `preference.xml` 右端那个
 * `android.R.id.widget_frame`（一个竖直 LinearLayout），往里加一颗 8dp 的圆点。
 * 所以圆点永远贴在行的最右边垂直居中，不用改任何布局文件。
 *
 * 圆点用 tag 复用（同一行反复 bind 也只会加一次）。
 */
open class RedDotPreference(context: Context) : Preference(context) {

    private var dotVisible: Boolean = false

    /** 由调用方按「当前有没有未读」设置；设置后这一行若已绑过，会立刻刷新。 */
    fun setDotVisible(visible: Boolean) {
        if (dotVisible == visible) return
        dotVisible = visible
        notifyChanged()
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val frame = holder.itemView.findViewById<ViewGroup>(android.R.id.widget_frame) ?: return
        // 空 frame 是 wrap_content，宽度为 0，常亮也不占位；点本身按 dotVisible 显隐
        frame.visibility = View.VISIBLE
        val existing = frame.findViewWithTag<View>(TAG)
        if (!dotVisible) {
            existing?.visibility = View.GONE
            return
        }

        val dot = existing ?: run {
            val size = (frame.resources.displayMetrics.density * 8f + 0.5f).toInt()
            val endMargin = (frame.resources.displayMetrics.density * 12f + 0.5f).toInt()
            val v = View(context).apply {
                tag = TAG
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFFE53935.toInt())
                }
            }
            frame.addView(
                v,
                LinearLayout.LayoutParams(size, size).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    marginEnd = endMargin
                }
            )
            v
        }
        dot.visibility = if (dotVisible) View.VISIBLE else View.GONE
    }

    companion object {
        private const val TAG = "meng_red_dot"
    }
}