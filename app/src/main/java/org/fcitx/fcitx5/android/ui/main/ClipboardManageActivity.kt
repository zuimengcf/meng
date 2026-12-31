/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ScrollView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import org.fcitx.fcitx5.android.data.clipboard.ClipboardGroupDialog
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.addTextChangedListener
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncState
import org.fcitx.fcitx5.android.data.UserDataManager
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.ClipboardPeerSync
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncForegroundService
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncNotifications
import org.fcitx.fcitx5.android.data.clipboard.PluginDataSync
import org.fcitx.fcitx5.android.data.webdav.WebDavClipboardDelta
import org.fcitx.fcitx5.android.data.webdav.WebDavCrypto
import org.fcitx.fcitx5.android.data.webdav.WebDavSyncManager
import org.fcitx.fcitx5.android.data.webdav.WebDavSyncStore
import org.fcitx.fcitx5.android.data.clipboard.RimeLexiconSync
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.databinding.ActivityClipboardManageBinding
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp
import splitties.views.topPadding
import java.io.File

/** Full-screen clipboard: group filters, list tools and a separate stateful room panel. */
class ClipboardManageActivity : AppCompatActivity() {

    private lateinit var binding: ActivityClipboardManageBinding
    private val scope get() = lifecycleScope
    private val syncUiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastListFingerprint = ""
    private var selectedGroup = 0 // 0=全部，-1=未分组，>0=分组 ID
    private var groupSignature = ""
    private var loadGeneration = 0
    private var displayedGeneration = -1
    private var dragging = false
    private var syncing = false
    private var advancedMode = false
    private var advancedFilter = 0 // 0=有效条目，1=已删除，2=全部，3=未同步，4=已同步，5=可能送达/未知
    private var searchQuery = ""
    private var searchExpanded = false
    private val advancedGesture = ClipboardAdvancedGesture()
    private var displayedEntries: List<ClipboardEntry> = emptyList()
    private var roomDialog: AlertDialog? = null
    private var roomDialogStatus: TextView? = null
    private var roomDialogMode = ""
    private val pagePrefs by lazy { getSharedPreferences("clipboard_manage_ui", MODE_PRIVATE) }
    private val syncUiRefresh = object : Runnable {
        override fun run() {
            refreshSyncUI()
            refreshEntriesIfChanged()
            maybeShowIncomingPairing()
            syncUiHandler.postDelayed(this, 1000L)
        }
    }

    private fun refreshEntriesIfChanged() {
        if (binding.clipboardManageList.scrollState != RecyclerView.SCROLL_STATE_IDLE) return
        scope.launch {
            val fingerprint = withContext(Dispatchers.IO) { org.fcitx.fcitx5.android.data.clipboard.ClipboardSnapshotStore.fingerprint() +
                    ":" + ClipboardManager.receiptRevision() + if (advancedMode) ":" + ClipboardManager.advancedEntries().joinToString { "${it.id}:${it.hasBeenSynced}:${it.syncExposurePending}" } else "" }
            if (fingerprint != lastListFingerprint) {
                lastListFingerprint = fingerprint
                loadEntries()
            }
        }
    }

    private lateinit var adapter: ClipboardManageAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper
    /** 列表排序模式：0=最新在上（时间倒序） 1=置顶优先 2=自定义拖拽顺序 */
    private var sortMode = 0


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sortMode = (savedInstanceState?.getInt("sortMode") ?: pagePrefs.getInt("sortMode", 0)).coerceIn(0, 7)
        selectedGroup = savedInstanceState?.getInt("selectedGroup") ?: pagePrefs.getInt("selectedGroup", 0)
        binding = ActivityClipboardManageBinding.inflate(layoutInflater)
        setContentView(binding.root)

        enableEdgeToEdge()
        // 处理状态栏/导航栏 insets：顶栏顶部避开状态栏，列表底部避开手势导航条
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val statusBars = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            binding.clipboardManageTopbar.topPadding = statusBars.top
            binding.clipboardManageList.updatePadding(bottom = dp(88) + navBars.bottom)
            binding.clipboardManageFab.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                rightMargin = dp(16) + navBars.right
                bottomMargin = dp(16) + navBars.bottom
            }
            windowInsets
        }

        advancedMode = savedInstanceState?.getBoolean("advancedMode") ?: false
        advancedFilter = (savedInstanceState?.getInt("advancedFilter") ?: 0).coerceIn(0, 5)
        searchQuery = savedInstanceState?.getString("clipboardSearch").orEmpty()
        searchExpanded = savedInstanceState?.getBoolean("clipboardSearchExpanded") ?: searchQuery.isNotBlank()
        updateAdvancedTitle()
        binding.clipboardManageTitle.setOnClickListener {
            if (advancedGesture.tap(android.os.SystemClock.elapsedRealtime())) {
                advancedMode = true
                updateAdvancedTitle()
                toast("已进入高级模式：可查看同步状态、删除标记及恢复操作")
                loadEntries()
            }
        }
        binding.clipboardManageSearch.setText(searchQuery)
        binding.clipboardManageSearch.addTextChangedListener {
            searchQuery = it?.toString().orEmpty().trim()
            loadEntries()
        }
        binding.clipboardManageSearchToggle.setOnClickListener { setSearchExpanded(true) }
        binding.clipboardManageSearchClose.setOnClickListener { setSearchExpanded(false) }
        binding.clipboardManageAdvancedFilter.setOnClickListener { showAdvancedFilter() }
        binding.clipboardManageSearchRow.visibility = if (searchExpanded) View.VISIBLE else View.GONE
        binding.clipboardManageSearchToggle.visibility = if (searchExpanded) View.GONE else View.VISIBLE
        binding.clipboardManageBack.setOnClickListener { finish() }

        adapter = ClipboardManageAdapter(
            this,
            AppPrefs.getInstance().clipboard.clipboardMaskSensitive.getValue(),
            onClick = { entry -> if (advancedMode || entry.deleted) showAdvancedEntry(entry) else onEntryClick(entry) },
            onShare = { entry -> shareEntry(entry) },
            onDelete = { entry -> confirmDelete(entry) },
            onStartDrag = { holder ->
                if (canDragEntries()) {
                    dragging = true
                    itemTouchHelper.startDrag(holder)
                } else toast("请退出高级模式、清除搜索，并在「全部」中选择自定义排序后拖动")
            },
            metadata = { entry -> if (advancedMode) entryMetadata(entry) else "" },
            onDetails = { entry -> if (advancedMode) showAdvancedEntry(entry) }
        )
        binding.clipboardManageList.adapter = adapter
        binding.clipboardManageList.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)

        // 拖动排序：长按拖动手柄上下拖动，松手后持久化 sortOrder
        itemTouchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                return if (canDragEntries())
                    makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) else 0
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from in 0 until adapter.itemCount && to in 0 until adapter.itemCount) {
                    adapter.swap(from, to)
                }
                return true
            }

            override fun isLongPressDragEnabled() = false

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                if (dragging) { persistOrder(); dragging = false }
            }
        })
        itemTouchHelper.attachToRecyclerView(binding.clipboardManageList)

        // 顶部同步按钮：点击弹出同步操作菜单
        binding.clipboardManageSync.setOnClickListener { showSyncMenu() }

        // 右下角悬浮按钮 = 直接同步一次（用户预期就是「点一下同步」）。
        // 对等同步还没开时才弹菜单，那里才有「开启对等同步 / 配对设备」的入口。
        binding.clipboardManageFab.setOnClickListener {
            if (ClipboardPeerSync.running) syncAllPeers() else showSyncMenu()
        }
        binding.clipboardRoomCard.setOnClickListener { showSyncMenu() }
        binding.clipboardManageGroups.visibility = View.GONE
        binding.clipboardManageSort.setOnClickListener { promptSortMode() }

        refreshSyncUI()
        loadEntries()
        if (intent.getBooleanExtra("show_sync_result", false)) {
            binding.root.post { showLatestSyncResult() }
        }
        if (intent.getBooleanExtra("show_sync", false)) {
            binding.root.post { showSyncMenu() }
        }
    }

    private fun peerMode(): String = if (ClipboardPeerSync.running) "peer" else "idle"

    private fun peerStatus(): String = if (ClipboardPeerSync.running) {
        val paired = ClipboardPeerSync.trustedPeers().size
        val found = ClipboardPeerSync.devices().size
        "对等同步已开启 · 已配对 $paired 台 · 发现 $found 台"
    } else "未开启对等同步"

    private fun peerDetail(): String = if (ClipboardPeerSync.running) {
        val me = ClipboardPeerSync.node?.deviceId?.take(12) ?: ""
        "本机 ID：$me\n" +
            "与同一局域网内的设备配对后自动双向同步；\n" +
            "配对靠 6 位校验码，两端一致即完成。"
    } else "同一局域网内开启对等同步，和任意设备配对后双向同步文字与图片。"

    private fun refreshSyncUI() {
        updateAdvancedTitle()
        binding.clipboardManageSync.text = "对等同步"
        binding.clipboardRoomStatus.text = if (syncing) "正在同步…" else peerStatus()
        binding.clipboardRoomDetail.text = peerDetail()
        binding.clipboardManageFab.contentDescription = if (syncing) "同步进行中" else "立即同步"
        binding.clipboardManageFab.isEnabled = !syncing
        if (roomDialog?.isShowing == true) {
            roomDialogStatus?.text = peerStatus() + "\n\n" + peerDetail()
        }
    }

    /** 对等同步控制：设备发现 + 配对 + 立即同步。 */
    private fun showSyncMenu() {
        if (roomDialog?.isShowing == true) return
        val content = formContent()
        val status = TextView(this).apply {
            text = peerStatus() + "\n\n" + peerDetail()
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(12))
        }
        content.addView(status)
        val dialog = AlertDialog.Builder(this).setTitle("对等同步")
            .setView(scrollContent(content)).setNegativeButton("收起", null).create()
        fun action(label: String, callback: () -> Unit) {
            content.addView(androidx.appcompat.widget.AppCompatButton(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener { dialog.dismiss(); callback() }
            })
        }
        val lexOn = RimeLexiconSync.enabled
        action(if (lexOn) "用户词库同步：已开启 · ${lexiconStatus()}" else "用户词库同步：已关闭") { toggleLexiconSync() }
        if (lexOn && ClipboardPeerSync.running) action("立即同步词库") { doLexiconSync() }
        action("词库自动同步间隔：${lexiconAutoIntervalLabel()}") { pickLexiconAutoInterval() }
        action("无人在线自动关闭：${idleTimeoutLabel()}") { pickIdleTimeout() }
        action("插件数据同步（${PluginDataSync.enabledPlugins(this).size} 个已开启）") { showPluginDataSyncDialog() }
        action("WebDAV 云备份（在「同步备份」页管理）") {
            startActivity(Intent(this@ClipboardManageActivity, SyncBackupActivity::class.java))
        }
        if (ClipboardPeerSync.running) {
            action(if (syncing) "同步进行中" else "立即同步全部已配对设备") { syncAllPeers() }
            val pending = pendingPairingCount()
            action(if (pending > 0) "配对请求（$pending 个待确认）" else "配对 / 管理设备") { showPeerList() }
            action("关闭对等同步") {
                ClipboardPeerSync.stop()
                ClipboardSyncForegroundService.requestStop(this@ClipboardManageActivity)
                refreshSyncUI()
            }
        } else {
            action("开启对等同步") {
                ClipboardPeerSync.onDevices = { runOnUiThread { refreshSyncUI() } }
                ClipboardPeerSync.start(this@ClipboardManageActivity)
                ClipboardSyncForegroundService.start(this@ClipboardManageActivity)
                refreshSyncUI()
            }
        }
        action("同步历史与恢复") { showSyncHistory() }
        action("最近同步结果") { showLatestSyncResult() }
        action("剪切板操作日志") { showOperationLog() }
        content.addView(TextView(this).apply {
            text = "同一局域网内的设备：一方点「配对」→ 两端 6 位码一致即互相信任 → 之后双向同步文字与删除。无主从、无房间。"
            setPadding(0, dp(12), 0, dp(8))
            textSize = 13f
        })
        roomDialog = dialog
        roomDialogStatus = status
        dialog.setOnDismissListener { if (roomDialog === dialog) { roomDialog = null; roomDialogStatus = null } }
        dialog.show()
    }

    /** 已发现的设备列表：可配对 / 取消配对 / 单独同步。 */
    private fun showPeerList() {
        val found = ClipboardPeerSync.devices()
        val paired = ClipboardPeerSync.trustedPeers()
        val pairedIds = paired.map { it.deviceId }.toSet()
        val items = ArrayList<Pair<String, () -> Unit>>()
        for (d in found) {
            val tag = if (d.deviceId in pairedIds) "已配对" else "未配对"
            val label = "${d.alias.ifBlank { d.deviceId.take(8) }} · $tag · ${d.host}:${d.port}"
            items += label to {
                if (d.deviceId in pairedIds) {
                    AlertDialog.Builder(this).setTitle(d.alias)
                        .setMessage("设备 ID：${d.deviceId}\n指纹：${d.fingerprint.take(32)}…")
                        .setPositiveButton("立即同步") { _, _ -> syncWithPeer(d.deviceId, d.baseUrl) }
                        .setNeutralButton("取消配对") { _, _ -> ClipboardPeerSync.unpair(d.deviceId); refreshSyncUI() }
                        .setNegativeButton("关闭", null).show()
                } else {
                    requestPairing(d.baseUrl)
                }
            }
        }
        if (items.isEmpty()) {
            AlertDialog.Builder(this).setTitle("设备")
                .setMessage("未发现局域网内设备。请确认两台设备连接同一 Wi-Fi，且都已开启对等同步。")
                .setPositiveButton("关闭", null).show()
            return
        }
        val labels = items.map { it.first }.toTypedArray()
        AlertDialog.Builder(this).setTitle("设备（${items.size}）")
            .setItems(labels) { _, i -> items[i].second() }
            .setPositiveButton("关闭", null)
            .setNeutralButton("手动输入 IP") { _, _ -> promptManualPair() }
            .show()
    }
    /** P2-5：组播被路由器隔离时的兜底——手填「IP:端口」直接向该地址发起配对。 */
    private fun promptManualPair() {
        val input = android.widget.EditText(this).apply {
            hint = "例如 192.168.1.23 （端口默认 ${ClipboardPeerSync.DEFAULT_PORT}）"
            setSingleLine(true)
        }
        AlertDialog.Builder(this).setTitle("手动配对")
            .setMessage("对端设备需已开启对等同步。输入对端 IP（组播被路由器隔离时用）。")
            .setView(input)
            .setPositiveButton("配对") { _, _ ->
                val raw = input.text.toString().trim()
                val (host, port) = if (raw.contains(':')) {
                    raw.substringBeforeLast(':') to raw.substringAfterLast(':').toIntOrNull()
                } else raw to null
                if (host.isEmpty()) { toast("请输入 IP 地址"); return@setPositiveButton }
                requestPairing("http://$host:${port ?: ClipboardPeerSync.DEFAULT_PORT}")
            }
            .setNegativeButton("取消", null).show()
    }

    // ---------------- 配对：发起 / 被发起 ----------------

    /**
     * 向对端发起配对。
     *
     * 【必须在 IO 线程】localsync 走的是裸 Socket，Android 在主线程里会直接抛
     * NetworkOnMainThreadException；以前这里同步调用 startPairing，异常被 runCatching 吞掉
     * 后返回 null，用户看到的就是「配对发起失败」。
     */
    private fun requestPairing(baseUrl: String) {
        toast("正在配对…")
        scope.launch {
            val r = withContext(Dispatchers.IO) { ClipboardPeerSync.startPairing(baseUrl) }
            val p = r
            if (p == null) {
                toast("配对发起失败（对端不可达或版本不一致）")
                return@launch
            }
            AlertDialog.Builder(this@ClipboardManageActivity).setTitle("配对校验码")
                .setMessage("请确认对端显示的 6 位码与此一致：\n\n${p.code}\n\n" +
                    "对端：${p.peerName} (${p.fingerprint.take(16)}…)\n\n" +
                    "对了之后，请在对端也点一次「一致，信任」——两端都确认才能同步。")
                .setPositiveButton("一致，信任") { _, _ ->
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            ClipboardPeerSync.confirmPairing(p.peerId, acceptKeyChange = false) != null
                        }
                        toast(if (ok) "本机已信任对端；请在对端也确认" else "确认失败（身份密钥已变化）")
                        refreshSyncUI()
                    }
                }
                .setNegativeButton("取消", null).show()
        }
    }

    /** 正在显示的配对请求框对应的 peerId（防止 1 秒轮询反复弹同一个框）。 */
    private var pairingDialogPeerId: String? = null

    /** 对端发起的配对请求确认框（本机是「被配对」的一侧）。 */
    private fun showIncomingPairing(p: io.localsync.crypto.PendingPairing) {
        if (isFinishing || isDestroyed) return
        pairingDialogPeerId = p.peerId
        val changed = p.keyChanged
        val dialog = AlertDialog.Builder(this).setTitle("有设备请求配对")
            .setMessage("${p.peerName.ifBlank { p.peerId.take(8) }} 请求与这台设备配对。\n\n" +
                "请确认对方屏幕上显示的 6 位码与此一致：\n\n${p.code}\n\n" +
                "指纹：${p.fingerprint.take(16)}…" +
                (if (changed) "\n\n⚠ 这台设备的身份密钥和上次不同。" else ""))
            .setPositiveButton("一致，信任") { _, _ ->
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        ClipboardPeerSync.confirmPairing(p.peerId, acceptKeyChange = changed) != null
                    }
                    toast(if (ok) "已配对" else "确认失败，请重试")
                    refreshSyncUI()
                }
            }
            .setNegativeButton("拒绝") { _, _ -> ClipboardPeerSync.rejectPairing(p.peerId) }
            .setCancelable(false)
            .create()
        dialog.setOnDismissListener {
            if (pairingDialogPeerId == p.peerId) pairingDialogPeerId = null
        }
        dialog.show()
    }

    /** 页面存活期间每秒钟看一眼有没有新的配对请求。 */
    private fun maybeShowIncomingPairing() {
        if (isFinishing || isDestroyed || pairingDialogPeerId != null) return
        val p = ClipboardPeerSync.pendingIncoming().firstOrNull() ?: return
        showIncomingPairing(p)
    }

    /** 待确认的配对请求数量（显示在菜单里，让用户知道有人在等）。 */
    private fun pendingPairingCount(): Int = ClipboardPeerSync.pendingIncoming().size

    private fun syncAllPeers() {
        if (syncing) { toast("同步正在进行，请稍候"); return }
        syncing = true
        refreshSyncUI()
        scope.launch {
            val r = withContext(Dispatchers.IO) { ClipboardPeerSync.syncAll() }
            val ok = r.count { it.second.isSuccess }
            when {
                r.isEmpty() -> toast("还没有已配对的设备，先在菜单里配对")
                else -> toast("同步完成：$ok/${r.size} 台设备")
            }
            syncing = false
            refreshSyncUI()
        }
    }

    private fun syncWithPeer(peerId: String, baseUrl: String) {
        if (syncing) { toast("同步正在进行，请稍候"); return }
        syncing = true
        refreshSyncUI()
        scope.launch {
            val r = withContext(Dispatchers.IO) { ClipboardPeerSync.syncWith(peerId, baseUrl) }
            toast(if (r.isSuccess) "同步完成" else "同步失败：${r.exceptionOrNull()?.message?.take(60)}")
            syncing = false
            refreshSyncUI()
        }
    }

    private fun lexiconStatus(): String {
        val err = RimeLexiconSync.lastError
        val last = RimeLexiconSync.lastSyncAt
        return when {
            err != null -> "上次失败：${err.take(30)}"
            last > 0 -> "上次 " + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(last))
            else -> "尚未同步"
        }
    }

    private fun lexiconAutoIntervalLabel(): String {
        val min = RimeLexiconSync.autoIntervalMin()
        return if (min % 60 == 0) "${min / 60} 小时" else "$min 分钟"
    }

    /** 手动设置词库自动同步间隔：预设档位 + 自定义输入。 */
    private fun pickLexiconAutoInterval() {
        val options = listOf(5, 15, 30, 60, 120, 240, 720)
        val current = RimeLexiconSync.autoIntervalMin()
        val labels = options.map { min ->
            val label = if (min % 60 == 0) "${min / 60} 小时" else "$min 分钟"
            if (min == current) "$label（当前）" else label
        } + "自定义…"
        // 说明：部分 ROM（EMUI 等）AlertDialog 同时用 setMessage + setItems 时列表不渲染，
        // 改为自定义 View：说明 TextView + ListView，保证档位列表可见可点。
        val pad = (resources.displayMetrics.density * 16).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(TextView(this).apply {
            text = "两次自动词库同步的最小间隔（本机设置，不与对端协商）。" +
                "实际频率不会高于对端同步频率；手动「立即同步词库」不受此限制。当前：${lexiconAutoIntervalLabel()}"
            setPadding(pad, pad / 2, pad, pad / 2)
        })
        val list = android.widget.ListView(this)
        list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        val dialog = AlertDialog.Builder(this)
            .setTitle("词库自动同步间隔")
            .setNegativeButton("取消", null)
            .create()
        list.setOnItemClickListener { _, _, which, _ ->
            dialog.dismiss()
            if (which < options.size) {
                RimeLexiconSync.setAutoIntervalMin(options[which])
                toast("已设为 ${lexiconAutoIntervalLabel()}")
                roomDialog?.dismiss(); showSyncMenu()
            } else {
                promptCustomInterval()
            }
        }
        dialog.setView(box.apply { addView(list) })
        dialog.show()
    }

    private fun promptCustomInterval() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "${RimeLexiconSync.MIN_AUTO_INTERVAL_MIN}-${RimeLexiconSync.MAX_AUTO_INTERVAL_MIN} 分钟"
            setText(RimeLexiconSync.autoIntervalMin().toString())
        }
        AlertDialog.Builder(this).setTitle("自定义间隔（分钟）")
            .setView(input)
            .setPositiveButton("确定") { _, _ ->
                val min = input.text.toString().toIntOrNull() ?: run { toast("请输入数字"); return@setPositiveButton }
                if (min < RimeLexiconSync.MIN_AUTO_INTERVAL_MIN || min > RimeLexiconSync.MAX_AUTO_INTERVAL_MIN) {
                    toast("范围 ${RimeLexiconSync.MIN_AUTO_INTERVAL_MIN}-${RimeLexiconSync.MAX_AUTO_INTERVAL_MIN} 分钟")
                    return@setPositiveButton
                }
                RimeLexiconSync.setAutoIntervalMin(min)
                toast("已设为 ${lexiconAutoIntervalLabel()}")
                roomDialog?.dismiss(); showSyncMenu()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    /** 无人在线自动关闭的档位文案。 */
    private fun idleTimeoutLabel(): String {
        val min = ClipboardPeerSync.idleTimeoutMin()
        return when {
            min <= 0 -> "永不"
            min % 60 == 0 -> "${min / 60} 小时"
            else -> "$min 分钟"
        }
    }
    /** 选择「多久没设备在线就自动关闭对等同步」。 */
    private fun pickIdleTimeout() {
        val options = listOf(5, 15, 30, 60, 120, 240, 720, 0)
        val current = ClipboardPeerSync.idleTimeoutMin()
        val labels = options.map { min ->
            val label = when {
                min <= 0 -> "永不"
                min % 60 == 0 -> "${min / 60} 小时"
                else -> "$min 分钟"
            }
            if (min == current) "$label（当前）" else label
        } + "自定义…"
        val pad = (resources.displayMetrics.density * 16).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(TextView(this).apply {
            text = "局域网里一直没有设备在线时，到点自动关闭对等同步（好让前台服务与 Wi-Fi 锁一起退出，省电）。" +
                "有设备在线就重新计时；选「永不」则一直开着。当前：${idleTimeoutLabel()}"
            setPadding(pad, pad / 2, pad, pad / 2)
        })
        val list = android.widget.ListView(this)
        list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        val dialog = AlertDialog.Builder(this)
            .setTitle("无人在线自动关闭")
            .setNegativeButton("取消", null)
            .create()
        list.setOnItemClickListener { _, _, which, _ ->
            dialog.dismiss()
            if (which < options.size) {
                ClipboardPeerSync.setIdleTimeoutMin(options[which])
                toast("已设为 ${idleTimeoutLabel()}")
                roomDialog?.dismiss(); showSyncMenu()
            } else {
                promptCustomIdleTimeout()
            }
        }
        dialog.setView(box.apply { addView(list) })
        dialog.show()
    }
    private fun promptCustomIdleTimeout() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "0 = 永不，或 ${ClipboardPeerSync.MIN_IDLE_TIMEOUT_MIN}-${ClipboardPeerSync.MAX_IDLE_TIMEOUT_MIN} 分钟"
            setText(ClipboardPeerSync.idleTimeoutMin().toString())
        }
        AlertDialog.Builder(this).setTitle("自定义自动关闭时长（分钟）")
            .setView(input)
            .setPositiveButton("确定") { _, _ ->
                val min = input.text.toString().toIntOrNull() ?: run { toast("请输入数字"); return@setPositiveButton }
                if (min != 0 && (min < ClipboardPeerSync.MIN_IDLE_TIMEOUT_MIN || min > ClipboardPeerSync.MAX_IDLE_TIMEOUT_MIN)) {
                    toast("范围 ${ClipboardPeerSync.MIN_IDLE_TIMEOUT_MIN}-${ClipboardPeerSync.MAX_IDLE_TIMEOUT_MIN} 分钟，或 0 永不关闭")
                    return@setPositiveButton
                }
                ClipboardPeerSync.setIdleTimeoutMin(min)
                toast("已设为 ${idleTimeoutLabel()}")
                roomDialog?.dismiss(); showSyncMenu()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }
    /** 词库开关：切换后把新的过滤规则推给节点（关闭 = 整棵 sync/ 目录不共享也不落地）。 */
    private fun toggleLexiconSync() {
        if (RimeLexiconSync.enabled) {
            RimeLexiconSync.enabled = false
            ClipboardPeerSync.applyLexiconFilters()
            toast("已关闭用户词库同步（已同步的词保留在本机）")
            return
        }
        AlertDialog.Builder(this).setTitle("开启用户词库同步？")
            .setMessage("会把 Rime 的 sync/ 目录（只限 *.userdb.txt 与 custom_phrase.dict.yaml）随对等同步搬运，" +
                "由 Rime 自己合并词频，不会互相覆盖。两端都需要开启。" +
                "合并只在键盘收起时进行。建议先在两台设备上点一次「立即同步词库」核对结果，再长期使用。")
            .setPositiveButton("开启") { _, _ ->
                RimeLexiconSync.enabled = true
                RimeLexiconSync.resetAutoAttempt()
                ClipboardPeerSync.applyLexiconFilters()
                toast("已开启，可点「立即同步词库」")
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    /**
     * 插件数据同步设置：列出已安装插件（原生 + 外部），逐个开关。
     *
     * 同步的是插件目录里的「用户数据」（图片剪贴板的 index + images、脚本插件的 store.json …），
     * 不是插件本体（manifest.json / plugin.js / 词典等由 .meng 包装的东西）。
     */
    private fun showPluginDataSyncDialog() {
        val plugins = withContextPluginList()
        if (plugins.isEmpty()) { toast("还没有安装任何插件"); return }
        val enabled = PluginDataSync.enabledPlugins(this)
        val labels = plugins.map { (id, name) ->
            (if (id in enabled) "✅ " else "☐ ") + name
        }.toTypedArray()
        val checked = plugins.map { it.first in enabled }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("插件数据同步")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val (id, name) = plugins[which]
                PluginDataSync.setEnabled(id, isChecked, this)
                ClipboardPeerSync.applyPluginDataSync(id, isChecked, this)
                toast(if (isChecked) "已开启「$name」的数据同步" else "已关闭「$name」的数据同步")
            }
            .setPositiveButton("完成") { _, _ ->
                // 关闭的插件退回 OFF 过滤，开启的补齐规则（toggle 里已即时生效，这里兜一次）
                ClipboardPeerSync.node?.let { PluginDataSync.applyFilters(it, this) }
                if (roomDialog?.isShowing == true) { roomDialog?.dismiss(); showSyncMenu() }
            }
            .setMessage("只同步插件自己的用户数据（图片、索引、store.json 等），不同步插件本体。\n" +
                "关闭后该插件的目录不再与本机之外交换内容。")
            .setNegativeButton("取消", null)
            .show()
    }

    /** 已装插件列表（id 到显示名）。读取失败时返回空表。 */
    private fun withContextPluginList(): List<Pair<String, String>> = runCatching {
        org.fcitx.fcitx5.android.plugin.PluginHost.snapshot().map { it.manifest.id to it.manifest.name }
    }.getOrDefault(emptyList())

    /** 手动同步词库：先让 Rime 导出本机快照，再与已配对设备同步，最后等对端快照回来后再合并。 */
    private fun doLexiconSync() {
        if (!ClipboardPeerSync.running) { toast("请先开启对等同步"); return }
        val peers = ClipboardPeerSync.trustedPeers()
        if (peers.isEmpty()) { toast("还没有已配对的设备"); return }
        toast("正在同步词库…")
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    RimeLexiconSync.prepare()?.let { return@runCatching "prep: $it" }
                    if (!RimeLexiconSync.mergeAndExport()) return@runCatching "键盘显示中，词库合并已推迟到键盘收起后"
                    val synced = ClipboardPeerSync.syncAll()
                    val ok = synced.count { it.second.isSuccess }
                    if (ok == 0) "对端同步失败：${synced.firstOrNull()?.second?.exceptionOrNull()?.message?.take(40) ?: "无响应"}"
                    else "词库同步完成（$ok/${synced.size} 台设备）"
                }
            }
            r.onSuccess { toast(it) }.onFailure { toast("词库同步失败：${it.message ?: it.javaClass.simpleName}") }
            refreshSyncUI()
        }
    }








    private fun showOperationLog() {
        scope.launch {
            val rows = withContext(Dispatchers.IO) {
                org.fcitx.fcitx5.android.data.clipboard.ClipboardAuditLog.recent()
            }
            val format = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
            val message = buildString {
                append("仅记录动作、时间和数量，不记录正文、图片或分组名。日志保留 30 天，最多 1000 条。\n\n")
                append("删除内容默认可恢复 7 天；到期清除正文与图片，仅留同步删除标记。\n\n")
                if (rows.isEmpty()) append("暂无操作记录（升级前操作不追溯）")
                rows.forEach { row ->
                    append(format.format(java.util.Date(row.timestamp))).append("  ")
                    append(org.fcitx.fcitx5.android.data.clipboard.ClipboardAuditPolicy.label(row.action))
                    append(" × ").append(row.count).append('\n')
                }
            }
            val text = TextView(this@ClipboardManageActivity).apply {
                this.text = message
                setTextIsSelectable(true)
                setPadding(dp(20), dp(12), dp(20), dp(12))
            }
            AlertDialog.Builder(this@ClipboardManageActivity).setTitle("剪切板操作日志")
                .setView(ScrollView(this@ClipboardManageActivity).apply { addView(text) })
                .setPositiveButton("关闭", null)
                .setNeutralButton("清空日志") { _, _ ->
                    AlertDialog.Builder(this@ClipboardManageActivity).setTitle("清空操作日志？")
                        .setMessage("仅清空此设备的操作记录，不删除剪切板内容，不影响同步。")
                        .setNegativeButton("取消", null).setPositiveButton("清空") { _, _ ->
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    org.fcitx.fcitx5.android.data.clipboard.ClipboardAuditLog.clear()
                                }
                                toast("操作日志已清空")
                            }
                        }.show()
                }.show()
        }
    }

    private fun showLatestSyncResult() {
        val result = ClipboardSyncNotifications.latest()
        if (result == null) { toast("暂无同步结果"); return }
        val time = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(result.timestamp))
        AlertDialog.Builder(this).setTitle("最近同步结果 · $time")
            .setMessage(result.detailText()).setPositiveButton("知道了", null)
            .setNeutralButton("最近20次") { _, _ -> showRecentSyncResults() }.show()
    }

    private fun showRecentSyncResults() {
        val results = ClipboardSyncNotifications.recent()
        val formatter = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
        AlertDialog.Builder(this).setTitle("最近的同步变动")
            .setItems(results.map { "${formatter.format(java.util.Date(it.timestamp))}\n${it.headline()}" }.toTypedArray()) { _, index ->
                AlertDialog.Builder(this).setTitle("同步变动明细")
                    .setMessage(results[index].detailText()).setPositiveButton("知道了", null).show()
            }.setNegativeButton("关闭", null).show()
    }

    private fun showSyncHistory() {
        scope.launch {
            val rows = withContext(Dispatchers.IO) {
                // Manager.revisions() applies ClipboardRevisionRecovery, including image
                // file/private-path checks. Do not resurrect the old deleted==false filter.
                ClipboardManager.revisions().sortedByDescending { it.ts }
            }
            if (rows.isEmpty()) { toast("暂无可恢复的历史版本"); return@launch }
            val formatter = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
            val labels = rows.map { row ->
                val value = row.entry?.let { if (it.sensitive) "敏感内容（点选查看）" else if (it.type.startsWith("image/")) "[图片] ${it.text}" else it.text }
                    ?: "[分组] ${row.group?.name.orEmpty()}"
                "${formatter.format(java.util.Date(row.ts))} · ${value.replace('\n', ' ').take(64)}"
            }.toTypedArray()
            AlertDialog.Builder(this@ClipboardManageActivity)
                .setTitle("同步历史与恢复（${rows.size} 个版本）")
                .setItems(labels) { _, index ->
                    val revision = rows[index]
                    val description = revision.entry?.text ?: "分组：${revision.group?.name.orEmpty()}"
                    AlertDialog.Builder(this@ClipboardManageActivity)
                        .setTitle("恢复这个历史版本？")
                        .setMessage("从未同步的内容会彻底删除；已同步、可能已送达或旧状态不明的正文和图像保留 7 天可恢复，过期后仅留空墓碑且不能恢复。\n\n恢复会产生一个新版本并同步到在线设备；不会清除其他历史。\n\n$description")
                        .setPositiveButton("恢复") { _, _ ->
                            scope.launch {
                                val result = runCatching { withContext(Dispatchers.IO) { ClipboardManager.restoreRevision(revision.id) } }
                                if (result.getOrDefault(false)) { toast("历史版本已恢复，等待在线同步"); loadEntries() }
                                else toast("未能恢复：${result.exceptionOrNull()?.message ?: "图片源或历史记录缺失"}")
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null).show()
                }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    /** 分享条目：文字走 ACTION_SEND text/plain，图片走 ACTION_SEND 图片类型（content URI 授权读取）。 */
    private fun shareEntry(entry: ClipboardEntry) {
        val isImage = entry.type.startsWith("image/") && entry.imagePath != null
        val intent = Intent(Intent.ACTION_SEND)
        intent.type = if (isImage) entry.type else "text/plain"
        if (isImage) {
            val file = File(entry.imagePath!!)
            if (!file.exists()) { toast("图片文件不存在"); return }
            val uri = buildImageContentUri(file) ?: Uri.fromFile(file)
            intent.putExtra(Intent.EXTRA_STREAM, uri)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newUri(contentResolver, entry.text, uri)
        } else {
            intent.putExtra(Intent.EXTRA_TEXT, entry.text)
        }
        val chooser = Intent.createChooser(intent, getString(R.string.share))
        runCatching { startActivity(chooser) }
            .onFailure { toast("分享失败") }
    }

    /** 条目点击：图片→弹出预览大图；文本→打开编辑页。 */
    private fun onEntryClick(entry: ClipboardEntry) {
        val isImage = entry.type.startsWith("image/") && entry.imagePath != null
        if (isImage) {
            previewImage(entry)
        } else {
            AppUtil.launchClipboardEdit(this, entry.id)
        }
    }

    /** 弹出图片预览对话框，底部提供「复制到剪贴板」按钮。 */
    private fun previewImage(entry: ClipboardEntry) {
        val file = File(entry.imagePath!!)
        if (!file.exists()) {
            toast("图片文件不存在")
            return
        }
        val imageView = android.widget.ImageView(this).apply {
            setImageURI(Uri.fromFile(file))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            maxHeight = (resources.displayMetrics.heightPixels * 0.6f).toInt()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.clipboard_image_preview_title)
            .setView(imageView)
            .setPositiveButton(R.string.clipboard_image_copy) { _, _ -> copyImageToClipboard(entry) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 复制图片到系统剪贴板（用 FileProvider content URI，确保目标可读；并抑制重复捕获）。 */
    private fun copyImageToClipboard(entry: ClipboardEntry) {
        val ok = ClipboardManager.copyImageToSystemClipboard(entry.imagePath!!, entry.text)
        toast(if (ok) R.string.clipboard_image_copied else R.string.clipboard_copy_failed)
    }

    /** 用应用 FileProvider 构造图片的可读 content URI（file:// 对目标不可读，DocumentsProvider 有权限问题）。 */
    private fun buildImageContentUri(file: File): Uri? {
        return try {
            androidx.core.content.FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                file,
            )
        } catch (e: Exception) {
            null
        }
    }

    private val advancedFilterNames = arrayOf("有效条目", "已删除标记", "全部（含删除）", "未同步", "已同步", "可能送达/状态不明")

    private fun updateAdvancedTitle() {
        binding.clipboardManageTitle.text = if (advancedMode) "全屏剪贴板 · 高级" else "全屏剪贴板"
        binding.clipboardManageAdvancedFilter.visibility = if (advancedMode) View.VISIBLE else View.GONE
    }

    private fun setSearchExpanded(expanded: Boolean) {
        searchExpanded = expanded
        binding.clipboardManageSearchRow.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.clipboardManageSearchToggle.visibility = if (expanded) View.GONE else View.VISIBLE
        if (expanded) {
            binding.clipboardManageSearch.requestFocus()
            binding.clipboardManageSearch.postDelayed({
                (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                    ?.showSoftInput(binding.clipboardManageSearch, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }, 120L)
        } else {
            binding.clipboardManageSearch.setText("")
            binding.clipboardManageSearch.clearFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.hideSoftInputFromWindow(binding.clipboardManageSearch.windowToken, 0)
            loadEntries()
        }
    }

    private fun canDragEntries() = sortMode == 2 && selectedGroup == 0 &&
        searchQuery.isBlank() && !advancedMode

    private fun matchesAdvancedFilter(entry: ClipboardEntry): Boolean = if (!advancedMode) !entry.deleted else when (advancedFilter) {
        1 -> entry.deleted
        2 -> true
        3 -> !entry.deleted && !entry.hasBeenSynced && !entry.syncExposurePending
        4 -> !entry.deleted && ClipboardManager.syncStatus(entry).state == ClipboardSyncState.RECEIPT_CONFIRMED
        5 -> !entry.deleted && ClipboardManager.syncStatus(entry).state in setOf(
            ClipboardSyncState.EXPOSURE_PENDING, ClipboardSyncState.SHARED_OR_LEGACY_UNKNOWN)
        else -> !entry.deleted
    }

    private fun entryMetadata(entry: ClipboardEntry): String {
        val status = ClipboardManager.syncStatus(entry)
        val state = when (status.state) {
            ClipboardSyncState.RECEIPT_CONFIRMED -> "已同步（当前版本有设备证据）"
            ClipboardSyncState.EXPOSURE_PENDING -> "可能送达/状态不明"
            ClipboardSyncState.SHARED_OR_LEGACY_UNKNOWN -> "共享或旧状态不明（按已同步保护）"
            ClipboardSyncState.LOCAL_ONLY -> "未同步（确认未暴露）"
        }
        val device = status.sourceOrLastModifiedDeviceId ?: "未知"
        val peers = status.receiptDeviceId ?: "无可验证记录（不推断旧设备）"
        return "${if (entry.deleted) "已标记删除 · " else ""}$state\n确认持有当前版本的设备：$peers\n最后修改设备：$device（非接收确认）\n条目 ID：${entry.id} · ${entry.syncId}"
    }

    private fun showAdvancedFilter() {
        AlertDialog.Builder(this).setTitle("高级状态筛选")
            .setSingleChoiceItems(advancedFilterNames, advancedFilter) { dialog, index ->
                advancedFilter = index
                dialog.dismiss()
                loadEntries()
            }.setNegativeButton("取消", null).show()
    }

    private fun showAdvancedEntry(entry: ClipboardEntry) {
        val choices = if (entry.deleted) arrayOf("恢复（仅保留期内且正文仍存在）", "强制清除正文与图片（永久保留删除标记）")
            else arrayOf("查看/编辑内容", "删除（按同步状态处理）", "强制清除正文与图片（同步过的永久留标记）")
        AlertDialog.Builder(this).setTitle("条目 ${entry.id}")
            .setMessage(entryMetadata(entry) + "\n\n已删除内容最多保留 7 天。恢复会产生新版本并同步；强制清除不可恢复，不承诺立即擦除离线设备上的副本。")
            .setPositiveButton("操作") { _, _ ->
                AlertDialog.Builder(this).setTitle("选择条目操作").setItems(choices) { _, which ->
                    if (entry.deleted && which == 0) confirmAdvancedAction(entry, false)
                    else if (!entry.deleted && which == 0) onEntryClick(entry)
                    else if (!entry.deleted && which == 1) confirmDelete(entry)
                    else confirmAdvancedAction(entry, true)
                }.setNegativeButton("取消", null).show()
            }.setNegativeButton("关闭", null).show()
    }

    private fun confirmAdvancedAction(entry: ClipboardEntry, force: Boolean) {
        AlertDialog.Builder(this).setTitle(if (force) "不可恢复地清除正文？" else "恢复此条目？")
            .setMessage(if (force) "立即清除本机正文、图片及对应历史内容。同步过或可能送达的条目仍永久保留并传播空删除标记，防止离线设备复活旧数据。其他离线设备需重新连接后处理。" else "仅限 7 天内且正文/图片仍存在的删除条目；恢复为新版本并正常同步。")
            .setPositiveButton(if (force) "强制清除" else "恢复") { _, _ ->
                scope.launch {
                    val result = runCatching { withContext(Dispatchers.IO) {
                        if (force) ClipboardManager.forceDelete(entry.id) else ClipboardManager.restoreDeleted(entry.id)
                    } }
                    toast(if (result.getOrDefault(false)) (if (force) "已清除正文；已共享条目的删除标记保留" else "已恢复，等待同步")
                        else "未完成：${result.exceptionOrNull()?.message ?: "条目已变化、已过期或正文不存在"}")
                    loadEntries()
                }
            }.setNegativeButton("取消", null).show()
    }

    private fun loadEntries() {
        if (dragging) return
        val generation = ++loadGeneration
        scope.launch {
            val groups = withContext(Dispatchers.IO) { ClipboardManager.getGroups() }
            if (generation != loadGeneration) return@launch
            if (selectedGroup > 0 && groups.none { it.id == selectedGroup }) selectedGroup = 0
            renderGroupFilters(groups)
            val filter = selectedGroup
            val entries = withContext(Dispatchers.IO) {
                if (advancedMode) ClipboardManager.advancedEntries().let { rows ->
                    when (sortMode) {
                        1 -> rows.sortedWith(compareByDescending<ClipboardEntry> { it.pinned }.thenByDescending { it.timestamp })
                        2 -> rows.sortedByDescending { it.sortOrder }
                        3 -> rows.sortedBy { it.timestamp }
                        4 -> rows.sortedByDescending { it.updatedAt }
                        5 -> rows.sortedBy { it.text }
                        6 -> rows.sortedWith(compareByDescending<ClipboardEntry> { it.type.startsWith("image/") }.thenByDescending { it.timestamp })
                        7 -> rows.sortedWith(compareBy<ClipboardEntry> { it.type.startsWith("image/") }.thenByDescending { it.timestamp })
                        else -> rows.sortedByDescending { it.timestamp }
                    }
                } else when (sortMode) {
                    1 -> ClipboardManager.getAllSorted()       // 置顶优先
                    2 -> ClipboardManager.getAllBySortOrder()  // 自定义拖拽
                    3 -> ClipboardManager.getAllByTimeAsc()    // 最旧在上
                    4 -> ClipboardManager.getAllByUpdatedAtDesc() // 最近更新
                    5 -> ClipboardManager.getAllByTextAsc()    // 字母顺序
                    6 -> ClipboardManager.getAllByImageFirst() // 图片优先
                    7 -> ClipboardManager.getAllByTextFirst()  // 纯文本优先
                    else -> ClipboardManager.getAllByTimeDesc() // 最新在上
                }
            }
            if (generation != loadGeneration || dragging) return@launch
            val visible = entries.filter { entry ->
                (selectedGroup == 0 || (selectedGroup == -1 && entry.groupId == 0) || entry.groupId == selectedGroup) &&
                    matchesAdvancedFilter(entry) && ClipboardEntrySearch.matches(searchQuery, entry.text, entry.id, entry.syncId)
            }
            displayedEntries = visible
            displayedGeneration = generation
            adapter.submit(visible)
            val name = if (selectedGroup == 0) "全部" else if (selectedGroup == -1) "未分组"
                else groups.firstOrNull { it.id == selectedGroup }?.name ?: "全部"
            binding.clipboardListSummary.text = "$name · ${visible.size} 条" +
                (if (searchQuery.isNotBlank()) " · 搜索结果" else "") +
                (if (advancedMode) " · ${advancedFilterNames[advancedFilter]}" else "")
            binding.clipboardManageSort.contentDescription = "排序：${sortName(sortMode)}"
            pagePrefs.edit().putInt("selectedGroup", selectedGroup).apply()
            binding.clipboardManageEmpty.text = if (searchQuery.isNotBlank()) "没有匹配条目" else if (advancedMode) "此筛选下暂无条目" else if (filter == 0) "暂无剪切板内容\n复制文字或图片后会显示在这里" else "这个分组还没有内容\n可通过条目上的分组按钮移入内容"
            if (lastListFingerprint.isEmpty()) {
                lastListFingerprint = withContext(Dispatchers.IO) { org.fcitx.fcitx5.android.data.clipboard.ClipboardSnapshotStore.fingerprint() +
                    ":" + ClipboardManager.receiptRevision() + if (advancedMode) ":" + ClipboardManager.advancedEntries().joinToString { "${it.id}:${it.hasBeenSynced}:${it.syncExposurePending}" } else "" }
            }
            binding.clipboardManageEmpty.visibility =
                if (visible.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun renderGroupFilters(groups: List<org.fcitx.fcitx5.android.data.clipboard.db.ClipboardGroup>) {
        // 【2.8.14 分组功能已删除】分组筛选条整块隐藏，只显示全部条目
        binding.clipboardGroupFilters.visibility = View.GONE
        selectedGroup = 0
        val signature = "none"
        if (signature == groupSignature) return
        groupSignature = signature
        binding.clipboardGroupFilters.removeAllViews()
    }

    /** Persist the entire unfiltered custom-order list only; filtered reordering is ambiguous. */
    private fun persistOrder() {
        if (!canDragEntries()) return
        val ids = (0 until adapter.itemCount).mapNotNull { adapter.entryAt(it)?.id }
        if (ids.isEmpty()) return
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    ids.forEachIndexed { i, id -> ClipboardManager.reorderEntry(id, (ids.size - i).toLong()) }
                }
            }.onSuccess { toast(R.string.clipboard_reorder_done) }
                .onFailure { toast("排序保存失败，请重试") }
            loadEntries()
        }
    }

    private fun sortName(mode: Int): String = when (mode) {
        1 -> "置顶优先"
        2 -> "自定义排序（拖拽）"
        3 -> "最旧在上"
        4 -> "最近更新"
        5 -> "字母顺序"
        6 -> "图片优先"
        7 -> "纯文本优先"
        else -> "最新在上"
    }

    /** 弹出排序方式选择框（共 8 种）。 */
    private fun promptSortMode() {
        val labels = arrayOf(
            "最新在上", "置顶优先", "自定义排序（拖拽）",
            "最旧在上", "最近更新", "字母顺序", "图片优先", "纯文本优先"
        )
        AlertDialog.Builder(this)
            .setTitle("选择排序方式")
            .setSingleChoiceItems(labels, sortMode) { dialog, which ->
                sortMode = which
                pagePrefs.edit().putInt("sortMode", sortMode).apply()
                if (which == 2 && selectedGroup != 0) { selectedGroup = 0; toast("自定义排序已切换到全部内容") }
                toast("已切换为：${sortName(sortMode)}")
                dialog.dismiss()
                loadEntries()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 滚动到列表底部（配合「最新在上」时查看最旧历史条目）。 */
    private fun scrollToBottom() {
        binding.clipboardManageList.post {
            val n = adapter.itemCount
            if (n > 0) binding.clipboardManageList.scrollToPosition(n - 1)
        }
    }

    /** 删除确认弹窗；同步状态决定七天保留期，过期后仅留不可恢复的空墓碑。 */
    private fun confirmDelete(entry: ClipboardEntry) {
        if (entry.deleted) { showAdvancedEntry(entry); return }
        AlertDialog.Builder(this)
            .setTitle(R.string.delete)
            .setMessage("从未同步的内容会彻底删除；已同步、可能已送达或旧状态不明的正文和图像保留 7 天可恢复，过期后仅留空墓碑且不能恢复。\n\n确定删除这条剪切板记录？")
            .setPositiveButton(android.R.string.ok) { _, _ ->
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { ClipboardManager.delete(entry.id) } }
                        .onSuccess { showDeletedSnackbar() }
                        .onFailure { toast("删除未完成：${it.message}") }
                    loadEntries()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 删除只给出简短反馈；同步历史在保留期内可恢复。 */
    private fun showDeletedSnackbar() {
        Snackbar.make(binding.root, "已删除", Snackbar.LENGTH_SHORT).show()
    }
    /** 弹出「移到分组」选择框：分组功能已删除，不再使用。 */
    @Suppress("unused")
    private fun promptMoveToGroup(entry: ClipboardEntry) {
        // 分组功能已下线（图片与分组独立成「图片剪贴板」插件入口），保留空实现避免外部引用报错。
    }



    // WebDAV 云备份的全部 UI 已迁到独立页 SyncBackupActivity，这里的旧弹窗链已删除。

    private fun formContent() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(8), dp(24), dp(8))
    }

    private fun scrollContent(content: LinearLayout) = ScrollView(this).apply { addView(content) }








    override fun onPause() {
        syncUiHandler.removeCallbacks(syncUiRefresh)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        loadEntries()
        refreshSyncUI()
        syncUiHandler.removeCallbacks(syncUiRefresh)
        syncUiHandler.post(syncUiRefresh)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selectedGroup", selectedGroup)
        outState.putInt("sortMode", sortMode)
        outState.putBoolean("advancedMode", advancedMode)
        outState.putInt("advancedFilter", advancedFilter)
        outState.putString("clipboardSearch", searchQuery)
        outState.putBoolean("clipboardSearchExpanded", searchExpanded)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        roomDialog?.dismiss()
        syncUiHandler.removeCallbacks(syncUiRefresh)
        super.onDestroy()
    }
}
