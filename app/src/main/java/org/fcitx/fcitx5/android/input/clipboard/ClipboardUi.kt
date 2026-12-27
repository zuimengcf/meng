/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import android.content.Context
import android.view.View
import android.widget.ViewAnimator
import androidx.transition.Fade
import androidx.transition.TransitionManager
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.coordinatorlayout.coordinatorLayout
import splitties.views.dsl.coordinatorlayout.defaultLParams
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.recyclerview.recyclerView
import timber.log.Timber

class ClipboardUi(override val ctx: Context, private val theme: Theme) : Ui {

    val recyclerView = recyclerView {
        addItemDecoration(SpacesItemDecoration(dp(4)))
    }

    /** 图片剪贴板插件入口（图标，不带文字）。 */
    val imageToggleButton = ToolButton(ctx, R.drawable.ic_baseline_image_24, theme).apply {
        contentDescription = ctx.getString(R.string.group_image_entry)
    }

    /**
     * 搜索开关按钮（放大镜）。点击启动独立搜索输入窗口（[ClipboardSearchActivity]）。
     * 剪切板窗口是输入法内嵌 View，无法直接弹出软键盘，故用独立 Activity 承载输入。
     *
     * 【必须用 ToolButton 而不是裸 ImageView】顶栏的图片入口与删除全部都是
     * ToolButton：图标由 theme.altKeyTextColor 统一着色（跟随主题，深浅色都看得
     * 见）、有圆形按压高亮、内层 padding 10dp 与其它按钮同尺寸。原先这里是裸
     * ImageView——没有 tint（直接吃 drawable 里写死的 #ffffff，浅色主题下几乎看
     * 不见）、没有按压反馈、padding 又是 6dp——四个图标并排时这两个明显比邻居
     * 大一号、颜色也对不上。换成 ToolButton 后四个按钮同一套样式。
     */
    val searchToggleButton = ToolButton(ctx, R.drawable.ic_baseline_search_24, theme).apply {
        contentDescription = ctx.getString(R.string.clipboard_search)
    }

    /**
     * 同步按钮（双箭头）。同 [searchToggleButton]：走 ToolButton 统一图标着色与按压态。
     */
    val syncToggleButton = ToolButton(ctx, R.drawable.ic_baseline_sync_24, theme).apply {
        contentDescription = ctx.getString(R.string.clipboard_sync)
    }

    val enableUi = ClipboardInstructionUi.Enable(ctx, theme)

    val emptyUi = ClipboardInstructionUi.Empty(ctx, theme)

    val viewAnimator =  view(::ViewAnimator) {
        add(recyclerView, lParams(matchParent, matchParent))
        add(emptyUi.root, lParams(matchParent, matchParent))
        add(enableUi.root, lParams(matchParent, matchParent))
    }

    private val keyBorder by ThemeManager.prefs.keyBorder
    private val disableAnimation by AppPrefs.getInstance().advanced.disableAnimation

    override val root = coordinatorLayout {
        if (!keyBorder) {
            backgroundColor = theme.barColor
        }
        add(viewAnimator, defaultLParams(matchParent, matchParent))
    }

    val deleteAllButton = ToolButton(ctx, R.drawable.ic_baseline_delete_sweep_24, theme).apply {
        contentDescription = ctx.getString(R.string.delete_all)
    }

    /** 输入法顶栏（TitleUi）扩展区：图片（图标入口） + 同步（双箭头） + 搜索（放大镜） + 删除全部。 */
    val extension = horizontalLayout {
        gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
        add(imageToggleButton, lParams(dp(40), dp(40)))
        // 与 imageToggleButton / deleteAllButton 同一套 lParams（40×40 方形）：
        // 原来是 matchParent 高，四个按钮高度规格不一，肉眼看着这两个更高一截。
        add(syncToggleButton, lParams(dp(40), dp(40)))
        add(searchToggleButton, lParams(dp(40), dp(40)))
        add(deleteAllButton, lParams(dp(40), dp(40)))
    }

    private fun setDeleteButtonShown(enabled: Boolean) {
        deleteAllButton.visibility = if (enabled) View.VISIBLE else View.INVISIBLE
    }

    fun switchUiByState(state: ClipboardStateMachine.State) {
        Timber.d("Switch clipboard to $state")
        if (!disableAnimation)
            TransitionManager.beginDelayedTransition(root, Fade().apply { duration = 100L })
        when (state) {
            ClipboardStateMachine.State.Normal -> {
                viewAnimator.displayedChild = 0
                setDeleteButtonShown(true)
            }
            ClipboardStateMachine.State.AddMore -> {
                viewAnimator.displayedChild = 1
                setDeleteButtonShown(false)
            }
            ClipboardStateMachine.State.EnableListening -> {
                viewAnimator.displayedChild = 2
                setDeleteButtonShown(false)
            }
        }
    }
}
