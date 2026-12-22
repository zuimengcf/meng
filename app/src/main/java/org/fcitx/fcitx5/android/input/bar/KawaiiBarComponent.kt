/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.bar

import android.graphics.Color
import android.os.Build
import android.util.Size
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestion
import android.view.inputmethod.InlineSuggestionsResponse
import android.view.inputmethod.InputMethodSubtype
import android.widget.FrameLayout
import android.widget.ViewAnimator
import android.widget.inline.InlineContentView
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.FcitxEvent.CandidateListEvent
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.State.ClickToAttachWindow
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.State.ClickToDetachWindow
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.State.Hidden
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.BooleanKey.CalculatorActive
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.BooleanKey.CandidateEmpty
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.BooleanKey.PreeditEmpty
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.TransitionEvent.CalculatorUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.TransitionEvent.CandidatesUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.TransitionEvent.ExtendedWindowAttached
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.TransitionEvent.PreeditUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarStateMachine.TransitionEvent.WindowDetached
import org.fcitx.fcitx5.android.input.bar.ui.CandidateUi
import org.fcitx.fcitx5.android.input.bar.ui.IdleUi
import org.fcitx.fcitx5.android.input.bar.ui.TitleUi
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.candidates.expanded.ExpandedCandidateStyle
import org.fcitx.fcitx5.android.input.candidates.expanded.window.FlexboxExpandedCandidateWindow
import org.fcitx.fcitx5.android.input.candidates.expanded.window.GridExpandedCandidateWindow
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateComponent
import org.fcitx.fcitx5.android.input.clipboard.ClipboardWindow
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.editing.TextEditingWindow
import org.fcitx.fcitx5.android.input.paste.PasteGateway
import org.fcitx.fcitx5.android.plugin.PasteSource
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.CustomGestureView
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.popup.PopupComponent
import org.fcitx.fcitx5.android.input.status.StatusAreaWindow
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.InputMethodUtil
import org.mechdancer.dependency.DynamicScope
import org.mechdancer.dependency.manager.must
import splitties.bitflags.hasFlag
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.core.add
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

class KawaiiBarComponent : UniqueViewComponent<KawaiiBarComponent, FrameLayout>(),
    InputBroadcastReceiver {

    private val context by manager.context()
    private val theme by manager.theme()
    private val service by manager.inputMethodService()
    private val windowManager: InputWindowManager by manager.must()
    private val horizontalCandidate: HorizontalCandidateComponent by manager.must()
    private val commonKeyActionListener: CommonKeyActionListener by manager.must()
    private val popup: PopupComponent by manager.must()

    private val prefs = AppPrefs.getInstance()

    private val clipboardSuggestion = prefs.clipboard.clipboardSuggestion
    private val clipboardItemTimeout = prefs.clipboard.clipboardItemTimeout
    private val clipboardMaskSensitive by prefs.clipboard.clipboardMaskSensitive
    private val passwordQuickFill by prefs.clipboard.passwordQuickFill
    private val expandedCandidateStyle by prefs.keyboard.expandedCandidateStyle
    private val expandToolbarByDefault by prefs.keyboard.expandToolbarByDefault
    private val toolbarNumRowOnPassword by prefs.keyboard.toolbarNumRowOnPassword
    private val showVoiceInputButton by prefs.keyboard.showVoiceInputButton
    private val preferredVoiceInput by prefs.keyboard.preferredVoiceInput

    private var clipboardTimeoutJob: Job? = null

    private var isClipboardFresh: Boolean = false
    private var isInlineSuggestionPresent: Boolean = false
    private var isCapabilityFlagsPassword: Boolean = false
    /**
     * 当前焦点所在的密码框能用的密码条目（null = 没有建议条）。
     *
     * 【为什么存条目本身而不是布尔】点击时要用它；且「有没有可填」这件事
     * 每次 onStartInput 只能算一次（读加密库要解密整表，别在每帧重算）。
     * 只在 onStartInput 里刷新——输入过程中库或包名不会变。
     */
    private var passwordSuggestionEntry: org.fcitx.fcitx5.android.data.password.PasswordEntry? = null
    private var isKeyboardLayoutNumber: Boolean = false
    private var isToolbarManuallyToggled: Boolean = false

    private enum class NumberRowState { Auto, ForceShow, ForceHide }

    private var numberRowState = NumberRowState.Auto

    @Keep
    private val onClipboardUpdateListener =
        ClipboardManager.OnClipboardUpdateListener {
            if (!clipboardSuggestion.getValue()) return@OnClipboardUpdateListener
            service.lifecycleScope.launch {
                if (it.text.isEmpty()) {
                    isClipboardFresh = false
                    idleUi.clipboardUi.text.text = ""
                } else {
                    idleUi.clipboardUi.text.text = if (it.sensitive && clipboardMaskSensitive) {
                        ClipboardEntry.BULLET.repeat(min(42, it.text.length))
                    } else {
                        it.text.take(42)
                    }
                    isClipboardFresh = true
                    launchClipboardTimeoutJob()
                }
                evalIdleUiState()
            }
        }

    @Keep
    private val onClipboardSuggestionUpdateListener =
        ManagedPreference.OnChangeListener<Boolean> { _, it ->
            if (!it) {
                isClipboardFresh = false
                evalIdleUiState()
                clipboardTimeoutJob?.cancel()
                clipboardTimeoutJob = null
            }
        }

    @Keep
    private val onClipboardTimeoutUpdateListener =
        ManagedPreference.OnChangeListener<Int> { _, _ ->
            when (idleUi.currentState) {
                IdleUi.State.Clipboard -> {
                    // renew timeout when clipboard suggestion is present
                    launchClipboardTimeoutJob()
                }
                else -> {}
            }
        }

    private fun launchClipboardTimeoutJob() {
        clipboardTimeoutJob?.cancel()
        val timeout = clipboardItemTimeout.getValue() * 1000L
        // never transition to ClipboardTimedOut state when timeout < 0
        if (timeout < 0L) return
        clipboardTimeoutJob = service.lifecycleScope.launch {
            delay(timeout)
            ClipboardManager.clearTransientDecryptedClipboardEntry()
            isClipboardFresh = false
            clipboardTimeoutJob = null
        }
    }

    private fun evalIdleUiState(fromUser: Boolean = false) {
        val newState = when {
            numberRowState == NumberRowState.ForceShow -> IdleUi.State.NumberRow
            isClipboardFresh -> IdleUi.State.Clipboard
            isInlineSuggestionPresent -> IdleUi.State.InlineSuggestion
            /* 【密码建议条的最高优先级】焦点在密码框、库里有能对上的条目、
             * 且用户没关开关 → 状态栏变成「🔒 填入 xxx」。放在数字行
             * （isCapabilityFlagsPassword）之前：密码框里那行数字键
             * 现在被「一句话填好」比多一排数字更有用；数字行在
             * 用户点过菜单折叠后照样能出现（numberRowState 的 ForceShow
             * 仍排第一）。 */
            passwordSuggestionEntry != null -> IdleUi.State.PasswordFill
            isCapabilityFlagsPassword && !isKeyboardLayoutNumber && numberRowState != NumberRowState.ForceHide -> IdleUi.State.NumberRow
            /**
             * state matrix:
             *                               expandToolbarByDefault
             *                          |   \   |    true |   false
             * isToolbarManuallyToggled |  true |   Empty | Toolbar
             *                          | false | Toolbar |   Empty
             */
            expandToolbarByDefault == isToolbarManuallyToggled -> IdleUi.State.Empty
            else -> IdleUi.State.Toolbar
        }
        if (newState == idleUi.currentState) return
        idleUi.updateState(newState, fromUser)
    }

    private val hideKeyboardCallback = View.OnClickListener {
        service.requestHideSelf(0)
    }

    private val swipeDownExpandCallback = CustomGestureView.OnGestureListener { _, e ->
        if (e.type == CustomGestureView.GestureType.Up && e.totalY > 0) {
            service.requestHideSelf(0)
            true
        } else false
    }

    // Combined gesture: determine primary direction by comparing totalX and totalY.
    // - If horizontal is dominant and left, show number row (when allowed).
    // - If vertical is dominant and down, hide keyboard.
    private val swipeHideKeyboardCallback = CustomGestureView.OnGestureListener { v, e ->
        require(v is ToolButton)
        val numberRowAvailable = isCapabilityFlagsPassword && !isKeyboardLayoutNumber
        if (numberRowAvailable) {
            val dir = if (context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_LTR) 1 else -1
            // `e.x` and `e.y` are relative to the view's top-left corner
            val centerX = e.x - v.width / 2f
            val centerY = e.y - v.height / 2f

            val distance = hypot(centerX, centerY)
            // the button is ↓, so apply -90 degrees offset
            var angle = atan2(-centerX, centerY) * (180f / PI.toFloat())

            when (e.type) {
                CustomGestureView.GestureType.Move -> {
                    angle = if (angle in -45f..45f) {
                        angle.coerceIn(-10f, 10f)
                    } else abs(angle).coerceIn(90f - 10f, 90f + 10f) * dir
                    v.iconRotation = angle
                }
                CustomGestureView.GestureType.Up -> {
                    val handled = when (angle) {
                        in -45f..45f if distance > v.swipeThresholdX -> {
                            service.requestHideSelf(0)
                            true
                        }
                        !in -45f..45f if distance > v.swipeThresholdY -> {
                            v.iconRotation = 90f * dir
                            numberRowState = NumberRowState.ForceShow
                            evalIdleUiState(fromUser = true)
                            true
                        }
                        else -> false
                    }
                    v.iconRotation = 0f
                    return@OnGestureListener handled
                }
                else -> {}
            }
        }

        if (e.type == CustomGestureView.GestureType.Up && abs(e.totalY) > abs(e.totalX) && e.totalY > 0) {
            service.requestHideSelf(0)
            true
        } else false
    }

    private var voiceInputSubtype: Pair<String, InputMethodSubtype>? = null

    private val switchToVoiceInputCallback = View.OnClickListener {
        val (id, subtype) = voiceInputSubtype ?: return@OnClickListener
        InputMethodUtil.switchInputMethod(service, id, subtype)
    }

    private val idleUi: IdleUi by lazy {
        IdleUi(context, theme, popup, commonKeyActionListener).apply {
            menuButton.setOnClickListener {
                when (idleUi.currentState) {
                    IdleUi.State.Empty -> {
                        isToolbarManuallyToggled = !expandToolbarByDefault
                        evalIdleUiState(fromUser = true)
                    }
                    IdleUi.State.Toolbar -> {
                        isToolbarManuallyToggled = expandToolbarByDefault
                        evalIdleUiState(fromUser = true)
                    }
                    else -> {
                        isToolbarManuallyToggled = !expandToolbarByDefault
                        idleUi.updateState(IdleUi.State.Toolbar, fromUser = true)
                    }
                }
                // reset timeout timer (if present) when user switch layout
                if (clipboardTimeoutJob != null) {
                    launchClipboardTimeoutJob()
                }
            }
            menuButton.setOnLongClickListener {
                service.showKeyboardPositionMenu()
                true
            }
            menuButton.longPressEnabled = true
            hideKeyboardButton.apply {
                setOnClickListener(hideKeyboardCallback)
                swipeEnabled = true
                swipeThresholdY = dp(HEIGHT.toFloat())
                swipeThresholdX = swipeThresholdY
                onGestureListener = swipeHideKeyboardCallback
            }
            buttonsUi.apply {
                undoButton.setOnClickListener {
                    service.sendCombinationKeyEvents(KeyEvent.KEYCODE_Z, ctrl = true)
                }
                redoButton.setOnClickListener {
                    service.sendCombinationKeyEvents(KeyEvent.KEYCODE_Z, ctrl = true, shift = true)
                }
                cursorMoveButton.setOnClickListener {
                    windowManager.attachWindow(TextEditingWindow())
                }
                clipboardButton.setOnClickListener {
                    windowManager.attachWindow(ClipboardWindow())
                }
                passwordButton.setOnClickListener {
                    windowManager.attachWindow(
                        org.fcitx.fcitx5.android.input.password.PasswordFillWindow()
                    )
                }
                // 密码填充按钮：开关打开且库里至少有一条才显示（空库时点开只有一句提示，
                // 摆个永远「点了没东西」的按钮比不显示更糟）
                passwordButton.visibility =
                    if (passwordQuickFill && org.fcitx.fcitx5.android.data.password.PasswordStore.list().isNotEmpty())
                        View.VISIBLE else View.GONE
                moreButton.setOnClickListener {
                    // 通用命令入口：输入框以 `.` `/` `。` 开头且命令已注册 → 直接进插件面板；
                    // 否则照常弹「更多」。
                    //
                    // 【为什么挂在「更多」上，而不是单独加一个按钮、也不是在输入时拦截】
                    //   ① 不在输入时拦截：`.` 是英文句号，`。` 是中文句号，`/` 是斜杠。
                    //      用户打「好。明天见」时宿主若抢走输入，等于把他的标点吃掉——
                    //      这是最不该发生的一类错误，宁可要一次额外点按。
                    //   ② 不加油门按钮：「更多」本来就是「我要用插件」的动作，命令入口
                    //      正是插件的一种；再开一个按钮会把同一件事拆成两个入口，
                    //      用户还得记住「哪个入口对应哪种插件」。
                    //
                    // 【为什么这里读输入框】点按发生在主线程，读一次全文很快；
                    // 而解析与查表都在 [CommandRouter] 里，本处只做「照着结果走」。
                    // 【隐藏快捷命令 .key】强制打开密码填充面板。
                    //
                    // 正常入口只在密码框/账号框上出现（见 onStartInput 里那两处
                    // PasswordFieldKind 判断）；遇上既没标 inputType 变体、也没 hint
                    // 的自绘输入框，分类落到 Other，[passwordButton] 整个不显示，
                    // 用户就没有别的路了。敲 `.key` 点「更多」是那条后路。
                    // 命令本身从输入框里抹掉，不算上屏内容。
                    if (service.consumeHiddenKeyCommand()) {
                        windowManager.attachWindow(
                            org.fcitx.fcitx5.android.input.password.PasswordFillWindow(forceShow = true)
                        )
                        return@setOnClickListener
                    }
                    val q = service.readCurrentEditorTextForPlugin()
                    when (val routed = org.fcitx.fcitx5.android.plugin.CommandRouter.route(q)) {
                        null -> windowManager.attachWindow(StatusAreaWindow())
                        is org.fcitx.fcitx5.android.plugin.CommandRouter.Route.Unknown ->
                            windowManager.attachWindow(StatusAreaWindow())
                        is org.fcitx.fcitx5.android.plugin.CommandRouter.Route.Ok ->
                            windowManager.attachWindow(
                                org.fcitx.fcitx5.android.input.picker.PluginPanelWindow(
                                    routed.pluginId, routed.parsed,
                                )
                            )
                        // 冲突：谁都不打开，把撞名的插件 id 念出来。
                        //
                        // 【为什么必须让用户看见，而不是静默退回「更多」】静默的话，
                        // 用户敲 `.c` 只会觉得「这条命令坏了」，而实际是两个插件抢名字。
                        // 报出来他才能去关掉一个——那是他自己能解决的。
                        is org.fcitx.fcitx5.android.plugin.CommandRouter.Route.Conflict ->
                            android.widget.Toast.makeText(
                                context,
                                "命令「${routed.cmd}」被多个插件同时声明：${
                                    routed.pluginIds.joinToString("、")
                                }。已停用这条命令，请关闭其中一个插件。",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                    }
                }
            }
            clipboardUi.suggestionView.apply {
                setOnClickListener {
                    // 先判断是否为自动解密的临时明文（consume 会清掉 transient 标记，必须先判）
                    val wasTransient = ClipboardManager.hasTransientDecryptedClipboardEntry()
                    val text = ClipboardManager.consumeClipboardSuggestionText()
                    if (text != null) {
                        if (wasTransient) {
                            // 临时明文（sensitive 语义）不进插件管线，直接上屏
                            service.commitPaste(text)
                        } else {
                            PasteGateway.paste(PasteSource.Suggestion, text, null)
                        }
                    }
                    clipboardTimeoutJob?.cancel()
                    clipboardTimeoutJob = null
                    isClipboardFresh = false
                    idleUi.clipboardUi.text.text = ""
                    evalIdleUiState()
                }
                setOnLongClickListener {
                    if (!ClipboardManager.hasTransientDecryptedClipboardEntry()) {
                        ClipboardManager.lastEntry?.let {
                            AppUtil.launchClipboardEdit(context, it.id, true)
                        }
                    }
                    true
                }
            }
            numberRow.apply {
                onCollapseListener = {
                    numberRowState = NumberRowState.ForceHide
                    evalIdleUiState(fromUser = true)
                }
            }
            /* 密码建议条：点一下 → 把条目填进当前输入框。
             * 填完清掉建议条状态（焦点还在密码框，但已经填过一次了——
             * 再显示只会让用户以为没填上；重新聚焦框时 onStartInput 会再算）。 */
            passwordUi.suggestionView.setOnClickListener {
                val e = passwordSuggestionEntry
                if (e != null) {
                    val text = e.password.ifEmpty { e.username }
                    if (text.isNotEmpty()) {
                        service.commitPaste(text)
                        android.widget.Toast.makeText(
                            context, context.getString(R.string.password_quick_fill_done),
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                passwordSuggestionEntry = null
                evalIdleUiState()
            }
            passwordUi.suggestionView.setOnLongClickListener {
                windowManager.attachWindow(
                    org.fcitx.fcitx5.android.input.password.PasswordFillWindow()
                )
                true
            }
        }
    }

    private val candidateUi by lazy {
        CandidateUi(context, theme, horizontalCandidate.view).apply {
            expandButton.apply {
                swipeEnabled = true
                swipeThresholdY = dp(HEIGHT.toFloat())
                onGestureListener = swipeDownExpandCallback
            }
        }
    }

    private val titleUi by lazy {
        TitleUi(context, theme)
    }

    private val barStateMachine = KawaiiBarStateMachine.new {
        switchUiByState(it)
    }

    val expandButtonStateMachine = ExpandButtonStateMachine.new {
        when (it) {
            ClickToAttachWindow -> {
                setExpandButtonToAttach()
                setExpandButtonEnabled(true)
            }
            ClickToDetachWindow -> {
                setExpandButtonToDetach()
                setExpandButtonEnabled(true)
            }
            Hidden -> {
                setExpandButtonEnabled(false)
            }
        }
    }

    // set expand candidate button to create expand candidate
    private fun setExpandButtonToAttach() {
        candidateUi.expandButton.setOnClickListener {
            windowManager.attachWindow(
                when (expandedCandidateStyle) {
                    ExpandedCandidateStyle.Grid -> GridExpandedCandidateWindow()
                    ExpandedCandidateStyle.Flexbox -> FlexboxExpandedCandidateWindow()
                }
            )
        }
        candidateUi.expandButton.setIcon(R.drawable.ic_baseline_expand_more_24)
        candidateUi.expandButton.contentDescription = context.getString(R.string.expand_candidates_list)
    }

    // set expand candidate button to close expand candidate
    private fun setExpandButtonToDetach() {
        candidateUi.expandButton.setOnClickListener {
            windowManager.attachWindow(KeyboardWindow)
        }
        candidateUi.expandButton.setIcon(R.drawable.ic_baseline_expand_less_24)
        candidateUi.expandButton.contentDescription = context.getString(R.string.hide_candidates_list)
    }

    // should be used with setExpandButtonToAttach or setExpandButtonToDetach
    private fun setExpandButtonEnabled(enabled: Boolean) {
        candidateUi.expandButton.visibility = if (enabled) View.VISIBLE else View.INVISIBLE
    }

    private fun switchUiByState(state: KawaiiBarStateMachine.State) {
        val index = state.ordinal
        if (view.displayedChild == index) return
        val new = view.getChildAt(index)
        if (new != titleUi.root) {
            titleUi.setReturnButtonOnClickListener { }
            titleUi.setTitle("")
            titleUi.removeExtension()
        }
        view.displayedChild = index
    }

    override val view by lazy {
        ViewAnimator(context).apply {
            backgroundColor =
                if (ThemeManager.prefs.keyBorder.getValue()) Color.TRANSPARENT
                else theme.barColor
            add(idleUi.root, lParams(matchParent, matchParent))
            add(candidateUi.root, lParams(matchParent, matchParent))
            add(titleUi.root, lParams(matchParent, matchParent))
        }
    }

    override fun onScopeSetupFinished(scope: DynamicScope) {
        ClipboardManager.currentClipboardSuggestionEntry()?.let {
            val now = System.currentTimeMillis()
            val clipboardTimeout = clipboardItemTimeout.getValue() * 1000L
            if (clipboardTimeout < 0L || now - it.timestamp < clipboardTimeout) {
                onClipboardUpdateListener.onUpdate(it)
            } else if (ClipboardManager.hasTransientDecryptedClipboardEntry()) {
                ClipboardManager.clearTransientDecryptedClipboardEntry()
            }
        }
        ClipboardManager.addOnUpdateListener(onClipboardUpdateListener)
        clipboardSuggestion.registerOnChangeListener(onClipboardSuggestionUpdateListener)
        clipboardItemTimeout.registerOnChangeListener(onClipboardTimeoutUpdateListener)
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            idleUi.privateMode(info.imeOptions.hasFlag(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        }
        isCapabilityFlagsPassword = toolbarNumRowOnPassword && capFlags.has(CapabilityFlag.Password)
        /* 【密码建议条的数据源】只在「焦点在密码框」时算：非密码框不打扰用户。
         * 条目用 PasswordStore.match 按包名打分（与系统自动填充同一套），
         * 取第一条没重名冲突的。开关关掉 → 直接置 null。 */
        passwordSuggestionEntry = if (
            passwordQuickFill &&
                org.fcitx.fcitx5.android.data.password.PasswordFieldKind.of(info) ==
                org.fcitx.fcitx5.android.data.password.PasswordFieldKind.Password
        ) {
            runCatching {
                val pkg = runCatching { info.packageName?.toString() }.getOrNull()
                // 刚在账号框填过哪条，就优先建议那一条（同一个表单，见 PasswordFormMemory）
                val hit = org.fcitx.fcitx5.android.data.password.PasswordFormMemory.prefer(
                    pkg, org.fcitx.fcitx5.android.data.password.PasswordStore.match(null, pkg)
                )
                hit.firstOrNull { it.password.isNotEmpty() || it.username.isNotEmpty() }
            }.getOrNull()
        } else null
        if (passwordSuggestionEntry != null) {
            val e = passwordSuggestionEntry!!
            idleUi.passwordUi.text.text = "填入 " + e.site.ifBlank { e.username }
        }
        // 密码填充按钮的显隐每次开输入都重算：用户可能刚在密码库里加/删了条目，
        // 也可能刚拨了开关——只在工具栏初次构建时判一次会一直停在旧状态。
        idleUi.buttonsUi.passwordButton.visibility =
            if (passwordQuickFill &&
                org.fcitx.fcitx5.android.data.password.PasswordFieldKind.of(info) !=
                org.fcitx.fcitx5.android.data.password.PasswordFieldKind.Other &&
                org.fcitx.fcitx5.android.data.password.PasswordStore.list().isNotEmpty()
            ) View.VISIBLE else View.GONE
        isInlineSuggestionPresent = false
        numberRowState = NumberRowState.Auto
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            idleUi.inlineSuggestionsBar.clear()
        }
        voiceInputSubtype = InputMethodUtil.findVoiceSubtype(preferredVoiceInput)
        val shouldShowVoiceInput =
            showVoiceInputButton && voiceInputSubtype != null && !capFlags.has(CapabilityFlag.Password)
        idleUi.setHideKeyboardIsVoiceInput(
            shouldShowVoiceInput,
            if (shouldShowVoiceInput) switchToVoiceInputCallback else hideKeyboardCallback
        )
        evalIdleUiState()
    }

    override fun onPreeditEmptyStateUpdate(empty: Boolean) {
        barStateMachine.push(PreeditUpdated, PreeditEmpty to empty)
    }

    /** 计算器候选也通过状态机显示，保证界面与状态始终一致。 */
    fun notifyCandidateNonEmpty() {
        barStateMachine.push(CalculatorUpdated, CalculatorActive to true)
    }

    /** 结束计算候选覆盖：立即恢复普通候选或工具栏，保留扩展窗口的标题栏。 */
    fun notifyCandidateEmpty() {
        barStateMachine.push(CalculatorUpdated, CalculatorActive to false)
    }

    override fun onCandidateUpdate(data: CandidateListEvent.Data) {
        // 计算期间仍记录普通候选状态，退出时无需等待新事件即可正确恢复。
        barStateMachine.push(CandidatesUpdated, CandidateEmpty to data.candidates.isEmpty())
    }

    override fun onWindowAttached(window: InputWindow) {
        when (window) {
            is InputWindow.ExtendedInputWindow<*> -> {
                titleUi.setTitle(window.title)
                // 【返回键可见性必须每个窗口进来都重设】它原先只在 addExtension 里设，
                // 而 addExtension 只对提供扩展视图的窗口调用。插件面板与选择器都不提供，
                // 于是返回键的可见性会一直沿用上一个窗口留下的值：
                // 开过一次选择器（showTitle=false → 隐藏）之后，所有插件面板都没返回键，
                // 且再也恢复不了——用户只能靠系统手势收起输入法。
                // 这里无条件设一次，窗口自己的 showBackButton 说了算。
                titleUi.setBackButtonVisible(window.showBackButton)
                window.onCreateBarExtension()?.let {
                    titleUi.addExtension(
                        it, window.showTitle, window.anchorExtensionStart, window.showBackButton
                    )
                }
                titleUi.setReturnButtonOnClickListener {
                    windowManager.attachWindow(KeyboardWindow)
                }
                barStateMachine.push(ExtendedWindowAttached)
            }
            else -> {}
        }
    }

    override fun onWindowDetached(window: InputWindow) {
        barStateMachine.push(WindowDetached)
    }

    private val suggestionSize by lazy {
        Size(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(HEIGHT))
    }

    private val directExecutor by lazy {
        Executor { it.run() }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun handleInlineSuggestions(response: InlineSuggestionsResponse): Boolean {
        val suggestions = response.inlineSuggestions
        if (suggestions.isEmpty()) {
            isInlineSuggestionPresent = false
            evalIdleUiState()
            idleUi.inlineSuggestionsBar.clear()
            return true
        }
        var pinned: InlineSuggestion? = null
        val scrollable = mutableListOf<InlineSuggestion>()
        var extraPinnedCount = 0
        suggestions.forEach {
            if (it.info.isPinned) {
                if (pinned == null) {
                    pinned = it
                } else {
                    scrollable.add(extraPinnedCount++, it)
                }
            } else {
                scrollable.add(it)
            }
        }
        service.lifecycleScope.launch {
            idleUi.inlineSuggestionsBar.setPinnedView(
                pinned?.let { inflateInlineContentView(it) }
            )
        }
        service.lifecycleScope.launch {
            val views = scrollable.map { s ->
                service.lifecycleScope.async {
                    inflateInlineContentView(s)
                }
            }.awaitAll()
            idleUi.inlineSuggestionsBar.setScrollableViews(views)
        }
        isInlineSuggestionPresent = true
        evalIdleUiState()
        return true
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun inflateInlineContentView(suggestion: InlineSuggestion): InlineContentView? {
        return suspendCancellableCoroutine { c ->
            // callback view might be null
            suggestion.inflate(context, suggestionSize, directExecutor) { v ->
                c.resume(v)
            }
        }
    }

    companion object {
        const val HEIGHT = 40
    }

    fun onKeyboardLayoutSwitched(isNumber: Boolean) {
        isKeyboardLayoutNumber = isNumber
        evalIdleUiState()
    }

}
