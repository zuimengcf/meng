/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates.horizontal

import android.content.res.Configuration
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.view.inputmethod.EditorInfo
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.RecyclerView
import com.google.android.flexbox.FlexboxLayoutManager
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.BooleanKey.ExpandedCandidatesEmpty
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.TransitionEvent.ExpandedCandidatesUpdated
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.calculator.CalculatorEngineHolder
import org.fcitx.fcitx5.android.input.candidates.CandidateViewHolder
import org.fcitx.fcitx5.android.input.candidates.expanded.decoration.FlexboxVerticalDecoration
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AlwaysFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.AutoFillWidth
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateMode.NeverFillWidth
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.inputView
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.nativeime.NativeCandidate
import org.fcitx.fcitx5.android.input.nativeime.NativeCandidateKind
import org.fcitx.fcitx5.android.input.nativeime.NativeCandidateExtras
import org.fcitx.fcitx5.android.input.nativeime.NativeImeData
import org.fcitx.fcitx5.android.input.nativeime.NativeImeSessionHolder
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import kotlin.math.max

class HorizontalCandidateComponent :
    UniqueViewComponent<HorizontalCandidateComponent, RecyclerView>(), InputBroadcastReceiver {

    private val context by manager.context()
    private val fcitx by manager.fcitx()
    private val theme by manager.theme()
    private val service by manager.inputMethodService()
    private val inputView by manager.inputView()
    private val bar: KawaiiBarComponent by manager.must()
    private val preedit: org.fcitx.fcitx5.android.input.preedit.PreeditComponent by manager.must()

    /** 数字键盘计算器引擎（共享单例，按键分发喂入）。 */
    private val calculator = CalculatorEngineHolder.engine

    /** 候选栏当前是否正在展示计算器候选。 */
    var calculatorShowing = false
        private set

    /** 计算候选只覆盖显示，不丢弃期间收到的普通候选。 */
    private var lastNativeCandidates = FcitxEvent.CandidateListEvent.Data(total = 0)

    /** 原生输入辅助（笔画 / 九键 / 拆字 / 符号）候选覆盖态。 */
    var nativeImeShowing = false
        private set

    /** 原生候选当前展示的数据（点选时按 idx 取）。 */
    private var nativeImeCandidates: List<NativeCandidate> = emptyList()

    /**
     * 展开候选页取原生候选用（覆盖态期间）。
     * 原生候选不在 fcitx 引擎里，展开页问引擎是要不到的，只能从这里拿。
     */
    val nativeImeCandidateList: List<NativeCandidate> get() = nativeImeCandidates

    /**
     * 展开页点了一个原生候选：上屏并结束这一段原生输入。
     * @return true 表示已处理（调用方不要再走 fcitx.select）
     */
    fun commitNativeCandidateAt(index: Int): Boolean {
        if (!nativeImeShowing) return false
        val picked = nativeImeCandidates.getOrNull(index) ?: return false
        // 九键的「拼音建议」（ma / na）：点它不是上屏，是锁定音节 → 重新列这个音节的字
        if (picked.kind == NativeCandidateKind.T9Pinyin) {
            NativeImeSessionHolder.session.chooseSyllable(picked.text)
            val cands = NativeImeSessionHolder.session.currentCandidates()
            if (cands.isNotEmpty()) showNativeImeCandidates(cands)
            else hideNativeImeCandidates()
            return true
        }
        // 笔画的部首候选：不上屏，进入「以该部首筛字」——候选直接换成该部首下的字
        // （花落苦若…），继续打笔画可收窄；拼满自动上屏，回车强制上屏首候选。
        val session = NativeImeSessionHolder.session
        if (session.mode == org.fcitx.fcitx5.android.input.nativeime.NativeImeMode.Stroke &&
            NativeImeData.stroke().isRadical(picked.text) &&
            session.pendingRadicalNo < 0
        ) {
            if (session.startRadicalFilter(picked.text)) {
                val cands = session.currentCandidates()
                if (cands.isNotEmpty()) showNativeImeCandidates(cands)
                else hideNativeImeCandidates()
                return true
            }
            // 查不到部首号：退回直接上屏
        }
        service.commitText(picked.text)
        val session2 = NativeImeSessionHolder.session
        // 九键无边界连打选单字（6262 选「妈」）：只消费首音节数字（62），
        // 剩余 `62` 留在 buffer 等待第二个字——拼音组词的正确节奏
        if (session2.mode == org.fcitx.fcitx5.android.input.nativeime.NativeImeMode.T9 &&
            picked.text.length == 1 &&
            session2.retainFirstSyllableAfterCommit(picked.text) != null
        ) {
            val cands = session2.currentCandidates()
            if (cands.isNotEmpty()) {
                showNativeImeCandidates(cands)
                val shownPreedit = session2.preeditDisplay()
                preedit.updateNativePreedit(shownPreedit)
                service.setNativeComposing(shownPreedit)
                return true
            }
        }
        // 九键分词（62'63）：只结算首段，剩余 `63` 留在 buffer 继续输入
        if (session2.mode == org.fcitx.fcitx5.android.input.nativeime.NativeImeMode.T9 &&
            session2.retainAfterCommit() != null
        ) {
            val cands = session2.currentCandidates()
            if (cands.isNotEmpty()) {
                showNativeImeCandidates(cands)
                val shownPreedit = session2.preeditDisplay()
                preedit.updateNativePreedit(shownPreedit)
                service.setNativeComposing(shownPreedit)
                return true
            }
        }
        session2.clear()
        preedit.updateNativePreedit("")
        service.finishComposing()
        hideNativeImeCandidates()
        return true
    }

    /**
     * 候选栏尾部追加的原生增强候选（符号 emoji / 拆字）。
     *
     * 位置从 [baseCandidateCount] 开始，点选时直接 commitText，不走 fcitx select。
     */
    private var appendedExtras: List<CandidateWord> = emptyList()
    private var baseCandidateCount = 0

    private val fillStyle by AppPrefs.getInstance().keyboard.horizontalCandidateStyle
    private val maxSpanCountPref by lazy {
        AppPrefs.getInstance().keyboard.run {
            if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
                expandedCandidateGridSpanCount
            else
                expandedCandidateGridSpanCountLandscape
        }
    }

    private var layoutMinWidth = 0
    private var layoutFlexGrow = 1f

    /**
     * (for [HorizontalCandidateMode.AutoFillWidth] only)
     * Second layout pass is needed when:
     * [^1] total candidates count < maxSpanCount && [^2] RecyclerView cannot display all of them
     * In that case, displayed candidates should be stretched evenly (by setting flexGrow to 1.0f).
     */
    private var secondLayoutPassNeeded = false
    private var secondLayoutPassDone = false

    // Since expanded candidate window is created once the expand button was clicked,
    // we need to replay the last offset
    private val _expandedCandidateOffset = MutableSharedFlow<Int>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    val expandedCandidateOffset = _expandedCandidateOffset.asSharedFlow()

    private fun refreshExpanded(childCount: Int) {
        _expandedCandidateOffset.tryEmit(childCount)
        // 原生输入辅助（笔画/九键）候选可上百条：候选栏不滚动时 Flexbox 会把
        // 屏幕外的条目也 layout 出来，childCount == total，按旧判定会以为
        // 「没有溢出」而把展开键藏掉（用户：候选根本没放出来 / 不能展开）。
        // 原生候选存在时一律视为可展开——展开页本来就是竖向滚动的网格。
        val empty = if (nativeImeShowing) false else (adapter.total == childCount)
        bar.expandButtonStateMachine.push(
            ExpandedCandidatesUpdated,
            ExpandedCandidatesEmpty to empty
        )
    }

    val adapter: HorizontalCandidateViewAdapter by lazy {
        object : HorizontalCandidateViewAdapter(theme) {
            override fun onBindViewHolder(holder: CandidateViewHolder, position: Int) {
                super.onBindViewHolder(holder, position)
                holder.itemView.updateLayoutParams<FlexboxLayoutManager.LayoutParams> {
                    minWidth = layoutMinWidth
                    flexGrow = layoutFlexGrow
                }
                holder.itemView.setOnClickListener {
                    if (nativeImeShowing) {
                        // 原生输入辅助候选：上屏字/emoji，并结束这一段输入
                        commitNativeCandidateAt(holder.idx)
                        return@setOnClickListener
                    }
                    // 尾部追加的原生增强候选（emoji / 拆字）：直接上屏，不走 fcitx select
                    if (holder.idx >= baseCandidateCount && holder.idx < baseCandidateCount + appendedExtras.size) {
                        service.commitText(holder.candidate.text)
                        return@setOnClickListener
                    }
                    if (calculatorShowing) {
                        // 计算器候选：候选栏显示 `算式=答案`，点选上屏答案并结束本次计算
                        val text = calculator.result()
                        if (text != null) {
                            // 若用户尚未按 "="，则上屏 "=答案" 补全；否则直接上屏答案，避免重复等号
                            val commit = if (calculator.expressionEndsWithEqual()) text else "=$text"
                            service.commitText(commit)
                            calculator.finish()
                            hideCalculatorCandidate()
                        }
                    } else {
                        fcitx.launchOnReady { it.select(holder.idx) }
                    }
                }
                holder.itemView.setOnLongClickListener {
                    inputView.showCandidateActionMenu(holder.idx, holder.candidate.text, holder.ui.root)
                    true
                }
            }

            override fun onViewRecycled(holder: CandidateViewHolder) {
                holder.itemView.setOnClickListener(null)
                holder.itemView.setOnLongClickListener(null)
                super.onViewRecycled(holder)
            }
        }
    }

    val layoutManager: FlexboxLayoutManager by lazy {
        object : FlexboxLayoutManager(context) {
            override fun canScrollVertically() = false
            override fun canScrollHorizontally() = false
            override fun onLayoutCompleted(state: RecyclerView.State) {
                super.onLayoutCompleted(state)
                val cnt = this.childCount
                if (secondLayoutPassNeeded) {
                    if (cnt < adapter.candidates.size) {
                        // [^2] RecyclerView can't display all candidates
                        // update LayoutParams in onLayoutCompleted would trigger another
                        // onLayoutCompleted, skip the second one to avoid infinite loop
                        if (secondLayoutPassDone) return
                        secondLayoutPassDone = true
                        for (i in 0 until cnt) {
                            getChildAt(i)!!.updateLayoutParams<LayoutParams> {
                                flexGrow = 1f
                            }
                        }
                    } else {
                        secondLayoutPassNeeded = false
                    }
                }
                refreshExpanded(cnt)
            }
            // no need to override `generate{,Default}LayoutParams`, because HorizontalCandidateViewAdapter
            // guarantees ViewHolder's layoutParams to be `FlexboxLayoutManager.LayoutParams`
        }
    }

    private val dividerDrawable by lazy {
        ShapeDrawable(RectShape()).apply {
            val intrinsicSize = max(1, context.dp(1))
            intrinsicWidth = intrinsicSize
            intrinsicHeight = intrinsicSize
            paint.color = theme.dividerColor
        }
    }

    override val view by lazy {
        object : RecyclerView(context) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (fillStyle == AutoFillWidth) {
                    val maxSpanCount = maxSpanCountPref.getValue()
                    layoutMinWidth = w / maxSpanCount - dividerDrawable.intrinsicWidth
                }
            }
        }.apply {
            id = R.id.candidate_view
            itemAnimator = null
            adapter = this@HorizontalCandidateComponent.adapter
            layoutManager = this@HorizontalCandidateComponent.layoutManager
            addItemDecoration(FlexboxVerticalDecoration(dividerDrawable))
        }
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        // 新输入会话不能重放上一个编辑器的候选。
        lastNativeCandidates = FcitxEvent.CandidateListEvent.Data(total = 0)
        // 计算器覆盖态跨输入会话残留时，点击候选会进计算器分支并被无声吞掉
        // （calculator.result() 可能为 null，此时什么也不做），表现为「候选区点击失灵」。
        // 新输入会话开始时强制退出覆盖态。
        if (calculatorShowing) hideCalculatorCandidate()
        if (nativeImeShowing) hideNativeImeCandidates()
    }

    override fun onCandidateUpdate(data: FcitxEvent.CandidateListEvent.Data) {
        lastNativeCandidates = data.copy(candidates = data.candidates.copyOf())
        // 计算器激活时，用计算器结果候选覆盖 fcitx 候选
        if (calculatorShowing) {
            return
        }
        // 原生输入辅助覆盖态期间不让 fcitx 候选冲掉展示
        if (nativeImeShowing) {
            return
        }
        val candidates = data.candidates
        val total = data.total
        val maxSpanCount = maxSpanCountPref.getValue()
        when (fillStyle) {
            NeverFillWidth -> {
                layoutMinWidth = 0
                layoutFlexGrow = 0f
                secondLayoutPassNeeded = false
            }
            AutoFillWidth -> {
                layoutMinWidth = view.width / maxSpanCount - dividerDrawable.intrinsicWidth
                layoutFlexGrow = if (candidates.size < maxSpanCount) 0f else 1f
                // [^1] total candidates count < maxSpanCount
                secondLayoutPassNeeded = candidates.size < maxSpanCount
                secondLayoutPassDone = false
            }
            AlwaysFillWidth -> {
                layoutMinWidth = 0
                layoutFlexGrow = 1f
                secondLayoutPassNeeded = false
            }
        }
        // 尾部追加原生增强候选（emoji / 拆字），只挂首候选
        val extras = if (candidates.isNotEmpty())
            NativeCandidateExtras.extrasFor(candidates) else emptyArray()
        val shown = if (extras.isEmpty()) candidates else candidates + extras
        baseCandidateCount = candidates.size
        appendedExtras = extras.toList()
        adapter.updateCandidates(shown, total + extras.size)
        // not sure why empty candidates won't trigger `FlexboxLayoutManager#onLayoutCompleted()`
        if (shown.isEmpty()) {
            refreshExpanded(0)
        }
    }

    /**
     * 显示计算器候选：候选栏展示 `算式=答案`（如 `3+3=6`），
     * 点选时上屏的是答案（见 onBindViewHolder 点击逻辑）。
     * 由按键分发（CommonKeyActionListener）在计算器激活时调用。
     */
    fun showCalculatorCandidate() {
        val expr = calculator.expressionText()
        val answer = calculator.result()
        if (expr == null || answer == null) {
            // 如「1+」或除零：保留算式继续输入，但不占用一个空白候选栏。
            hideCalculatorCandidate()
            return
        }
        calculatorShowing = true
        // 展示 `算式=答案`（去掉可能已存在的末尾 `=`，避免重复）
        val display = expr.removeSuffix("=") + "=" + answer
        adapter.updateCandidates(arrayOf(CandidateWord("", display, "")), 1)
        refreshExpanded(1)
        // 强制候选栏显示 candidateUi（数字键盘无 fcitx 候选，需主动切 UI）
        bar.notifyCandidateNonEmpty()
    }

    /** 隐藏计算器候选，恢复 fcitx 候选显示。 */
    fun hideCalculatorCandidate() {
        calculatorShowing = false
        // 先恢复实际候选和对应标志，再退出覆盖；无需等待下一次 fcitx 事件。
        onCandidateUpdate(lastNativeCandidates)
        bar.onCandidateUpdate(lastNativeCandidates)
        bar.notifyCandidateEmpty()
    }

    /**
     * 展示原生输入辅助候选（笔画 / 九键 / 拆字 / 符号）。
     *
     * 数据来自 [NativeImeSessionHolder.session]，候选栏用与计算器相同的覆盖态：
     * 期间 fcitx 候选被挂起，点选后上屏并退出覆盖。
     *
     * @return 是否有候选可显示；无候选时自动收起覆盖态
     */
    fun showNativeImeCandidates(candidates: List<NativeCandidate>): Boolean {
        if (candidates.isEmpty()) {
            hideNativeImeCandidates()
            return false
        }
        nativeImeCandidates = candidates
        nativeImeShowing = true
        // 原生候选可能几十上百条（笔画 200、九键 30），不能沿用上次 fcitx 更新留下的
        // 填充宽度（minWidth 会把每条撑宽、flexGrow 会拉伸）——恢复成自然宽度，
        // 溢出部分靠候选栏横向滚动看全（layoutManager 已放开 native 态的横向滚动）。
        layoutMinWidth = 0
        layoutFlexGrow = 0f
        secondLayoutPassNeeded = false
        val words = Array(candidates.size) { i ->
            val c = candidates[i]
            CandidateWord("", c.text, c.comment)
        }
        adapter.updateCandidates(words, words.size)
        refreshExpanded(words.size)
        bar.notifyCandidateNonEmpty()
        return true
    }

    /** 隐藏原生输入辅助候选，恢复 fcitx 候选显示。 */
    fun hideNativeImeCandidates() {
        if (!nativeImeShowing) return
        nativeImeShowing = false
        nativeImeCandidates = emptyList()
        onCandidateUpdate(lastNativeCandidates)
        bar.onCandidateUpdate(lastNativeCandidates)
        bar.notifyCandidateEmpty()
    }
}
