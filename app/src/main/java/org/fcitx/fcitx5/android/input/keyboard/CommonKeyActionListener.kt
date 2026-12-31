/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.keyboard

import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.KeyState
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.smart.SmartInputContract
import org.fcitx.fcitx5.android.input.broadcast.PreeditEmptyStateComponent
import org.fcitx.fcitx5.android.input.calculator.CalculatorEngineHolder
import org.fcitx.fcitx5.android.input.calculator.CalculatorSession
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dialog.AddMoreInputMethodsPrompt
import org.fcitx.fcitx5.android.input.dialog.InputMethodPickerDialog
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener.BackspaceSwipeState.Reset
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener.BackspaceSwipeState.Selection
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener.BackspaceSwipeState.Stopped
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.CommitAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.DeleteSelectionAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.FcitxKeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.LangSwitchAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.MoveSelectionAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.PickerSwitchAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.QuickPhraseAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.ShowInputMethodPickerAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.SpaceLongPressAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.SymAction
import org.fcitx.fcitx5.android.input.keyboard.KeyAction.UnicodeAction
import org.fcitx.fcitx5.android.input.nativeime.NativeImeSessionHolder
import org.fcitx.fcitx5.android.input.preedit.PreeditComponent
import org.fcitx.fcitx5.android.input.pair.AutoPairBridge
import org.fcitx.fcitx5.android.input.picker.PickerWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.utils.switchToNextIME
import org.mechdancer.dependency.Dependent
import org.mechdancer.dependency.UniqueComponent
import org.mechdancer.dependency.manager.ManagedHandler
import org.mechdancer.dependency.manager.managedHandler
import org.mechdancer.dependency.manager.must

class CommonKeyActionListener :
    UniqueComponent<CommonKeyActionListener>(), Dependent, ManagedHandler by managedHandler() {

    enum class BackspaceSwipeState {
        Stopped, Selection, Reset
    }

    private val context by manager.context()
    private val fcitx by manager.fcitx()
    private val service by manager.inputMethodService()
    private val preeditState: PreeditEmptyStateComponent by manager.must()
    private val horizontalCandidate: HorizontalCandidateComponent by manager.must()
    private val preedit: PreeditComponent by manager.must()
    private val windowManager: InputWindowManager by manager.must()

    private var lastPickerType by AppPrefs.getInstance().internal.lastPickerType

    private val kbdPrefs = AppPrefs.getInstance().keyboard
    private val suggestOnSpace by AppPrefs.getInstance().smart.suggestOnSpace

    private val spaceKeyLongPressBehavior by kbdPrefs.spaceKeyLongPressBehavior
    private val langSwitchKeyBehavior by kbdPrefs.langSwitchKeyBehavior

    private var backspaceSwipeState = Stopped

    /** 数字键盘计算器引擎（共享单例，与候选栏同一实例）。 */
    private val calculator = CalculatorEngineHolder.engine
    private val calculatorSession = CalculatorSession(calculator)

    fun startCalculatorInput(allowed: Boolean) {
        calculatorSession.startInput(allowed)
        if (horizontalCandidate.calculatorShowing) horizontalCandidate.hideCalculatorCandidate()
    }

    fun endCalculatorInput() {
        calculatorSession.endInput()
        if (horizontalCandidate.calculatorShowing) horizontalCandidate.hideCalculatorCandidate()
    }

    /** 根据引擎活动状态刷新候选栏的计算器候选。 */
    private fun updateCalculatorCandidate() {
        if (calculator.isActive()) {
            horizontalCandidate.showCalculatorCandidate()
        } else if (horizontalCandidate.calculatorShowing) {
            horizontalCandidate.hideCalculatorCandidate()
        }
    }

    /** 离开数字键盘时清空计算器态（切键盘/符号/emoji 时由 KeyboardWindow 调用）。 */
    fun clearCalculator() {
        calculatorSession.clear()
        if (horizontalCandidate.calculatorShowing) horizontalCandidate.hideCalculatorCandidate()
    }

    /** 退出原生输入辅助：清会话 + 收起候选栏覆盖态（切键盘时由 KeyboardWindow 调用）。 */
    fun exitNativeIme() {
        NativeImeSessionHolder.session.exit()
        preedit.updateNativePreedit("")
        service.finishComposing()
        if (horizontalCandidate.nativeImeShowing) horizontalCandidate.hideNativeImeCandidates()
    }

    /**
     * 结束这一段原生输入：清会话、清输入预览与 composing、收起覆盖态候选。
     * 上屏（点候选 / 空格提交 / 清空）之后都走这里，避免输入框里残留 composing 串。
     */
    fun endNativeSegment() {
        NativeImeSessionHolder.session.clear()
        preedit.updateNativePreedit("")
        service.finishComposing()
        if (horizontalCandidate.nativeImeShowing) horizontalCandidate.hideNativeImeCandidates()
    }

    /**
     * 原生输入辅助按键分发：笔画码 / 九键数字 / 字母喂给 [NativeImeSessionHolder.session]，
     * 用候选栏覆盖态显示结果（与计算器同一套范式）。
     */
    private fun handleNativeImeKey(key: String) {
        val session = NativeImeSessionHolder.session
        when (session.mode) {
            org.fcitx.fcitx5.android.input.nativeime.NativeImeMode.Stroke -> {
                if (key.length == 1) session.appendStroke(key[0])
            }
            org.fcitx.fcitx5.android.input.nativeime.NativeImeMode.T9 -> {
                if (key.length == 1 && key[0] in '2'..'9') session.appendDigit(key[0])
                else if (key.length == 1 && key[0] in 'a'..'z') session.appendLetter(key[0])
                else if (key.length == 1 && key[0] == '0') { /* 0 在九键中未映射，忽略 */ }
            }
            else -> {
                session.setMode(org.fcitx.fcitx5.android.input.nativeime.NativeImeMode.Stroke)
                if (key.length == 1) session.appendStroke(key[0])
            }
        }
        refreshNativeImeUi(session)
    }

    /** 统一刷新原生输入辅助的 UI：输入预览（preedit）+ 候选栏覆盖态。 */
    private fun refreshNativeImeUi(
        session: org.fcitx.fcitx5.android.input.nativeime.NativeImeSession
    ) {
        // 部首筛字拼满（有字恰等于「部首码+buffer」且无更长延伸）：自动上屏该字。
        // 放在刷新 UI 之前，满了就根本没有「下一笔」可打，候选已到头。
        if (session.pendingRadicalNo >= 0 && session.radicalFilterComplete()) {
            val ch = session.radicalFilterExactChar()
            if (ch != null) service.commitText(ch)
            endNativeSegment()
            return
        }
        val shown = session.preeditDisplay()
        preedit.updateNativePreedit(shown)
        service.setNativeComposing(shown)
        val candidates = session.currentCandidates()
        if (candidates.isEmpty()) {
            if (horizontalCandidate.nativeImeShowing) horizontalCandidate.hideNativeImeCandidates()
        } else {
            horizontalCandidate.showNativeImeCandidates(candidates)
        }
    }

    /**
     * 按键发声（音乐键盘等）：把这次 KeyAction 换算成「用户实际敲下的字符」去查表。
     *
     * 【为什么要在这里换算而不是让插件认 action 类型】
     * 插件不该知道宿主的 KeyAction 结构（FcitxKeyAction/SymAction/CommitAction 是
     * 宿主内部语义）。插件只声明「按下字母 q 就播 piano_C3.mp3」这类纯字符映射，
     * 由宿主负责把各种 action 归一成字符——这样插件换一个输入法宿主也还能用。
     *
     * 【哪些 action 该响】
     *  - FcitxKeyAction：字母键走这条路（act 就是字符），取 act
     *  - CommitAction：符号键/候选上屏，text 是单字符时才算「敲键」
     *  - SymAction：数字键盘的符号键，sym 是字符码（可打印 ASCII 范围内才取）
     *  - 无字符的功能键（退格/回车/Tab/方向键，sym 在 0x7E 之上）：走随机音效。
     *    它们查不到固定表，但「敲错了按退格」也该有反馈——用户要的是
     *    「除了 26 个字母键，其余点击都出声」。
     *  - 其余（切输入法/滑动选区/大写锁定）：不发声。它们不是敲键动作。
     *
     * 【成本】一次 when 分支 + 一次 HashMap 查表；没有插件时 soundOf 立即返回 null。
     */
    private fun playKeySound(action: KeyAction) {
        // 带 Ctrl/Alt 的组合键不是演奏动作（复制粘贴之类），任何分支都不发声。
        // 先判掉，免得下面每个分支各写一遍。
        val states = when (action) {
            is FcitxKeyAction -> action.states
            is SymAction -> action.states
            else -> null
        }
        if (states != null && (states.ctrl || states.alt || states.meta)) return
        val ch = when (action) {
            is FcitxKeyAction -> action.act
            is CommitAction -> action.text
            is SymAction -> {
                val s = action.sym.sym
                // 可打印 ASCII 才当字符查表；功能键（退格 0xFF08 等）走下面的随机分支
                if (s in 0x20..0x7E) s.toChar().toString() else null
            }
            else -> null
        }
        if (ch != null && ch.length == 1) {
            // 一次按键只响一个声源：主题声效 → 音乐键盘插件 → 自带 000（见 KeySfx）
            org.fcitx.fcitx5.android.input.keysound.KeySfx.playChar(ch, context)
            return
        }
        // 无字符的按键：只有 SymAction 会走到这里（BackSpace/Return/Tab/方向键…）。
        // Shift 之类的修饰键若也发 SymAction，它们落在 0xFFE1 以上，一并按功能键处理——
        // 但那类键在大多数布局里只改 states、不发 action，实际不会响。
        if (action is SymAction && isPlainFunctionKey(action.sym.sym)) {
            // 退格走 delete 采样，其余功能键走 hold 采样（主题包的动作名）
            val sfxAction = when (action.sym.sym) {
                org.fcitx.fcitx5.android.core.FcitxKeyMapping.FcitxKey_BackSpace -> "delete"
                else -> "hold"
            }
            org.fcitx.fcitx5.android.input.keysound.KeySfx.playFunction(sfxAction, context)
        }
    }

    /**
     * 是否是「会响的功能键」。
     *
     * 【为什么不用白名单】白名单得逐条列出 BackSpace/Return/Tab/方向键/Delete/Home/End…
     * 漏一个就静音，而且以后布局里新增键位还得回来补。这里改用区间判定：
     *  - 0x7F 以上：功能键区（含 0xFF08 退格、0xFF0D 回车、0xFF51–0xFF54 方向键）
     *  - 排除 0xFFE1–0xFFEE：Shift/Ctrl/Alt/Meta/Super 等修饰键，
     *    它们是「按住」语义，连按反复响只会吵。
     */
    private fun isPlainFunctionKey(sym: Int): Boolean =
        sym > 0x7E && (sym < 0xFFE1 || sym > 0xFFEE)

    // there should be a new fcitx API for this
    private suspend fun FcitxAPI.commitAndReset() {
        if (inputMethodEntryCached.languageCode.startsWith("zh")) {
            // Chinese: select 1st candidate, except prediction candidates
            if (clientPreeditCached.isNotEmpty() || inputPanelCached.preedit.isNotEmpty()) {
                // preedit not empty, maybe there are candidates to select ...
                select(0)
            }
        } else {
            // Other languages: commit preedit as-is
            service.finishComposing()
        }
        reset()
    }

    private fun showInputMethodPicker() {
        fcitx.launchOnReady {
            service.lifecycleScope.launch {
                service.showDialog(InputMethodPickerDialog.build(it, service, context))
            }
        }
    }

    val listener by lazy {
        KeyActionListener { action, _ ->
            // 粘贴、滑动选区、切输入法等也会打断连续输入，不可只清 SymAction。
            if (action !is SymAction) clearCalculator()
            // 按键发声（音乐键盘等）：纯附加效果，绝不改变按键语义——
            // 发声失败/没装插件都只是静音，下面的分发照旧执行。
            playKeySound(action)
            when (action) {
                is FcitxKeyAction -> {
                    // 九键盘的分词键（`'`）：打成音节边界，不交给引擎（否则会被引擎当
                    // 普通字符上屏 / 提交候选，出现「63 还没选字就被上屏」）。
                    if (action.act == "'" && NativeImeSessionHolder.session.mode ==
                        org.fcitx.fcitx5.android.input.nativeime.NativeImeMode.T9
                    ) {
                        NativeImeSessionHolder.session.addBoundary()
                        refreshNativeImeUi(NativeImeSessionHolder.session)
                        return@KeyActionListener
                    }
                    service.postFcitxJob {
                        sendKey(action.act, action.states.states, action.code)
                    }
                }
                is SymAction -> {
                    // 原生输入辅助（笔画/九键）里退格只删输入串，不发给引擎也不真删文本。
                    // 判据用「会话模式 + 输入串非空」，不能用覆盖态——候选为空时覆盖态已收起，
                    // 那时按退格必须仍然只删输入串，否则会误删输入框里已有的文字。
                    // 部首筛字中退格删空 buffer 时退出筛字态（回到部首候选列表）。
                    if (action.sym.sym == FcitxKeyMapping.FcitxKey_BackSpace &&
                        NativeImeSessionHolder.session.isTypingNative()
                    ) {
                        val session = NativeImeSessionHolder.session
                        session.backspace()
                        if (session.pendingRadicalNo >= 0 && session.bufferText().isEmpty()) {
                            session.exitRadicalFilter()
                        }
                        refreshNativeImeUi(session)
                        return@KeyActionListener
                    }
                    // 部首筛字中回车：上屏当前拼成的字（恰好等于「部首码+buffer」的字，
                    // 没有就上屏首候选），结束这一段输入。
                    if (action.sym.sym == FcitxKeyMapping.FcitxKey_Return &&
                        NativeImeSessionHolder.session.pendingRadicalNo >= 0
                    ) {
                        val session = NativeImeSessionHolder.session
                        val exact = session.radicalFilterExactChar()
                        val cands = session.currentCandidates()
                        val commit = exact ?: cands.firstOrNull()?.text
                        if (commit != null) service.commitText(commit)
                        endNativeSegment()
                        return@KeyActionListener
                    }
                    // 原生输入辅助里空格 = 提交首候选（同拼音输入法惯例）
                    if (action.sym.sym == FcitxKeyMapping.FcitxKey_space &&
                        horizontalCandidate.nativeImeShowing
                    ) {
                        val session = NativeImeSessionHolder.session
                        val first = session.currentCandidates().firstOrNull()
                        if (first != null) service.commitText(first.text)
                        endNativeSegment()
                        return@KeyActionListener
                    }
                    calculatorSession.handleSym(action.sym.sym)
                    updateCalculatorCandidate()
                    service.postFcitxJob {
                        val isSmartSuggestionSpace =
                            action.sym.sym == FcitxKeyMapping.FcitxKey_space &&
                                !action.states.shift && !action.states.ctrl && !action.states.alt &&
                                !action.states.meta && !action.states.has(KeyState.Super) &&
                                !action.states.has(KeyState.Super2) &&
                                inputMethodEntryCached.uniqueName.contains("rime", ignoreCase = true) &&
                                inputMethodEntryCached.languageCode.startsWith("zh") &&
                                clientPreeditCached.isEmpty() &&
                                inputPanelCached.preedit.isEmpty() &&
                                getCandidates(0, 1).firstOrNull()?.comment
                                    ?.contains(SmartInputContract.SUGGESTION_SOURCE_MARKER) == true
                        if (isSmartSuggestionSpace) {
                            if (suggestOnSpace) {
                                select(0)
                            } else {
                                // Keep Space as a separator instead of accepting the smart suggestion.
                                reset()
                                service.lifecycleScope.launch { service.commitText(" ") }
                            }
                        } else {
                            sendKey(action.sym, action.states)
                        }
                        // 按空格 = 陪桌宠说话（站点版 spaceTalk）：只在桌宠挂载时生效
                        if (action.sym.sym == FcitxKeyMapping.FcitxKey_space &&
                            !action.states.ctrl && !action.states.alt && !action.states.meta
                        ) {
                            service.lifecycleScope.launch {
                                org.fcitx.fcitx5.android.input.enhance.EnhancePet.spaceTalk()
                            }
                        }
                    }
                }
                is CommitAction -> service.postFcitxJob {
                    commitAndReset()
                    // 成对输入：单字符括号/引号交给 AutoPairBridge 决定是否补右、包住选中、跳过右符号。
                    // 返回 true 表示它已经完成上屏，这里就不再做普通提交。
                    // 注意必须在 commitAndReset() 之后：那一步会清掉 composing 态，
                    // 否则下面的光标定位会被预编辑区挤偏。
                    if (AutoPairBridge.handleCommit(service, action.text)) return@postFcitxJob
                    service.lifecycleScope.launch { service.commitText(action.text) }
                }
                is QuickPhraseAction -> service.postFcitxJob {
                    commitAndReset()
                    triggerQuickPhrase()
                }
                is UnicodeAction -> service.postFcitxJob {
                    commitAndReset()
                    triggerUnicode()
                }
                is LangSwitchAction -> {
                    when (langSwitchKeyBehavior) {
                        LangSwitchBehavior.Enumerate -> {
                            service.postFcitxJob {
                                if (enabledIme().size < 2) {
                                    service.lifecycleScope.launch {
                                        service.showDialog(AddMoreInputMethodsPrompt.build(context))
                                    }
                                } else {
                                    enumerateIme()
                                }
                            }
                        }
                        LangSwitchBehavior.ToggleActivate -> {
                            service.postFcitxJob {
                                toggleIme()
                            }
                        }
                        LangSwitchBehavior.NextInputMethodApp -> {
                            service.switchToNextIME()
                        }
                    }
                }
                is ShowInputMethodPickerAction -> showInputMethodPicker()
                is MoveSelectionAction -> {
                    when (backspaceSwipeState) {
                        Stopped -> {
                            backspaceSwipeState = if (
                                preeditState.isEmpty &&
                                horizontalCandidate.adapter.total <= 0 // total is -1 on initialization
                            ) {
                                service.applySelectionOffset(action.start, action.end)
                                Selection
                            } else {
                                Reset
                            }
                        }
                        Selection -> {
                            service.applySelectionOffset(action.start, action.end)
                        }
                        Reset -> {}
                    }
                }
                is DeleteSelectionAction -> {
                    when (backspaceSwipeState) {
                        Stopped -> {}
                        Selection -> service.deleteSelection()
                        Reset -> if (action.totalCnt < 0) { // swipe left
                            service.postFcitxJob { reset() }
                        }
                    }
                    backspaceSwipeState = Stopped
                }
                is PickerSwitchAction -> {
                    // update lastSymbolType only when specified explicitly
                    val key = action.key?.also { k -> lastPickerType = k.name }
                        ?: runCatching { PickerWindow.Key.valueOf(lastPickerType) }.getOrNull()
                        ?: PickerWindow.Key.Emoji
                    ContextCompat.getMainExecutor(service).execute {
                        windowManager.attachWindow(key)
                    }
                }
                is KeyAction.NativeImeInputAction -> handleNativeImeKey(action.key)
                is KeyAction.NativeImeExitAction -> {
                    NativeImeSessionHolder.session.exit()
                    preedit.updateNativePreedit("")
                    service.finishComposing()
                    if (horizontalCandidate.nativeImeShowing) horizontalCandidate.hideNativeImeCandidates()
                }
                is KeyAction.NativeImeClearAction -> {
                    NativeImeSessionHolder.session.clear()
                    refreshNativeImeUi(NativeImeSessionHolder.session)
                }
                is SpaceLongPressAction -> {
                    when (spaceKeyLongPressBehavior) {
                        SpaceLongPressBehavior.None -> {}
                        SpaceLongPressBehavior.Enumerate -> service.postFcitxJob {
                            enumerateIme()
                        }
                        SpaceLongPressBehavior.ToggleActivate -> service.postFcitxJob {
                            toggleIme()
                        }
                        SpaceLongPressBehavior.ShowPicker -> showInputMethodPicker()
                    }
                }
                else -> {}
            }
        }
    }
}
