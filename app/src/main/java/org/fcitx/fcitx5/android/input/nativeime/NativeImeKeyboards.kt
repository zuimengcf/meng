/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.nativeime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.keyboard.BackspaceKey
import org.fcitx.fcitx5.android.input.keyboard.BaseKeyboard
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import org.fcitx.fcitx5.android.input.keyboard.KeyDef.Appearance.Variant
import org.fcitx.fcitx5.android.input.keyboard.LayoutSwitchKey
import org.fcitx.fcitx5.android.input.keyboard.MiniSpaceKey
import org.fcitx.fcitx5.android.input.keyboard.NumPadKey
import org.fcitx.fcitx5.android.input.keyboard.NumberKeyboard
import org.fcitx.fcitx5.android.input.keyboard.ReturnKey
import org.fcitx.fcitx5.android.input.keyboard.SeparatorKey
import org.fcitx.fcitx5.android.input.keyboard.SymbolKey
import org.fcitx.fcitx5.android.input.keyboard.TextKeyboard
import org.fcitx.fcitx5.android.input.picker.PickerWindow

/** 原生数字键盘：长期驻留布局，几何完全照抄 NumberKeyboard。 */
object NativeImeKeyboards {
    const val STROKE = "NativeDigitStroke"
    const val T9 = "NativeDigitT9"
    fun isNative(name: String): Boolean = name == STROKE || name == T9

    /**
     * 进程内记住的原生盘面（笔画 / 九键）。
     *
     * 输入法收起再弹出（onStartInput）会强制切回文本键盘并退出原生模式，
     * 用户正在打的笔画/九键串就丢了。进原生盘面时记下、显式退出（按 ABC）
     * 时清空；onStartInput 发现有记忆就还原到该盘面，而不是被拽回文本键盘。
     */
    @JvmStatic
    var savedLayout: String? = null
}

/**
 * 原生数字键：数字大字（同 NumberKeyboard 的 30sp），副标题小字（笔画名或字母组）。
 * 只喂给 [NativeImeSession]，不发给 fcitx。
 */
class NativeImeKey(
    digit: String,
    sub: String,
    percentWidth: Float = 0f
) : KeyDef(
    if (sub.isEmpty())
        Appearance.Text(
            displayText = digit,
            textSize = 30f,
            percentWidth = percentWidth,
            variant = Variant.Normal,
            rawText = true
        )
    else
        Appearance.AltText(
            displayText = digit,
            altText = sub,
            textSize = 30f,
            percentWidth = percentWidth,
            variant = Variant.Normal,
            rawAltText = true
        ),
    setOf(Behavior.Press(KeyAction.NativeImeInputAction(digit)))
)

/** 清空键（占 NumberKeyboard 的 `/` 位）：清掉当前原生输入串。 */
private class NativeImeClearKey : KeyDef(
    Appearance.Text(
        displayText = "\u6e05\u7a7a",
        textSize = 16f,
        textStyle = Typeface.BOLD,
        percentWidth = 0.15f,
        variant = Variant.Alternative,
        rawText = true
    ),
    setOf(Behavior.Press(KeyAction.NativeImeClearAction))
)

/**
 * 数字键盘入口键（占 NumberKeyboard 的 `=` 位）：**点击只切到真正的数字键盘**；
 * **长按**才在笔画 / 九键两个原生盘面之间切换（用户：点 123 只进数字键盘，长按才进两模式）。
 */
private class NativeImeNumberEntryKey : KeyDef(
    Appearance.Text(
        displayText = "123",
        textSize = 16f,
        textStyle = Typeface.BOLD,
        percentWidth = 0.13333f,
        variant = Variant.AltForeground,
        rawText = true
    ),
    setOf(
        Behavior.Press(KeyAction.LayoutSwitchAction(NumberKeyboard.Name)),
        Behavior.LongPress(KeyAction.NativeImeToggleMode)
    )
)

/**
 * 原生数字键盘：与 [org.fcitx.fcitx5.android.input.keyboard.NumberKeyboard] 同一套几何。
 *
 * ```
 *   !   1  2  3  清空
 *   ?   4  5  6  ␣
 *   '   7  8  9  ⌫
 *  ABC , !?# 0 123 . ↵
 * ```
 *
 * [t9] = false → 笔画盘（1-5 副标题为 一丨丿㇏𠃍）；
 * [t9] = true  → 九键盘（2-9 副标题为 abc…wxyz）。副标题不混写。
 */
@SuppressLint("ViewConstructor")
class DigitKeyboard(
    context: Context,
    theme: Theme,
    t9: Boolean
) : BaseKeyboard(context, theme, if (t9) T9Layout else StrokeLayout) {
    companion object {
        const val Name = "NativeDigit"

        /** 副标题：笔画盘（1-5 对应 一丨丿㇏折）。 */
        private val STROKE_SUBS = mapOf(
            "1" to "\u4e00",
            "2" to "\u4e28",
            "3" to "\u4e3f",
            "4" to "\u31cf",
            "5" to "\ud840\udccd",
            // 0 在笔画盘不参与笔画码 → 作通配符（任意笔画）
            "0" to "*"
        )

        /** 副标题：九键盘（2-9 字母组）。 */
        private val T9_SUBS = mapOf(
            "2" to "abc", "3" to "def", "4" to "ghi", "5" to "jkl",
            "6" to "mno", "7" to "pqrs", "8" to "tuv", "9" to "wxyz"
        )

        private fun build(subs: Map<String, String>): List<List<KeyDef>> {
            // 1-9 为 0 (fill)，0 键沿用 NumberKeyboard 的 0.23334 宽
            fun d(n: String) = NativeImeKey(n, subs[n].orEmpty(), if (n == "0") 0.23334f else 0f)
            return listOf(
                listOf(
                    SymbolKey("!", 0.15f, Variant.Alternative),
                    d("1"), d("2"), d("3"),
                    NativeImeClearKey()
                ),
                listOf(
                    SymbolKey("?", 0.15f, Variant.Alternative),
                    d("4"), d("5"), d("6"),
                    MiniSpaceKey()
                ),
                listOf(
                    SeparatorKey(0.15f, Variant.Alternative),
                    d("7"), d("8"), d("9"),
                    BackspaceKey(percentWidth = 0.15f, variant = Variant.Alternative)
                ),
                listOf(
                    LayoutSwitchKey("ABC", TextKeyboard.Name, 0.15f, Variant.Alternative),
                    NumPadKey(",", 0xffac, 30f, 0.1f, Variant.Alternative),
                    LayoutSwitchKey("!?#", PickerWindow.Key.Symbol.name, 0.13333f, Variant.AltForeground),
                    d("0"),
                    NativeImeNumberEntryKey(),
                    NumPadKey(".", 0xffae, 30f, 0.1f, Variant.Alternative),
                    ReturnKey(0.15f)
                )
            )
        }

        val StrokeLayout: List<List<KeyDef>> by lazy { build(STROKE_SUBS) }
        val T9Layout: List<List<KeyDef>> by lazy { build(T9_SUBS) }
    }
}
