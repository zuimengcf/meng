/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.transition.Slide
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.InputMethodEntry
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.broadcast.ReturnKeyDrawableComponent
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.picker.PickerWindow
import org.fcitx.fcitx5.android.input.keyboard.config.KeyboardLayoutLoader
import org.fcitx.fcitx5.android.input.keyboard.config.TextKeyboardLayouts
import org.fcitx.fcitx5.android.input.nativeime.NativeImeMode
import org.fcitx.fcitx5.android.input.nativeime.NativeImeSessionHolder
import org.fcitx.fcitx5.android.input.nativeime.DigitKeyboard
import org.fcitx.fcitx5.android.input.nativeime.NativeImeKeyboards
import org.fcitx.fcitx5.android.input.popup.PopupActionListener
import org.fcitx.fcitx5.android.input.popup.PopupComponent
import org.fcitx.fcitx5.android.input.wm.EssentialWindow
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.mechdancer.dependency.manager.must
import splitties.views.dsl.core.add
import splitties.views.dsl.core.frameLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent

class KeyboardWindow : InputWindow.SimpleInputWindow<KeyboardWindow>(), EssentialWindow,
    InputBroadcastReceiver {

    private val service by manager.inputMethodService()
    private val fcitx by manager.fcitx()
    private val theme by manager.theme()
    private val commonKeyActionListener: CommonKeyActionListener by manager.must()
    private val windowManager: InputWindowManager by manager.must()
    private val popup: PopupComponent by manager.must()
    private val bar: KawaiiBarComponent by manager.must()
    private val returnKeyDrawable: ReturnKeyDrawableComponent by manager.must()

    companion object : EssentialWindow.Key

    override val key: EssentialWindow.Key
        get() = KeyboardWindow

    override fun enterAnimation(lastWindow: InputWindow) = Slide().apply {
        slideEdge = Gravity.BOTTOM
    }.takeIf {
        // disable animation switching between picker
        lastWindow !is PickerWindow
    }

    override fun exitAnimation(nextWindow: InputWindow) =
        super.exitAnimation(nextWindow).takeIf {
            // disable animation switching between picker
            nextWindow !is PickerWindow
        }

    private lateinit var keyboardView: FrameLayout

    private var layoutRevision = KeyboardLayoutLoader.revision
    private val keyboards: HashMap<String, BaseKeyboard> by lazy {
        hashMapOf(
            TextKeyboard.Name to TextKeyboard(context, theme),
            TextKeyboard.EnglishName to TextKeyboard(context, theme, layoutName = TextKeyboard.EnglishName),
            NumberKeyboard.Name to NumberKeyboard(context, theme),
            NativeImeKeyboards.STROKE to DigitKeyboard(context, theme, false),
            NativeImeKeyboards.T9 to DigitKeyboard(context, theme, true)
        ).also { layoutRevision = KeyboardLayoutLoader.revision }
    }
    private var currentKeyboardName = ""
    private var activeTextLayoutName = TextKeyboard.Name
    private var lastSymbolType: String by AppPrefs.getInstance().internal.lastSymbolLayout

    private val currentKeyboard: BaseKeyboard? get() = keyboards[currentKeyboardName]

    private val keyActionListener = KeyActionListener { it, source ->
        if (it is KeyAction.LayoutSwitchAction) {
            switchLayout(it.act)
        } else if (it is KeyAction.NativeImeToggleMode) {
            toggleNativeImeMode()
        } else {
            commonKeyActionListener.listener.onKeyAction(it, source)
        }
    }

    private val popupActionListener: PopupActionListener by lazy {
        popup.listener
    }

    // This will be called EXACTLY ONCE
    override fun onCreateView(): View {
        keyboardView = context.frameLayout(R.id.keyboard_view)
        activeTextLayoutName = TextKeyboardLayouts.forInputMethod(fcitx.runImmediately { inputMethodEntryCached })
        attachLayout(activeTextLayoutName)
        return keyboardView
    }

    private fun detachCurrentLayout() {
        currentKeyboard?.also {
            it.onDetach()
            keyboardView.removeView(it)
            it.keyActionListener = null
            it.popupActionListener = null
        }
    }

    private fun attachLayout(target: String, ime: InputMethodEntry? = null) {
        currentKeyboardName = target
        currentKeyboard?.let {
            it.keyActionListener = keyActionListener
            it.popupActionListener = popupActionListener
            keyboardView.apply { add(it, lParams(matchParent, matchParent)) }
            it.onAttach()
            it.onReturnDrawableUpdate(returnKeyDrawable.resourceId)
            it.onInputMethodUpdate(ime ?: fcitx.runImmediately { inputMethodEntryCached })
        }
    }

    fun switchLayout(to: String, remember: Boolean = true) {
        ContextCompat.getMainExecutor(service).execute {
            // 符号/数字页的 Text 返回入口必须跟随当前引擎模式，而非固定回中文。
            activeTextLayoutName = TextKeyboardLayouts.forInputMethod(fcitx.runImmediately { inputMethodEntryCached })
            // 「上次符号页」里若残留了原生键盘名（笔画 / 九键），点 ?123 就会串进那两模式。
            // 那两个模式只能从长按进入，这里一概回落到符号页。
            val remembered = lastSymbolType.takeIf { !NativeImeKeyboards.isNative(it) }
                ?: PickerWindow.Key.Symbol.name
            val target = TextKeyboardLayouts.resolveTarget(to.ifEmpty { remembered }, activeTextLayoutName)
            if (keyboards.containsKey(target)) {
                // 原生数字键盘不写进「上次符号页」：?123 仍回符号页 → NumberKeyboard
                if (remember && !TextKeyboardLayouts.isText(target) &&
                    !NativeImeKeyboards.isNative(target)
                ) {
                    lastSymbolType = target
                }
                if (target == currentKeyboardName) return@execute
                // 离开数字键盘时清空计算器态
                if (currentKeyboardName == NumberKeyboard.Name && target != NumberKeyboard.Name) {
                    commonKeyActionListener.clearCalculator()
                }
                // 原生输入辅助（笔画 / 九键）随键盘切换进/出
                syncNativeImeMode(target)

                detachCurrentLayout()
                attachLayout(target)
                if (windowManager.isAttached(this)) {
                    notifyBarLayoutChanged()
                }
            } else {
                // 切到符号/emoji picker：也清空计算器态
                if (currentKeyboardName == NumberKeyboard.Name) {
                    commonKeyActionListener.clearCalculator()
                }
                if (remember) {
                    lastSymbolType = PickerWindow.Key.Symbol.name
                }
                windowManager.attachWindow(PickerWindow.Key.Symbol)
            }
        }
    }

    /** 按当前键盘名同步原生输入辅助模式；离开原生键盘即退出该模式。 */
    private fun syncNativeImeMode(target: String) {
        val session = NativeImeSessionHolder.session
        when (target) {
            NativeImeKeyboards.STROKE -> {
                NativeImeKeyboards.savedLayout = NativeImeKeyboards.STROKE
                session.setMode(NativeImeMode.Stroke)
            }
            NativeImeKeyboards.T9 -> {
                NativeImeKeyboards.savedLayout = NativeImeKeyboards.T9
                session.setMode(NativeImeMode.T9)
            }
            else -> if (session.mode == NativeImeMode.Stroke || session.mode == NativeImeMode.T9) {
                // 显式离开原生盘面（按 ABC / ?123 等）：记忆一并清掉，
                // 之后 onStartInput 回文本键盘，不再自动还原。
                NativeImeKeyboards.savedLayout = null
                commonKeyActionListener.exitNativeIme()
            }
        }
    }

    /** 原生数字键盘内的「笔⇄拼」切换：原地换盘面，不清 buffer。 */
    private fun toggleNativeImeMode() {
        val session = NativeImeSessionHolder.session
        val target = when (session.mode) {
            NativeImeMode.Stroke -> NativeImeKeyboards.T9
            NativeImeMode.T9 -> NativeImeKeyboards.STROKE
            else -> return
        }
        // 直接换盘面，不清会话（保持已输入的串与候选）
        if (keyboards.containsKey(target)) {
            syncNativeImeMode(target)
            detachCurrentLayout()
            attachLayout(target)
            if (windowManager.isAttached(this)) {
                notifyBarLayoutChanged()
            }
        }
    }

    private fun refreshSavedLayouts() {
        if (!::keyboardView.isInitialized || layoutRevision == KeyboardLayoutLoader.revision) return
        val target = currentKeyboardName.ifEmpty { TextKeyboard.Name }
        popup.dismissAll()
        detachCurrentLayout()
        keyboards.clear()
        keyboards[TextKeyboard.Name] = TextKeyboard(context, theme)
        keyboards[TextKeyboard.EnglishName] = TextKeyboard(context, theme, layoutName = TextKeyboard.EnglishName)
        keyboards[NumberKeyboard.Name] = NumberKeyboard(context, theme)
        keyboards[NativeImeKeyboards.STROKE] = DigitKeyboard(context, theme, false)
        keyboards[NativeImeKeyboards.T9] = DigitKeyboard(context, theme, true)
        layoutRevision = KeyboardLayoutLoader.revision
        attachLayout(TextKeyboardLayouts.resolveTarget(target, activeTextLayoutName))
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        refreshSavedLayouts()
        // 数字/电话框永远用真实数字键盘；文本框若之前在原生盘面（笔画/九键），
        // 还原回去——输入法收起再弹出不该把用户打了一半的笔画/九键串丢掉。
        val targetLayout = when (info.inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER -> NumberKeyboard.Name
            InputType.TYPE_CLASS_PHONE -> NumberKeyboard.Name
            else -> NativeImeKeyboards.savedLayout ?: TextKeyboard.Name
        }
        switchLayout(targetLayout, remember = false)
    }

    override fun onImeUpdate(ime: InputMethodEntry) {
        activeTextLayoutName = TextKeyboardLayouts.forInputMethod(ime)
        if (::keyboardView.isInitialized && TextKeyboardLayouts.isText(currentKeyboardName) &&
            currentKeyboardName != activeTextLayoutName) {
            popup.dismissAll()
            detachCurrentLayout()
            attachLayout(activeTextLayoutName, ime)
            if (windowManager.isAttached(this)) notifyBarLayoutChanged()
        } else currentKeyboard?.onInputMethodUpdate(ime)
    }

    override fun onPunctuationUpdate(mapping: Map<String, String>) {
        currentKeyboard?.onPunctuationUpdate(mapping)
    }

    override fun onReturnKeyDrawableUpdate(resourceId: Int) {
        currentKeyboard?.onReturnDrawableUpdate(resourceId)
    }

    override fun onAttached() {
        activeTextLayoutName = TextKeyboardLayouts.forInputMethod(fcitx.runImmediately { inputMethodEntryCached })
        refreshSavedLayouts()
        if (TextKeyboardLayouts.isText(currentKeyboardName) && currentKeyboardName != activeTextLayoutName) {
            popup.dismissAll()
            detachCurrentLayout()
            attachLayout(activeTextLayoutName)
        }
        currentKeyboard?.let {
            it.keyActionListener = keyActionListener
            it.popupActionListener = popupActionListener
            it.onAttach()
        }
        notifyBarLayoutChanged()
    }

    override fun onDetached() {
        commonKeyActionListener.clearCalculator()
        currentKeyboard?.let {
            it.onDetach()
            it.keyActionListener = null
            it.popupActionListener = null
        }
        popup.dismissAll()
    }

    // Call this when
    // 1) the keyboard window was newly attached
    // 2) currently keyboard window is attached and switchLayout was used
    private fun notifyBarLayoutChanged() {
        bar.onKeyboardLayoutSwitched(currentKeyboardName == NumberKeyboard.Name)
    }
}
