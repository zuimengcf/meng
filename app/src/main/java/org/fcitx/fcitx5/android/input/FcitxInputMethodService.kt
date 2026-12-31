/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipDescription
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.LruCache
import android.util.Size
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputMethodSubtype
import android.widget.FrameLayout
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.FcitxAPI
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.core.KeyStates
import org.fcitx.fcitx5.android.core.KeySym
import org.fcitx.fcitx5.android.core.ScancodeMapping
import org.fcitx.fcitx5.android.core.SubtypeManager
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.data.InputFeedbacks
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.stats.InputStatsManager
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.cursor.CursorRange
import org.fcitx.fcitx5.android.input.cursor.CursorTracker
import org.fcitx.fcitx5.android.input.pair.CARET_MARK
import org.fcitx.fcitx5.android.utils.InputMethodUtil
import org.fcitx.fcitx5.android.utils.MessagePhraseCipherOperations
import org.fcitx.fcitx5.android.utils.alpha
import org.fcitx.fcitx5.android.utils.forceShowSelf
import org.fcitx.fcitx5.android.utils.inputMethodManager
import org.fcitx.fcitx5.android.utils.isTypeNull
import org.fcitx.fcitx5.android.utils.monitorCursorAnchor
import org.fcitx.fcitx5.android.utils.styledColorOrDefault
import org.fcitx.fcitx5.android.utils.styledFloat
import org.fcitx.fcitx5.android.utils.withBatchEdit
import splitties.bitflags.hasFlag
import splitties.dimensions.dp
import splitties.resources.styledColor
import timber.log.Timber
import java.io.File
import kotlin.math.max

data class MessagePhraseCipherEditorSnapshot(
    val text: String,
    val startOffset: Int,
    val isComplete: Boolean,
)

class FcitxInputMethodService : LifecycleInputMethodService() {

    private lateinit var fcitx: FcitxConnection

    private var jobs = Channel<Job>(capacity = Channel.UNLIMITED)

    private val cachedKeyEvents = LruCache<Int, KeyEvent>(78)
    private var cachedKeyEventIndex = 0

    /**
     * Saves MetaState produced by hardware keyboard with "sticky" modifier keys, to clear them in order.
     * See also [InputConnection#clearMetaKeyStates(int)](https://developer.android.com/reference/android/view/inputmethod/InputConnection#clearMetaKeyStates(int))
     */
    private var lastMetaState: Int = 0

    private lateinit var pkgNameCache: PackageNameCache

    private lateinit var decorView: View
    private lateinit var contentView: FrameLayout
    private var inputView: InputView? = null
    private var candidatesView: CandidatesView? = null

    private val navbarMgr = NavigationBarManager()
    private val inputDeviceMgr = InputDeviceManager { isVirtualKeyboard ->
        postFcitxJob {
            setCandidatePagingMode(if (isVirtualKeyboard) 0 else 1)
        }
        currentInputConnection?.monitorCursorAnchor(!isVirtualKeyboard)
        if (isVirtualKeyboard) {
            hideStatusIcon()
        } else {
            showStatusIcon(StatusIconMapping.fromEntry(fcitx.runImmediately { inputMethodEntryCached }))
        }
        window.window?.let {
            navbarMgr.evaluate(it, isVirtualKeyboard)
        }
    }

    private var capabilityFlags = CapabilityFlags.DefaultFlags

    /** 服务生命周期内是否已初始化过默认中文输入法（仅首个输入上下文时执行一次） */
    private var initializedImeLanguage = false

    private val selection = CursorTracker()

    val currentInputSelection: CursorRange
        get() = selection.latest

    fun isMessagePhraseCipherAllowed(): Boolean {
        val inputType = currentInputEditorInfo.inputType
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val passwordInput = when (inputClass) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
        return !passwordInput &&
            !capabilityFlags.has(CapabilityFlag.Password) &&
            !capabilityFlags.has(CapabilityFlag.Sensitive) &&
            !capabilityFlags.has(CapabilityFlag.NoSpellCheck)
    }

    fun isMessagePhraseCipherEnabled(): Boolean =
        AppPrefs.getInstance().internal.messagePhraseCipherEnabled.getValue()

    /**
     * 读取当前输入框整段文本（供面板型插件求值用）。
     * 与 [readCurrentEditorTextForMessagePhraseCipher] 不同：不依赖任何开关、不受
     * 「64 个 code point」上限约束，直接取当前编辑器全文（含光标前/后）。
     * 密码/敏感框（capabilityFlags）仍会被门控拦截，返回 null。
     * 注意：NoSpellCheck 只表示「不拼写检查」，聊天 App 输入框几乎都带此标志，
     * 与安全性无关，不拦截——否则 TTS/插件面板在聊天场景全部失效。
     * 失败或非完整提取返回 null（调用方自行降级）。
     */
    fun readCurrentEditorTextForPlugin(): String? {
        if (capabilityFlags.has(CapabilityFlag.Password) ||
            capabilityFlags.has(CapabilityFlag.Sensitive)
        ) return null
        val ic = currentInputConnection ?: return null
        val request = ExtractedTextRequest().apply {
            hintMaxChars = 65536
            hintMaxLines = 1024
        }
        val extracted = runCatching { ic.getExtractedText(request, 0) }.getOrNull() ?: return null
        return extracted.text?.toString()?.takeIf { it.isNotEmpty() }
    }

    /**
     * 【隐藏快捷命令】`.key`：抹掉输入框里的这条命令并返回 true。
     *
     * 用途是「强制打开密码填充面板」：正常的密码填充入口只在 [PasswordFieldKind.Password]
     * / [PasswordFieldKind.Username] 出现过（见 KawaiiBarComponent 的 passwordButton 与
     * passwordSuggestionEntry）。万一某个自绘输入框既没标 inputType 变体、也没写 hint，
     * 分类只能落到 Other ——那时入口整个不显示，用户没有别的路可走。`.key` 就是那条路。
     *
     * 【为什么不能用 readCurrentEditorTextForPlugin】它对密码/敏感框返回 null（正确：
     * 插件不该读到口令）。可这条命令恰恰最需要能在「疑似密码框」里被认出来，所以这里
     * 单独读一次，只用于比对命令字面量，不保存、不外传。
     *
     * @return 本次输入框内容就是 `.key`（`.key` / `/key` / `。key`，大小写不限）时 true
     */
    fun consumeHiddenKeyCommand(): Boolean {
        val ic = currentInputConnection ?: return false
        val request = ExtractedTextRequest().apply {
            hintMaxChars = 256
            hintMaxLines = 4
        }
        val raw = runCatching { ic.getExtractedText(request, 0) }.getOrNull()
            ?.text?.toString() ?: return false
        if (!hiddenKeyCmd.equals(raw.trim(), ignoreCase = true) &&
            !isHiddenKeyWithPrefix(raw.trim())
        ) return false
        // 抹掉输入框里的 `.key`——它只是命令，不是要上屏的内容
        runCatching {
            var done = false
            ic.withBatchEdit {
                if (ic.setSelection(0, raw.length)) {
                    resetComposingState()
                    done = runCatching { ic.commitText("", 1) }.getOrDefault(false)
                }
                if (!done) {
                    done = runCatching { ic.deleteSurroundingText(raw.length, 0) }.getOrDefault(false)
                }
            }
        }
        return true
    }
    private fun isHiddenKeyWithPrefix(t: String): Boolean {
        if (t.length < 4) return false
        if (t[0] != '.' && t[0] != '/' && t[0] != '。' && t[0] != '／') return false
        return t.substring(1).trim().equals(hiddenKeyCmd, ignoreCase = true)
    }
    private val hiddenKeyCmd = "key"

    fun readCurrentEditorTextForMessagePhraseCipher(): MessagePhraseCipherEditorSnapshot? {
        if (!isMessagePhraseCipherEnabled() || !isMessagePhraseCipherAllowed()) return null
        val ic = currentInputConnection ?: return null
        val request = ExtractedTextRequest().apply {
            // 50 code points can occupy 100 UTF-16 units; ask for room to detect one extra pair.
            hintMaxChars = (MessagePhraseCipherOperations.MAX_ORIGINAL_CODE_POINTS + 1) * 2
            hintMaxLines = MessagePhraseCipherOperations.MAX_ORIGINAL_CODE_POINTS + 1
        }
        val extracted = runCatching { ic.getExtractedText(request, 0) }.getOrNull() ?: return null
        val text = extracted.text?.toString() ?: return null
        val complete = extracted.startOffset == 0 &&
            extracted.partialStartOffset == -1 && extracted.partialEndOffset == -1
        return MessagePhraseCipherEditorSnapshot(text, extracted.startOffset, complete)
    }

    /**
     * 完整替换当前输入框全文（供面板型插件点按用，如词典点按 = 全文替换为词条+释义）。
     * 读取全文 → 全选 → 替换为新文本。密码/敏感框禁用（与 readCurrentEditorTextForPlugin 同 gate）。
     * 成功返回 true；无输入框/非完整提取/替换失败返回 false（调用方可以降级为普通 commit）。
     */
    fun replaceCurrentEditorTextForPlugin(replacement: String): Boolean {
        if (capabilityFlags.has(CapabilityFlag.Password) ||
            capabilityFlags.has(CapabilityFlag.Sensitive) ||
            capabilityFlags.has(CapabilityFlag.NoSpellCheck)
        ) return false
        val ic = currentInputConnection ?: return false
        val snapshot = readCurrentEditorTextForPlugin() ?: return false
        // 全选现有全文再替换（getExtractedText 已拿到全文，直接 setSelection 全选）
        val len = snapshot.length
        if (len == 0) return false
        var accepted = false
        ic.withBatchEdit {
            if (ic.setSelection(0, len)) {
                resetComposingState()
                accepted = ic.commitText(replacement, 1)
            }
        }
        if (!accepted) return false
        selection.predict(replacement.length)
        return true
    }

    /**
     * 清空当前输入框全部内容（供面板型插件 CLEAR 通道用，如生图/生语音成功后清掉提示词）。
     *
     * 【为什么不复用 [replaceCurrentEditorTextForPlugin]("")】
     * 那条路全选之后 `commitText("", 1)`。空串 commit 在多数 App 里是空操作：
     * `InputConnection.commitText` 返回 false，或者返回 true 但什么都不删。
     * 宿主拿到 false 会降级成 `CommitAction("")`，仍然什么都不发生——
     * 用户点「清空」看到的是一点反应都没有，还以为是自己没点中。
     * 所以这里改成三段式，从「最像用户按删除键」的做法开始试：
     *
     *   1. 有选区 → `commitText("")`：这是文本框里真实按下删除键时的等价操作，
     *      支持选区的 App 一律吃这一条。
     *   2. 没选区或第 1 步失败 → `deleteSurroundingText(len, len)`：
     *      一次删掉光标前后各 len 个字符，覆盖「光标在文中任意位置」的情形。
     *   3. 还不行就退回 `setComposingText("", 1)` ——某些输入法自绘输入框只认组合文本通道。
     *
     * 任一成功即返回 true。密码/敏感框一律不动（与读取侧同一道 gate）：
     * 清空属于写操作，比读更该拦，不能因为「只是删」就放行。
     *
     * 注意 NoSpellCheck **不在**拦截之列——聊天 App 输入框几乎都带这个标志，
     * 拦了就等于清空在绝大多数实际场景里失效（与 [readCurrentEditorTextForPlugin] 一致）。
     */
    fun clearEditorTextForPlugin(): Boolean {
        if (capabilityFlags.has(CapabilityFlag.Password) ||
            capabilityFlags.has(CapabilityFlag.Sensitive)
        ) return false
        val ic = currentInputConnection ?: return false
        val snapshot = readCurrentEditorTextForPlugin() ?: return false
        val len = snapshot.length
        if (len == 0) return true   // 本来就是空的，算清空成功（不是失败）
        var done = false
        ic.withBatchEdit {
            // ① 全选 + commitText("")：等价于「选中全部再按删除」
            if (ic.setSelection(0, len)) {
                resetComposingState()
                done = runCatching { ic.commitText("", 1) }.getOrDefault(false)
            }
            // ② 兜底：光标前后各删 len 个字符
            if (!done) {
                ic.setSelection(len, len)
                done = runCatching { ic.deleteSurroundingText(len, len) }.getOrDefault(false)
            }
            // ③ 再兜底：某些自绘输入框只认组合文本通道
            if (!done) {
                done = runCatching {
                    ic.setComposingText("", 1)
                    true
                }.getOrDefault(false)
            }
        }
        if (!done) return false
        resetComposingState()
        selection.predict(0)
        return true
    }

    private val composing = CursorRange()
    private var composingText = FormattedText.Empty

    /** 用户最近一次实时敲入的拼音/简拼编码（供 commit 时自学习习惯码 → 词）。 */
    @Volatile
    private var lastTypedCode: String = ""

    private fun resetComposingState() {
        composing.clear()
        composingText = FormattedText.Empty
    }

    private var cursorUpdateIndex: Int = 0

    private var highlightColor: Int = DefaultHighlightColor

    private val prefs = AppPrefs.getInstance()
    private val inlineSuggestions by prefs.keyboard.inlineSuggestions
    private val ignoreSystemCursor by prefs.advanced.ignoreSystemCursor

    private val recreateInputViewPrefs: Array<ManagedPreference<*>> = arrayOf(
        prefs.keyboard.expandKeypressArea,
        prefs.advanced.disableAnimation,
        prefs.advanced.ignoreSystemWindowInsets,
        // 层级开关（背景 / 键帽 / 特效）一改，键盘要重建才能生效
        ThemeManager.prefs.layerBackground,
        ThemeManager.prefs.layerKeycap,
        ThemeManager.prefs.layerEffect,
    )

    private fun replaceInputView(theme: Theme): InputView {
        val newInputView = InputView(this, fcitx, theme)
        setInputView(newInputView)
        inputDeviceMgr.setInputView(newInputView)
        inputView = newInputView
        return newInputView
    }

    private fun replaceCandidateView(theme: Theme): CandidatesView {
        val newCandidatesView = CandidatesView(this, fcitx, theme)
        // replace CandidatesView manually
        contentView.removeView(candidatesView)
        // put CandidatesView directly under content view
        contentView.addView(newCandidatesView)
        inputDeviceMgr.setCandidatesView(newCandidatesView)
        candidatesView = newCandidatesView
        return newCandidatesView
    }

    private fun replaceInputViews(theme: Theme) {
        navbarMgr.evaluate(window.window!!, inputDeviceMgr.isVirtualKeyboard)
        replaceInputView(theme)
        replaceCandidateView(theme)
    }

    @Keep
    private val recreateInputViewListener = ManagedPreference.OnChangeListener<Any> { _, _ ->
        replaceInputView(ThemeManager.activeTheme)
    }

    @Keep
    private val recreateCandidatesViewListener = ManagedPreferenceProvider.OnChangeListener {
        replaceCandidateView(ThemeManager.activeTheme)
    }

    @Keep
    private val onThemeChangeListener = ThemeManager.OnThemeChangeListener {
        replaceInputViews(it)
    }

    /**
     * Post a fcitx operation to [jobs] to be executed
     *
     * Unlike `fcitx.runOnReady` or `fcitx.launchOnReady` where
     * subsequent operations can start if the prior operation is not finished (suspended),
     * [postFcitxJob] ensures that operations are executed sequentially.
     */
    fun postFcitxJob(block: suspend FcitxAPI.() -> Unit): Job {
        val job = fcitx.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            fcitx.runOnReady(block)
        }
        jobs.trySend(job)
        return job
    }

    override fun onCreate() {
        fcitx = FcitxDaemon.connect(javaClass.name)
        instance = this
        org.fcitx.fcitx5.android.input.paste.PasteGateway.attach(this)
        lifecycleScope.launch {
            jobs.consumeEach { it.join() }
        }
        lifecycleScope.launch {
            fcitx.runImmediately { eventFlow }.collect {
                handleFcitxEvent(it)
            }
        }
        pkgNameCache = PackageNameCache(this)
        recreateInputViewPrefs.forEach {
            it.registerOnChangeListener(recreateInputViewListener)
        }
        prefs.candidates.registerOnChangeListener(recreateCandidatesViewListener)
        ThemeManager.addOnChangedListener(onThemeChangeListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            postFcitxJob {
                SubtypeManager.syncWith(enabledIme())
            }
        }
        super.onCreate()
        decorView = window.window!!.decorView
        contentView = decorView.findViewById(android.R.id.content)
        lastKnownConfig = resources.configuration
        // ── 插件宿主：键盘一起来就开始扫，不等用户点面板 ──
        //
        // 【为什么必须在这里】插件宿主的初始化（扫 files/plugins/ 目录、把每个
        // plugin.js / data.json / rules.json 读进内存、为面板型插件派生预热线程）
        // 原先**只在 snapshot() 或 panelModelOf() 时才触发**——而这两个恰好就是
        // 「用户打开面板 / 打开状态条」的那一刻。于是预热被它本该避免的那次点击
        // 触发，表现就是「第一次打开必卡，之后都很快」。
        //
        // 【为什么不阻塞 onCreate】只把活派给后台低优先级线程，键盘首帧不等它。
        // 从键盘弹出到用户真去点面板，中间通常有数秒（打字、找按钮），足够扫完。
        org.fcitx.fcitx5.android.plugin.PluginHost.prewarmAllAsync("ime-oncreate")
    }

    /**
     * 服务启动后确保默认使用 rime（已内置中州韵）并注册到启用列表。
     *
     * 上一版本只做「激活不移除」，导致全新安装或 rime 解析异常时 rime 从未被
     * 加入启用输入法组，英文键盘一直拦在前面。本版补齐「注册」：
     * - rime 在 available 列表里但不在 enabled 列表 → 把 rime 追加进启用列表并保存；
     * - 移除内置 pinyin（用 rime 取代，避免歧义）；
     * - 若 rime 已被其它项占用则激活 rime；否则激活任意中文输入法兜底。
     */
    private suspend fun FcitxAPI.ensureDefaultImeIsChinese() {
        runCatching {
            val enabled = enabledIme().toMutableList()
            val availableMap = availableIme().associateBy { it.uniqueName }
            val current = currentIme().uniqueName

            // 1. 若 rime 尚未注册进启用列表但引擎存在（available），则补注册并保存
            if (enabled.none { it.uniqueName == RIME_IME_NAME }) {
                val rimeEntry = availableMap[RIME_IME_NAME]
                if (rimeEntry != null) {
                    enabled.add(rimeEntry)
                    setEnabledIme(enabled.map { it.uniqueName }.toTypedArray())
                    Timber.d("Ensure default IME: registered rime into enabled list")
                }
            } else {
                // rime 已在启用列表，回填内存列表里可能缺失的最后一个（避免下方移除 pinyin 时列表失真）
            }

            // 2. 若启用列表中还有内置 pinyin，用 rime 顶替（彻底移除 pinyin）
            val hasBuiltinPinyin = enabled.any { it.uniqueName == "pinyin" }
            if (hasBuiltinPinyin) {
                val kept = enabled.filter { it.uniqueName != "pinyin" }
                if (kept.isNotEmpty()) {
                    setEnabledIme(kept.map { it.uniqueName }.toTypedArray())
                    Timber.d("Ensure default IME: removed builtin pinyin, keeping ${kept.map { it.uniqueName }}")
                }
            }

            // 3. 激活 rime（现已保证在启用列表）；否则激活任意中文输入法兜底
            if (enabled.any { it.uniqueName == RIME_IME_NAME }) {
                if (current != RIME_IME_NAME) {
                    Timber.d("Ensure default IME rime: activate $RIME_IME_NAME")
                    activateIme(RIME_IME_NAME)
                }
            } else {
                val chinese = enabled.firstOrNull { it.languageCode.startsWith("zh") }
                val currentIsChinese = enabled.firstOrNull { it.uniqueName == current }?.languageCode
                    ?.startsWith("zh") == true
                if (chinese != null && !currentIsChinese) {
                    Timber.d("Ensure default IME is Chinese: activate ${chinese.uniqueName}")
                    activateIme(chinese.uniqueName)
                }
            }
        }.onFailure {
            Timber.w(it, "Failed to ensure default IME is Chinese")
        }
    }

    private fun handleFcitxEvent(event: FcitxEvent<*>) {
        when (event) {
            is FcitxEvent.InputPanelEvent -> {
                // 捕获用户实时敲入的拼音/简拼编码（供上屏时自学习习惯码 → 词）
                // Empty/cancelled compositions must not leak their code into
                // a later paste or next-word suggestion commit.
                lastTypedCode = event.data.preedit.toString().takeIf { code ->
                    code.isNotEmpty() && code.length <= 64 &&
                        code.all { it in 'a'..'z' || it in 'A'..'Z' || it == '\'' || it == ' ' }
                }.orEmpty()
            }
            is FcitxEvent.CommitStringEvent -> {
                commitText(event.data.text, event.data.cursor, lastTypedCode)
            }
            is FcitxEvent.KeyEvent -> event.data.let event@{
                if (it.states.virtual) {
                    // KeyEvent from virtual keyboard
                    when (it.sym.sym) {
                        FcitxKeyMapping.FcitxKey_BackSpace -> handleBackspaceKey()
                        FcitxKeyMapping.FcitxKey_Return -> handleReturnKey()
                        FcitxKeyMapping.FcitxKey_Left -> handleArrowKey(KeyEvent.KEYCODE_DPAD_LEFT)
                        FcitxKeyMapping.FcitxKey_Right -> handleArrowKey(KeyEvent.KEYCODE_DPAD_RIGHT)
                        else -> if (it.unicode > 0) {
                            commitText(Character.toString(it.unicode))
                        } else {
                            Timber.w("Unhandled Virtual KeyEvent: $it")
                        }
                    }
                } else {
                    // KeyEvent from physical keyboard (or input method engine forwardKey)
                    // use cached event if available
                    cachedKeyEvents.remove(it.timestamp)?.let { keyEvent ->
                        /**
                         * intercept the KeyEvent which would cause the default [android.text.method.QwertyKeyListener]
                         * to show a Gingerbread-style CharacterPickerDialog
                         */
                        if (keyEvent.unicodeChar == KeyCharacterMap.PICKER_DIALOG_INPUT.code) {
                            currentInputConnection?.sendKeyEvent(
                                KeyEvent(
                                    keyEvent.downTime, keyEvent.eventTime,
                                    keyEvent.action, keyEvent.keyCode,
                                    keyEvent.repeatCount, keyEvent.metaState, -1,
                                    keyEvent.scanCode, keyEvent.flags, keyEvent.source
                                )
                            )
                            return@event
                        }
                        currentInputConnection?.sendKeyEvent(keyEvent)
                        if (KeyEvent.isModifierKey(keyEvent.keyCode)) {
                            when (keyEvent.action) {
                                KeyEvent.ACTION_DOWN -> {
                                    // save current metaState when modifier key down
                                    lastMetaState = keyEvent.metaState
                                }
                                KeyEvent.ACTION_UP -> {
                                    // only clear metaState that would be missing when this modifier key up
                                    currentInputConnection?.clearMetaKeyStates(lastMetaState xor keyEvent.metaState)
                                    lastMetaState = keyEvent.metaState
                                }
                            }
                        }
                        return@event
                    }
                    // simulate key event
                    val keyCode = it.sym.keyCode
                    if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                        // recognized keyCode
                        val eventTime = SystemClock.uptimeMillis()
                        if (it.up) {
                            sendUpKeyEvent(eventTime, keyCode, it.states.metaState)
                        } else {
                            sendDownKeyEvent(eventTime, keyCode, it.states.metaState)
                        }
                    } else {
                        // no matching keyCode, commit character once on key down
                        if (!it.up && it.unicode > 0) {
                            commitText(Character.toString(it.unicode))
                        } else {
                            Timber.w("Unhandled Fcitx KeyEvent: $it")
                        }
                    }
                }
            }
            is FcitxEvent.ClientPreeditEvent -> {
                updateComposingText(event.data)
            }
            is FcitxEvent.DeleteSurroundingEvent -> {
                val (before, after) = event.data
                handleDeleteSurrounding(before, after)
            }
            is FcitxEvent.IMChangeEvent -> {
                lastTypedCode = ""
                InputStatsManager.resetSession()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val im = event.data.uniqueName
                    val subtype = SubtypeManager.subtypeOf(im) ?: return
                    skipNextSubtypeChange = im
                    // [^1]: notify system that input method subtype has changed
                    switchInputMethod(InputMethodUtil.componentName, subtype)
                }
                if (inputDeviceMgr.evaluateOnInputMethodActivate()) {
                    showStatusIcon(StatusIconMapping.fromEntry(event.data))
                }
            }
            is FcitxEvent.SwitchInputMethodEvent -> {
                val (reason) = event.data
                if (reason != FcitxEvent.SwitchInputMethodEvent.Reason.CapabilityChanged &&
                    reason != FcitxEvent.SwitchInputMethodEvent.Reason.Other
                ) {
                    if (inputDeviceMgr.evaluateOnInputMethodSwitch()) {
                        // show inputView for [CandidatesView] when input method switched by user
                        forceShowSelf()
                    }
                }
            }
            else -> {}
        }
    }

    private fun handleDeleteSurrounding(before: Int, after: Int) {
        val ic = currentInputConnection ?: return
        if (before > 0) {
            selection.predictOffset(-before)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ic.deleteSurroundingTextInCodePoints(before, after)
        } else {
            ic.deleteSurroundingText(before, after)
        }
    }

    private fun handleBackspaceKey() {
        val lastSelection = selection.latest
        if (lastSelection.isNotEmpty()) {
            selection.predict(lastSelection.start)
        } else if (lastSelection.start > 0) {
            selection.predictOffset(-1)
        }
        // In practice nobody (apart from ourselves) would set `privateImeOptions` to our
        // `DeleteSurroundingFlag`, leading to a behavior of simulating backspace key pressing
        // in almost every EditText.
        if (currentInputEditorInfo.privateImeOptions != DeleteSurroundingFlag ||
            currentInputEditorInfo.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_NULL
        ) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            return
        }
        if (lastSelection.isEmpty()) {
            if (lastSelection.start <= 0) {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                currentInputConnection.deleteSurroundingTextInCodePoints(1, 0)
            } else {
                currentInputConnection.deleteSurroundingText(1, 0)
            }
        } else {
            currentInputConnection.commitText("", 0)
        }
    }

    private fun handleReturnKey() {
        currentInputEditorInfo.run {
            if (inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_NULL ||
                imeOptions.hasFlag(EditorInfo.IME_FLAG_NO_ENTER_ACTION)
            ) {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                return
            }
            if (actionLabel?.isNotEmpty() == true && actionId != EditorInfo.IME_ACTION_UNSPECIFIED) {
                currentInputConnection.performEditorAction(actionId)
                return
            }
            when (val action = imeOptions and EditorInfo.IME_MASK_ACTION) {
                EditorInfo.IME_ACTION_UNSPECIFIED,
                EditorInfo.IME_ACTION_NONE -> sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                else -> currentInputConnection.performEditorAction(action)
            }
        }
    }

    private fun handleArrowKey(keyCode: Int) {
        val type = currentInputEditorInfo.inputType and InputType.TYPE_MASK_CLASS
        val variation = currentInputEditorInfo.inputType and InputType.TYPE_MASK_VARIATION
        if (type == InputType.TYPE_NULL ||
            // confirm URL suggestion in browser location bar, see also https://bugzilla.mozilla.org/show_bug.cgi?id=1999915
            type == InputType.TYPE_CLASS_TEXT && variation == InputType.TYPE_TEXT_VARIATION_URI
        ) {
            sendDownUpKeyEvents(keyCode)
            return
        }
        val (start, end) = currentInputSelection
        val offset = if (start == end) 1 else 0
        val target = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> start - offset
            KeyEvent.KEYCODE_DPAD_RIGHT -> end + offset
            else -> return
        }
        currentInputConnection.setSelection(target, target)
    }

    /** Replaces the entire current editor text without recording it in input statistics or history. */
    fun replaceCurrentEditorTextWithoutLogging(expectedText: String, replacement: String): Boolean {
        if (!isMessagePhraseCipherEnabled() || !isMessagePhraseCipherAllowed()) return false
        val ic = currentInputConnection ?: return false
        val snapshot = readCurrentEditorTextForMessagePhraseCipher() ?: return false
        if (currentInputConnection !== ic || !snapshot.isComplete || snapshot.text != expectedText) return false
        val start = snapshot.startOffset
        val end = start + snapshot.text.length

        var accepted = false
        ic.withBatchEdit {
            if (ic.setSelection(start, end)) {
                accepted = ic.commitText(replacement, 1)
            }
        }
        if (!accepted) return false

        resetComposingState()
        lastTypedCode = ""
        selection.predict(start + replacement.length)
        return true
    }

    fun commitText(text: String, cursor: Int = -1, inputCode: String = "") {
        // Clipboard/emoji/direct-text commits have no pinyin code. Only the
        // engine commit event above supplies it for habit learning.
        val code = inputCode
        lastTypedCode = ""
        val ic = currentInputConnection ?: return
        val privacyRestricted = capabilityFlags.has(CapabilityFlag.Password) ||
            capabilityFlags.has(CapabilityFlag.Sensitive) ||
            capabilityFlags.has(CapabilityFlag.NoSpellCheck) ||
            capabilityFlags.has(CapabilityFlag.Url) ||
            capabilityFlags.has(CapabilityFlag.Email)
        // Do not even query privacy-restricted editors. A null cursor read is
        // evidence only that verification is unavailable, never evidence of success.
        val beforeCommit = if (privacyRestricted) null else
            runCatching { ic.getTextBeforeCursor((text.length + 64).coerceAtMost(256), 0)?.toString() }.getOrNull()
        fun recordOutcome(accepted: Boolean, finishComposing: Boolean = false) {
            if (privacyRestricted) return
            val after = runCatching { ic.getTextBeforeCursor((text.length + 64).coerceAtMost(256), 0)?.toString() }.getOrNull()
            val outcome = org.fcitx.fcitx5.android.data.stats.CommitVerification.classify(
                text, beforeCommit, after, finishComposing = finishComposing, accepted = accepted
            )
            InputStatsManager.recordOutcome(outcome, text, code)
        }
        // when composing text equals commit content, finish composing text as-is
        if (composing.isNotEmpty() && composingText.toString() == text) {
            val c = if (cursor == -1) text.length else cursor
            val target = composing.start + c
            resetComposingState()
            ic.withBatchEdit {
                if (selection.current.start != target) {
                    selection.predict(target)
                    ic.setSelection(target, target)
                }
                val accepted = ic.finishComposingText()
                recordOutcome(accepted, finishComposing = true)
            }
            return
        }
        // committed text should replace composing (if any), replace selected range (if any),
        // or simply prepend before cursor
        val start = if (composing.isEmpty()) selection.latest.start else composing.start
        resetComposingState()
        if (cursor == -1) {
            selection.predict(start + text.length)
            val accepted = ic.commitText(text, 1)
            recordOutcome(accepted)
        } else {
            val target = start + cursor
            selection.predict(target)
            var accepted = false
            ic.withBatchEdit {
                accepted = commitText(text, 1)
                setSelection(target, target)
            }
            recordOutcome(accepted)
        }
        // 桌宠喂食：上屏的字数算「打了多少字」（成长层的唯一入口）。
        // 只数非空白字符（与站点版 `t.replace(/\s/g,"").length` 同口径），
        // 且桌宠没装时 onTyped 第一行就返回，热路径上只是一次 null 判断。
        notifyPetTyped(text)
    }

    /** 把这次上屏的有效字数交给桌宠成长层（无桌宠 = 立即返回）。 */
    private fun notifyPetTyped(text: String) {
        if (text.isEmpty()) return
        if (!org.fcitx.fcitx5.android.input.enhance.EnhancePet.isActive()) return
        var n = 0
        for (c in text) if (!c.isWhitespace()) n++
        if (n <= 0) return
        org.fcitx.fcitx5.android.input.enhance.EnhancePet.onTyped(n)
    }
    fun commitPaste(text: String) {
        // 粘贴上屏：与引擎 commitText 平行但不进输入统计（粘贴内容不属于打字习惯，
        // 不该进 recordOutcome/recordUnlocked 学习）。
        val ic = currentInputConnection ?: return
        resetComposingState()
        lastTypedCode = ""
        selection.predict(selection.latest.start + text.length)
        ic.commitText(text, 1)
    }

    // ===== 成对输入支持（供 AutoPairEngine 与面板插件共用）=====

    /**
     * 成对输入所需的编辑器状态。全部字段都可能为「未知」（null / false），
     * 调用方必须按保守语义解释：拿不到就当没有选区、右边没字。
     */
    data class PairEditorState(
        /** 是否有非空选区（有选区时敲左括号 = 包住选中，而不是补右） */
        val hasSelection: Boolean,
        /** 光标右侧紧邻文本（最多取 8 个 UTF-16 单元，够判右符号）；读不到 → 空串 */
        val textAfter: String,
        /** 光标左侧紧邻文本（最多取 8 个单元，供 noRepeatAfter 判断）；读不到 → 空串 */
        val textBefore: String,
        /** 密码/敏感框：一切成对行为都必须关掉，连读上下文都不该发生 */
        val restricted: Boolean,
    )

    /**
     * 采集成对输入决策所需的编辑器状态。
     *
     * 敏感框（密码/敏感/关闭拼写检查）一律返回 `restricted = true` 且不读任何文本：
     * 成对输入是锦上添花的功能，不值得为此读取密码框内容。
     */
    fun pairEditorState(): PairEditorState {
        if (capabilityFlags.has(CapabilityFlag.Password) ||
            capabilityFlags.has(CapabilityFlag.Sensitive) ||
            capabilityFlags.has(CapabilityFlag.NoSpellCheck)
        ) {
            return PairEditorState(
                hasSelection = false, textAfter = "", textBefore = "", restricted = true
            )
        }
        val ic = currentInputConnection
            ?: return PairEditorState(
                hasSelection = false, textAfter = "", textBefore = "", restricted = false
            )
        val sel = selection.latest
        val hasSelection = !sel.isEmpty()
        // 各取 8 个单元足够判右符号与 noRepeatAfter 前缀：最长的内置前缀也就 2 字符
        val after = runCatching { ic.getTextAfterCursor(8, 0)?.toString() }.getOrNull().orEmpty()
        val before = runCatching { ic.getTextBeforeCursor(8, 0)?.toString() }.getOrNull().orEmpty()
        return PairEditorState(
            hasSelection = hasSelection, textAfter = after, textBefore = before, restricted = false
        )
    }

    /**
     * 上屏一段文本，并把光标放到「距文本起点 [caretFromStart] 个 UTF-16 单元」处。
     *
     * 与 [commitText] 的区别：**不修正到末尾**。`（）` 上屏后必须停在两括号之间，
     * 否则成对输入就等于白做。
     *
     * @param caretFromStart < 0 表示沿用默认（光标留在末尾）
     */
    fun commitWithCaret(text: String, caretFromStart: Int) {
        if (text.isEmpty()) return
        val ic = currentInputConnection ?: return
        val start = if (composing.isEmpty()) selection.latest.start else composing.start
        resetComposingState()
        lastTypedCode = ""
        val caret = caretFromStart.coerceIn(0, text.length)
        val target = start + caret
        var accepted = false
        ic.withBatchEdit {
            accepted = ic.commitText(text, 1)
            // 只有真的插进去了才调光标：accepted=false 时编辑器没动，挪光标会让光标乱跳
            if (accepted && caret != text.length) {
                ic.setSelection(target, target)
            }
        }
        if (accepted) selection.predict(target)
    }

    /**
     * 用 [open]…[close] 包住当前选区。
     *
     * 实现上不「先替换选中再插右括号」——那样中间两次 commit 会让部分 App
     * 的输入法回调短暂看到残缺文本（表现为闪烁或撤销栈断裂）。
     * 这里一次请求全文：读出选中内容 → 单次 commitText 完整结果。
     *
     * 返回 false 表示无法完成（无选区 / 敏感框 / 读不到选中内容），调用方应降级为普通插入。
     */
    fun wrapSelection(open: String, close: String): Boolean {
        if (capabilityFlags.has(CapabilityFlag.Password) ||
            capabilityFlags.has(CapabilityFlag.Sensitive) ||
            capabilityFlags.has(CapabilityFlag.NoSpellCheck)
        ) return false
        val ic = currentInputConnection ?: return false
        val sel = selection.latest
        if (sel.isEmpty()) return false
        val selected = runCatching {
            ic.getSelectedText(0)?.toString()
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        val wrapped = open + selected + close
        var accepted = false
        ic.withBatchEdit {
            accepted = ic.commitText(wrapped, 1)
        }
        if (!accepted) return false
        resetComposingState()
        lastTypedCode = ""
        selection.predict(sel.start + wrapped.length)
        return true
    }

    /**
     * 提交面板点按文本，并处理其中的 [CARET_MARK]。
     *
     * 没有标记时行为与普通 commit 完全一致（光标到末尾），
     * 所以任何老插件不写标记都不会受影响。
     */
    fun commitHonoringCaretMark(raw: String) {
        if (raw.indexOf(CARET_MARK) < 0) {
            commitWithCaret(raw, -1)
            return
        }
        val idx = raw.indexOf(CARET_MARK)
        val text = raw.replace(CARET_MARK.toString(), "")
        commitWithCaret(text, idx)
    }


    /** PasteGateway 读取当前能力标志（密码框门控用） */
    fun capabilityFlags(): org.fcitx.fcitx5.android.core.CapabilityFlags = capabilityFlags

    /**
     * 直插图片到当前输入框（若目标声明支持图片类型内容提交）。
     * 用 FileProvider 暴露的 content URI 构造 InputContentInfo，成功后返回 true；
     * 失败返回 false，由调用方降级为复制到系统剪贴板。
     */
    fun commitImage(imagePath: String, mime: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val ic = currentInputConnection ?: return false
        val file = File(imagePath)
        if (!file.exists()) return false

        // 按扩展名校正真实 MIME（避免把 PNG/WebP 误报为 image/jpeg 导致宿主匹配失败）
        val actualMime = when (file.extension.lowercase()) {
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "jpg", "jpeg" -> "image/jpeg"
            // Telegram 动画贴纸：官方 MIME 是 application/x-tgsticker。
            // 也有对端按 image/tgs 声明，两者都在下面 contentMimeTypes 白名单里兼容。
            "tgs" -> "application/x-tgsticker"
            else -> mime
        }
        // 宿主未声明支持图片 MIME 时 commitContent 必然失败，提前返回 false 由调用方降级
        val mimeTypes = currentInputEditorInfo.contentMimeTypes
        if (mimeTypes.isNullOrEmpty() || !mimeTypes.any {
                it == "*/*" || it == "image/*" ||
                    it.equals(actualMime, ignoreCase = true) ||
                    // .tgs 的两种声明形式：官方 application/x-tgsticker、部分对端 image/tgs。
                    // 只对图片类做这层等价判断，避免放宽其它类型的匹配。
                    (actualMime == "application/x-tgsticker" &&
                        it.equals("image/tgs", ignoreCase = true)) ||
                    (it.endsWith("/*") && actualMime.startsWith(it.removeSuffix("/*"), ignoreCase = true))
            }) {
            return false
        }

        return try {
            // 用 FileProvider 暴露 files/clipboard_images/（见 res/xml/filepaths.xml），
            // 避免 DocumentsProvider 的 MANAGE_DOCUMENTS 权限导致目标应用读取失败（"不支持的附件"）
            val contentUri = androidx.core.content.FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                file,
            )
            val description = ClipDescription(
                file.name, arrayOf(actualMime)
            )
            val info = InputContentInfo(contentUri, description)
            // 必须授予目标应用读取 URI 的临时权限（INPUT_CONTENT_GRANT_READ_URI_PERMISSION），
            // 否则目标应用读不到 FileProvider 暴露的文件，报「不支持的附件」。
            val ok = ic.commitContent(
                info,
                InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                null
            )
            if (ok) resetComposingState()
            ok
        } catch (e: Exception) {
            Timber.w(e, "commitImage failed")
            false
        }
    }

    /**
     * 把任意文件作为「内容」提交给当前输入框（附件/贴纸/文档类）。
     *
     * 与 [commitImage] 的区别在匹配策略：
     *  - commitImage 是**图片语义**：MIME 落在图片大类，允许通配与 tgs 的别名，
     *    目的是「把这张图当图片插入」；
     *  - 本函数是**文件语义**：按真实 MIME 精确匹配（含通配符与对应大类），
     *    不放宽、不猜别名。目标明确声明收这种文件才走 commitContent，
     *    否则返回 false 由调用方降级到系统分享——绝不把文件硬塞给不认识它的编辑器。
     *
     * 返回 false 表示目标不接受（未声明该 MIME / 系统版本过低 / commitContent 失败）。
     */
    fun commitFileContent(filePath: String, mime: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val ic = currentInputConnection ?: return false
        val file = File(filePath)
        if (!file.exists() || file.length() == 0L) return false

        val mimeTypes = currentInputEditorInfo.contentMimeTypes
        if (mimeTypes.isNullOrEmpty() || !mimeTypes.any {
                it == "*/*" || it.equals(mime, ignoreCase = true) ||
                    (it.endsWith("/*") && mime.startsWith(it.removeSuffix("/*"), ignoreCase = true))
            }) {
            return false
        }

        return try {
            val contentUri = androidx.core.content.FileProvider.getUriForFile(
                this, "${packageName}.fileprovider", file,
            )
            val info = InputContentInfo(contentUri, ClipDescription(file.name, arrayOf(mime)))
            val ok = ic.commitContent(
                info,
                InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                null
            )
            if (ok) resetComposingState()
            ok
        } catch (e: Exception) {
            Timber.w(e, "commitFileContent failed")
            false
        }
    }

    /**
     * 当前编辑器是否声明接受音频类内容提交（微信/QQ 语音输入框等）。
     * 用 contentMimeTypes 判定；不支持时上层不触发 TTS，避免浪费合成。
     */
    fun supportsAudioCommit(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        if (currentInputConnection == null) return false
        val mimeTypes = currentInputEditorInfo.contentMimeTypes ?: return false
        return mimeTypes.any {
            it == "*/*" || it == "audio/*" ||
                (it.endsWith("/*") && "audio/*".startsWith(it.removeSuffix("/*"), ignoreCase = true))
        }
    }

    /**
     * 直插音频到当前输入框（文字转语音直发用）。
     * 与 [commitImage] 同构：FileProvider 暴露 content URI → InputContentInfo → commitContent。
     */
    fun commitAudio(audioPath: String, mime: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val ic = currentInputConnection ?: return false
        val file = File(audioPath)
        if (!file.exists() || file.length() == 0L) return false

        val actualMime = when (file.extension.lowercase()) {
            "wav" -> "audio/wav"
            "mp3" -> "audio/mpeg"
            "aac", "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "amr" -> "audio/amr"
            "3gp" -> "audio/3gpp"
            else -> mime
        }
        val mimeTypes = currentInputEditorInfo.contentMimeTypes
        if (mimeTypes.isNullOrEmpty() || !mimeTypes.any {
                it == "*/*" || it == "audio/*" ||
                    it.equals(actualMime, ignoreCase = true) ||
                    (it.endsWith("/*") && actualMime.startsWith(it.removeSuffix("/*"), ignoreCase = true))
            }) {
            return false
        }

        return try {
            // FileProvider 暴露 cacheDir/tts_audio/（见 res/xml/filepaths.xml）
            val contentUri = androidx.core.content.FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                file,
            )
            val description = ClipDescription(
                file.name, arrayOf(actualMime)
            )
            val info = InputContentInfo(contentUri, description)
            // 与 commitImage 同：必须授予目标应用读取 URI 的临时权限，否则目标应用读不到文件
            val ok = ic.commitContent(
                info,
                InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                null
            )
            if (ok) resetComposingState()
            ok
        } catch (e: Exception) {
            Timber.w(e, "commitAudio failed")
            false
        }
    }

    private fun sendDownKeyEvent(eventTime: Long, keyEventCode: Int, metaState: Int = 0) {
        currentInputConnection?.sendKeyEvent(
            KeyEvent(
                eventTime,
                eventTime,
                KeyEvent.ACTION_DOWN,
                keyEventCode,
                0,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                ScancodeMapping.keyCodeToScancode(keyEventCode),
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
            )
        )
    }

    private fun sendUpKeyEvent(eventTime: Long, keyEventCode: Int, metaState: Int = 0) {
        currentInputConnection?.sendKeyEvent(
            KeyEvent(
                eventTime,
                SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP,
                keyEventCode,
                0,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                ScancodeMapping.keyCodeToScancode(keyEventCode),
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
            )
        )
    }

    fun deleteSelection() {
        val lastSelection = selection.latest
        if (lastSelection.isEmpty()) return
        selection.predict(lastSelection.start)
        currentInputConnection?.commitText("", 1)
    }

    fun sendCombinationKeyEvents(
        keyEventCode: Int,
        alt: Boolean = false,
        ctrl: Boolean = false,
        shift: Boolean = false
    ) {
        var metaState = 0
        if (alt) metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        if (ctrl) metaState = metaState or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (shift) metaState = metaState or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        val eventTime = SystemClock.uptimeMillis()
        if (alt) sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT)
        if (ctrl) sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT)
        if (shift) sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT)
        sendDownKeyEvent(eventTime, keyEventCode, metaState)
        sendUpKeyEvent(eventTime, keyEventCode, metaState)
        if (shift) sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT)
        if (ctrl) sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT)
        if (alt) sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT)
    }

    fun applySelectionOffset(offsetStart: Int, offsetEnd: Int = 0) {
        val lastSelection = selection.latest
        currentInputConnection?.also {
            val start = max(lastSelection.start + offsetStart, 0)
            val end = max(lastSelection.end + offsetEnd, 0)
            if (start > end) return
            selection.predict(start, end)
            it.setSelection(start, end)
        }
    }

    fun cancelSelection() {
        val lastSelection = selection.latest
        if (lastSelection.isEmpty()) return
        val end = lastSelection.end
        selection.predict(end)
        currentInputConnection?.setSelection(end, end)
    }

    private lateinit var lastKnownConfig: Configuration

    override fun onConfigurationChanged(newConfig: Configuration) {
        postFcitxJob { reset() }
        // 主题多套搭配的自动切换（日夜 / 时段 / 轮换）到点就换
        ThemeManager.refreshVariantIfNeeded()
        // 节令限定主题到点自动换 / 换回
        org.fcitx.fcitx5.android.data.theme.ThemeSeasonal.maybeAutoSwitch()
        /**
         * skip keyboard|keyboardHidden changes, because we have [inputDeviceMgr]
         * skip uiMode (system light/dark mode) changes, because we have [onThemeChangeListener]
         * to replace InputView(s) when needed
         * [android.inputmethodservice.InputMethodService.onConfigurationChanged] would call
         * resetStateForNewConfiguration() which calls initViews() causes InputView(s) to be replaced again
         * https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-15.0.0_r36/core/java/android/inputmethodservice/InputMethodService.java#1984
         */
        val f = ActivityInfo.CONFIG_KEYBOARD or
                ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
                ActivityInfo.CONFIG_UI_MODE
        val diff = lastKnownConfig.diff(newConfig)
        Timber.d("onConfigurationChanged diff=$diff")
        /**
         * perform `super.onConfigurationChanged` only when `newConfig` diff fall outside "skipped" flags
         * we have to calculate the mask ourselves because nobody knows how `handledConfigChanges` works
         * https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-15.0.0_r36/core/java/android/inputmethodservice/InputMethodService.java#1876
         */
        if (diff and f != diff) {
            super.onConfigurationChanged(newConfig)
        }
        lastKnownConfig = newConfig
    }

    override fun onWindowShown() {
        super.onWindowShown()
        highlightColor =
            styledColorOrDefault(android.R.attr.colorAccent, DefaultHighlightColor).alpha(0.4f)
        InputFeedbacks.syncSystemPrefs()
    }

    override fun onCreateInputView(): View? {
        replaceInputViews(ThemeManager.activeTheme)
        // We will call `setInputView` by ourselves. This is fine.
        return null
    }

    override fun setInputView(view: View) {
        super.setInputView(view)
        // input method layout has not changed in 11 years:
        // https://android.googlesource.com/platform/frameworks/base/+/ae3349e1c34f7aceddc526cd11d9ac44951e97b6/core/res/res/layout/input_method.xml
        // expand inputArea to fullscreen
        contentView.findViewById<FrameLayout>(android.R.id.inputArea)
            .updateLayoutParams<ViewGroup.LayoutParams> {
                height = ViewGroup.LayoutParams.MATCH_PARENT
            }
        /**
         * expand InputView to fullscreen, since [android.inputmethodservice.InputMethodService.setInputView]
         * would set InputView's height to [ViewGroup.LayoutParams.WRAP_CONTENT]
         */
        view.updateLayoutParams<ViewGroup.LayoutParams> {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }
    }

    override fun onConfigureWindow(win: Window, isFullscreen: Boolean, isCandidatesOnly: Boolean) {
        win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private var inputViewLocation = intArrayOf(0, 0)

    override fun onComputeInsets(outInsets: Insets) {
        if (inputDeviceMgr.isVirtualKeyboard) {
            inputView?.keyboardView?.getLocationInWindow(inputViewLocation)
            outInsets.apply {
                if (inputView?.isFloatingKeyboard == true) {
                    // A floating panel must not resize or pan the target app.
                    contentTopInsets = decorView.height
                    visibleTopInsets = decorView.height
                } else {
                    contentTopInsets = inputViewLocation[1]
                    visibleTopInsets = inputViewLocation[1]
                }
                touchableInsets = Insets.TOUCHABLE_INSETS_REGION
                inputView?.computeTouchableRegion(touchableRegion)
            }
        } else {
            val n = decorView.findViewById<View>(android.R.id.navigationBarBackground)?.height ?: 0
            val h = decorView.height - n
            outInsets.apply {
                contentTopInsets = h
                visibleTopInsets = h
                touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
            }
        }
    }

    // always show InputView since we delegate CandidatesView's visibility to it
    @SuppressLint("MissingSuperCall")
    override fun onEvaluateInputViewShown() = true

    fun superEvaluateInputViewShown() = super.onEvaluateInputViewShown()

    override fun onEvaluateFullscreenMode() = false

    private fun forwardKeyEvent(event: KeyEvent): Boolean {
        // reason to use a self increment index rather than timestamp:
        // KeyUp and KeyDown events actually can happen on the same time
        val timestamp = cachedKeyEventIndex++
        cachedKeyEvents.put(timestamp, event)
        val sym = KeySym.fromKeyEvent(event)
        if (sym != null) {
            val states = KeyStates.fromKeyEvent(event)
            val up = event.action == KeyEvent.ACTION_UP
            postFcitxJob {
                sendKey(sym, states, event.scanCode, up, timestamp)
            }
            return true
        }
        Timber.d("Skipped KeyEvent: $event")
        return false
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // request to show floating CandidatesView when pressing physical keyboard
        if (inputDeviceMgr.evaluateOnKeyDown(event, this)) {
            postFcitxJob {
                focus(true)
            }
            forceShowSelf()
        }
        return forwardKeyEvent(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        return forwardKeyEvent(event) || super.onKeyUp(keyCode, event)
    }

    // Added in API level 14, deprecated in 29
    // it's needed because editors still use it even on API 36
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onViewClicked(focusChanged: Boolean) {
        super.onViewClicked(focusChanged)
        inputDeviceMgr.evaluateOnViewClicked(this)
    }

    @RequiresApi(34)
    override fun onUpdateEditorToolType(toolType: Int) {
        super.onUpdateEditorToolType(toolType)
        inputDeviceMgr.evaluateOnUpdateEditorToolType(toolType, this)
    }

    private var firstBindInput = true

    override fun onBindInput() {
        val uid = currentInputBinding.uid
        val pkgName = pkgNameCache.forUid(uid)
        Timber.d("onBindInput: uid=$uid pkg=$pkgName")
        currentPkg = pkgName // 快照给插件面板（ctx.pkg → 自动打卡）
        postFcitxJob {
            // ensure InputContext has been created before focusing it
            activate(uid, pkgName)
        }
        if (firstBindInput) {
            firstBindInput = false
            // only use input method from subtype for the first `onBindInput`, because
            // 1. fcitx has `ShareInputState` option, thus reading input method from subtype
            //    everytime would ruin `ShareInputState=Program`
            // 2. im from subtype should be read once, when user changes input method from other
            //    app to a subtype of ours via system input method picker (on 34+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val subtype = inputMethodManager.currentInputMethodSubtype ?: return
                val im = SubtypeManager.inputMethodOf(subtype)
                postFcitxJob {
                    activateIme(im)
                }
            }
        }
    }

    /**
     * When input method changes internally (eg. via language switch key or keyboard shortcut),
     * we want to notify system that subtype has changed (see [^1]), then ignore the incoming
     * [onCurrentInputMethodSubtypeChanged] callback.
     * Input method should only be changed when user changes subtype in system input method picker
     * manually.
     */
    private var skipNextSubtypeChange: String? = null

    override fun onCurrentInputMethodSubtypeChanged(newSubtype: InputMethodSubtype) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val im = SubtypeManager.inputMethodOf(newSubtype)
            Timber.d("onCurrentInputMethodSubtypeChanged: im=$im")
            // don't change input method if this "subtype change" was our notify to system
            // see [^1]
            if (skipNextSubtypeChange == im) {
                skipNextSubtypeChange = null
                return
            }
            postFcitxJob {
                activateIme(im)
            }
        }
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        inputView?.endCalculatorInput()
        lastTypedCode = ""
        InputStatsManager.resetSession()
        // update selection as soon as possible
        // sometimes when restarting input, onUpdateSelection happens before onStartInput, and
        // initialSel{Start,End} is outdated. but it's the client app's responsibility to send
        // right cursor position, try to workaround this would simply introduce more bugs.
        selection.resetTo(attribute.initialSelStart, attribute.initialSelEnd)
        resetComposingState()
        val flags = CapabilityFlags.fromEditorInfo(attribute)
        capabilityFlags = flags
        // EditorInfo may change between onStartInput and onStartInputView
        inputDeviceMgr.notifyOnStartInput(attribute)
        Timber.d("onStartInput: initialSel=${selection.current}, restarting=$restarting")
        val isNullType = attribute.isTypeNull()
        // wait until InputContext created/activated
        postFcitxJob {
            if (restarting) {
                // when input restarts in the same editor, focus out to clear previous state
                focus(false)
                // try focus out before changing CapabilityFlags,
                // to avoid confusing state of different text fields
            }
            // EditorInfo can be different in onStartInput and onStartInputView,
            // especially in browsers
            setCapFlags(flags)
            // for hardware keyboard, focus to allow switching input methods before onStartInputView
            if (!isNullType) {
                focus(true)
            }
        }
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        Timber.d("onStartInputView: restarting=$restarting")
        // TODO 插件的到期提醒 tick：键盘每次弹出时检查一次（不做后台闹钟，
        // 严格符合「打开输入法后提醒」语义）。读 store.json → 调插件 tick →
        // 按 notifyStyle 设置分流 toast / dialog。
        if (!restarting) {
            postFcitxJob { org.fcitx.fcitx5.android.plugin.PluginHost.todoTick() }
        }
        // 键盘弹起＝这场输入开始：互动背景（enhance.interact.backgrounds）在这次会话里
        // 临时换一张（按日期 + 好感解锁挑）。**只临时**，收起时 endEnhanceSession 还原。
        inputView?.beginEnhanceSession()
        // 部分 ROM 会漏发剪贴板变化回调：键盘弹出时补查一次（按系统时间戳去重，不会重复记录）。
        if (!restarting) org.fcitx.fcitx5.android.data.clipboard.ClipboardManager.recheckPrimaryClip()
        // 词库同步：键盘显示期间不触发 Rime 合并（fcitx5-rime 的 sync 会结束输入会话，吞掉未上屏内容）
        org.fcitx.fcitx5.android.data.clipboard.RimeLexiconSync.inputViewActive = true
        // 首个输入上下文建立后（此时 fcitx 才有活动 InputContext，activateIme/setCurrentInputMethod
        // 才能生效），自动确保默认输入法是中文，避免"冷启动/重启后第一个键盘是英文"。
        if (!initializedImeLanguage) {
            initializedImeLanguage = true
            postFcitxJob {
                ensureDefaultImeIsChinese()
            }
        }
        postFcitxJob {
            focus(true)
        }
        // 成对规则预热：规则要跨沙箱取（suspend），而按键路径不能挂起等。
        // 趁键盘弹起、用户还没开始打字这段时间把规则表拉进内存，
        // 之后每次敲括号只是查一次内存表。放协程里做，不拖慢键盘显示。
        lifecycleScope.launch {
            org.fcitx.fcitx5.android.input.pair.AutoPairConfig.preload()
        }
        // 按键发声预热：同理，把「按键 → 音频」映射拉进内存、采样灌进 SoundPool。
        // 音乐键盘插件没装/关掉时这一步什么都不做（映射为空），零成本。
        lifecycleScope.launch {
            org.fcitx.fcitx5.android.input.keysound.KeySoundBridge.preload(this@FcitxInputMethodService)
        }
        // App 自带音效（000 标准通用）：四-action wav 灌进 SoundPool，主题/插件都没声时兜底。
        lifecycleScope.launch {
            org.fcitx.fcitx5.android.input.keysound.BuiltinSfx.preload()
        }
        ThemeManager.refreshVariantIfNeeded()
        // 节令限定主题到点自动换 / 换回（键盘弹出是必然触发点，比定时器可靠）
        org.fcitx.fcitx5.android.data.theme.ThemeSeasonal.maybeAutoSwitch()
        // WebDAV 自动云备份：默认 7 天一次，到点且已配置才真正上传（静默，不打扰）
        lifecycleScope.launch {
            runCatching {
                org.fcitx.fcitx5.android.data.webdav.WebDavSyncManager.maybeAutoBackup()
            }.onFailure { timber.log.Timber.w(it, "webdav auto backup check failed") }
        }
        if (inputDeviceMgr.evaluateOnStartInputView(info, this)) {
            // because onStartInputView will always be called after onStartInput,
            // editorInfo and capFlags should be up-to-date
            inputView?.startInput(info, capabilityFlags, restarting)
        } else {
            if (currentInputConnection?.monitorCursorAnchor() != true) {
                if (!decorLocationUpdated) {
                    updateDecorLocation()
                }
                // anchor CandidatesView to bottom-left corner in case InputConnection does not
                // support monitoring CursorAnchorInfo
                candidatesView?.updateCursorAnchor(contentSize)
            }
            showStatusIcon(StatusIconMapping.fromEntry(fcitx.runImmediately { inputMethodEntryCached }))
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        // onUpdateSelection can left behind when user types quickly enough, eg. long press backspace
        cursorUpdateIndex += 1
        Timber.d("onUpdateSelection: old=[$oldSelStart,$oldSelEnd] new=[$newSelStart,$newSelEnd] cand=[$candidatesStart,$candidatesEnd]")
        handleCursorUpdate(
            newSelStart,
            newSelEnd,
            candidatesStart,
            candidatesEnd,
            cursorUpdateIndex
        )
        inputView?.updateSelection(newSelStart, newSelEnd)
    }

    private val contentSize = floatArrayOf(0f, 0f)
    private val decorLocation = floatArrayOf(0f, 0f)
    private val decorLocationInt = intArrayOf(0, 0)
    private var decorLocationUpdated = false

    private fun updateDecorLocation() {
        contentSize[0] = contentView.width.toFloat()
        contentSize[1] = contentView.height.toFloat()
        decorView.getLocationOnScreen(decorLocationInt)
        decorLocation[0] = decorLocationInt[0].toFloat()
        decorLocation[1] = decorLocationInt[1].toFloat()
        // contentSize and decorLocation can be completely wrong,
        // when measuring right after the very first onStartInputView() of an IMS' lifecycle
        if (contentSize[0] > 0 && contentSize[1] > 0) {
            decorLocationUpdated = true
        }
    }

    private val anchorPosition = floatArrayOf(0f, 0f, 0f, 0f)

    override fun onUpdateCursorAnchorInfo(info: CursorAnchorInfo) {
        val bounds = info.getCharacterBounds(0)
        if (bounds != null) {
            // anchor to start of composing span instead of insertion mark if available
            val horizontal =
                if (candidatesView?.layoutDirection == View.LAYOUT_DIRECTION_RTL) bounds.right else bounds.left
            anchorPosition[0] = horizontal
            anchorPosition[1] = bounds.bottom
            anchorPosition[2] = horizontal
            anchorPosition[3] = bounds.top
        } else {
            anchorPosition[0] = info.insertionMarkerHorizontal
            anchorPosition[1] = info.insertionMarkerBottom
            anchorPosition[2] = info.insertionMarkerHorizontal
            anchorPosition[3] = info.insertionMarkerTop
        }
        // avoid calling `decorView.getLocationOnScreen` repeatedly
        if (!decorLocationUpdated) {
            updateDecorLocation()
        }
        if (anchorPosition.any(Float::isNaN)) {
            // anchor candidates view to bottom-left corner in case CursorAnchorInfo is invalid
            candidatesView?.updateCursorAnchor(contentSize)
            return
        }
        // params of `Matrix.mapPoints` must be [x0, y0, x1, y1]
        info.matrix.mapPoints(anchorPosition)
        val (xOffset, yOffset) = decorLocation
        anchorPosition[0] -= xOffset
        anchorPosition[1] -= yOffset
        anchorPosition[2] -= xOffset
        anchorPosition[3] -= yOffset
        candidatesView?.updateCursorAnchor(anchorPosition, contentSize)
    }

    private fun handleCursorUpdate(
        newSelStart: Int,
        newSelEnd: Int,
        newComposingStart: Int,
        newComposingEnd: Int,
        updateIndex: Int
    ) {
        if (selection.consume(newSelStart, newSelEnd)) {
            // try restore composing range in case it was dropped by InputFilter
            // but only when prediction matches, since InputFilter can also change editor content
            // ref:
            // https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-15.0.0_r36/core/java/android/widget/Editor.java#2083
            // https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-15.0.0_r36/core/java/android/widget/TextView.java#7351
            if (newComposingStart == -1 && newComposingEnd == -1 && composing.isNotEmpty()) {
                currentInputConnection?.setComposingRegion(composing.start, composing.end)
            }
            return // do nothing if prediction matches
        } else {
            // cursor update can't match any prediction: it's treated as a user input
            inputView?.invalidateCalculator()
            selection.resetTo(newSelStart, newSelEnd)
            lastTypedCode = ""
            InputStatsManager.resetSession()
        }
        // skip selection range update, we only care about selection cursor (zero width) here
        if (newSelStart != newSelEnd) return
        // do reset if composing is empty && input panel is not empty
        if (composing.isEmpty()) {
            postFcitxJob {
                if (!isEmpty()) {
                    Timber.d("handleCursorUpdate: reset")
                    reset()
                }
            }
            return
        }
        // check if cursor inside composing text
        if (composing.contains(newSelStart)) {
            if (ignoreSystemCursor) return
            // fcitx cursor position is relative to client preedit (composing text)
            val position = newSelStart - composing.start
            // move fcitx cursor when cursor position changed
            if (position != composingText.cursor) {
                // cursor in InvokeActionEvent counts by "UTF-8 characters"
                val codePointPosition = composingText.codePointCountUntil(position)
                postFcitxJob {
                    if (updateIndex != cursorUpdateIndex) return@postFcitxJob
                    Timber.d("handleCursorUpdate: move fcitx cursor to $codePointPosition")
                    moveCursor(codePointPosition)
                }
            }
        } else {
            Timber.d("handleCursorUpdate: focus out/in")
            resetComposingState()
            // cursor outside composing range, finish composing as-is
            currentInputConnection?.finishComposingText()
            // `fcitx.reset()` here would commit preedit after new cursor position
            // since we have `ClientUnfocusCommit`, focus out and in would do the trick
            postFcitxJob {
                focusOutIn()
            }
        }
    }

    // because setComposingText(text, cursor) can only put cursor at end of composing,
    // sometimes onUpdateSelection would receive event with wrong cursor position.
    // those events need to be filtered.
    // because of https://android.googlesource.com/platform/frameworks/base.git/+/refs/tags/android-11.0.0_r45/core/java/android/view/inputmethod/BaseInputConnection.java#851
    // it's not possible to set cursor inside composing text
    private fun updateComposingText(text: FormattedText) {
        val ic = currentInputConnection ?: return
        val lastSelection = selection.latest
        ic.beginBatchEdit()
        if (composingText.spanEquals(text)) {
            // composing text content is up-to-date
            // update cursor only when it's not empty AND cursor position is valid
            if (text.length > 0 && text.cursor >= 0) {
                val p = text.cursor + composing.start
                if (p != lastSelection.start) {
                    Timber.d("updateComposingText: set Android selection ($p, $p)")
                    ic.setSelection(p, p)
                    selection.predict(p)
                }
            }
        } else {
            // composing text content changed
            Timber.d("updateComposingText: '$text' lastSelection=$lastSelection")
            if (text.isEmpty()) {
                if (composing.isEmpty()) {
                    // do not reset saved selection range when incoming composing
                    // and saved composing range are both empty:
                    // composing.start is invalid when it's empty.
                    selection.predict(lastSelection.start)
                } else {
                    // clear composing text, put cursor at start of original composing
                    selection.predict(composing.start)
                    composing.clear()
                }
                ic.setComposingText("", 1)
            } else {
                val start = if (composing.isEmpty()) lastSelection.start else composing.start
                composing.update(start, start + text.length)
                // skip cursor reposition when:
                // - preedit cursor is at the end
                // - cursor position is invalid
                if (text.cursor == text.length || text.cursor < 0) {
                    selection.predict(composing.end)
                    ic.setComposingText(text.toSpannedString(highlightColor), 1)
                } else {
                    val p = text.cursor + composing.start
                    selection.predict(p)
                    ic.setComposingText(text.toSpannedString(highlightColor), 1)
                    ic.setSelection(p, p)
                }
            }
            Timber.d("updateComposingText: composing=$composing")
        }
        composingText = text
        ic.endBatchEdit()
    }

    /**
     * Finish composing text and leave cursor position as-is.
     * Also updates internal composing state of [FcitxInputMethodService].
     */
    /**
     * 外部（原生输入辅助：笔画 / 九键）直接设定输入串（composing text）。
     *
     * fcitx 引擎不知道原生输入，但输入框里必须能看到正在打的笔画串 / 数字串，
     * 所以由宿主直接把这段字塞进 composing span，用户看得见、上屏时能被替换掉。
     *
     * @param text 空串表示清掉 composing
     */
    fun setNativeComposing(text: String) {
        val ic = currentInputConnection ?: return
        if (text.isEmpty()) {
            finishComposing()
            return
        }
        composingText = FormattedText(arrayOf(text), intArrayOf(0), text.length)
        val lastSelection = selection.latest
        val start = if (composing.isEmpty()) lastSelection.start else composing.start
        composing.update(start, start + text.length)
        ic.setComposingText(text, 1)
        selection.predict(composing.end)
    }

    fun finishComposing() {
        val ic = currentInputConnection ?: return
        if (composing.isEmpty()) return
        composing.clear()
        composingText = FormattedText.Empty
        ic.finishComposingText()
    }

    @SuppressLint("RestrictedApi")
    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? {
        // ignore inline suggestion when disabled by user || using physical keyboard with floating candidates view
        if (!inlineSuggestions || !inputDeviceMgr.isVirtualKeyboard) return null
        val theme = ThemeManager.activeTheme
        val chipDrawable =
            if (theme.isDark) R.drawable.bkg_inline_suggestion_dark else R.drawable.bkg_inline_suggestion_light
        val chipBg = Icon.createWithResource(this, chipDrawable).setTint(theme.keyTextColor)
        val style = InlineSuggestionUi.newStyleBuilder()
            .setSingleIconChipStyle(
                ViewStyle.Builder()
                    .setBackgroundColor(Color.TRANSPARENT)
                    .setPadding(0, 0, 0, 0)
                    .build()
            )
            .setChipStyle(
                ViewStyle.Builder()
                    .setBackground(chipBg)
                    .setPadding(dp(10), 0, dp(10), 0)
                    .build()
            )
            .setTitleStyle(
                TextViewStyle.Builder()
                    .setLayoutMargin(dp(4), 0, dp(4), 0)
                    .setTextColor(theme.keyTextColor)
                    .setTextSize(14f)
                    .build()
            )
            .setSubtitleStyle(
                TextViewStyle.Builder()
                    .setTextColor(theme.altKeyTextColor)
                    .setTextSize(12f)
                    .build()
            )
            .setStartIconStyle(
                ImageViewStyle.Builder()
                    .setTintList(ColorStateList.valueOf(theme.altKeyTextColor))
                    .build()
            )
            .setEndIconStyle(
                ImageViewStyle.Builder()
                    .setTintList(ColorStateList.valueOf(theme.altKeyTextColor))
                    .build()
            )
            .build()
        val styleBundle = UiVersions.newStylesBuilder()
            .addStyle(style)
            .build()
        val specBuilder = InlinePresentationSpec
            .Builder(Size(0, 0), Size(Int.MAX_VALUE, Int.MAX_VALUE))
            .setStyle(styleBundle)
        // 【为什么必须 setContentTypes】InlinePresentationSpec 未声明任何 contentTypes 时，
        // 系统视 IME 为「不接受敏感数据」，autofill provider（GMS 等）会被禁止在
        // inline suggestion 里返回密码/验证码等敏感条目，onInlineSuggestionsResponse
        // 只会收到空响应甚至不回调——表现就是「系统提供的验证码填充用不了」。
        // 声明 text/plain（普通建议）与 text/password（含 OTP 等敏感类目，API 33+）。
        // 本地 compileSdk 的 android.widget.inline stub 无此方法（API 35 才加入
        // android.view.inputmethod.InlinePresentationSpec），故反射调用，设备上有就生效。
        runCatching {
            specBuilder.javaClass
                .getMethod("setContentTypes", List::class.java)
                .invoke(specBuilder, listOf("text/plain", "text/password"))
        }
        val spec = specBuilder.build()
        return InlineSuggestionsRequest.Builder(listOf(spec))
            .setMaxSuggestionCount(InlineSuggestionsRequest.SUGGESTION_COUNT_UNLIMITED)
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        if (!inlineSuggestions || !inputDeviceMgr.isVirtualKeyboard) return false
        return inputView?.handleInlineSuggestions(response) == true
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        Timber.d("onFinishInputView: finishingInput=$finishingInput")
        // 键盘收起＝这场输入结束：互动背景是「临时」的，立刻还原成主题自己的背景。
        // 不写回 Theme.Custom.backgroundImage，只把这次会话的临时覆盖撤掉（见 EnhanceBackdrop）。
        inputView?.endEnhanceSession()
        org.fcitx.fcitx5.android.data.clipboard.RimeLexiconSync.inputViewActive = false
        org.fcitx.fcitx5.android.data.clipboard.RimeLexiconSync.onInputIdle()
        inputView?.endCalculatorInput()
        lastTypedCode = ""
        InputStatsManager.resetSession()
        decorLocationUpdated = false
        inputDeviceMgr.onFinishInputView()
        currentInputConnection?.apply {
            finishComposingText()
            monitorCursorAnchor(false)
        }
        resetComposingState()
        postFcitxJob {
            focusOutIn()
        }
        hideStatusIcon()
        showingDialog?.dismiss()
    }

    override fun onFinishInput() {
        Timber.d("onFinishInput")
        inputView?.endCalculatorInput()
        lastTypedCode = ""
        InputStatsManager.resetSession()
        postFcitxJob {
            focus(false)
        }
        capabilityFlags = CapabilityFlags.DefaultFlags
    }

    override fun onUnbindInput() {
        cachedKeyEvents.evictAll()
        cachedKeyEventIndex = 0
        cursorUpdateIndex = 0
        // currentInputBinding can be null on some devices under some special Multi-screen mode
        val uid = currentInputBinding?.uid ?: return
        Timber.d("onUnbindInput: uid=$uid")
        postFcitxJob {
            deactivate(uid)
        }
    }

    override fun onDestroy() {
        org.fcitx.fcitx5.android.input.paste.PasteGateway.detach(this)
        if (instance === this) instance = null
        recreateInputViewPrefs.forEach {
            it.unregisterOnChangeListener(recreateInputViewListener)
        }
        prefs.candidates.unregisterOnChangeListener(recreateCandidatesViewListener)
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        super.onDestroy()
        // Fcitx might be used in super.onDestroy()
        FcitxDaemon.disconnect(javaClass.name)
    }

    /** 展示剪切板窗口（搜索完成/取消后调用，回到过滤后的剪切板列表而非键盘输入状态）。 */
    fun showClipboardWindow() {
        inputView?.showClipboardWindow()
    }

    fun showKeyboardPositionMenu() {
        inputView?.showKeyboardPositionMenu()
    }

    private var showingDialog: Dialog? = null

    fun showDialog(dialog: Dialog) {
        showingDialog?.dismiss()
        dialog.window?.also {
            it.attributes.apply {
                token = decorView.windowToken
                type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
            }
            it.addFlags(
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_DIM_BEHIND
            )
            it.setDimAmount(styledFloat(android.R.attr.backgroundDimAmount))
        }
        dialog.setOnDismissListener {
            // A button may open the adjustment dialog before the mode menu's
            // asynchronous dismiss callback arrives. Keep tracking the new one.
            if (showingDialog === dialog) showingDialog = null
        }
        dialog.show()
        showingDialog = dialog
    }

    @Suppress("ConstPropertyName")
    companion object {
        const val DefaultHighlightColor = 0x008577  // material_deep_teal_500
        const val DeleteSurroundingFlag = "org.fcitx.fcitx5.android.DELETE_SURROUNDING"

        /** 内置 rime（中州韵）输入法的 uniqueName。 */
        const val RIME_IME_NAME = "rime"

        /** 当前存活的输入法服务实例（供搜索输入窗口等跨组件调用）。 */
        @Volatile
        var instance: FcitxInputMethodService? = null
            private set
        /** 当前绑定输入的应用包名（onBindInput 快照），面板插件经 ctx.pkg 读取做自动打卡。 */
        @Volatile
        var currentPkg: String? = null
    }
}
