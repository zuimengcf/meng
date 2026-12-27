/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.picker

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import androidx.annotation.DrawableRes
import androidx.core.view.isVisible
import org.fcitx.fcitx5.android.data.theme.IconGradients
import org.fcitx.fcitx5.android.data.theme.ThemeAutoColor
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.advanced
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.utils.alpha
import org.fcitx.fcitx5.android.utils.pressHighlightDrawable
import org.fcitx.fcitx5.android.utils.rippleDrawable
import splitties.resources.drawable
import splitties.views.dsl.constraintlayout.after
import splitties.views.dsl.constraintlayout.before
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.view
import splitties.views.gravityCenter
import splitties.views.imageDrawable

class PickerTabsUi(override val ctx: Context, val theme: Theme) : Ui {

    companion object {
        val keyRipple by ThemeManager.prefs.keyRippleEffect
    }

    inner class TabUi : Ui {
        override val ctx = this@PickerTabsUi.ctx

        var position: Int = -1

        val label = textView {
            textSize = 16f // sp
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(theme.keyTextColor)
        }

        val icon = imageView()

        override val root = view(::CustomGestureView) {
            add(label, lParams {
                gravity = gravityCenter
            })
            add(icon, lParams {
                gravity = gravityCenter
            })
            if (keyRipple) {
                background = rippleDrawable(theme.keyPressHighlightColor)
            } else {
                foreground = pressHighlightDrawable(theme.keyPressHighlightColor)
            }
            setOnClickListener {
                onTabClick(this@TabUi)
            }
        }

        fun setLabel(str: String) {
            label.text = str
            labelColorOverride?.let { label.setTextColor(it) }
            icon.isVisible = false
            label.isVisible = true
        }

        fun setIcon(@DrawableRes src: Int) {
            // 用 ImageView 的 imageTintList 上色（Drawable.setTint 对共享 ConstantState 的
            // 矢量图常常不生效，图标会一直保持矢量里写死的 #ffffff）
            icon.imageDrawable = ctx.drawable(src)
            icon.imageTintList = ColorStateList.valueOf(theme.keyTextColor.alpha(0.5f))
            label.isVisible = false
            icon.isVisible = true
        }

        fun setActive(active: Boolean) {
            val base = labelColorOverride ?: theme.keyTextColor
            val color = base.alpha(if (active) 1f else 0.5f)
            if (labelColorOverride != null) {
                // 文字类标签（颜文字 "(^_^)" 等）与图标同一口径：满亮度、不压暗，激活只放大 1.12
                label.setTextColor(base)
                val s = if (active) 1.12f else 1f
                label.scaleX = s
                label.scaleY = s
            } else {
                label.setTextColor(color)
            }
            if (gradientStyle != null) {
                // 渐变图标不做 alpha 压暗（资源包 MengIcon 是满亮度 + 激活放大 1.12），否则整体发灰
                icon.alpha = 1f
                icon.scaleX = if (active) 1.12f else 1f
                icon.scaleY = if (active) 1.12f else 1f
            } else {
                icon.imageTintList = ColorStateList.valueOf(color)
            }
        }

        var gradientStyle: String? = null

        /** 文字类标签的染色：家族渐变主题用色阶中段色，底色对比不够就退回文字色。 */
        var labelColorOverride: Int? = null

        /** 家族渐变图标（advanced.iconStyle = qinghua/flame/... 时）：顶栏图标用同色阶渐变。 */
        fun applyGradientIcon(@DrawableRes src: Int, style: String, active: Boolean) {
            val size = (ctx.resources.displayMetrics.density * 22).toInt()
            val d = IconGradients.gradientDrawable(ctx, src, style, size) ?: return
            icon.imageDrawable = d
            icon.imageTintList = null
            // 渐变图标满亮度显示（不用 alpha 压暗，否则整枚发灰）
            icon.alpha = 1f
            val s = if (active) 1.12f else 1f
            icon.scaleX = s
            icon.scaleY = s
            label.isVisible = false
            icon.isVisible = true
        }
    }

    private var tabs: Array<TabUi> = arrayOf()
    private var selected = -1

    private var onTabClick: (TabUi.(Int) -> Unit)? = null

    override val root = constraintLayout { }

    fun setTabs(categories: List<PickerData.Category>) {
        tabs.forEach { root.removeView(it.root) }
        selected = -1
        val gradStyle = theme.advanced?.iconStyle?.takeIf { IconGradients.hasGradient(it) }
        tabs = Array(categories.size) {
            val category = categories[it]
            TabUi().apply {
                position = it
                if (category.icon != 0) {
                    val g = gradStyle != null &&
                        IconGradients.gradientDrawable(ctx, category.icon, gradStyle, (ctx.resources.displayMetrics.density * 22).toInt()) != null
                    if (g) {
                        gradientStyle = gradStyle
                        applyGradientIcon(category.icon, gradStyle!!, false)
                    } else {
                        setIcon(category.icon)
                    }
                } else {
                    // 文字类标签也染家族色阶中段色（对比度不足 3.0 就别染，仍用文字色）
                    IconGradients.midColor(theme.advanced?.iconStyle)?.let { mid ->
                        if (ThemeAutoColor.contrastRatio(mid, theme.barColor) >= 3.0f) {
                            labelColorOverride = mid
                        }
                    }
                    setLabel(category.label)
                }
                setActive(false)
            }
        }
        tabs.forEachIndexed { i, tabUi ->
            root.add(tabUi.root, root.lParams {
                centerVertically()
                if (i == 0) startOfParent() else after(tabs[i - 1].root)
                if (i == tabs.size - 1) endOfParent() else before(tabs[i + 1].root)
            })
        }
    }

    fun activateTab(index: Int) {
        if (index == selected) return
        if (selected >= 0) {
            tabs[selected].setActive(false)
        }
        tabs[index].setActive(true)
        selected = index
    }

    private fun onTabClick(tabUi: TabUi) {
        onTabClick?.invoke(tabUi, tabUi.position)
    }

    fun setOnTabClickListener(listener: (TabUi.(Int) -> Unit)? = null) {
        onTabClick = listener
    }
}
