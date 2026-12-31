/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.preedit

import android.view.View
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.theme
import org.mechdancer.dependency.Dependent
import org.mechdancer.dependency.UniqueComponent
import org.mechdancer.dependency.manager.ManagedHandler
import org.mechdancer.dependency.manager.managedHandler
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.horizontalPadding

class PreeditComponent : UniqueComponent<PreeditComponent>(), Dependent, InputBroadcastReceiver,
    ManagedHandler by managedHandler() {

    private val context by manager.context()
    private val theme by manager.theme()

    val ui by lazy {
        val keyBorder = ThemeManager.prefs.keyBorder.getValue()
        val bkgColor =
            if (!keyBorder && theme is Theme.Builtin) theme.barColor else theme.backgroundColor
        PreeditUi(context, theme, setupTextView = {
            backgroundColor = bkgColor
            horizontalPadding = dp(8)
        }).apply {
            // TODO make it customizable
            root.alpha = 0.8f
            root.visibility = View.INVISIBLE
        }
    }

    /** 原生输入辅助（笔画 / 九键）的输入串；非空时压过引擎 preedit。 */
    private var nativePreedit: String = ""

    /**
     * 显示原生输入串（笔画串 / 数字串）。
     *
     * 原生输入不走 fcitx，引擎的 preedit 永远是空的；没有这一步，用户打下笔画
     * 在输入框里什么都看不到。空串＝收起。
     */
    fun updateNativePreedit(text: String) {
        nativePreedit = text
        if (text.isNotEmpty()) {
            showPreeditText(text)
        } else {
            showPreeditText("")
        }
    }

    private fun showPreeditText(text: String) {
        val data = if (text.isEmpty()) {
            FcitxEvent.InputPanelEvent.Data()
        } else {
            FcitxEvent.InputPanelEvent.Data(
                preedit = FormattedText(arrayOf(text), intArrayOf(0), text.length),
                auxUp = FormattedText.Empty,
                auxDown = FormattedText.Empty,
                tabs = emptyArray()
            )
        }
        ui.update(data)
        ui.root.visibility = if (ui.visible) View.VISIBLE else View.INVISIBLE
    }

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) {
        // 原生输入串还在时不还原引擎（空的）preedit，否则刚打下的笔画串会闪没
        if (nativePreedit.isNotEmpty()) {
            showPreeditText(nativePreedit)
            return
        }
        ui.update(data)
        ui.root.visibility = if (ui.visible) View.VISIBLE else View.INVISIBLE
    }
}
