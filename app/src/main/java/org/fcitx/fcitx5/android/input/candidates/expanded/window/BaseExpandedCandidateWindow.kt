/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input.candidates.expanded.window

import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.RectShape
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.core.CandidateAction
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.BooleanKey.ExpandedCandidatesEmpty
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.TransitionEvent.ExpandedCandidatesAttached
import org.fcitx.fcitx5.android.input.bar.ExpandButtonStateMachine.TransitionEvent.ExpandedCandidatesDetached
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.broadcast.ReturnKeyDrawableComponent
import org.fcitx.fcitx5.android.input.candidates.CandidateViewHolder
import org.fcitx.fcitx5.android.input.candidates.expanded.CandidateTabActionsAdapter
import org.fcitx.fcitx5.android.input.candidates.expanded.CandidatesPagingSource
import org.fcitx.fcitx5.android.input.candidates.expanded.ExpandedCandidateLayout
import org.fcitx.fcitx5.android.input.candidates.expanded.NativeCandidatesPagingSource
import org.fcitx.fcitx5.android.input.candidates.expanded.PagingCandidateViewAdapter
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateComponent
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.inputView
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener
import org.fcitx.fcitx5.android.input.nativeime.NativeImeSessionHolder
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import splitties.views.recyclerview.verticalLayoutManager
import kotlin.math.max

abstract class BaseExpandedCandidateWindow<T : BaseExpandedCandidateWindow<T>> :
    InputWindow.SimpleInputWindow<T>(), InputBroadcastReceiver {

    protected val service by manager.inputMethodService()
    protected val theme by manager.theme()
    protected val fcitx by manager.fcitx()
    protected val inputView by manager.inputView()
    private val commonKeyActionListener: CommonKeyActionListener by manager.must()
    private val bar: KawaiiBarComponent by manager.must()
    private val horizontalCandidate: HorizontalCandidateComponent by manager.must()
    private val windowManager: InputWindowManager by manager.must()
    private val returnKeyDrawable: ReturnKeyDrawableComponent by manager.must()

    protected val disableAnimation by AppPrefs.getInstance().advanced.disableAnimation

    private lateinit var candidateLayout: ExpandedCandidateLayout

    protected val dividerDrawable by lazy {
        ShapeDrawable(RectShape()).apply {
            val intrinsicSize = max(1, context.dp(1))
            intrinsicWidth = intrinsicSize
            intrinsicHeight = intrinsicSize
            paint.color = theme.dividerColor
        }
    }

    abstract fun onCreateCandidateLayout(): ExpandedCandidateLayout

    final override fun onCreateView(): View {
        candidateLayout = onCreateCandidateLayout().apply {
            scrollableTabs.apply {
                adapter = tabsAdapter
                layoutManager = verticalLayoutManager()
            }
            pinnedTabs.apply {
                adapter = pinnedTabsAdapter
                layoutManager = verticalLayoutManager()
            }
        }
        return candidateLayout
    }

    private val keyActionListener = KeyActionListener { it, source ->
        if (it is KeyAction.LayoutSwitchAction) {
            when (it.act) {
                ExpandedCandidateLayout.Keyboard.UpBtnLabel -> prevPage()
                ExpandedCandidateLayout.Keyboard.DownBtnLabel -> nextPage()
                // 单字模式开关（在上箭头上方）：只筛候选，不改引擎状态
                ExpandedCandidateLayout.Keyboard.SingleBtnLabel -> toggleSingleMode()
            }
        } else {
            commonKeyActionListener.listener.onKeyAction(it, source)
        }
    }

    /**
     * 单字模式：展开页只看单字（正常模式是全部候选）。
     *
     * 【为什么状态挂在这个窗口上】展开页一关一开就是一次「用户重新打开」，
     * 那时应该回到默认（全候选）。若把开关存进 prefs，就变成「上次开了，
     * 这次一打开还是单字」，用户会像「候选怎么少了」一样莫名。
     * 展开页自己的开关就跟着展开页活。
     */
    protected var singleMode: Boolean = false
        private set

    /**
     * 切换单字模式：改状态 → 重画按钮 → 让 pager 用新的过滤条件从当前 offset 重拉。
     *
     * 【为什么重建 Pager 而不是 refresh】pagingSourceFactory 里读的是 singleMode；
     * 只 refresh 会让 Paging 复用旧 source（还是旧过滤条件）。所以把 pager 换成
     * 新实例，再重新 collect。
     */
    private fun toggleSingleMode() {
        // 原生输入辅助（笔画 / 九键）候选很多（同码 60 条、数字串几十条），展开页的「单字」键
        // 在原生模式下改为筛选：笔画 = 部首，九键 = 首音节轮换。
        if (horizontalCandidate.nativeImeShowing) {
            val s = NativeImeSessionHolder.session
            s.toggleFilter()
            // 刷候选（覆盖态重新铺）→ 展开页那边用新列表重起 pager
            val cands = s.currentCandidates()
            if (cands.isNotEmpty()) horizontalCandidate.showNativeImeCandidates(cands)
            updateFilterLabel()
            rebuildPager()
            return
        }
        singleMode = !singleMode
        candidateLayout.embeddedKeyboard.setSingleMode(singleMode)
        rebuildPager()
    }

    private fun rebuildPager() {
        candidatesSubmitJob?.cancel()
        val pager = Pager(
            config = PagingConfig(pageSize = 48, enablePlaceholders = false),
            pagingSourceFactory = {
                // 原生输入辅助（笔画 / 九键）的候选不在引擎里，展开页改从覆盖态拿
                if (horizontalCandidate.nativeImeShowing) {
                    NativeCandidatesPagingSource(
                        horizontalCandidate.nativeImeCandidateList,
                        singleOnly = singleMode,
                    )
                } else {
                    CandidatesPagingSource(
                        fcitx,
                        total = horizontalCandidate.adapter.total,
                        offset = adapter.offset,
                        singleOnly = singleMode,
                    )
                }
            }
        )
        candidatesSubmitJob = service.lifecycleScope.launch {
            pager.flow.collectLatest { adapter.submitData(it) }
        }
    }

    abstract val adapter: PagingCandidateViewAdapter
    abstract val layoutManager: RecyclerView.LayoutManager

    val tabsAdapter by lazy {
        object : CandidateTabActionsAdapter(theme, false) {
            override fun onTriggerTabAction(id: Int) {
                fcitx.launchOnReady { it.triggerCandidateListTabAction(id) }
            }
        }
    }

    val pinnedTabsAdapter by lazy {
        object : CandidateTabActionsAdapter(theme, true) {
            override fun onTriggerTabAction(id: Int) {
                fcitx.launchOnReady { it.triggerCandidateListTabAction(id) }
            }
        }
    }

    private fun updateTabs(newTabs: Array<CandidateAction>) {
        val tabs = newTabs.takeWhile { !it.isSeparator }
        val pinnedTabs = newTabs.drop(tabs.size + 1).filter { !it.isSeparator }
        if (tabs.isEmpty() && pinnedTabs.isEmpty()) {
            candidateLayout.tabsContainer.visibility = View.GONE
        } else {
            candidateLayout.tabsContainer.visibility = View.VISIBLE
        }
        tabsAdapter.updateTabs(tabs)
        pinnedTabsAdapter.updateTabs(pinnedTabs)
    }

    private var offsetJob: Job? = null

    private var candidatesSubmitJob: Job? = null

    abstract fun prevPage()

    abstract fun nextPage()

    override fun onAttached() {
        bar.expandButtonStateMachine.push(ExpandedCandidatesAttached)
        candidateLayout.embeddedKeyboard.also {
            it.onReturnDrawableUpdate(returnKeyDrawable.resourceId)
            it.keyActionListener = keyActionListener
        }
        updateTabs(fcitx.runImmediately { inputPanelCached.tabs })
        offsetJob = service.lifecycleScope.launch {
            horizontalCandidate.expandedCandidateOffset.collect {
                if (it <= 0) {
                    windowManager.attachWindow(KeyboardWindow)
                } else {
                    candidateLayout.resetPosition()
                    adapter.refreshWithOffset(it)
                }
            }
        }
        // 展开页每次重新打开：单字模式回到默认（关），再按当前状态起 pager
        singleMode = false
        candidateLayout.embeddedKeyboard.setSingleMode(false)
        updateFilterLabel()
        rebuildPager()
    }

    fun bindCandidateUiViewHolder(holder: CandidateViewHolder) {
        holder.itemView.setOnClickListener {
            // 原生候选（笔画 / 九键）不在引擎里，直接上屏并结束这一段输入
            if (horizontalCandidate.commitNativeCandidateAt(holder.idx)) {
                // 会话仍在继续（部首筛字 / 九键分词剩余段）：留在展开页，重建 pager 刷新候选
                val session = NativeImeSessionHolder.session
                if (horizontalCandidate.nativeImeShowing &&
                    (session.pendingRadicalNo >= 0 || session.isTypingNative())
                ) {
                    rebuildPager()
                    return@setOnClickListener
                }
                windowManager.attachWindow(KeyboardWindow)
                return@setOnClickListener
            }
            fcitx.launchOnReady { it.select(holder.idx) }
        }
        holder.itemView.setOnLongClickListener {
            inputView.showCandidateActionMenu(holder.idx, holder.candidate.text, holder.ui.root)
            true
        }
    }

    fun recycleCandidateViewHolder(holder: CandidateViewHolder) {
        holder.itemView.setOnClickListener(null)
        holder.itemView.setOnLongClickListener(null)
    }

    /**
     * 原生输入辅助下，把「单字」键改成筛选状态标签：
     * 笔画 → 全部 / 部首；九键 → 全部 / na / ma …（按钮的值才是当前生效的）。
     */
    private fun updateFilterLabel() {
        val kb = candidateLayout.embeddedKeyboard
        if (!horizontalCandidate.nativeImeShowing) {
            kb.setFilterLabel(null)
            return
        }
        val s = NativeImeSessionHolder.session
        when (s.mode) {
            org.fcitx.fcitx5.android.input.nativeime.NativeImeMode.Stroke ->
                kb.setFilterLabel(if (s.radicalOnly) "部首" else "部首")
            org.fcitx.fcitx5.android.input.nativeime.NativeImeMode.T9 ->
                kb.setFilterLabel(s.chosenSyllable.ifEmpty { "拼音" })
            else -> kb.setFilterLabel(null)
        }
    }
    override fun onDetached() {
        // 单字模式是**临时**的：退出展开候选就关，下次打开是正常全候选列表。
        // 窗口是常驻复用的（不重建），所以卸载时必须显式复位——
        // 否则「上次开过单字，下次打开候选还是只有单字」。
        singleMode = false
        candidateLayout.embeddedKeyboard.setSingleMode(false)
        candidateLayout.embeddedKeyboard.setFilterLabel(null)
        bar.expandButtonStateMachine.push(
            ExpandedCandidatesDetached,
            ExpandedCandidatesEmpty to (horizontalCandidate.adapter.total == adapter.offset)
        )
        candidatesSubmitJob?.cancel()
        offsetJob?.cancel()
        candidateLayout.embeddedKeyboard.keyActionListener = null
    }

    override fun onPreeditEmptyStateUpdate(empty: Boolean) {
        if (empty) {
            windowManager.attachWindow(KeyboardWindow)
        }
    }

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) {
        updateTabs(data.tabs)
    }

}