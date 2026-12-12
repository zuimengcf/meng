/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.clipboard

import android.annotation.SuppressLint
import android.content.Intent

import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.annotation.Keep
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncClient
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncDiscovery
import org.fcitx.fcitx5.android.data.clipboard.ClipboardRoomForm
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncSettings
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncServer
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardGroup
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.Emoji17TextView
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.BooleanKey.ClipboardDbEmpty
import org.fcitx.fcitx5.android.input.paste.PasteGateway
import org.fcitx.fcitx5.android.plugin.PasteSource
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.BooleanKey.ClipboardListeningEnabled
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.State.AddMore
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.State.EnableListening
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.State.Normal
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.TransitionEvent.ClipboardDbUpdated
import org.fcitx.fcitx5.android.input.clipboard.ClipboardStateMachine.TransitionEvent.ClipboardListeningUpdated
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.layout.KeyboardMode
import org.fcitx.fcitx5.android.input.dialog.keyboardPositionDialogBuilder
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.EventStateMachine
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.toast
import org.fcitx.fcitx5.android.utils.styledColorOrDefault
import org.mechdancer.dependency.manager.must
import splitties.dimensions.dp
import splitties.resources.styledColor
import splitties.views.dsl.core.withTheme
import splitties.views.setPaddingDp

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

    private val keyboardMode by AppPrefs.getInstance().keyboard.keyboardMode
    private var lastAttachedKeyboardMode: KeyboardMode? = null

    /** 当前选中的分组 id（0 = 全部，-1 = 未分组，>0 = 某分组）。 */
    private var currentGroupId = 0

    /** 临时分句分组 id；>0 表示当前存在一个待清理的临时分组。 */
    private var segmentGroupId = 0

    /** 当前搜索关键字（空串 = 不搜索）。 */
    private var currentQuery = ""

    /**
     * 顶栏同步按钮的快速握手状态机。
     *
     * 【为什么不用跳页】剪切板是输入法内嵌 View，跳出去再回来键盘就收了，
     * 「想同步一下」变成「打断当前输入」。所以这里全程留在键盘上：
     * 已连接 → 踢一下立刻重连；未连接 → 限时扫局域网，扫到就同步。
     *
     * 【为什么只扫 60 秒】手按下去的那一刻，对端要么就在同一个 Wi-Fi 里（几秒内
     * 一定能应答），要么根本不在（等再久也没用）。60 秒是「用户在等」的心理上限，
     * 也是「忘了关就一直耗电」的兜底。到点没扫到就自己停，不留后台线程。
     */
    private var handshaking = false
    private var handshakeJob: Job? = null

    private companion object {
        /** 单次握手超时：一个地址连不上不该拖住后续候选。 */
        const val HANDSHAKE_TIMEOUT_MS = 3_000
        /** 局域网发现预算：广播 + 等应答，1.5 秒足够覆盖一个 /24。 */
        const val DISCOVERY_BUDGET_MS = 1_500
        /**
         * 临时房间的开门窗口。
         *
         * 顶栏按钮开的是「临时房间」：只在本进程内监听，到点自关。
         * 60 秒是「另一台设备这时点按钮能扫到它」与「不要把端口一直占着」的折中——
         * 比发现预算（1.5s）+ 握手（3s）宽裕得多，也够用户慢慢拿起另一台设备。
         * 对端一旦推来内容（onClientSynced 回调）就提前关。
         */
        const val HOST_WINDOW_MS = 60_000L
        /**
         * 窗口到期后，若这一串请求还没走完，最多再等这么久。
         *
         * 【为什么不硬截断】窗口到点时若正在传图片，直接 stop() 会让对端读到
         * RST、留下半截 .part 文件，用户看到的是「传了一半失败」，比多等几秒糟得多。
         * 但也不能无限等（对端可能挂死不放），故给一个硬上限兜底。
         */
        const val HOST_DRAIN_MS = 120_000L
        /**
         * 「安静多久算这一串请求结束了」。
         *
         * 一次 syncOnce 是多个短连接（engine_hello → engine_pull → engine_push → …），
         * 请求之间 activeConnectionCount 会短暂归零。若只认「当前有没有连接」，
         * 就会在空隙里误判结束、把服务器关掉，对端第二条请求直接连不上。
         *
         * 所以改用「最近一次 accept 距今多久」判定：只要 3 秒内还有人连进来，
         * 就认为这一串还在继续。这个值要明显大于两个请求之间的空隙（通常几十到
         * 几百毫秒），又远小于用户的耐心上限。
         */
        const val HOST_QUIET_MS = 3_000L
    }

    /**
     * 快速握手。
     *
     * 【顺序反过来：先开自己的门，再去敲别人的门】
     *
     * 原来是「先扫，扫不到才开房」。两台设备同时按下按钮时这套顺序必然空转：
     * A 扫的那 1.5 秒里 B 还没开门，B 扫的那 1.5 秒里 A 也还没开门，双方扫完
     * 都一无所获，各自白等三四秒才开房，然后还得再等对方扫第二轮。用户看到的
     * 就是「按下去半天没反应」。
     *
     * 现在：先 bind 起临时房间（几十毫秒，纯本机操作），再开始扫。房间一起来，
     * 本机的端口就已经在应答 QUERY，因此任意一方按下按钮的瞬间对方就能命中，
     * 不需要两边都走完「扫描失败」这一步。
     *
     * 【扫描不会被自己的房间吃掉】discover() 的 socket 绑的是临时端口
     * （openSocket(null) → bind(0)），只有公告线程绑 18524；对端回 ANNOUNCE 是
     * 单播到 QUERY 的来源端口，也就是那个临时端口，不会跟本机公告线程抢包。
     */
    private fun quickSyncHandshake() {
        if (ClipboardSyncClient.joinedRoom.isNotEmpty()) {
            // 已在房间里（管理页开的常驻房间）：同步是「确认连接」，不是「找房间」。
            //
            // 【只触发一次，不要连点连同步】kick 只是把同步循环叫醒，真正干活的是
            // 那条 loop——它醒来后自己会 syncOnce 一遍并回到等待。所以这里不能再补
            // 一次 syncOnce，否则「kick 唤醒一次 + 这里手动一次」就是两遍。
            // 也不做去抖：loop 内部的 awaitChangeOrHeartbeat 本身就是单次消费，
            // 多点几次只是让它尽快跑一轮，不会叠加。
            ClipboardSyncClient.kick("剪切板顶栏手动同步")
            context.toast("正在同步…")
            return
        }
        if (handshaking) {
            // 再点一次 = 取消，不必等满预算
            handshakeJob?.cancel()
            handshakeJob = null
            setSyncButtonBusy(false)
            context.toast("已取消")
            return
        }
        // 【一键也负责第一次初始化】没有默认密码时自动生成一把并保存，
        // 而不是把用户赶去管理页填表——「一键」的意思就是零前置操作。
        val stored = ClipboardSyncSettings.getDefaultPassword()
        // true 表示这把密码是本次一键生成的：两台设备各生成一把不同的密码会互相进不去，
        // 必须在 toast 里把密码告诉用户，让他知道要在另一台上填同一把。
        var generatedPwd = false
        val roomPwd: String = if (!stored.isNullOrBlank()) {
            stored
        } else {
            // 只取无歧义字符（去掉 0O1lI），16 位家庭局域网绰绰有余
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

            // ① 先把门开起来，不等扫描。这一步是纯本机操作（bind + 起公告线程），
            // 起来的瞬间本机就能被组播发现，与下面的扫描并行进行。
            //
            // 【会合方式：谁"上位"谁当主机，只产生一条连接】
            //
            // 两台设备同时按按钮时，如果双方都开门、又互相扫描发现，就会各自 joinRoom
            // 到对方：两边都成了"客户端"，同一批内容来回推两遍——用户看到的就是
            // "同步完成之后又同步了一次"。
            //
            // 所以定一条双方都能独立算出、且必然一致的规则：拿自己的 IP 与对方 IP
            // 做数值比较，数值大的那台当主机，小的那台当客户端。这条规则不需要协商、
            // 不需要额外往返，两台机器各自算出的结论必然相反，因此永远恰好一主一从。
            //
            // 判定点放在"发现对方之后"，所以本地开门仍然是最先做的（几十毫秒），
            // 不会因为等裁决而拖慢。
            val myIp = ClipboardSyncServer.localAddress

            // 【不能误关别人的房】管理页「创建房间」可能已经开着一个常驻房间，
            // 此时 start() 会直接把已有端口返回（它只 bind 一次）。那种房间是用户的，
            // 不该被这颗按钮顺手关掉，所以先记下它原本在不在跑。
            val alreadyHosting = ClipboardSyncServer.isRunning
            // 【基准时间：只认"这次开门之后"来人】
            // lastAcceptAt 是全局的，管理页常驻房间可能早就有客户端来过。若直接拿它
            // 判"有人来过"，会立刻误判成功。所以记下开门这一刻，之后晚于它才算数。
            val openedAt = android.os.SystemClock.elapsedRealtime()
            val hostedOk = runCatching {
                ClipboardSyncServer.start(ClipboardRoomForm.DEFAULT_PORT, roomPwd) { count ->
                    // 对端推来了新的 count 条：目的达成
                    if (count > 0) gotHit.set(true)
                }
            }.getOrDefault(0) > 0
            // 【"有人来过"才是同步成功的判据，不是"收到新内容"】
            //
            // 之前只用 onClientSynced(count>0) 判定，隐含假设"同步 = 对端推来新条目"。
            // 但两边内容本来就一致时，对端来同步会推 0 条：它照样连上了、照样对齐了，
            // 回调却不触发。于是本机明明同步成功，仍要干等到 60 秒超时才报
            // 「没找到对方设备」——用户看到的是假失败。
            //
            // 真实的成功标志是：这次开门之后，有客户端真的连进来过。
            fun peerArrived(): Boolean = gotHit.get() ||
                ClipboardSyncServer.lastAcceptAt >= openedAt
            // 只有「这次是我开的」才在收尾时关掉；本来就有的常驻房间原样留着。
            val startedByMe = hostedOk && !alreadyHosting
            // 已经在当主机的这台，候选里可能出现自己的地址（handshakeCandidates 见
            // isRunning 就会加）。连自己是没意义的空转，剔掉。
            val selfAddr = if (alreadyHosting && ClipboardSyncServer.port > 0)
                "http://${ClipboardSyncServer.localAddress}:${ClipboardSyncServer.port}" else ""
            val peerCandidates = if (selfAddr.isEmpty()) candidates
                else candidates.filterNot { it.first.trimEnd('/') == selfAddr.trimEnd('/') }

            // 关掉本机临时房间，但先把这一串请求走完。
            //
            // 【不能只看 activeSockets】一次 syncOnce 是一串短连接
            // （engine_hello → engine_pull → engine_push → …），请求之间有真实空隙：
            // 那一刻 activeConnectionCount 就是 0。旧代码在窗口到点时只要看见 0
            // 就立刻 stop()，于是对端发第二条请求时端口已经没了，报「找不到连接」——
            // 用户看到的就是「同步只消耗了第一个请求，第二个就断了」。
            //
            // 因此判据换成：还有连接挂着，或者最近 QUIET_MS 内还有人连进来，
            // 就说明这一串还没走完，继续等。直到彻底安静 QUIET_MS 才关。
            suspend fun closeMine() {
                if (!startedByMe) return
                withTimeoutOrNull(HOST_DRAIN_MS.toLong()) {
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

            // 依次试一组候选：任何一个握上就返回它。
            suspend fun tryAll(list: List<Pair<String, String>>): Pair<String, String>? {
                for ((addr, pass) in list) {
                    if (!isActive) return null
                    tried++
                    // isHostReachable 是一次真实握手（heartbeat），密码错会立刻返回 false。
                    // 【必须限时】主机 IP 不在线时 TCP 连接会挂到系统默认超时（几十秒），
                    // 一个死地址就能把后面所有候选拖死。withTimeout 保证每个候选最多占 3 秒。
                    val ok = runCatching {
                        withTimeout(HANDSHAKE_TIMEOUT_MS.toLong()) {
                            ClipboardSyncClient.isHostReachable(addr, pass)
                        }
                    }.getOrDefault(false)
                    if (ok) return addr to pass
                }
                return null
            }
            // ② 一边扫一边敲：门已经开着，两边同时按按钮也能立刻接上。
            //
            // 【只取"该由我连的那一台"】候选里可能有不止一个地址（上次记的主机、
            // 本次扫到的房间）。若逐个都连，就会一次按钮触发多次同步。这里只挑
            // 与对方做上位比较后该我连的那一台：对方 IP 比我大 → 我是从，去连它。
            // 同一时刻对方算出的结论相反，于是它留着自己的房间等我来。
            fun normalizeAddr(a: String): String =
                if (a.startsWith("http://") || a.startsWith("https://")) a else "http://$a"
            fun hostOf(addr: String): String =
                runCatching { java.net.URI(normalizeAddr(addr)).host ?: "" }.getOrDefault("")
            fun shouldDialAsClient(peerHost: String): Boolean {
                val a = runCatching { java.net.InetAddress.getByName(peerHost) }.getOrNull() ?: return true
                val b = runCatching { java.net.InetAddress.getByName(myIp) }.getOrNull() ?: return true
                // 逐字节无符号比较，IPv4 字典序即数值序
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

            // 已当主机的这台不主动去连别人：一对一同步只需要一条连接，
            // 由从方发起即可。这样两个方向不会同时发生，「同步完又同步一次」消失。
            var hit: Pair<String, String>? = null
            if (!startedByMe) {
                hit = tryAll(peerCandidates.filter { shouldDialAsClient(hostOf(it.first)) })
                if (hit == null && isActive && !gotHit.get()) {
                    // 记住的主机不在线，不代表局域网里没有房间——再发一轮 QUERY。
                    // 另一台设备刚开房、本机从没连过时，候选列表本来是空的，全靠这一步。
                    val found = runCatching {
                        withTimeout(DISCOVERY_BUDGET_MS.toLong() + HANDSHAKE_TIMEOUT_MS) {
                            ClipboardSyncDiscovery.discover(DISCOVERY_BUDGET_MS)
                        }
                    }.getOrDefault(emptyList())
                    // 【自己没开成房时必须放下身段】正常情形我是从方，只连上位。
                    // 但如果本机开门失败（端口被旧版进程占着、或权限异常），上位收不到
                    // 我的房间，而我又只肯连上位——两边都不动就是死锁。所以开房没成功时
                    // 取消上位过滤，谁应答就敲谁。
                    val strict = startedByMe
                    hit = tryAll(
                        found.map { "http://$it" to roomPwd }
                            .filter { !strict || shouldDialAsClient(hostOf(it.first)) }
                    )
                }
            } else {
                // 我是上位：不主动敲门，留着自己的房间等对方来。
                //
                // 但**必须**先扫一眼——万一对方先起了房间（它比我早按按钮，或者它
                // 是管理页里一直开着常驻房间的那台），那它就是在当主机。这时我不能
                // 干等：一是它未必会让位，二是双方都等于是死锁。
                //
                // 这里的过滤条件与上面刻意不同：只要扫到任何一台开着默认端口的房间
                // 就去连，不套 shouldDialAsClient。理由是上位方本来就该是"没人来就
                // 自己扛"，一旦发现有既有房间，让位是正确的；此时谁 IP 大不重要。
                val found = runCatching {
                    withTimeout(DISCOVERY_BUDGET_MS.toLong() + HANDSHAKE_TIMEOUT_MS) {
                        ClipboardSyncDiscovery.discover(DISCOVERY_BUDGET_MS)
                    }
                }.getOrDefault(emptyList())
                // 排除自己的地址（本机房间也会应答 QUERY，扫到自己毫无意义）
                val others = found.map { "http://$it" to roomPwd }
                    .filterNot { hostOf(it.first) == myIp }
                if (others.isNotEmpty()) hit = tryAll(others)
            }
            // ③ 收尾。三种情况：
            //   · 敲到了别人的门 → 当客户端，自己那间无人问津，连接走完就关；
            //   · 对端已在往本机推 → 让它推完再关，不提前掐；
            //   · 两边都没接上 → 留 60 秒窗口给对方上门。
            if (hit == null && !peerArrived() && startedByMe) {
                withTimeoutOrNull(HOST_WINDOW_MS.toLong()) {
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
                        // 【只同步一次，不留常驻会话】joinRoom 会拉起 loop/waitLoop/monitor
                        // 三个后台作业，手动 syncOnce 之外它们还会再同步一遍——那正是
                        // 「同步完又同步一次」的来源。这里用一次性入口：连一次、同步一次、
                        // 立刻退出，不启动任何常驻作业。
                        runCatching { ClipboardSyncClient.syncOnceByAddress(addr, pass) }
                        // 记住这个主机，下次按钮可以优先直接敲它（只存地址与端口，不建会话）
                        ClipboardSyncSettings.saveClient(addr, java.net.URI(addr).port.coerceAtLeast(0), pass)
                        context.toast("已同步")
                        // 同步改了库，刷新当前列表让用户立刻看见新内容
                        submitCurrentPager()
                    }
                    // 【"有人来过"即成功】本机当主机时，对端连进来同步过就算成功——
                    // 不管它推来的是几条。两边内容本来就一致时它推 0 条，那也是同步成功。
                    peerArrived() -> {
                        context.toast("已同步")
                        submitCurrentPager()
                    }
                    else -> {
                        // 不能报「已开启」——那会让人以为房间还在，下次去找它。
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

    /**
     * 按信任度排列的候选「地址 + 密码」。
     *
     * 顺序即优先级：
     *  1. 本机开房（端口已知，密码取 host 会话里的那把）——本机也要参与同步；
     *  2. 上次会话/记住的主机地址 + 该主机记住的密码；
     *  3. 上次会话主机 + 默认密码（主机改过密码时用得上）；
     *  4. 局域网默认端口 + 默认密码——「另一台刚开房、本机从没连过」的常见情形。
     * 不猜网段：没有对方 IP 就从候选中略去，宁可明确报「连不上」，也不拿
     * 254 个地址去撞——撞出来的可能不是自己的房间。
     */
    private fun handshakeCandidates(pwd: String): List<Pair<String, String>> {
        val out = LinkedHashSet<Pair<String, String>>()
        // 1. 本机开房：起服务的那次已经把端口和密码写进 host 会话
        if (ClipboardSyncServer.isRunning && ClipboardSyncServer.port > 0) {
            val self = "http://${ClipboardSyncServer.localAddress}:${ClipboardSyncServer.port}"
            val hostPwd = ClipboardSyncSettings.readSession()
                ?.takeIf { it.mode == "host" }?.password
            hostPwd?.let { out += self to it }
            out += self to pwd
        }
        // 2/3. 上次会话（客户端）与记住的主机
        val session = ClipboardSyncSettings.readSession()
        if (session != null && session.host.isNotBlank() && session.mode == "client") {
            ClipboardSyncSettings.rememberedPassword(session.host)?.let { out += session.host to it }
            out += session.host to (session.password.takeIf { it.isNotBlank() } ?: pwd)
            out += session.host to pwd
        }
        return out.toList()
    }

    /** 握手进行中就换成另一套视觉，让「在搜索」和「没在搜索」一眼可分。 */
    private fun setSyncButtonBusy(busy: Boolean) {
        handshaking = busy
        // 半透明即可表达「正在忙」：一眼就能看出在搜索，不该再点
        ui.syncToggleButton.alpha = if (busy) 0.5f else 1f
    }

    private fun buildPager(): Pager<Int, ClipboardEntry> {
        val groupId = currentGroupId
        val query = currentQuery.trim()
        return Pager(PagingConfig(pageSize = 16, enablePlaceholders = false)) {
            if (query.isNotEmpty()) {
                // 有搜索：限定当前分组（全部/未分组/某分组）
                when (groupId) {
                    0 -> ClipboardManager.search(query)
                    -1 -> ClipboardManager.searchIn(-1, query) // 未分组搜索
                    else -> ClipboardManager.searchIn(groupId, query)
                }
            } else {
                // 无搜索：按分组过滤
                when (groupId) {
                    0 -> ClipboardManager.allEntries()
                    -1 -> ClipboardManager.entriesInGroup(0)
                    else -> ClipboardManager.entriesInGroup(groupId)
                }
            }
        }
    }

    private var adapterSubmitJob: Job? = null
    private var pagerSubmissionId = 0L
    private var suppressEmptyStateDuringPagerReset: Long? = null
    private var awaitingNonEmptyAfterPagerReset: Long? = null

    private fun submitCurrentPager(clearPreviousPage: Boolean = false) {
        val submissionId = ++pagerSubmissionId
        adapterSubmitJob?.cancel()
        suppressEmptyStateDuringPagerReset = null
        awaitingNonEmptyAfterPagerReset = null
        val pager = buildPager()
        adapterSubmitJob = service.lifecycleScope.launch {
            if (clearPreviousPage) {
                suppressEmptyStateDuringPagerReset = submissionId
                try {
                    adapter.submitData(PagingData.empty<ClipboardEntry>())
                } finally {
                    if (suppressEmptyStateDuringPagerReset == submissionId) {
                        suppressEmptyStateDuringPagerReset = null
                    }
                }
                if (pagerSubmissionId != submissionId) return@launch
                if (adapter.snapshot().items.isEmpty()) {
                    awaitingNonEmptyAfterPagerReset = submissionId
                }
            }
            pager.flow.collectLatest { pagingData ->
                adapter.submitData(pagingData)
            }
        }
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

            override fun onEdit(entry: ClipboardEntry) {
                val isImage = entry.type.startsWith("image/") && entry.imagePath != null
                if (isImage) {
                    val uri = ClipboardManager.imageContentUri(entry.imagePath!!)
                    if (uri != null) {
                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, entry.type)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        service.startActivity(viewIntent)
                    } else {
                        context.toast(R.string.clipboard_image_not_found)
                    }
                } else {
                    AppUtil.launchClipboardEdit(context, entry.id)
                }
            }

            override fun onMoveToGroup(entry: ClipboardEntry) {
                service.lifecycleScope.launch {
                    val groups = ClipboardManager.getGroups()
                    promptMoveToGroup(entry, groups)
                }
            }

            override fun onShare(entry: ClipboardEntry) {
                val isImage = entry.type.startsWith("image/") && entry.imagePath != null
                val target = Intent(Intent.ACTION_SEND).apply {
                    if (isImage) {
                        val uri = ClipboardManager.imageContentUri(entry.imagePath!!)
                        if (uri != null) {
                            type = entry.type
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        } else {
                            // 无法构造 URI 时降级为文本分享
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, entry.text)
                        }
                    } else {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, entry.text)
                    }
                }
                val chooser = Intent.createChooser(target, null).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                service.startActivity(chooser)
            }

            override fun onDelete(id: Int) {
                service.lifecycleScope.launch {
                    ClipboardManager.delete(id)
                    showDeletedSnackbar()
                }
            }

            override fun onPaste(entry: ClipboardEntry) {
                val isImage = entry.type.startsWith("image/") && entry.imagePath != null
                if (isImage) {
                    // 优先直插当前输入框（目标支持 image/* 时）；失败降级复制到系统剪贴板
                    val ok = service.commitImage(entry.imagePath!!, entry.type)
                    if (!ok) {
                        // 用 FileProvider content URI 写入系统剪贴板（跨应用可读），
                        // 并抑制本次主动写入触发的重新捕获，避免产生重复条目
                        ClipboardManager.copyImageToSystemClipboard(entry.imagePath!!, entry.text)
                        context.toast(R.string.clipboard_image_copied)
                    }
                } else {
                    PasteGateway.paste(PasteSource.Panel, entry.text, entry)
                }
                if (clipboardReturnAfterPaste) windowManager.attachWindow(KeyboardWindow)
            }

            override fun onSegment(entry: ClipboardEntry) {
                if (entry.type.startsWith("image/") || entry.imagePath != null) {
                    if (entry.imagePath != null) {
                        ClipboardManager.copyImageToSystemClipboard(entry.imagePath!!, entry.text)
                        context.toast(R.string.clipboard_image_copied)
                    }
                    return
                }
                service.lifecycleScope.launch {
                    // 先清理上一次的临时分组（仅数据库，UI 稍后统一刷新）
                    if (segmentGroupId > 0) {
                        val oldGid = segmentGroupId
                        segmentGroupId = 0
                        ClipboardManager.purgeGroup(oldGid)
                    }
                    val groupId = ClipboardManager.segmentToGroup(entry.id)
                    if (groupId < 0) {
                        context.toast(R.string.segment_single)
                        // 如果刚清理过旧分组，需刷新分组栏
                        val groups = ClipboardManager.getGroups()
                        populateGroupFilterBar(groups)
                        submitCurrentPager()
                        return@launch
                    }
                    segmentGroupId = groupId
                    // 刷新分组栏，然后切换到新分组
                    val groups = ClipboardManager.getGroups()
                    populateGroupFilterBar(groups)
                    currentGroupId = groupId
                    refreshGroupButtonHighlight()
                    submitCurrentPager()
                }
            }
        }
    }

    private val ui by lazy {
        ClipboardUi(context, theme).apply {
            recyclerView.apply {
                // Standard keeps the historical two-column presentation.  Compact
                // windows can be substantially narrower (and large fonts make an
                // entry wider), so derive the span from the actual container width.
                layoutManager = StaggeredGridLayoutManager(2, StaggeredGridLayoutManager.VERTICAL)
                addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                    val width = right - left
                    val oldWidth = oldRight - oldLeft
                    if (width > 0 && (width != oldWidth || keyboardMode != lastAttachedKeyboardMode)) {
                        updateSpanCount(width)
                    }
                }
                adapter = this@ClipboardWindow.adapter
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
                        showDeletedSnackbar()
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
            // 同步按钮（双箭头）：就在搜索放大镜左边。
            // 已在房间里 → 立刻重新确认连接（等价于管理页的「同步一次」）；
            // 不在房间里 → 快速握手：限时扫描局域网，连上就开始同步，超时自动放弃。
            syncToggleButton.setOnClickListener { quickSyncHandshake() }
            // 搜索开关（放大镜）：未过滤时点击启动独立搜索输入窗口；过滤中点击取消搜索过滤
            searchToggleButton.setOnClickListener {
                if (currentQuery.isNotEmpty()) {
                    // 取消搜索过滤：清空关键词，恢复全部条目
                    currentQuery = ""
                    org.fcitx.fcitx5.android.ui.main.ClipboardSearchResult.keyword = ""
                    updateSearchButtonState()
                    submitCurrentPager()
                } else {
                    AppUtil.launchClipboardSearch(context)
                    // 从搜索窗口返回后应用关键词，见 onAttached 与 onSearchApplied
                }
            }
        }
    }


    private val adapterPagesUpdatedListener: () -> Unit = {
        val empty = adapter.snapshot().items.isEmpty()
        if (empty) {
            if (suppressEmptyStateDuringPagerReset != pagerSubmissionId &&
                awaitingNonEmptyAfterPagerReset != pagerSubmissionId
            ) {
                stateMachine.push(ClipboardDbUpdated, ClipboardDbEmpty to true)
            }
        } else {
            if (awaitingNonEmptyAfterPagerReset == pagerSubmissionId) {
                awaitingNonEmptyAfterPagerReset = null
            }
            stateMachine.push(ClipboardDbUpdated, ClipboardDbEmpty to false)
        }
    }

    /** 填充分组筛选条：全部 + 各分组。 */
    private fun populateGroupFilterBar(groups: List<org.fcitx.fcitx5.android.data.clipboard.db.ClipboardGroup>) {
        val bar = ui.groupFilterBar
        bar.removeAllViews()
        val allBtn = groupFilterButton(context.getString(R.string.group_all), 0)
        bar.addView(allBtn)
        groups.forEach { g ->
            bar.addView(groupFilterButton(g.name, g.id))
        }
        refreshGroupButtonHighlight()
    }

    /** 构造单个分组筛选按钮。 */
    private fun groupFilterButton(label: String, groupId: Int): android.widget.TextView {
        return Emoji17TextView(context).apply {
            text = label
            textSize = 15f
            setTextColor(theme.keyTextColor)
            setBackgroundColor(theme.clipboardEntryColor)
            setPaddingDp(12, 8, 12, 8)
            gravity = android.view.Gravity.CENTER_VERTICAL
            setOnClickListener {
                if (currentGroupId != groupId) {
                    service.lifecycleScope.launch {
                        // 顺序执行：先清完临时分组（事务提交后），再切分组、再刷新，
                        // 避免 purge 的 Room invalidate 与新 Pager 查询竞争造成临时空白
                        if (segmentGroupId > 0 && currentGroupId == segmentGroupId && groupId != segmentGroupId) {
                            purgeSegmentGroup()
                        }
                        val clearPreviousPage = groupId == 0 && adapter.snapshot().items.isNotEmpty()
                        currentGroupId = groupId
                        refreshGroupButtonHighlight()
                        submitCurrentPager(clearPreviousPage)
                        ui.recyclerView.stopScroll()
                        ui.recyclerView.scrollToPosition(0)
                    }
                }
            }
            tag = groupId
        }
    }

    /** 高亮当前选中的分组按钮。 */
    private fun refreshGroupButtonHighlight() {
        for (i in 0 until ui.groupFilterBar.childCount) {
            val btn = ui.groupFilterBar.getChildAt(i) as? android.widget.TextView ?: continue
            val gid = btn.tag as? Int ?: 0
            val active = gid == currentGroupId
            btn.setBackgroundColor(
                if (active) theme.genericActiveBackgroundColor else theme.clipboardEntryColor
            )
            btn.setTextColor(
                if (active) theme.genericActiveForegroundColor else theme.keyTextColor
            )
        }
    }

    /** 清理临时分句分组及其条目，并从分组栏移除按钮。 */
    private suspend fun purgeSegmentGroup() {
        if (segmentGroupId <= 0) return
        val gid = segmentGroupId
        segmentGroupId = 0
        ClipboardManager.purgeGroup(gid)
        val groups = ClipboardManager.getGroups()
        populateGroupFilterBar(groups)
        if (currentGroupId == gid) {
            currentGroupId = 0
            refreshGroupButtonHighlight()
            submitCurrentPager()
        }
    }

    override fun onCreateView(): View = ui.root

    /** 弹出「移到分组」选择框：未分组 + 全部分组。 */
    private fun promptMoveToGroup(
        entry: ClipboardEntry,
        groups: List<org.fcitx.fcitx5.android.data.clipboard.db.ClipboardGroup>
    ) {
        val labels = arrayOf(context.getString(R.string.group_ungrouped)) + groups.map { it.name }
        val groupIds = arrayOf(0) + groups.map { it.id }
        val dialog = keyboardPositionDialogBuilder(context)
            .setTitle(R.string.move_to_group)
            .setItems(labels) { _, which ->
                val gid = groupIds[which]
                service.lifecycleScope.launch {
                    ClipboardManager.setEntryGroup(entry.id, gid)
                    submitCurrentPager()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        service.showDialog(dialog)
    }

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
                    if (ids.isNotEmpty()) showDeletedSnackbar()
                }
            }
            setOnDismissListener {
                if (it === promptMenu) promptMenu = null
            }
            show()
        }
    }

    @SuppressLint("RestrictedApi")
    private fun showDeletedSnackbar() {
        snackbarInstance = Snackbar.make(snackbarCtx, ui.root, "已删除", Snackbar.LENGTH_LONG)
            .setBackgroundTint(theme.popupBackgroundColor)
            .setTextColor(theme.popupTextColor)
            .addCallback(object : Snackbar.Callback() {
                override fun onDismissed(transientBottomBar: Snackbar, event: Int) {
                    if (snackbarInstance === transientBottomBar) snackbarInstance = null
                }
            }).apply {
                val hMargin = snackbarCtx.dp(24)
                val vMargin = snackbarCtx.dp(16)
                view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    leftMargin = hMargin
                    rightMargin = hMargin
                    bottomMargin = vMargin
                }
                show()
            }
    }

    /** 依据当前是否搜索过滤，切换顶栏搜索按钮图标（放大镜 ↔ 取消 X）。 */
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

    private fun updateSpanCount(width: Int = ui.recyclerView.width) {
        if (width <= 0) return
        val spanCount = if (keyboardMode == KeyboardMode.Standard) {
            2
        } else {
            (width / context.dp(180f)).toInt().coerceIn(1, 2)
        }
        (ui.recyclerView.layoutManager as? StaggeredGridLayoutManager)?.let {
            if (it.spanCount != spanCount) it.spanCount = spanCount
        }
    }

    override fun onAttached() {
        updateSpanCount()
        lastAttachedKeyboardMode = keyboardMode
        // 若用户刚通过独立搜索输入窗口（ClipboardSearchActivity）返回，应用其关键词
        currentQuery = org.fcitx.fcitx5.android.ui.main.ClipboardSearchResult.keyword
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
        // manually switch to initial ui
        ui.switchUiByState(initialState)
        adapter.addOnPagesUpdatedListener(adapterPagesUpdatedListener)
        service.lifecycleScope.launch {
            val groups = ClipboardManager.getGroups()
            populateGroupFilterBar(groups)
        }
        submitCurrentPager()
        clipboardEnabledPref.registerOnChangeListener(clipboardEnabledListener)
    }

    override fun onDetached() {
        clipboardEnabledPref.unregisterOnChangeListener(clipboardEnabledListener)
        adapter.removeOnPagesUpdatedListener(adapterPagesUpdatedListener)
        adapter.onDetached()
        adapterSubmitJob?.cancel()
        adapterSubmitJob = null
        pagerSubmissionId++
        suppressEmptyStateDuringPagerReset = null
        awaitingNonEmptyAfterPagerReset = null
        promptMenu?.dismiss()
        snackbarInstance?.dismiss()
        // 退出剪切板时清理临时分句分组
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
