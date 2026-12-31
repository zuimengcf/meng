/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.Context
import io.localsync.LocalSyncNode
import io.localsync.TrustedPeer
import io.localsync.crypto.PendingPairing
import io.localsync.crypto.StoreKeyProvider
import io.localsync.discovery.DiscoveredDevice
import io.localsync.discovery.MulticastDiscovery
import io.localsync.net.KernelProfile
import io.localsync.net.PeerAddr
import io.localsync.net.SyncSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.utils.appContext
import java.io.File

/**
 * 对等同步的宿主侧入口：一台设备 = 一个 [LocalSyncNode]，没有「房间」概念。
 *
 * - 启动后监听固定端口（[DEFAULT_PORT]），并用组播发现其它设备；
 * - 配对靠 6 位校验码（两端一致后信任），之后只信公钥；
 * - 同步是双向的：任一台设备 `syncWith(peer)` 即可，没有主从。
 *
 * 【命名空间：本应用独占 appId】内核默认 profile 的 appId 是 `localsync`（路径 `/localsync/`、
 * 握手 appId `localsync`、并开 LocalSend 兼容）。同一 Wi-Fi 下若有别的 App 也嵌这套内核，
 * 两个 App 会落在**同一个命名空间**里：组播公告互相可见、握手按 appId 放行，于是「扫到别的
 * 软件的 sync core」。这里换成自己的 appId，隔离是内核自带的四层：
 *   1) HTTP 路径前缀变成 `/mengime/`，旧前缀的路由不存在；
 *   2) 端口由 appId 哈希导出（basePort 55240、multicastPort 54240），与默认 53318 / 53317 不重叠；
 *   3) hello/info 握手核对 appId，跨 App 直接 403；
 *   4) 发现层只接受 `app == "mengime"` 的公告，别的 App 的公告在入表前就被丢掉。
 */
object ClipboardPeerSync {
    /** 本应用在 localsync 内核里的 appId（只用小写字母/数字/连字符）。 */
    const val APP_ID = "mengime"
    /** 由 [APP_ID] 导出的专属 profile：pathPrefix `/mengime`、basePort 55240、multicastPort 54240。 */
    private val PROFILE: KernelProfile = KernelProfile.forApp(APP_ID)

    /** 监听端口（= profile.basePort = 55240），不再用内核默认的 53318 / 53319。 */
    val DEFAULT_PORT: Int get() = PROFILE.basePort

    private const val STORE_FILE = "localsync-peer.json"
    private const val IDENTITY_FILE = "identity.keystore"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var syncJob: Job? = null

    @Volatile
    var node: LocalSyncNode? = null
        private set

    @Volatile
    var running: Boolean = false
        private set

    /** 立刻做一次本地扫描 + 发现刷新（网络恢复/亮屏时由前台服务调用） */
    fun requestScan() {
        val n = node ?: return
        scope.launch { runCatching { n.engine.scan() } }
        runCatching { n.discovery?.refresh() }
    }

    /** 已发现设备回调（在 IO 线程） */
    @Volatile
    var onDevices: ((List<DiscoveredDevice>) -> Unit)? = null
    /** 待确认配对回调（在 IO 线程） */
    @Volatile
    var onPairingRequest: ((PendingPairing) -> Unit)? = null

    /**
     * 对端发起的配对请求（等本机确认）。
     *
     * 【为什么必须存起来】被配对端也要 [LocalSyncNode.confirmPairing] 一次才会把对端公钥
     * 写进 keyRing —— 只让发起端确认的话，对端后续的每次加密调用都会被 401 拒掉，
     * 界面上「已配对」但永远同步不了。内核通过 onPairingRequest 把 PendingPairing 递出来，
     * 本对象先收在这里，等 UI（剪切板管理页）来弹确认框。
     * 超过 [PAIR_TTL_MS] 的条目按过期丢掉（内核侧过期时间是 5 分钟）。
     */
    private val incoming = java.util.concurrent.ConcurrentHashMap<String, Pair<PendingPairing, Long>>()
    private const val PAIR_TTL_MS = 5 * 60_000L

    // ---------------- 无设备在线自动关闭 ----------------
    /**
     * 本机同时只开着一个 sync node，发现列表为空就说明局域网上没有别的设备。
     * 长时间没人，节点也没必要常驻（Wi-Fi 锁 + 组播锁 + 前台服务都在耗电），到点自动停。
     */
    private const val PREFS = "clipboard_peer_sync"
    private const val KEY_IDLE_TIMEOUT = "idle_timeout_min"
    /** 默认无人在线多久自动关闭（分钟）。 */
    const val DEFAULT_IDLE_TIMEOUT_MIN = 30
    /** 可选最小值；0 = 永不自动关闭。 */
    const val IDLE_TIMEOUT_OFF = 0
    const val MIN_IDLE_TIMEOUT_MIN = 5
    const val MAX_IDLE_TIMEOUT_MIN = 720

    private fun prefs(context: Context = appContext) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 无人在线自动关闭的时长（分钟）；0 表示永不自动关闭。 */
    fun idleTimeoutMin(context: Context = appContext): Int {
        val stored = prefs(context).getInt(KEY_IDLE_TIMEOUT, DEFAULT_IDLE_TIMEOUT_MIN)
        return if (stored == IDLE_TIMEOUT_OFF) IDLE_TIMEOUT_OFF
        else stored.coerceIn(MIN_IDLE_TIMEOUT_MIN, MAX_IDLE_TIMEOUT_MIN)
    }

    /** 设置无人在线自动关闭的时长（分钟）；0 = 永不自动关闭。 */
    fun setIdleTimeoutMin(minutes: Int, context: Context = appContext) {
        val v = if (minutes <= 0) IDLE_TIMEOUT_OFF else minutes.coerceIn(MIN_IDLE_TIMEOUT_MIN, MAX_IDLE_TIMEOUT_MIN)
        prefs(context).edit().putInt(KEY_IDLE_TIMEOUT, v).apply()
    }

    /** 最后一次看到「有设备在线」的时刻（毫秒）；0 = 未启动。 */
    @Volatile
    private var lastPeerSeenAt = 0L

    /**
     * 距离自动关闭还剩多少毫秒；0 = 不会自动关闭（已关闭或设成永不）。
     * UI 用它显示与提示倒计时，别在状态里自己算。
     */
    fun idleShutdownRemainingMs(): Long {
        if (!running) return 0L
        val timeoutMin = idleTimeoutMin()
        if (timeoutMin <= 0) return 0L
        val seen = lastPeerSeenAt
        if (seen <= 0L) return timeoutMin * 60_000L
        return (timeoutMin * 60_000L - (System.currentTimeMillis() - seen)).coerceAtLeast(0L)
    }

    /**
     * 心跳里调用：有设备在线就把计时钟拨到当前；一直没有就等到点了自动停同步。
     * 在这里停而非另起定时器：发现列表本来就是靠心跳刷新，同一个循环里判断不用额外线程。
     */
    private fun idleAutoShutdownCheck() {
        if (!running) return
        val timeoutMin = idleTimeoutMin()
        val now = System.currentTimeMillis()
        if (timeoutMin <= 0) { lastPeerSeenAt = now; return }
        if (devices().isNotEmpty()) { lastPeerSeenAt = now; return }
        if (lastPeerSeenAt <= 0L) { lastPeerSeenAt = now; return }
        if (now - lastPeerSeenAt < timeoutMin * 60_000L) return
        timber.log.Timber.i("clipboard peer sync: no device online for %d min, auto stopping", timeoutMin)
        // 先让前台服务停（它停的时候也会再调一次 stop()），再停节点。顺序反了会留着一个没有节点的通知。
        runCatching { ClipboardSyncForegroundService.requestStop(appContext) }
        stop()
    }

    private var store: PeerSyncStore? = null

    fun start(context: Context = appContext, port: Int = DEFAULT_PORT) {
        if (running) return
        val dir = File(context.filesDir, "clipboard_sync").apply { mkdirs() }
        val st = PeerSyncStore(File(dir, STORE_FILE))
        store = st
        val n = LocalSyncNode(
            store = st,
            name = deviceName(),
            keyProvider = KeystoreKeyProvider(st, File(dir, IDENTITY_FILE)),
            logger = { msg, t -> if (t != null) timber.log.Timber.w(t, msg) else timber.log.Timber.d(msg) },
            // 必须显式给 profile：不给就是内核默认的 localsync 命名空间，会和别的 App 串台。
            profile = PROFILE,
        )
        n.onPairingRequest = { p ->
            // 先存下来（被配对端也要确认），再通知 UI 弹窗。
            incoming[p.peerId] = p to System.currentTimeMillis()
            onPairingRequest?.invoke(p)
        }
        n.registerCollection(ClipboardPeerCollection())
        // 图片剪贴板插件的索引：一张图一条记录，逐条合并（文件级的 index.json 会被整份覆盖）
        n.registerCollection(ClipImagePeerCollection())
        // Rime 用户词库：sync/ 目录挂成文件夹集合，搬运交给 localsync，合并交给 Rime 自己
        n.registerFolder(RimeLexiconSync.folderSpec())
        // 主题文件：files/theme/ 整棵目录同步（主题 json + 背景图 + 键盘布局）
        n.registerFolder(org.fcitx.fcitx5.android.data.theme.ThemeSync.folderSpec(context))
        // 插件数据同步：按插件逐个开关，只搬「用户数据」（图片字节、store.json …）
        PluginDataSync.attachAll(n, installedPluginIds(), context)
        n.start(port = port, discovery = listOf(
            // 组播端口跟着 profile 走（54240），不再占 localsync 的 53317。
            // 子网扫描（SubnetScanner）已去掉：它只会去探 53317 的 LocalSend 兼容接口，
            // 而 profile.localSendCompat 在自定义 appId 下恒为 false，扫到的也全被 appId 过滤丢掉。
            MulticastDiscovery(port = PROFILE.multicastPort),
        ))
        // 对端快照落到本机后，提醒 RimeLexiconSync 在键盘空闲时合并
        n.engine.addListener { collection, keys ->
            if (collection == RimeLexiconSync.FOLDER_COLLECTION) RimeLexiconSync.onFolderChanged(keys)
        }
        // 主题文件从对端落地后，刷新内存里的主题列表并让活动主题跟上（键盘也重建）
        n.engine.addListener { collection, _ ->
            if (collection == org.fcitx.fcitx5.android.data.theme.ThemeSync.FOLDER_COLLECTION) {
                org.fcitx.fcitx5.android.data.theme.ThemeSync.onFolderChanged()
            }
        }
        node = n
        running = true
        // 刚开就从现在开始计时：停掉重开后不会立刻被判超时。
        lastPeerSeenAt = System.currentTimeMillis()


        // 发现到的设备列表（含未配对）
        val hub = n.discovery
        hub?.addListener { list -> onDevices?.invoke(list) }

        // 本地变更扫描 → 剪贴板有变化就自动同步 → 词库按自己的间隔做一次「导出 → 同步 → 合并」
        syncJob = scope.launch {
            // 事件驱动：ClipboardSyncSignal.changed()（复制/删除/编辑等本地变更）与
            // Room invalidationTracker 都会唤醒这里的循环，立刻扫描 + 同步；
            // 没有 5 秒轮询了。30 秒心跳兜底覆盖「信号丢失」（进程被杀重启、标志位错过等）。
            while (running) {
                ClipboardSyncSignal.awaitChangeOrHeartbeat(IDLE_HEARTBEAT_MS)
                if (!running) break
                runCatching { n.engine.scan() }
                // 触发自动同步的只看剪贴板两个集合：词库 / 插件文件夹的变动**不算**。
                // 【为什么必须分开】词库快照一变就 syncAll → 对端 10 秒后合并导出新快照 →
                // 又变了又 syncAll …… 词库会从「一小时一次」变成十几秒一次的自激循环。
                // 词库仍然只由 autoLexiconCycle 的 60 分钟周期推动。
                val clipOps = runCatching {
                    n.engine.scan(listOf(ClipboardPeerCollection.COLLECTION, ClipImagePeerCollection.COLLECTION))
                }.getOrNull()?.opCount ?: 0
                runCatching { autoSyncIfDirty(clipOps) }
                runCatching { autoLexiconCycle(n) }
                // 每轮心跳都判一次「还有没有设备在线」，久无人就自动关掉同步。
                runCatching { idleAutoShutdownCheck() }
                if (!running) break
            }
        }
    }

    /** 无变化时的心跳间隔（毫秒）：兜底扫描 + 词库周期推动。 */
    private const val IDLE_HEARTBEAT_MS = 30_000L

    /** 上次自动同步的时间戳（毫秒）；去抖用，避免一次复制触发连续多次会话。 */
    @Volatile
    private var lastAutoSyncAt = 0L
    /** 自动同步的最短间隔：期间又扫出变化也不重复开会话。 */
    private const val AUTO_SYNC_DEBOUNCE_MS = 4_000L

    /**
     * 自动同步：剪贴板有本地变更（`opCount > 0`）时，跟所有已配对设备同步一次。
     *
     * 【为什么要这一步】旧房间版有常驻 `loop()` + 长轮询 `wait/1` + `NOTIFY` 广播，一改秒级扩散；
     * 对等版只有手点「立即同步」才会交换 —— 于是「A 复制一段文字，B 不会自动收到」。
     * 这里用「扫描出变化」当触发信号，把实时性补回来（代价是每次变化最多晚 5 秒）。
     *
     * 【只认剪贴板两个集合】调用方传进来的 `opCount` 只统计
     * `ClipboardPeerCollection` / `ClipImagePeerCollection`；词库和插件文件夹的变动不触发这里
     * （词库另有 60 分钟的 `autoLexiconCycle`，否则会自激）。
     */
    private suspend fun autoSyncIfDirty(opCount: Int) {
        if (opCount <= 0) return
        val now = System.currentTimeMillis()
        if (now - lastAutoSyncAt < AUTO_SYNC_DEBOUNCE_MS) return
        lastAutoSyncAt = now
        if (trustedPeers().isEmpty()) return
        // 结果统计由 syncAll() 内部统一发布（P2-9），这里不重复发。
        syncAll()
    }

    /** 已安装插件的 id 列表（原生 + 外部）。用于给已开启数据同步的插件挂文件夹。 */
    private fun installedPluginIds(): List<String> =
        runCatching { org.fcitx.fcitx5.android.plugin.PluginHost.snapshot().map { it.manifest.id } }
            .getOrDefault(emptyList())

    /**
     * 插件数据同步开关变化后调用：把新的过滤规则推给节点。
     * 新开启的插件若还没挂文件夹，这里补注册。
     */
    fun applyPluginDataSync(pluginId: String, enabled: Boolean, context: Context = appContext) {
        PluginDataSync.setEnabled(pluginId, enabled, context)
        val n = node ?: return
        PluginDataSync.attach(n, pluginId, context)
        if (enabled) PluginDataSync.applyFilters(n, context)
    }

    /**
     * 词库的自动同步：把本机快照先导出（Rime sync），再与全部已配对设备同步一次，
     * 对端快照落到本机后由 [RimeLexiconSync.onFolderChanged] 在键盘空闲时合并。
     * 频率由 [RimeLexiconSync.autoIntervalMin]（默认 60 分钟）限制，键盘显示中不触发。
     */
    private suspend fun autoLexiconCycle(n: LocalSyncNode) {
        if (!RimeLexiconSync.enabled || RimeLexiconSync.inputViewActive) return
        if (RimeLexiconSync.msSinceLastAutoAttempt() < RimeLexiconSync.AUTO_INTERVAL_MS) return
        RimeLexiconSync.markAutoAttempt()
        RimeLexiconSync.prepare()
        if (!RimeLexiconSync.mergeAndExport()) return
        runCatching { n.engine.scan() }
        syncAll()
    }

    fun stop() {
        running = false
        incoming.clear()
        syncJob?.cancel()
        syncJob = null
        node?.stop()
        node = null
        store = null
    }

    /** 词库开关变化后把新的过滤规则推给节点（关闭 = 整棵 sync/ 目录不共享也不落地）。 */
    fun applyLexiconFilters() {
        val n = node ?: return
        runCatching { n.setFolderFilters(RimeLexiconSync.FOLDER_ID, RimeLexiconSync.folderFilters(), RimeLexiconSync.MAX_FILE_BYTES) }
    }

    /** 发现到的设备（仅本机 identity 之外的） */
    fun devices(): List<DiscoveredDevice> = node?.discovery?.devices().orEmpty()

    /** 已配对设备列表 */
    fun trustedPeers() = node?.trustedPeers().orEmpty()

    /** 发起配对，返回 6 位码待用户确认 */
    fun startPairing(baseUrl: String): PendingPairing? =
        runCatching { node?.startPairing(baseUrl) }.getOrNull()

    fun confirmPairing(peerId: String, acceptKeyChange: Boolean = false): TrustedPeer? {
        val r = runCatching { node?.confirmPairing(peerId, acceptKeyChange) }.getOrNull()
        if (r != null) incoming.remove(peerId)
        return r
    }

    /** 对端发起、还没确认的配对请求（按时间排序，超时的丢掉）。 */
    fun pendingIncoming(): List<PendingPairing> {
        val cut = System.currentTimeMillis() - PAIR_TTL_MS
        incoming.entries.removeIf { it.value.second < cut }
        return incoming.values.map { it.first }.sortedBy { it.peerName }
    }

    /** 用户拒绝了一个对端发起的配对（同时让内核忘掉它，否则 5 分钟内还会被当成待确认）。 */
    fun rejectPairing(peerId: String) {
        incoming.remove(peerId)
        runCatching { node?.rejectPairing(peerId) }
    }

    fun unpair(peerId: String) {
        incoming.remove(peerId)
        runCatching { node?.unpair(peerId) }
    }

    /** 与某台已配对设备做一次双向同步 */
    fun syncWith(peerId: String, baseUrl: String): Result<SyncSession.Report> = runCatching {
        val n = node ?: error("sync node not started")
        n.syncWith(PeerAddr(baseUrl, peerId))
    }

    /** P2-5：组播被路由器隔离时的兜底——用户手填「IP:端口」直接向该地址发起配对。 */
    fun pairWithHost(host: String, port: Int = DEFAULT_PORT): Result<PendingPairing> = runCatching {
        val n = node ?: error("sync node not started")
        n.startPairing("http://$host:$port")
    }

    /**
     * 与所有已配对设备同步（自动发现地址）。
     *
     * 同步成功后调 [markAllShared]：对等同步没有逐条回执，所以用「已经跟至少一台设备交换过一次」
     * 当作「这些条目已共享」的判据 —— 它同时决定删除能不能留下墓碑（见 [ClipboardDeletionPolicy]）。
     *
     * 统计发布（P2-9）：所有同步路径（自动 / 手动 / 词库周期）都从 [syncAll] 走，
     * 所以「同步前快照 → 同步 → 有可见变化就 publish」放在这里，各入口行为一致。
     */
    fun syncAll(): List<Pair<String, Result<SyncSession.Report>>> {
        val n = node ?: return emptyList()
        val before = ClipboardPeerStats.snapshot()
        val found = devices().associateBy { it.deviceId }
        val out = ArrayList<Pair<String, Result<SyncSession.Report>>>()

        for (t in trustedPeers()) {
            val d = found[t.deviceId] ?: continue
            out += t.deviceId to runCatching { n.syncWith(PeerAddr(d.baseUrl, t.deviceId)) }
        }
        // 回执判定（P0-3）：一次成功的会话里，对端把本机全部版本向量确认拉走，
        // 所以「会话成功」= 对端确认了本机所有条目的当前版本。逐条记录证据，
        // `syncStatus()` 的 RECEIPT_CONFIRMED 分支从此有数据来源。
        for ((peerId, r) in out) {
            r.getOrNull()?.let { recordReceipts(peerId) }
        }
        if (out.any { it.second.isSuccess }) {
            markAllShared()
            ClipboardPeerStats.publish(before)
        }
        return out
    }

    /**
     * P0-3：把本机全部条目的当前版本记为「对端已确认」。localsync 的会话语义保证
     * 一次成功会话就是对端对本机全量状态的确认，无需逐条 ACK。
     */
    private fun recordReceipts(peerId: String) {
        scope.launch {
            runCatching {
                val versions = ClipboardManager.syncDao().getSyncTokens().associate { it.syncId to it.token() }
                ClipboardReceiptStore.record(peerId, versions)
            }.onFailure { timber.log.Timber.w(it, "recordReceipts failed") }
        }
    }

    /** 一次成功交换后把本机全部带 syncId 的条目记为「已共享」（供删除墓碑判据使用）。 */
    private fun markAllShared() {
        scope.launch {
            runCatching {
                ClipboardDelivery.withLock {
                    ClipboardManager.withSyncLock { ClipboardManager.syncDao().markAllShared() }
                }
            }.onFailure { timber.log.Timber.w(it, "markAllShared failed") }
        }
    }

    private fun deviceName(): String =
        runCatching { android.os.Build.MODEL ?: "Android" }.getOrDefault("Android")
}
