/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme.widget

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.fcitx.fcitx5.android.data.theme.MixCatalog
import splitties.dimensions.dp

/**
 * 混搭选择条：横向可滚动，每格一张真实缩略图 + 标签。
 *
 * 【关键约束】选中项变化时只调 [setSelection] 换高亮格，
 * **不要**重建整个 View（重建会把页面滚动位置打回顶部）。
 */
class MixStrip(
    ctx: Context,
    items: List<MixCatalog.Option>,
    current: String?,
    onPick: (String?) -> Unit,
) : HorizontalScrollView(ctx) {

    private val cells = ArrayList<Pair<String?, View>>(items.size)

    init {
        isHorizontalScrollBarEnabled = false
        val cell = ctx.dp(64)
        val strip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
        }
        for ((id, bmp, label) in items) {
            val column = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
                setOnClickListener {
                    // 点选后自己把高亮移过去，不能只等外部 setSelection（否则高亮永远停在初始项）
                    applySelection(id)
                    onPick(id)
                }
            }
            val iv = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(cell, cell)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
                if (bmp != null) setImageBitmap(bmp)
                else setBackgroundColor(Color.parseColor("#44888888"))
            }
            column.addView(iv)
            column.addView(TextView(ctx).apply {
                text = label
                textSize = 11f
                gravity = android.view.Gravity.CENTER
                setPadding(0, ctx.dp(2), 0, 0)
            })
            strip.addView(column)
            cells.add(id to column)
        }
        addView(strip)
        applySelection(current)
    }

    /** 只换高亮格，不重建列表（重建会把滚动位置打回顶部）。 */
    fun setSelection(sel: String?) {
        applySelection(sel)
    }

    private fun applySelection(sel: String?) {
        for ((id, v) in cells) {
            v.setBackgroundResource(
                if (id == sel) android.R.drawable.btn_default_small
                else android.R.drawable.list_selector_background
            )
        }
    }
}