/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import org.fcitx.fcitx5.android.core.KeyStates
import org.fcitx.fcitx5.android.core.KeySym
import org.fcitx.fcitx5.android.core.ScancodeMapping
import org.fcitx.fcitx5.android.input.picker.PickerWindow

sealed class KeyAction {

    data class FcitxKeyAction(
        val act: String,
        val code: Int = ScancodeMapping.charToScancode(act[0]),
        val states: KeyStates = KeyStates.Virtual
    ) : KeyAction()

    data class SymAction(val sym: KeySym, val states: KeyStates = KeyStates.Virtual) : KeyAction()

    data class CommitAction(val text: String, val modeAwarePunctuation: Boolean = true) : KeyAction()

    data class CapsAction(val lock: Boolean) : KeyAction()

    data object QuickPhraseAction : KeyAction()

    data object UnicodeAction : KeyAction()

    data object LangSwitchAction : KeyAction()

    data object ShowInputMethodPickerAction : KeyAction()

    data class LayoutSwitchAction(val act: String = "") : KeyAction()

    data class MoveSelectionAction(val start: Int = 0, val end: Int = 0) : KeyAction()

    data class DeleteSelectionAction(val totalCnt: Int = 0) : KeyAction()

    data class PickerSwitchAction(val key: PickerWindow.Key? = null) : KeyAction()

    data object SpaceLongPressAction : KeyAction()

    /**
     * 原生输入辅助按键（笔画码 / 九键数字 / 字母）。
     *
     * 这些键**不发给 fcitx**，只喂给 [org.fcitx.fcitx5.android.input.nativeime.NativeImeSession]，
     * 候选由候选栏覆盖态显示（同计算器那套）。
     */
    data class NativeImeInputAction(val key: String) : KeyAction()

    /** 退出原生输入辅助（切回普通键盘 / 上屏后）。 */
    data object NativeImeExitAction : KeyAction()

    /** 在原生数字键盘内切换笔画 / 九键盘面。 */
    data object NativeImeToggleMode : KeyAction()
    /** 清空原生输入串（数字键盘的「清空」键）。 */
    data object NativeImeClearAction : KeyAction()

}
