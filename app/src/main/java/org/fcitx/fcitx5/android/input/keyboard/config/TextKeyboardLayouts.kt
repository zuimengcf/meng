/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.keyboard.config

import org.fcitx.fcitx5.android.core.InputMethodEntry

/** 中文 Text 与英文 English 独立实例、独立 JSON；切模式只切键盘，不改写配置。 */
object TextKeyboardLayouts {
    fun isText(name: String): Boolean = name == "Text" || name == "English"

    fun forInputMethod(ime: InputMethodEntry): String {
        // 引擎还没起来时的占位条目（uniqueName 为空）无法判断中英文，默认按中文
        // Text 处理：否则先按 English 装一次键盘，等 IMChangeEvent 到达又换回
        // Text —— 用户看到的「两次加载 / 闪一下」。中文是默认输入法（见
        // ensureDefaultImeIsChinese），按它开局最稳。
        if (ime.uniqueName.isEmpty() && ime.languageCode.isEmpty()) return "Text"
        return if (KeyboardPunctuationMode.isChinese(
            ime.languageCode, ime.addon, ime.uniqueName,
            ime.subMode.icon, ime.subMode.label, ime.subMode.name, ime.icon
        )) "Text" else "English"
    }

    /** Text/ABC 是逻辑文字键盘返回入口，数字与符号页不跟随中英文模式跳走。 */
    fun resolveTarget(requested: String, activeText: String): String =
        if (isText(requested)) activeText else requested
}
