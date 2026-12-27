/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.utils.inputMethodManager

/**
 * 主题试打窗口：弹出输入框 + 唤起键盘，打完几个字就能看当前主题的实际效果。
 * （系统在应用内弹键盘需要有个有正常输入连线的 EditText，所以在独立 Activity 里做。）
 */
class ThemeTryActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.attributes.gravity = Gravity.TOP
        setContentView(R.layout.activity_theme_try)
        val input = findViewById<android.widget.EditText>(R.id.theme_try_input)
        findViewById<android.view.View>(R.id.theme_try_close).setOnClickListener { finish() }
        input.requestFocus()
        input.post {
            inputMethodManager.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }
}