/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.bar.ui.idle

import android.content.Context
import android.text.TextUtils
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.Emoji17TextView
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.utils.rippleDrawable
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.dsl.constraintlayout.after
import splitties.views.dsl.constraintlayout.before
import splitties.views.dsl.constraintlayout.centerInParent
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.verticalMargin
import splitties.views.dsl.core.wrapContent
import splitties.views.imageDrawable
import splitties.views.dsl.core.view

/**
 * 「密码快速填充」建议条：焦点落进密码框时，状态栏自动出现。
 *
 * 【和剪贴板建议条同一个壳】左边锁图标 + 一句话，点一下 = 把匹配到的密码
 * 填进当前输入框。它的存在意义是「不用打开任何面板」——用户点进密码框，
 * 键盘一弹出来中间这条就已经是「🔒 填入 taobao.com」，点一下完事。
 *
 * 如果没有匹配到的条目、或用户关了 passwordQuickFill 开关，宿主不会切到
 * 这个状态（见 KawaiiBarComponent.evalIdleUiState），所以本条永远只显示
 * 「有东西可填」的情况。
 */
class PasswordSuggestionUi(override val ctx: Context, private val theme: Theme) : Ui {
    private val icon = imageView {
        imageDrawable = drawable(R.drawable.ic_baseline_lock_24)!!.apply {
            setTint(theme.altKeyTextColor)
        }
    }
    val text = view(::Emoji17TextView) {
        isSingleLine = true
        maxWidth = dp(180)
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(theme.altKeyTextColor)
    }
    private val layout = constraintLayout {
        val spacing = dp(4)
        add(icon, lParams(dp(18), dp(18)) {
            startOfParent(spacing)
            before(text)
            centerVertically()
        })
        add(text, lParams(wrapContent, wrapContent) {
            after(icon, spacing)
            endOfParent(spacing)
            centerVertically()
        })
    }
    val suggestionView = CustomGestureView(ctx).apply {
        add(layout, lParams(wrapContent, matchParent))
        background = rippleDrawable(theme.keyPressHighlightColor)
    }
    override val root = constraintLayout {
        add(suggestionView, lParams(wrapContent, matchConstraints) {
            centerInParent()
            verticalMargin = dp(4)
        })
    }
}