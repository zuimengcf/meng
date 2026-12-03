/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.View
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.Emoji17TextView
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent
import splitties.views.dsl.core.view
import splitties.views.imageDrawable
import splitties.views.setPaddingDp

class ClipboardEntryUi(override val ctx: Context, private val theme: Theme, radius: Float) : Ui {

    val textView = Emoji17TextView(ctx).apply {
        minLines = 1
        maxLines = 4
        textSize = 14f
        setPaddingDp(8, 4, 8, 4)
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(theme.keyTextColor)
    }

    /** 图片条目的缩略图（type 以 image/ 开头时显示） */
    val imageView = imageView {
        visibility = View.GONE
        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        setPaddingDp(4, 4, 4, 4)
    }

    val pin = imageView {
        imageDrawable = drawable(R.drawable.ic_baseline_push_pin_24)!!.apply {
            setTint(theme.altKeyTextColor)
            setAlpha(0.3f)
        }
    }

    val layout = constraintLayout {
        add(textView, lParams(matchParent, wrapContent) {
            centerVertically()
        })
        add(imageView, lParams(dp(64), dp(64)) {
            centerHorizontally()
        })
        add(pin, lParams(dp(12), dp(12)) {
            bottomOfParent(dp(2))
            endOfParent(dp(2))
        })
    }

    override val root = CustomGestureView(ctx).apply {
        isClickable = true
        minimumHeight = dp(30)
        // 条目较矮，长按期间手指轻微漂移容易滑出 view 边界导致长按被静默取消（表现为「长按偶尔没反应」）。
        // 额外放宽边界判定（touchSlop 之外再叠加），移动出界取消长按仍保留，只是容忍度变大。
        boundsSlop = dp(16f)
        foreground = RippleDrawable(
            ColorStateList.valueOf(theme.keyPressHighlightColor), null,
            GradientDrawable().apply {
                cornerRadius = radius
                setColor(Color.WHITE)
            }
        )
        background = GradientDrawable().apply {
            cornerRadius = radius
            setColor(theme.clipboardEntryColor)
        }
        add(layout, lParams(matchParent, wrapContent))
    }

    fun setEntry(text: String, pinned: Boolean, imagePath: String? = null) {
        val isImage = imagePath != null
        textView.visibility = if (isImage) View.GONE else View.VISIBLE
        imageView.visibility = if (isImage) View.VISIBLE else View.GONE
        textView.text = text
        if (isImage) {
            runCatching { imageView.setImageURI(android.net.Uri.fromFile(java.io.File(imagePath))) }
        }
        pin.visibility = if (pinned) View.VISIBLE else View.GONE
    }
}
