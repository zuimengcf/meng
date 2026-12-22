/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import android.annotation.SuppressLint
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.PopupMenu
import androidx.annotation.Keep
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import com.google.android.material.snackbar.BaseTransientBottomBar.BaseCallback
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.ClipboardRoomForm
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncClient
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncDiscovery
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncServer
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncSettings
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.BooleanKey.ClipboardDbEmpty
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.BooleanKey.ClipboardListeningEnabled
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.State.AddMore
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.State.EnableListening
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.State.Normal
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.TransitionEvent.ClipboardDbUpdated
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.TransitionEvent.ClipboardListeningUpdated
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.paste.PasteGateway
import org.fcitx.fcitx5.android.input.picker.PluginPanelWindow
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.plugin.PasteSource
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.native.ClipImagePlugin
import org.fcitx.fcitx5.android.ui.main.ClipboardSearchResult
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.EventStateMachine
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.styledColorOrDefault
import org.fcitx.fcitx5.android.utils.toast
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import splitties.resources.styledColor
import splitties.views.dsl.core.withTheme

class ClipboardWindow : InputWindow.ExtendedInputWindow<ClipboardWindow>() {

    private val service: FcitxInputMethodService by manager.inputMethodService()
    private val windowManager: InputWindowManager by manager.must()
    private val theme by manager.theme()

    private val snackbarCtx by lazy {
        context.withTheme(R.style.InputViewSnackbarTheme)
    }
    private var snackbarInstance: Snackbar? = null

    private lateinit var stateMachine: EventStateMachine<ClipboardStateMachine.State, ClipboardStateMachine.TransitionEvent, ClipboardStateMachine.BooleanKey>

    @Keep
    private val clipboardEnabledListener = ManagedPreference.OnChangeListener<Boolean> { _, it ->
        stateMachine.push(
            ClipboardListeningUpdated, ClipboardListeningEnabled to it
        )
    }

    private val prefs = AppPrefs.getInstance().clipboard

    private val clipboardEnabledPref = prefs.clipboardListening
    private val clipboardReturnAfterPaste by prefs.clipboardReturnAfterPaste
    private val clipboardMaskSensitive by prefs.clipboardMaskSensitive

    private val clipboardEntryRadius by ThemeManager.prefs.clipboardEntryRadius

    /** 当前搜索关键字（空串 = 不搜索）。 */
    private var currentQuery = ""

    /** 临时分句分组 id；>0 表示当前存在一个待清理的临时分组。 */
    private var segmentGroupId = 0

    /** 顶栏同步按钮的快速握手状态机。 */
    private var handshaking = false
    private var handshakeJob: Job? = null

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 3_000
        const val DISCOVERY_BUDGET_MS = 1_500
        const val HOST_WINDOW_MS = 60_000L
        const val HOST_DRAIN_MS = 120_000L
        const val HOST_QUIET_MS = 3_000L
    }

    private fun quickSyncHandshake() {
        if (ClipboardSyncClient.joinedRoom.isNotEmpty()) {
            ClipboardSyncClient.kick("剪切板顶栏手动同步")
            context.toast("正在同步…")
            return
        }
        if (handshaking) {
            handshakeJob?.cancel()
            handshakeJob = null
            setSyncButtonBusy(false)
            context.toast("已取消")
            return
        }
        val stored = ClipboardSyncSettings.getDefaultPassword()
        var generatedPwd = false
        val roomPwd: String = if (!stored.isNullOrBlank()) {
            stored
        } else {
            val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"
            val rnd = java.security.SecureRandom()
            val fresh = buildString { repeat(16) { append(alphabet[rnd.nextInt(alphabet.length)]) } }
            runCatching { ClipboardSyncSettings.saveDefaultPassword(fresh) }.onFailure {
                context.toast("无法保存同步密码：${it.message}")
                return
            }
            generatedPwd = true
            context.toast("已生成同步密码 $fresh，另一台设备需填写同一密码")
            fresh
        }
        val candidates = handshakeCandidates(roomPwd)
        setSyncButtonBusy(true)
        context.toast("正在开门并搜索局域网…")
        handshakeJob = service.lifecycleScope.launch(Dispatchers.IO) {
            var tried = 0
            val gotHit = java.util.concurrent.atomic.AtomicBoolean(false)
            val myIp = ClipboardSyncServer.localAddress
            val alreadyHosting = ClipboardSyncServer.isRunning
            val openedAt = android.os.SystemClock.elapsedRealtime()
            val hostedOk = runCatching {
                ClipboardSyncServer.start(ClipboardRoomForm.DEFAULT_PORT, roomPwd) { count ->
                    if (count > 0) gotHit.set(true)
                }
            }.getOrDefault(0) > 0
            fun peerArrived(): Boolean = gotHit.get() ||
                ClipboardSyncServer.lastAcceptAt >= openedAt
            val startedByMe = hostedOk && !alreadyHosting
            val selfAddr = if (alreadyHosting && ClipboardSyncServer.port > 0)
                "http://${ClipboardSyncServer.localAddress}:${ClipboardSyncServer.port}" else ""
            val peerCandidates = if (selfAddr.isEmpty()) candidates
                else candidates.filterNot { it.first.trimEnd('/') == selfAddr.trimEnd('/') }
            suspend fun closeMine() {
                if (!startedByMe) return
                withTimeoutOrNull(HOST_DRAIN_MS) {
                    while (isActive) {
                        val idle = android.os.SystemClock.elapsedRealtime() - ClipboardSyncServer.lastAcceptAt
                        val busy = ClipboardSyncServer.activeConnectionCount > 0 ||
                            (ClipboardSyncServer.lastAcceptAt > 0L && idle < HOST_QUIET_MS)
                        if (!busy) break
                        delay(250)
                    }
                }
                runCatching { ClipboardSyncServer.stop() }
            }
            suspend fun tryAll(list: List<Pair<String, String>>): Pair<String, String>? {
                for ((addr, pass) in list) {
                    if (!isActive) return null
                    tried++
                    val ok = runCatching {
                        withTimeout(HANDSHAKE_TIMEOUT_MS.toLong()) {
                            ClipboardSyncClient.isHostReachable(addr, pass)
                        }
                    }.getOrDefault(false)
                    if (ok) return addr to pass
                }
                return null
            }
            fun normalizeAddr(a: String): String =
                if (a.startsWith("http://") || a.startsWith("https://")) a else "http://$a"
            fun hostOf(addr: String): String =
                runCatching { java.net.URI(normalizeAddr(addr)).host ?: "" }.getOrDefault("")
            fun shouldDialAsClient(peerHost: String): Boolean {
                val a = runCatching { java.net.InetAddress.getByName(peerHost) }.getOrNull() ?: return true
                val b = runCatching { java.net.InetAddress.getByName(myIp) }.getOrNull() ?: return true
                val ca = a.address; val cb = b.address
                val cmp = if (ca.size != cb.size) ca.size - cb.size else {
                    var r = 0
                    for (i in ca.indices) {
                        val d = (ca[i].toInt() and 0xFF) - (cb[i].toInt() and 0xFF)
                        if (d != 0) { r = d; break }
                    }
                    r
                }
                return cmp > 0
            }
            var hit: Pair<String, String>? = null
            if (!startedByMe) {
                hit = tryAll(peerCandidates.filter { shouldDialAsClient(hostOf(it.first)) })
                if (hit == null && isActive && !gotHit.get()) {
                    val found = runCatching {
                        withTimeout(DISCOVERY_BUDGET_MS.toLong() + HANDSHAKE_TIMEOUT_MS) {
                            ClipboardSyncDiscovery.discover(DISCOVERY_BUDGET_MS)
                        }
                    }.getOrDefault(emptyList())
                    val strict = startedByMe
                    hit = tryAll(
                        found.map { "http://$it" to roomPwd }
                            .filter { !strict || shouldDialAsClient(hostOf(it.first)) }
                    )
                }
            } else {
                val found = runCatching {
                    withTimeout(DISCOVERY_BUDGET_MS.toLong() + HANDSHAKE_TIMEOUT_MS) {
                        ClipboardSyncDiscovery.discover(DISCOVERY_BUDGET_MS)
                    }
                }.getOrDefault(emptyList())
                val others = found.map { "http://$it" to roomPwd }
                    .filterNot { hostOf(it.first) == myIp }
                if (others.isNotEmpty()) hit = tryAll(others)
            }
            if (hit == null && !peerArrived() && startedByMe) {
                withTimeoutOrNull(HOST_WINDOW_MS) {
                    while (isActive && !peerArrived()) delay(250)
                }
            }
            closeMine()
            withContext(Dispatchers.Main) {
                handshakeJob = null
                setSyncButtonBusy(false)
                when {
                    hit != null -> {
                        val (addr, pass) = hit
                        runCatching { ClipboardSyncClient.syncOnceByAddress(addr, pass) }
                        ClipboardSyncSettings.saveClient(addr, java.net.URI(addr).port.coerceAtLeast(0), pass)
                        context.toast("已同步")
                        submitCurrentPager()
                    }
                    peerArrived() -> {
                        context.toast("已同步")
                        submitCurrentPager()
                    }
                    else -> {
                        val secs = HOST_WINDOW_MS / 1000
                        val tip = if (generatedPwd) "\n同步密码：$roomPwd" else ""
                        context.toast(
                            when {
                                !hostedOk -> "无法在本机开房，也没找到对方房间，请检查 Wi-Fi$tip"
                                tried == 0 -> "已临时开放 ${secs} 秒，但没找到对方设备，请检查 Wi-Fi$tip"
                                else -> "已临时开放 ${secs} 秒，试过 $tried 个地址没连上，请核对密码$tip"
                            }
                        )
                        submitCurrentPager()
                    }
                }
            }
        }
    }

    private fun handshakeCandidates(pwd: String): List<Pair<String, String>> {
        val out = LinkedHashSet<Pair<String, String>>()
        if (ClipboardSyncServer.isRunning && ClipboardSyncServer.port > 0) {
            val self = "http://${ClipboardSyncServer.localAddress}:${ClipboardSyncServer.port}"
            val hostPwd = ClipboardSyncSettings.readSession()
                ?.takeIf { it.mode == "host" }?.password
            hostPwd?.let { out += self to it }
            out += self to pwd
        }
        val session = ClipboardSyncSettings.readSession()
        if (session != null && session.host.isNotBlank() && session.mode == "client") {
            ClipboardSyncSettings.rememberedPassword(session.host)?.let { out += session.host to it }
            out += session.host to (session.password.takeIf { it.isNotBlank() } ?: pwd)
            out += session.host to pwd
        }
        return out.toList()
    }

    private fun setSyncButtonBusy(busy: Boolean) {
        handshaking = busy
        ui.syncToggleButton.alpha = if (busy) 0.5f else 1f
    }

    /** 与原版完全一致的单一 Pager：整个窗口生命周期只建一个，
     *  pagingSourceFactory 每次 Room 失效时由 Paging 库重新调用，
     *  所以查询词变化只需调用 adapter.refresh()，不必重建 flow 订阅。 */
    private val clipboardEntriesPager by lazy {
        // 【锚点修复】enablePlaceholders 必须保持原版的默认 true：关掉占位符后，
        // 删除触发的 Paging 失效重载无法恢复滚动锚点，会把滚到第 100 条的列表
        // 直接拉回顶部（原版 PagingConfig(pageSize = 16) 就是默认 true）。
        Pager(PagingConfig(pageSize = 16)) {
            val q = currentQuery.trim()
            if (q.isNotEmpty()) ClipboardManager.search(q)
            else ClipboardManager.allEntries()
        }
    }
    private var adapterSubmitJob: Job? = null
    /** 每次「换查询词 / 分句后」上屏刷新：走 PagingDataAdapter.refresh()，
     *  复用同一条 flow.collect 订阅（原版结构），不取消正在进行的 submitData。 */
    private fun submitCurrentPager() {
        adapter.refresh()
    }

    private val adapter: ClipboardAdapter by lazy {
        object : ClipboardAdapter(
            theme,
            context.dp(clipboardEntryRadius.toFloat()),
            clipboardMaskSensitive
        ) {
            override fun onPin(id: Int) {
                service.lifecycleScope.launch { ClipboardManager.pin(id) }
            }

            override fun onUnpin(id: Int) {
                service.lifecycleScope.launch { ClipboardManager.unpin(id) }
            }

            override fun onEdit(id: Int) {
                AppUtil.launchClipboardEdit(context, id)
            }

            override fun onSegment(entry: ClipboardEntry) {
                service.lifecycleScope.launch {
                    if (segmentGroupId > 0) {
                        val oldGid = segmentGroupId
                        segmentGroupId = 0
                        ClipboardManager.purgeGroup(oldGid)
                    }
                    val groupId = ClipboardManager.segmentToGroup(entry.id)
                    if (groupId < 0) {
                        context.toast(R.string.segment_single)
                        submitCurrentPager()
                        return@launch
                    }
                    segmentGroupId = groupId
                    submitCurrentPager()
                }
            }

            override fun onShare(entry: ClipboardEntry) {
                val target = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, entry.text)
                }
                val chooser = Intent.createChooser(target, null).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                service.startActivity(chooser)
            }

            override fun onDelete(id: Int) {
                service.lifecycleScope.launch {
                    ClipboardManager.delete(id)
                    showDeletedSnackbar(id)
                }
            }

            override fun onPaste(entry: ClipboardEntry) {
                PasteGateway.paste(PasteSource.Panel, entry.text, entry)
                if (clipboardReturnAfterPaste) windowManager.attachWindow(KeyboardWindow)
            }
        }
    }

    private val ui by lazy {
        ClipboardUi(context, theme).apply {
            recyclerView.apply {
                val staggered = StaggeredGridLayoutManager(2, StaggeredGridLayoutManager.VERTICAL)
                layoutManager = staggered
                adapter = this@ClipboardWindow.adapter
                // 0 宽子项必须在绘制前修好：挂 OnPreDraw，渲染前检查所有子项，
                // 发现宽度为 0 就按同列正常宽度重新 measure/layout，并返回 false
                // 取消这一帧（下一帧即为正确画面）。
                viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        var zero = 0
                        for (i in 0 until childCount) {
                            if (getChildAt(i).width <= 0) {
                                zero++
                            }
                        }
                        if (zero == 0) return true
                        healZeroWidth()
                        return false
                    }
                })
                // 使用默认的 DefaultItemAnimator 动画。
            }
            ItemTouchHelper(object : ItemTouchHelper.Callback() {
                override fun getMovementFlags(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder
                ): Int {
                    return makeMovementFlags(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT)
                }

                override fun onMove(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder,
                    target: RecyclerView.ViewHolder
                ): Boolean {
                    return false
                }

                override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                    val entry = adapter.getEntryAt(viewHolder.bindingAdapterPosition) ?: return
                    service.lifecycleScope.launch {
                        ClipboardManager.delete(entry.id)
                        showDeletedSnackbar(entry.id)
                    }
                }
            }).attachToRecyclerView(recyclerView)
            enableUi.enableButton.setOnClickListener {
                clipboardEnabledPref.setValue(true)
            }
            deleteAllButton.setOnClickListener {
                service.lifecycleScope.launch {
                    promptDeleteAll(ClipboardManager.haveUnpinned())
                }
            }
            // 图片剪贴板插件入口（图标）
            imageToggleButton.setOnClickListener {
                val available = PluginHost.snapshot().any {
                    it.manifest.id == ClipImagePlugin.PLUGIN_ID && it.manifest.action == "panel"
                }
                if (available) {
                    windowManager.attachWindow(PluginPanelWindow(ClipImagePlugin.PLUGIN_ID))
                } else {
                    context.toast("图片剪贴板插件不可用")
                }
            }
            syncToggleButton.setOnClickListener { quickSyncHandshake() }
            searchToggleButton.setOnClickListener {
                if (currentQuery.isNotEmpty()) {
                    currentQuery = ""
                    ClipboardSearchResult.keyword = ""
                    updateSearchButtonState()
                    submitCurrentPager()
                } else {
                    AppUtil.launchClipboardSearch(context)
                }
            }
        }
    }

    override fun onCreateView(): View = ui.root

    private var promptMenu: PopupMenu? = null

    private fun promptDeleteAll(skipPinned: Boolean) {
        promptMenu?.dismiss()
        promptMenu = PopupMenu(context, ui.deleteAllButton).apply {
            menu.add(buildSpannedString {
                bold {
                    color(context.styledColorOrDefault(android.R.attr.colorAccent, theme.genericActiveForegroundColor)) {
                        append(context.getString(if (skipPinned) R.string.delete_all_except_pinned else R.string.delete_all_pinned_items))
                    }
                }
            }).isEnabled = false
            menu.add(android.R.string.cancel)
            menu.item(android.R.string.ok) {
                service.lifecycleScope.launch {
                    val ids = ClipboardManager.deleteAll(skipPinned)
                    if (ids.isNotEmpty()) showDeletedSnackbar(*ids)
                }
            }
            setOnDismissListener {
                if (it === promptMenu) promptMenu = null
            }
            show()
        }
    }

/** 待撤销的条目 id 队列；「撤销」按下去时把整批恢复。 */
    private val pendingDeleteIds = arrayListOf<Int>()

    /**
     * 把被测量成 0 宽的条目子项按所在列的正常宽度重新 measure + layout。
     * StaggeredGridLayoutManager 重排后个别子项的 lp 仍是 MATCH_PARENT(-1)，
     * 但 measuredWidth/width 都是 0；此时 requestLayout() 不会再重新测量这个子项。
     * 这里用同列正常子项的列宽/列左边界给它补一次精确测量和落位。
     */
    private fun healZeroWidth() {
        val rv = ui.recyclerView
        if (rv.width <= 0) return
        val spanWidth = IntArray(2) { 0 }
        val spanLeft = IntArray(2) { -1 }
        for (i in 0 until rv.childCount) {
            val c = rv.getChildAt(i)
            if (c.width <= 0) continue
            val s = (c.layoutParams as? StaggeredGridLayoutManager.LayoutParams)?.spanIndex ?: 0
            if (spanWidth[s] == 0) {
                spanWidth[s] = c.width
                spanLeft[s] = c.left
            }
        }
        var healed = 0
        for (i in 0 until rv.childCount) {
            val c = rv.getChildAt(i)
            if (c.width > 0) continue
            val s = (c.layoutParams as? StaggeredGridLayoutManager.LayoutParams)?.spanIndex ?: 0
            val w = spanWidth[s]
            val l = spanLeft[s]
            if (w <= 0 || l < 0) continue
            val h = c.height
            if (h <= 0) continue
            c.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
            )
            c.layout(l, c.top, l + w, c.top + h)
            healed++
        }
        if (healed > 0) rv.invalidate()
    }

    /** 删除完成后调用的 Snackbar：与原版一致，带「撤销」按钮。 */
    @SuppressLint("RestrictedApi")
    private fun showDeletedSnackbar(vararg ids: Int) {
        ids.forEach { pendingDeleteIds.add(it) }
        val str = context.resources.getString(R.string.num_items_deleted, pendingDeleteIds.size)
        snackbarInstance = Snackbar.make(snackbarCtx, ui.root, str, Snackbar.LENGTH_LONG)
            .setBackgroundTint(theme.popupBackgroundColor)
            .setTextColor(theme.popupTextColor)
            .setActionTextColor(theme.genericActiveBackgroundColor)
            .setAction(R.string.undo) {
                service.lifecycleScope.launch {
                    ClipboardManager.undoDelete(*pendingDeleteIds.toIntArray())
                    pendingDeleteIds.clear()
                }
            }
            .addCallback(object : Snackbar.Callback() {
                override fun onDismissed(transientBottomBar: Snackbar, event: Int) {
                    if (snackbarInstance === transientBottomBar) snackbarInstance = null
                    // 【按原版】Snackbar 自然消失/被划掉时只调 ClipboardManager.realDelete()。
                    // 【锚点修复】这里原来还多调了一次 adapter.refresh()：refresh 会让
                    // Paging 从头重载第一页（itemCount 先缩到第一页大小），RecyclerView
                    // 把滚动位置 clamp 回顶部——「在第 100 条删除，列表弹回顶部」就是它。
                    // 删除本身已经由 Room 失效传播到 PagingSource，不需要 refresh。
                    when (event) {
                        BaseCallback.DISMISS_EVENT_SWIPE,
                        BaseCallback.DISMISS_EVENT_TIMEOUT -> {
                            service.lifecycleScope.launch {
                                ClipboardManager.realDelete()
                                pendingDeleteIds.clear()
                            }
                        }
                        // 【按原版】MANUAL（snackbarInstance?.dismiss()，如切窗时）不触发
                        // realDelete+refresh，避免一次多余的 Room 失效 → 全量重载 → 动画
                        // 重启（这是「多次重排/动画乱」的放大器之一）。
                        BaseCallback.DISMISS_EVENT_MANUAL,
                        BaseCallback.DISMISS_EVENT_ACTION,
                        BaseCallback.DISMISS_EVENT_CONSECUTIVE -> {
                            // 用户点了「撤销」或又删了别的：交给上面对应的路径处理
                        }
                    }
                }
            }).apply {
                val hMargin = snackbarCtx.dp(24)
                val vMargin = snackbarCtx.dp(16)
                view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    leftMargin = hMargin
                    rightMargin = hMargin
                    bottomMargin = vMargin
                }
                ((view as FrameLayout).getChildAt(0) as com.google.android.material.snackbar.SnackbarContentLayout).apply {
                    messageView.letterSpacing = 0f
                    actionView.letterSpacing = 0f
                }
                show()
            }
    }

    private fun updateSearchButtonState() {
        ui.searchToggleButton.setImageResource(
            if (currentQuery.isNotEmpty()) R.drawable.ic_baseline_close_24
            else R.drawable.ic_baseline_search_24
        )
        ui.searchToggleButton.contentDescription = context.getString(
            if (currentQuery.isNotEmpty()) R.string.clipboard_search_cancel_filter
            else R.string.clipboard_search
        )
    }

    override fun onAttached() {
        currentQuery = ClipboardSearchResult.keyword
        updateSearchButtonState()
        val isEmpty = ClipboardManager.itemCount == 0
        val isListening = clipboardEnabledPref.getValue()
        val initialState = when {
            !isListening -> EnableListening
            isEmpty -> AddMore
            else -> Normal
        }
        stateMachine = ClipboardStateMachine.new(initialState, isEmpty, isListening) {
            ui.switchUiByState(it)
        }
        ui.switchUiByState(initialState)
        // 与原版逐行一致：LoadState 监听 + 一次性 flow.collect。
        adapter.addLoadStateListener {
            val empty = it.append.endOfPaginationReached && adapter.itemCount < 1
            stateMachine.push(ClipboardDbUpdated, ClipboardDbEmpty to empty)
        }
        adapterSubmitJob = service.lifecycleScope.launch {
            clipboardEntriesPager.flow.collect {
                adapter.submitData(it)
            }
        }
        clipboardEnabledPref.registerOnChangeListener(clipboardEnabledListener)
    }
    override fun onDetached() {
        // 【修复】窗口被拆下时把所有子项的 item 动画与属性动画收干净、复位，
        // 避免半程状态（alpha=0 / ty≠0）跟着回收视图进池，下次复用变成
        // 永久透明的空洞条目。
        try {
            ui.recyclerView.itemAnimator?.run {
                endAnimations()
                isRunning
            }
            for (i in 0 until ui.recyclerView.childCount) {
                val c = ui.recyclerView.getChildAt(i)
                c.animate().cancel()
                c.alpha = 1f
                c.translationX = 0f
                c.translationY = 0f
                c.scaleX = 1f
                c.scaleY = 1f
            }
        } catch (_: Throwable) {
        }
        clipboardEnabledPref.unregisterOnChangeListener(clipboardEnabledListener)
        adapter.onDetached()
        adapterSubmitJob?.cancel()
        adapterSubmitJob = null
        promptMenu?.dismiss()
        snackbarInstance?.dismiss()
        if (segmentGroupId > 0) {
            val gid = segmentGroupId
            segmentGroupId = 0
            service.lifecycleScope.launch { ClipboardManager.purgeGroup(gid) }
        }
    }

    override val title: String by lazy {
        context.getString(R.string.clipboard)
    }

    override val anchorExtensionStart = true

    override fun onCreateBarExtension(): View = ui.extension
}
