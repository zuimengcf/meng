/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import androidx.annotation.Keep
import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardDao
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardDatabase
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardGroup
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardGroupDao
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.input.clipboard.ClipboardSentenceSplitter
import org.fcitx.fcitx5.android.utils.WeakHashSet
import org.fcitx.fcitx5.android.utils.snapshot
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.clipboardManager
import org.fcitx.fcitx5.android.utils.MessagePhraseCipherClipboardEventDeduplicator
import org.fcitx.fcitx5.android.utils.MessagePhraseCipherClipboardPolicy
import org.fcitx.fcitx5.android.utils.timestamp
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

object ClipboardManager : ClipboardManager.OnPrimaryClipChangedListener,
    CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default) {

    /**
     * 构造剪切板图片的可读 content URI（经 FileProvider 暴露 files/clipboard_images/，跨应用可读）。
     * 返回 null 表示无法构造（如图片不在应用外部文件目录内），此时由调用方降级处理。
     */
    fun imageContentUri(imagePath: String): Uri? = try {
        val file = File(imagePath)
        if (!file.exists()) return null
        androidx.core.content.FileProvider.getUriForFile(
            appContext,
            "${BuildConfig.APPLICATION_ID}.fileprovider",
            file,
        )
    } catch (e: Exception) {
        null
    }

    private lateinit var clbDb: ClipboardDatabase
    private lateinit var clbDao: ClipboardDao
    private lateinit var clbGroupDao: ClipboardGroupDao

    /** 供同步引擎读取 DAO（仅内部使用）。 */
    internal fun syncDao(): ClipboardDao = clbDao
    internal fun syncGroupDao(): ClipboardGroupDao = clbGroupDao
    internal fun syncDatabase(): ClipboardDatabase = clbDb

    private val syncPrefs: android.content.SharedPreferences by lazy {
        appContext.getSharedPreferences("clipboard_sync", android.content.Context.MODE_PRIVATE)
    }

    /** 同步写库/合并操作统一串行锁：保证多客户端/多并发下「合并→推进水位线→回收墓碑」严格顺序、不并行。 */
    private val syncMutex = Mutex()
    private var lastObservedRemoteTime: Long = 0L
    internal fun observeRemoteTime(remote: Long): Long {
        val persisted = syncPrefs.getLong("clipboard_logical_clock", 0L)
        val next = ClipboardSyncRules.nextLogicalTime(System.currentTimeMillis(), remote, persisted, lastObservedRemoteTime)
        lastObservedRemoteTime = next
        check(syncPrefs.edit().putLong("clipboard_logical_clock", next).commit()) { "无法持久保存同步版本时钟" }
        return next
    }

    internal fun nextMutationTime(): Long = observeRemoteTime(0L)

    /** 同步锁当前是否被占用（长时间合并/快照时为 true）；只读，用于心跳快速路径。 */
    internal val isSyncBusy: Boolean get() = syncMutex.isLocked

    internal fun enableSyncRetention() {
        if (!syncPrefs.getBoolean("retain_complete_sync_collection", false)) {
            check(syncPrefs.edit().putBoolean("retain_complete_sync_collection", true).commit()) { "无法保存完整同步保留设置" }
        }
    }

    /** 在同步写库锁内执行 [block]，保证所有同步写操作串行、不颠倒顺序。 */
    private var syncBaselineReady = false
    private var oversizeRepaired = false
    internal suspend fun <T> withSyncLock(block: suspend () -> T): T = syncMutex.withLock {
        // 先修复读不出来的超长行（> CursorWindow），否则下面任何读全表的操作都会永久失败。
        if (!oversizeRepaired) {
            runCatching { withContext(Dispatchers.IO) { ClipboardSizeLimits.repairOversizedRows(clbDb.openHelper.writableDatabase) } }
                .onFailure { Timber.w(it, "clipboard oversize repair failed") }
            oversizeRepaired = true
        }
        // Recover committed history before baseline generation, purge, export or sync.
        ClipboardOplog.replayPending(clbDb)
        if (!syncBaselineReady) {
            ClipboardOplog.withTransaction(clbDb) { ensureSyncDataUnlocked() }
            syncBaselineReady = true
        }
        block()
    }

    /**
     * 按设备分水位线的增量同步基准。
     * 每台设备各自记账 `last_sync_at_<deviceId>`，互不干扰（多设备时钟不一致也不误漏）。
     */
    private fun watermarkKey(deviceId: String): String = "last_sync_at_$deviceId"

    /** 本机水位线（用于决定上报哪些增量）。 */
    internal fun lastSyncAt(): Long = syncPrefs.getLong(watermarkKey(ClipboardOplog.deviceId), 0L)

    /** 推进某设备的水位线。 */
    internal fun setDeviceWatermark(deviceId: String, ts: Long) {
        syncPrefs.edit().putLong(watermarkKey(deviceId), ts).apply()
    }

    /** 读取某设备的水位线（墓碑按设备确认清理用；未知设备按 0 处理，不清理）。 */
    internal fun deviceWatermark(deviceId: String): Long = syncPrefs.getLong(watermarkKey(deviceId), 0L)

    /** 所有已知设备的水位线 map（deviceId -> 时刻，含本机）。 */
    internal fun allWatermarks(): Map<String, Long> {
        val all = HashMap<String, Long>()
        all[ClipboardOplog.deviceId] = lastSyncAt()
        syncPrefs.all.forEach { (k, v) ->
            if (k.startsWith("last_sync_at_") && v is Long) {
                all[k.removePrefix("last_sync_at_")] = v
            }
        }
        return all
    }

    /**
     * 合并对端分发来的全网水位线（多设备同步信息随快照传播）。
     * 每台设备取各自的最大值并持久化——这样即使换主机/主机下线，
     * 每台设备仍掌握全网水位线，墓碑确认不锁死在同一台主机。
     */
    internal fun mergeWatermarks(remote: Map<String, Long>, durable: Boolean = false) {
        if (remote.isEmpty()) return
        val editor = syncPrefs.edit()
        remote.forEach { (deviceId, ts) ->
            if (deviceId.isBlank()) return@forEach
            val cur = syncPrefs.getLong(watermarkKey(deviceId), 0L)
            if (ts > cur) editor.putLong(watermarkKey(deviceId), ts)
        }
        if (durable) check(editor.commit()) { "无法持久保存备份同步水位线" } else editor.apply()
    }

    /**
     * 墓碑按设备确认后清理。
     *
     * 删除墓碑带 `deleted=1 + syncId`，是删除意图的传播载体，须保留到所有设备都已越过它，
     * 否则对端存活副本会把它传回来造成“复活”。
     *
     * 安全条件：**所有已知设备**（含本机）的水位线都已 ≥ 墓碑.updatedAt（即所有设备都已同步越过该删除）。
     * 满足后该删除已送达全部设备，可物理回收墓碑。
     *
     * 调用方须持有 mutex（由同步引擎在持锁内调用）。
     */
    internal suspend fun recycleConfirmedTombstones() {
        // Tombstones are retained permanently.  A physical deletion here would
        // allow an old replica to re-introduce the entry on a later merge.
    }

    fun interface OnClipboardUpdateListener {
        fun onUpdate(entry: ClipboardEntry)
    }

    private val clipboardManager = appContext.clipboardManager


    var itemCount: Int = 0
        private set

    private suspend fun updateItemCount() {
        itemCount = clbDao.itemCount()
    }
    /** 供对等同步适配器写回后刷新条目计数（不产生 Room 失效）。 */
    internal suspend fun refreshItemCountInternal() {
        updateItemCount()
    }

    internal suspend fun clearLastEntryAndRefreshCount() {
        lastEntry = null
        updateItemCount()
    }

    private val onUpdateListeners = WeakHashSet<OnClipboardUpdateListener>()

    var transformer: ((String) -> String)? = null

    fun addOnUpdateListener(listener: OnClipboardUpdateListener) {
        onUpdateListeners.add(listener)
    }

    fun removeOnUpdateListener(listener: OnClipboardUpdateListener) {
        onUpdateListeners.remove(listener)
    }

    private val enabledPref = AppPrefs.getInstance().clipboard.clipboardListening
    private val clipboardItemTimeoutPref = AppPrefs.getInstance().clipboard.clipboardItemTimeout
    private val messagePhraseCipherEnabledPref = AppPrefs.getInstance().internal.messagePhraseCipherEnabled
    private val messagePhraseCipherKeyPref = AppPrefs.getInstance().internal.messagePhraseCipherKey

    @Keep
    private val enabledListener = ManagedPreference.OnChangeListener<Boolean> { _, _ ->
        updatePrimaryClipListenerRegistration()
    }

    @Keep
    private val messagePhraseCipherKeyListener = ManagedPreference.OnChangeListener<String> { _, _ ->
        clearTransientDecryptedClipboardEntry()
    }

    private fun updatePrimaryClipListenerRegistration() {
        val historyEnabled = enabledPref.getValue()
        val autoDecryptEnabled = messagePhraseCipherEnabledPref.getValue()
        if (!autoDecryptEnabled) clearTransientDecryptedClipboardEntry()
        if (MessagePhraseCipherClipboardPolicy.shouldListen(historyEnabled, autoDecryptEnabled)) {
            clipboardManager.addPrimaryClipChangedListener(this)
            logPhraseClipboard("listener registered: history=$historyEnabled autoDecrypt=$autoDecryptEnabled")
        } else {
            clipboardManager.removePrimaryClipChangedListener(this)
            logPhraseClipboard("listener removed: history=$historyEnabled autoDecrypt=$autoDecryptEnabled")
        }
    }

    private val limitPref = AppPrefs.getInstance().clipboard.clipboardHistoryLimit

    @Keep
    private val limitListener = ManagedPreference.OnChangeListener<Int> { _, _ ->
        launch { removeOutdated() }
    }

    var lastEntry: ClipboardEntry? = null

    private fun updateLastEntry(entry: ClipboardEntry) {
        lastEntry = entry
        onUpdateListeners.snapshot().forEach { runCatching { it.onUpdate(entry) } }
    }

    fun init(context: Context) {
        clbDb = Room
            .databaseBuilder(context, ClipboardDatabase::class.java, "clbdb")
            .addMigrations(ClipboardDatabase.MIGRATION_8_9, ClipboardDatabase.MIGRATION_9_10, ClipboardDatabase.MIGRATION_10_11, ClipboardDatabase.MIGRATION_11_12)
            .addCallback(object : androidx.room.RoomDatabase.Callback() {
                override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    super.onOpen(db)
                    ClipboardDatabasePragmas.enableSecureDelete(db)
                }
            })
            // A downgrade must fail instead of silently destroying the clipboard database.
            .build()
        clbDao = clbDb.clipboardDao()
        clbGroupDao = clbDb.clipboardGroupDao()
        // Any committed write to the synced tables makes the cached heartbeat fingerprint stale.
        clbDb.invalidationTracker.addObserver(object : androidx.room.InvalidationTracker.Observer(
            arrayOf(org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry.TABLE_NAME,
                org.fcitx.fcitx5.android.data.clipboard.db.ClipboardGroup.TABLE_NAME)) {
            override fun onInvalidated(tables: Set<String>) = ClipboardSyncSignal.invalidate()
        })
        updatePrimaryClipListenerRegistration()
        enabledPref.registerOnChangeListener(enabledListener)
        messagePhraseCipherEnabledPref.registerOnChangeListener(enabledListener)
        messagePhraseCipherKeyPref.registerOnChangeListener(messagePhraseCipherKeyListener)
        limitListener.onChange(limitPref.key, limitPref.getValue())
        limitPref.registerOnChangeListener(limitListener)
        launch {
            ClipboardSyncLog.sanitizeLegacy()
            ClipboardSyncNotificationStore.sanitizeLegacy()
            ClipboardPurge.purgeExpiredDeleted()
            updateItemCount()
            // 【2.8.14 图片剪贴板独立】旧版把图片存在 clipboard 表里；升级后第一次启动
            // 把它们一次性搬到插件数据目录（ClipImageStore），并清掉旧图片行与分组。
            // 幂等：没有旧图片行时什么也不做。
            runCatching { ClipImageStore.migrateLegacyFromClipboard() }
            runCatching { ClipImageStore.migrateIfNeeded() }
            // 【对等同步·旧数据回填】syncId 为空的行（升级前的历史数据 / 取消分组、导入留下的）
            // 不回填就永远进不了同步（PeerCollection 以 syncId 为主键，空 key 直接跳过）。
            // 幂等：没有空 syncId 行时什么也不做。
            runCatching { backfillLegacySyncIds() }
        }
        launch {
            while (isActive) {
                delay(60L * 60L * 1000L)
                runCatching { ClipboardPurge.purgeExpiredDeleted() }
            }
        }
    }

    suspend fun get(id: Int) = clbDao.get(id)

    /** 被覆盖/拒绝的版本，仅供恢复面板使用，不直接加入可见列表。 */
    suspend fun revisions(): List<SyncRevision> = withSyncLock {
        ClipboardPurge.purgeExpiredDeletedUnlocked()
        ClipboardOplog.readAll().asReversed().filter { op ->
            ClipboardRevisionRecovery.canRestore(op, ::recoverableImage)
        }.map { op ->
            SyncRevision(ClipboardOplog.revisionId(op), op.syncId, op.ts, op.deviceId, op.opType, op.entry, op.group)
        }
    }

    private fun recoverableImage(path: String): Boolean =
        ClipboardPurge.isPrivateClipboardImage(path) && File(path).isFile

    /** 高级管理列表：包含仍保留的删除墓碑；正文已清理的墓碑仍会返回。 */
    suspend fun advancedEntries(): List<ClipboardEntry> = withSyncLock {
        ClipboardPurge.purgeExpiredDeletedUnlocked()
        clbDao.getAllIncludingDeleted().sortedWith(
            compareByDescending<ClipboardEntry> { it.pinned }
                .thenByDescending { it.timestamp }
                .thenByDescending { it.updatedAt }
        )
    }

    /** lastModifiedBy is source/last-modifier only, never a receiving-peer acknowledgement. */
    fun syncStatus(entry: ClipboardEntry): ClipboardSyncStatus {
        val receiptDevices = ClipboardReceiptStore.getAll(entry.syncId, ClipboardReceiptVersion.token(entry.updatedAt, entry.lastModifiedBy.ifBlank { ClipboardOplog.deviceId }))
        return when {
        receiptDevices.isNotEmpty() -> ClipboardSyncStatus(
            ClipboardSyncState.RECEIPT_CONFIRMED, peerReceiptConfirmed = true,
            receiptDeviceId = receiptDevices.joinToString(","),
            sourceOrLastModifiedDeviceId = entry.lastModifiedBy.takeIf { it.isNotBlank() },
        )
        !entry.hasBeenSynced && !entry.syncExposurePending -> ClipboardSyncStatus(
            ClipboardSyncState.LOCAL_ONLY,
            sourceOrLastModifiedDeviceId = entry.lastModifiedBy.takeIf { it.isNotBlank() },
        )
        entry.syncExposurePending -> ClipboardSyncStatus(
            ClipboardSyncState.EXPOSURE_PENDING,
            sourceOrLastModifiedDeviceId = entry.lastModifiedBy.takeIf { it.isNotBlank() },
        )
        else -> ClipboardSyncStatus(
            if (receiptDevices.isNotEmpty()) ClipboardSyncState.RECEIPT_CONFIRMED
            else ClipboardSyncState.SHARED_OR_LEGACY_UNKNOWN,
            peerReceiptConfirmed = receiptDevices.isNotEmpty(),
            receiptDeviceId = receiptDevices.joinToString(",").takeIf { it.isNotBlank() },
            sourceOrLastModifiedDeviceId = entry.lastModifiedBy.takeIf { it.isNotBlank() },
        )
        }
    }

    /** Monotonic receipt-store revision for refreshing advanced status labels. */
    fun receiptRevision(): Long = ClipboardReceiptStore.revision

    /** 显式恢复一个历史条目版本；恢复是新的本机版本，会正常进入同步。 */
    suspend fun restoreRevision(id: String): Boolean = withSyncLock {
        ClipboardPurge.purgeExpiredDeletedUnlocked()
        restoreRevisionUnlocked(id)
    }

    private suspend fun restoreRevisionUnlocked(id: String): Boolean {
        val op = ClipboardOplog.readAll().firstOrNull { ClipboardOplog.revisionId(it) == id } ?: return false
        if (!ClipboardRevisionRecovery.canRestore(op, ::recoverableImage)) return false
        op.group?.let { payload ->
            val old = clbGroupDao.getBySyncId(op.syncId)
            val now = nextMutationTime()
            ClipboardOplog.withTransaction(clbDb) {
                val stable = op.syncId.ifBlank { ClipboardOplog.newSyncId() }
                val restored = (old ?: ClipboardGroup(name = payload.name, sortOrder = payload.sortOrder))
                    .copy(name = payload.name, sortOrder = payload.sortOrder, syncId = stable,
                        updatedAt = now, deleted = false, deviceId = ClipboardOplog.deviceId)
                clbGroupDao.upsert(restored)
                ClipboardOplog.append(ClipboardOplog.OP_GROUP_RENAME, stable,
                    group = ClipboardOplog.GroupOp(restored.name, restored.sortOrder), ts = now)
            }
            return true
        }
        val payload = op.entry ?: return false
        val local = clbDao.getBySyncId(op.syncId) ?: ClipboardEntry(text = payload.text, syncId = op.syncId)
        val imagePath = if (payload.type.startsWith("image/")) {
            imageBase64ToFile(payload.imageData, payload.type)
                ?: payload.imagePath?.takeIf { ClipboardPurge.isPrivateClipboardImage(it) && File(it).isFile }
                ?: local.imagePath?.takeIf { ClipboardPurge.isPrivateClipboardImage(it) && File(it).isFile }
                ?: return false
        } else null
        val now = nextMutationTime()
        ClipboardOplog.withTransaction(clbDb) {
            val group = payload.groupSyncId.takeIf { it.isNotBlank() }?.let { clbGroupDao.getBySyncId(it) }
                ?: payload.groupName.takeIf { it.isNotBlank() }?.let { clbGroupDao.getByName(it) }
            clbDao.upsert(local.copy(text = payload.text, pinned = payload.pinned, timestamp = payload.timestamp,
                type = payload.type, sensitive = payload.sensitive, deleted = false,
                imagePath = imagePath, sortOrder = payload.sortOrder,
                groupId = group?.id ?: 0, groupSyncId = group?.syncId ?: payload.groupSyncId,
                updatedAt = now, syncId = local.syncId.ifEmpty { ClipboardOplog.newSyncId() },
                lastModifiedBy = ClipboardOplog.deviceId))
            ClipboardOplog.append(ClipboardOplog.OP_INSERT, local.syncId.ifEmpty { op.syncId },
                payload.copy(deleted = false, imagePath = imagePath, imageData = null), ts = now)
        }
        updateItemCount(); return true
    }

    /** 恢复删除条目。过期或正文/图片已清理的墓碑不可恢复。 */
    suspend fun restoreDeleted(id: Int): Boolean = withSyncLock {
        ClipboardPurge.purgeExpiredDeletedUnlocked()
        val row = clbDao.getAllIncludingDeleted().firstOrNull { it.id == id && it.deleted }
            ?: return@withSyncLock false
        val revision = ClipboardOplog.readAll().asReversed().firstOrNull {
            it.syncId == row.syncId && ClipboardRevisionRecovery.canRestore(it, ::recoverableImage)
        } ?: return@withSyncLock false
        restoreRevisionUnlocked(ClipboardOplog.revisionId(revision))
    }

    /**
     * 立即清除正文、私有图片及历史正文，但永久保留删除墓碑和删除操作传播。
     * 这是不可逆操作：后续 restoreDeleted 必然返回 false。
     */
    suspend fun forceDelete(id: Int): Boolean = ClipboardDelivery.withLock {
        withSyncLock {
            val old = clbDao.getAllIncludingDeleted().firstOrNull { it.id == id }
                ?: return@withSyncLock false
            if (!ClipboardDeletionPolicy.needsTombstone(old.hasBeenSynced, old.syncExposurePending)) {
                ClipboardOplog.withTransaction(clbDb) { deleteEntryUnlocked(old) }
                if (lastEntry?.id == id) lastEntry = null
                updateItemCount()
                return@withSyncLock true
            }
            rememberDeletedClip(old)
            val stable = old.syncId.ifEmpty { ClipboardOplog.newSyncId() }
            val now = nextMutationTime()
            val paths = (listOfNotNull(old.imagePath) + ClipboardOplog.imagePathsForSyncId(stable)).distinct()
            ClipboardOplog.withTransaction(clbDb) {
                val tombstone = old.copy(text = "", imagePath = null, pinned = false,
                    syncId = stable, deleted = true, updatedAt = now,
                    lastModifiedBy = ClipboardOplog.deviceId,
                    hasBeenSynced = true, syncExposurePending = false)
                clbDao.upsert(tombstone)
                ClipboardOplog.append(ClipboardOplog.OP_DELETE, stable, entry = entryOp(tombstone, true), ts = now)
                // Soft rewrite removes all historical payloads while retaining the blank DELETE op.
                ClipboardOplog.stageDeletion(ClipboardOplog.Deletion(stable, now, hard = false, imagePaths = paths))
            }
            if (lastEntry?.id == id) lastEntry = null
            updateItemCount()
            true
        }
    }

    /** 默认「图片」分组的展示名（复制的图片自动归入此组）。 */
    const val DEFAULT_IMAGE_GROUP_NAME = "图片"

    private var defaultImageGroupId = 0

    /**
     * 确保默认「图片」分组存在并返回其 groupId。
     * 复制的图片条目（captureImageEntry）会自动归入该分组，便于集中查看。
     * 分组只存本地 Room 库，不写导出，不影响与小企鹅互操作。
     */
    suspend fun ensureDefaultImageGroup(): Int = withSyncLock {
        ClipboardOplog.withTransaction(clbDb) { ensureDefaultImageGroupUnlocked() }
    }

    private suspend fun ensureDefaultImageGroupUnlocked(): Int {
        if (defaultImageGroupId == 0 || clbGroupDao.get(defaultImageGroupId)?.deleted != false) {
            val existing = clbGroupDao.getAll().firstOrNull { it.name == DEFAULT_IMAGE_GROUP_NAME }
            defaultImageGroupId = existing?.id ?: clbGroupDao.insert(
                ClipboardGroup(name = DEFAULT_IMAGE_GROUP_NAME, sortOrder = 0,
                    syncId = ClipboardOplog.newSyncId(), updatedAt = nextMutationTime(),
                    deviceId = ClipboardOplog.deviceId)
            ).toInt()
            clbGroupDao.get(defaultImageGroupId)?.let { group ->
                if (!ClipboardOplog.hasBaselineOp(group.syncId)) ClipboardOplog.append(ClipboardOplog.OP_GROUP_ADD,
                    group.syncId, group = ClipboardOplog.GroupOp(group.name, group.sortOrder), ts = group.updatedAt)
            }
        }
        return defaultImageGroupId
    }

    suspend fun haveUnpinned() = clbDao.haveUnpinned()

    fun allEntries() = clbDao.allEntries()

    /** 全量读取未删除条目（供全屏管理页直接展示）。 */
    suspend fun getAll(): List<ClipboardEntry> = clbDao.getAll()

    /** 全量读取未删除条目，按手动排序优先、其次时间倒序（最新在最上面）。 */
    suspend fun getAllSorted(): List<ClipboardEntry> = clbDao.getAllSorted()

    /** 按时间倒序读取（最新在上，不做置顶优先）。 */
    suspend fun getAllByTimeDesc(): List<ClipboardEntry> = clbDao.getAllByTimeDesc()

    /**
     * 时间窗口内的最近文本条目（带 LIMIT，图片已排除）。
     * 面板只关心最近 10 分钟，不该为此把整张表读进内存——见 [ClipboardDao.getRecentTextSince]。
     */
    suspend fun getRecentTextSince(cutoff: Long, now: Long, limit: Int): List<ClipboardEntry> =
        clbDao.getRecentTextSince(cutoff, now, limit)

    /** 时间窗口内的最近图片条目（带 LIMIT，类型条件下推到 SQL）。 */
    suspend fun getRecentImagesSince(cutoff: Long, now: Long, limit: Int): List<ClipboardEntry> =
        clbDao.getRecentImagesSince(cutoff, now, limit)

    /** 按时间正序读取（最旧在上）。 */
    suspend fun getAllByTimeAsc(): List<ClipboardEntry> = clbDao.getAllByTimeAsc()

    /** 按更新时间倒序读取（最近变更/最近操作过的在顶）。 */
    suspend fun getAllByUpdatedAtDesc(): List<ClipboardEntry> = clbDao.getAllByUpdatedAtDesc()

    /** 按文本字典序读取（忽略大小写，其次时间倒序）。 */
    suspend fun getAllByTextAsc(): List<ClipboardEntry> = clbDao.getAllByTextAsc()

    /** 图片优先（图片在最前，其余按时间倒序）。 */
    suspend fun getAllByImageFirst(): List<ClipboardEntry> = clbDao.getAllByImageFirst()

    /** 纯文本优先（文本在最前，图片靠后，其余按时间倒序）。 */
    suspend fun getAllByTextFirst(): List<ClipboardEntry> = clbDao.getAllByTextFirst()

    /** 按自定义拖拽顺序读取（sortOrder 越大越靠前）。 */
    suspend fun getAllBySortOrder(): List<ClipboardEntry> = clbDao.getAllBySortOrder()

    /** 更新某条目的手动排序位置（拖动排序用）。 */
    suspend fun reorderEntry(id: Int, sortOrder: Long) = withSyncLock {
        ClipboardOplog.withTransaction(clbDb) {
            clbDao.get(id)?.let { old ->
                val now = nextMutationTime()
                val stable = old.syncId.ifEmpty { ClipboardOplog.newSyncId() }
                val updated = old.copy(sortOrder = sortOrder, syncId = stable,
                    updatedAt = now, lastModifiedBy = ClipboardOplog.deviceId)
                clbDao.upsert(updated)
                ClipboardOplog.append(ClipboardOplog.OP_SET_GROUP, stable,
                    entry = entryOp(updated, updated.deleted), ts = now)
            }
        }
    }

    private suspend fun entryOp(e: ClipboardEntry, deleted: Boolean = e.deleted) = ClipboardOplog.EntryOp(
        text = e.text, pinned = e.pinned, timestamp = e.timestamp, type = e.type,
        sensitive = e.sensitive, deleted = deleted, groupName = groupNameById(e.groupId),
        imagePath = e.imagePath, groupSyncId = e.groupSyncId, sortOrder = e.sortOrder)

    /**
     * 旧数据回填：给 syncId 为空的行补跨设备主键并追加一条基线操作，让它们进入同步。
     *
     * 谁会产生空 syncId 的行：升级前的历史数据、旧协议（房间模式）的导入路径、
     * 以及任何绕过 [ClipboardOplog] 直接插表的遗留代码。不回填的话这些行
     * 永远不进同步（`ClipboardPeerCollection` 以 syncId 为主键，空 key 直接跳过），
     * 且「未同步」筛选会把它们全部亮出来。
     *
     * 设计：
     * - 幂等：只处理 `syncId=''` 的行，`backfillSyncId` 带 `AND syncId=''` 条件，并发也不会双写；
     * - `updatedAt` 重置为当前变异时钟（旧行的 0 会在字段级 LWW 里永远输给任何对端版本）；
     * - `hasBeenSynced=1`：这些行在被回填前从未暴露给任何对端，但回填本身不产生新内容，
     *   若置 0 会立刻被自动同步推给所有设备——与旧版本「升级后数据不主动上传」的语义一致；
     * - 同时补一条基线 op，避免恢复/快照路径把回填行当孤儿。
     */
    private suspend fun backfillLegacySyncIds() = withSyncLock {
        val legacy = clbDao.getLegacyNoSyncId()
        if (legacy.isEmpty()) return@withSyncLock
        Timber.i("clipboard: backfilling %d legacy row(s) with syncId", legacy.size)
        for (row in legacy) {
            val syncId = ClipboardOplog.newSyncId()
            val now = nextMutationTime()
            val updated = row.copy(
                syncId = syncId, updatedAt = now, hasBeenSynced = true,
                lastModifiedBy = ClipboardOplog.deviceId,
            )
            ClipboardOplog.withTransaction(clbDb) {
                if (clbDao.backfillSyncId(row.id, syncId, now) > 0) {
                    ClipboardOplog.append(ClipboardOplog.OP_HISTORY_ENTRY, syncId,
                        entry = entryOp(updated, deleted = row.deleted), ts = now)
                }
            }
        }
        updateItemCount()
    }
    suspend fun pin(id: Int) = mutateEntry(id, ClipboardOplog.OP_PIN) { it.copy(pinned = true) }
    suspend fun unpin(id: Int) = mutateEntry(id, ClipboardOplog.OP_PIN) { it.copy(pinned = false) }
    suspend fun updateText(id: Int, text: String) = mutateEntry(id, ClipboardOplog.OP_UPDATE_TEXT) { it.copy(text = text) }

    /**
     * 把指定条目的文本分句后插入到临时分组「分句」中，返回分组 id。
     * 原条目不变。如果只有一段则返回 -1 表示无需分组。
     */
    suspend fun segmentToGroup(id: Int, groupName: String = "分句"): Int = withSyncLock {
        val source = clbDao.get(id) ?: return@withSyncLock -1
        val text = source.text
        val segments = ClipboardSentenceSplitter.split(text)
        if (segments.size <= 1) return@withSyncLock -1

        ClipboardOplog.withTransaction(clbDb) {
            // 创建临时分组
            val groups = clbGroupDao.getAll()
            val order = (groups.maxOfOrNull { it.sortOrder } ?: 0) + 1
            val now = nextMutationTime()
            val groupSyncId = ClipboardOplog.newSyncId()
            val groupId = clbGroupDao.insert(
                ClipboardGroup(name = groupName, sortOrder = order,
                    syncId = groupSyncId, updatedAt = now, deviceId = ClipboardOplog.deviceId)
            ).toInt()
            ClipboardOplog.append(ClipboardOplog.OP_GROUP_ADD, groupSyncId,
                group = ClipboardOplog.GroupOp(groupName, order), ts = now)

            // 逐段插入条目到该分组（第一段时间戳最大，排在列表最前）
            val groupSyncIdStr = clbGroupDao.get(groupId)?.syncId.orEmpty()
            val baseTime = System.currentTimeMillis()
            for ((idx, seg) in segments.withIndex()) {
                val ts = nextMutationTime()
                val syncId = ClipboardOplog.newSyncId()
                val entry = ClipboardEntry(
                    text = seg,
                    pinned = false,
                    timestamp = baseTime - idx,
                    type = source.type,
                    sensitive = source.sensitive,
                    groupId = groupId,
                    groupSyncId = groupSyncIdStr,
                    syncId = syncId,
                    updatedAt = ts,
                    lastModifiedBy = ClipboardOplog.deviceId,
                    hasBeenSynced = false
                )
                clbDao.insert(entry)
                ClipboardOplog.append(ClipboardOplog.OP_INSERT, syncId,
                    entry = entryOp(entry, false), ts = ts)
            }
            groupId
        }
    }


    private suspend fun mutateEntry(id: Int, opType: String, transform: (ClipboardEntry) -> ClipboardEntry) = withSyncLock {
        var result: ClipboardEntry? = null
        ClipboardOplog.withTransaction(clbDb) {
            val old = clbDao.get(id) ?: return@withTransaction
            val now = nextMutationTime()
            val stable = old.syncId.ifEmpty { ClipboardOplog.newSyncId() }
            val updated = transform(old).copy(syncId = stable, updatedAt = now, lastModifiedBy = ClipboardOplog.deviceId)
            clbDao.upsert(updated)
            ClipboardOplog.append(opType, stable, entry = entryOp(updated, false), ts = now)
            result = updated
        }
        result?.let { if (lastEntry?.id == id) updateLastEntry(it) }
    }

    /** Unexposed local rows are erased; shared/uncertain rows retain recoverable content for seven days. */
    internal suspend fun deleteEntryUnlocked(old: ClipboardEntry, now: Long = nextMutationTime()) {
        // 先留档再删：捕获协程可能正排队等锁，拿到锁后靠这张表认出「这是刚删的那条」。
        rememberDeletedClip(old)
        val stable = old.syncId.ifEmpty { ClipboardOplog.newSyncId() }
        val tombstone = ClipboardDeletionPolicy.retainedDeletion(old, stable, now, ClipboardOplog.deviceId)
        if (tombstone != null) {
            // Ensure a live revision exists even for legacy/imported rows without an INSERT.
            ClipboardOplog.archive(stable, old.updatedAt, old.lastModifiedBy,
                entry = entryOp(old, false))
            clbDao.upsert(tombstone)
            ClipboardOplog.append(ClipboardOplog.OP_DELETE, stable, entry = entryOp(tombstone, true), ts = now)
        } else {
            val paths = (listOfNotNull(old.imagePath) + ClipboardOplog.imagePathsForSyncId(stable)).distinct()
            // 硬删（未同步过的本地条目）前留内存快照，供 Snackbar「撤销」恢复。
            synchronized(deletedSnapshots) { deletedSnapshots[old.id] = old }
            clbDao.deleteById(old.id)
            ClipboardOplog.stageDeletion(ClipboardOplog.Deletion(stable, now, hard = true, imagePaths = paths))
        }
    }

    suspend fun delete(id: Int) = ClipboardDelivery.withLock {
        withSyncLock {
            if (lastEntry?.id == id) lastEntry = null
            ClipboardOplog.withTransaction(clbDb) { clbDao.get(id)?.let { deleteEntryUnlocked(it) } }
            updateItemCount()
        }
    }

    suspend fun deleteAll(skipPinned: Boolean = true): IntArray = ClipboardDelivery.withLock {
        withSyncLock {
            val ids = if (skipPinned) clbDao.findUnpinnedIds() else clbDao.findAllIds()
            if (lastEntry?.id?.let { it in ids } == true) lastEntry = null
            ClipboardOplog.withTransaction(clbDb) {
                // Read once and persist one logical clock value, not one fsync/query per selected row.
                val selected = ids.toHashSet()
                val now = nextMutationTime()
                clbDao.getAll().filter { it.id in selected }.forEach { deleteEntryUnlocked(it, now) }
            }
            updateItemCount(); ids
        }
    }

    /**
     * 【撤销删除】把刚删掉的条目恢复回来（Snackbar 上点「撤销」）。
     * 两条路径：
     *  1）墓碑还在（deleted=1 的行）→ 直接 deleted=0，并写一条新的 OP_INSERT 让同步
     *    把「复活」传播出去（新时间戳晚于墓碑，不会被同步侧的墓碑守卫拒绝）；
     *  2）行已被物理删除（未同步过的本地条目）→ 用删除时留在内存里的快照重新插入。
     */
    suspend fun undoDelete(vararg ids: Int) = ClipboardDelivery.withLock {
        withSyncLock {
            ClipboardOplog.withTransaction(clbDb) {
                val now = nextMutationTime()
                for (id in ids) {
                    val row = clbDao.getAny(id)
                    if (row != null) {
                        if (!row.deleted) continue
                        val stable = row.syncId.ifEmpty { ClipboardOplog.newSyncId() }
                        val revived = row.copy(
                            syncId = stable, deleted = false,
                            updatedAt = now, lastModifiedBy = ClipboardOplog.deviceId
                        )
                        clbDao.upsert(revived)
                        ClipboardOplog.append(ClipboardOplog.OP_INSERT, stable,
                            entry = entryOp(revived, false), ts = now)
                    } else {
                        val snap = synchronized(deletedSnapshots) { deletedSnapshots[id] }
                            ?: continue
                        val stable = ClipboardOplog.newSyncId()
                        val revived = snap.copy(
                            id = 0, deleted = false, syncId = stable,
                            updatedAt = now, lastModifiedBy = ClipboardOplog.deviceId
                        )
                        clbDao.insert(revived)
                        ClipboardOplog.append(ClipboardOplog.OP_INSERT, stable,
                            entry = entryOp(revived, false), ts = now)
                    }
                }
            }
            updateItemCount()
        }
    }

    suspend fun realDelete() = withSyncLock {
        // 只物理清理“从未同步过”的本地残留（无 syncId）。
        // 带 syncId 的墓碑必须保留：它们是删除意图的传播载体，
        // 若删掉则本机快照不再包含这些条目，对端存活副本会把它们传回来造成“复活”。
        ClipboardOplog.withTransaction(clbDb) { clbDao.realDeleteLocalOnly() }
    }

    /** Main-callable retention entry point; returns the number of deleted rows purged. */
    suspend fun purgeExpiredDeleted(
        now: Long = System.currentTimeMillis(),
        retentionMs: Long = ClipboardPurge.DEFAULT_RETENTION_MS,
    ): Int = ClipboardPurge.purgeExpiredDeleted(now, retentionMs)

    /* ===== 搜索（额外配置，快速寻找） ===== */

    fun search(query: String) = clbDao.search(query)

    /** 搜索并返回完整列表（供全屏搜索结果页直接展示，非分页）。 */
    suspend fun searchAll(query: String): List<ClipboardEntry> = clbDao.searchAll(query)

    /** 搜索限定在某分组内：groupId>0 用该组；groupId==0 全量；groupId==-1 未分组。 */
    fun searchIn(groupId: Int, query: String) = when {
        groupId > 0 -> clbDao.searchInGroup(groupId, query)
        groupId == -1 -> clbDao.searchUngrouped(query)
        else -> clbDao.search(query)
    }

    /* ===== 分组（额外配置，快速寻找） ===== */

    suspend fun getGroups(): List<ClipboardGroup> = clbGroupDao.getAll()

    suspend fun getGroup(id: Int): ClipboardGroup? = clbGroupDao.get(id)

    suspend fun addGroup(name: String): Int = withSyncLock {
        ClipboardOplog.withTransaction(clbDb) {
            val groups = clbGroupDao.getAll(); val order = (groups.maxOfOrNull { it.sortOrder } ?: 0) + 1
            val now = nextMutationTime(); val syncId = ClipboardOplog.newSyncId()
            val id = clbGroupDao.insert(ClipboardGroup(name = name, sortOrder = order, syncId = syncId, updatedAt = now, deviceId = ClipboardOplog.deviceId)).toInt()
            ClipboardOplog.append(ClipboardOplog.OP_GROUP_ADD, syncId, group = ClipboardOplog.GroupOp(name, order), ts = now); id
        }
    }

    suspend fun renameGroup(id: Int, name: String) = withSyncLock {
        ClipboardOplog.withTransaction(clbDb) {
            val old = clbGroupDao.get(id) ?: return@withTransaction
            val now = nextMutationTime(); val stable = old.syncId.ifEmpty { ClipboardOplog.newSyncId() }
            val updated = old.copy(name = name, syncId = stable, updatedAt = now, deviceId = ClipboardOplog.deviceId)
            clbGroupDao.upsert(updated)
            ClipboardOplog.append(ClipboardOplog.OP_GROUP_RENAME, stable, group = ClipboardOplog.GroupOp(name, old.sortOrder), ts = now)
        }
    }

    suspend fun reorderGroup(id: Int, sortOrder: Int) = withSyncLock {
        ClipboardOplog.withTransaction(clbDb) {
            clbGroupDao.get(id)?.let { old ->
                val now = nextMutationTime(); val stable = old.syncId.ifEmpty { ClipboardOplog.newSyncId() }
                clbGroupDao.upsert(old.copy(sortOrder = sortOrder, syncId = stable,
                    updatedAt = now, deviceId = ClipboardOplog.deviceId))
                ClipboardOplog.append(ClipboardOplog.OP_GROUP_RENAME, stable,
                    group = ClipboardOplog.GroupOp(old.name, sortOrder), ts = now)
            }
        }
    }

    /** 删除分组，并把该组下条目移回「未分组」。 */
    suspend fun deleteGroup(id: Int) = withSyncLock {
        ClipboardOplog.withTransaction(clbDb) {
            val group = clbGroupDao.get(id) ?: return@withTransaction
            val now = nextMutationTime(); val stable = group.syncId.ifEmpty { ClipboardOplog.newSyncId() }
            clbDao.getAllIncludingDeleted().filter { it.groupId == id }.forEach { old ->
                val ets = nextMutationTime(); val es = old.syncId.ifEmpty { ClipboardOplog.newSyncId() }
                val cleared = old.copy(groupId = 0, groupSyncId = "", syncId = es, updatedAt = ets, lastModifiedBy = ClipboardOplog.deviceId)
                clbDao.upsert(cleared)
                ClipboardOplog.append(ClipboardOplog.OP_SET_GROUP, es, entry = entryOp(cleared, cleared.deleted), ts = ets)
            }
            clbGroupDao.markDeleted(id, now, ClipboardOplog.deviceId)
            clbGroupDao.setSyncInfo(id, stable, now, ClipboardOplog.deviceId)
            ClipboardOplog.append(ClipboardOplog.OP_GROUP_DELETE, stable, group = ClipboardOplog.GroupOp(group.name, group.sortOrder), ts = now)
        }
    }

    /** 彻底删除分组及其组内所有条目（不移回未分组）。用于清理临时分组。
     * 与 delete()/deleteAll() 同样持有 Delivery 栅栏：硬删除不得与在途的
     * 捕获→发送交错，否则已捕获的未同步条目会被硬删后仍被发出、在对端复活。 */
    suspend fun purgeGroup(id: Int) = ClipboardDelivery.withLock {
        withSyncLock {
            ClipboardOplog.withTransaction(clbDb) {
                val group = clbGroupDao.get(id) ?: return@withTransaction
                val now = nextMutationTime()
                val stable = group.syncId.ifEmpty { ClipboardOplog.newSyncId() }
                clbDao.getAllIncludingDeleted().filter { it.groupId == id }.forEach { old ->
                    deleteEntryUnlocked(old, now)
                }
                clbGroupDao.markDeleted(id, now, ClipboardOplog.deviceId)
                clbGroupDao.setSyncInfo(id, stable, now, ClipboardOplog.deviceId)
                ClipboardOplog.append(ClipboardOplog.OP_GROUP_DELETE, stable, group = ClipboardOplog.GroupOp(group.name, group.sortOrder), ts = now)
            }
            updateItemCount()
        }
    }

    suspend fun setEntryGroup(entryId: Int, groupId: Int) = withSyncLock {
        ClipboardOplog.withTransaction(clbDb) {
            val old = clbDao.get(entryId) ?: return@withTransaction
            val group = if (groupId == 0) null else clbGroupDao.get(groupId)
            val now = nextMutationTime(); val stable = old.syncId.ifEmpty { ClipboardOplog.newSyncId() }
            val updated = old.copy(groupId = group?.id ?: 0, groupSyncId = group?.syncId ?: "", syncId = stable, updatedAt = now, lastModifiedBy = ClipboardOplog.deviceId)
            clbDao.upsert(updated)
            ClipboardOplog.append(ClipboardOplog.OP_SET_GROUP, stable, entry = entryOp(updated, false), ts = now)
        }
    }

    fun entriesInGroup(groupId: Int) = if (groupId > 0) clbDao.entriesInGroup(groupId) else clbDao.ungroupedEntries()

    suspend fun countInGroup(groupId: Int) = clbDao.countInGroup(groupId)

    private suspend fun groupNameById(groupId: Int): String {
        if (groupId == 0) return ""
        // 分组名可能尚未缓存；直接从库读取，兼顾同步定位
        return runCatching { clbGroupDao.get(groupId)?.name }.getOrNull() ?: ""
    }

    /** 供同步引擎读取本地完整数据。 */
    suspend fun readAllIncludingDeleted() = clbDao.getAllIncludingDeleted()
    suspend fun readAllGroupsIncludingAll() = clbGroupDao.getAllIncludingAll()

    /**
     * 同步前「托底生成」：扫描本地全部非删除条目与分组，为尚未出现在 oplog 中的
     * 历史数据补生成基线操作（INSERT / GROUP_ADD），使旧数据也能被局域网同步拉取，
     * 而不只限于近期复制产生的日志。生成过的数据（syncId 已在 oplog）会跳过。
     * 返回本轮新生成的基线条数。
     */
    suspend fun ensureSyncData(): Int = withSyncLock { ClipboardOplog.withTransaction(clbDb) { ensureSyncDataUnlocked() } }

    /** Caller must hold withSyncLock and, for migration/snapshot, the Room transaction. */
    internal suspend fun ensureSyncDataUnlocked(): Int {
        var generated = 0
        // Advance the logical clock past every persisted version without
        // rewriting those versions (old timestamps are part of their identity).
        val persistedMax = maxOf(
            clbDao.getAllIncludingDeleted().maxOfOrNull { maxOf(it.updatedAt, it.timestamp) } ?: 0L,
            clbGroupDao.getAllIncludingAll().maxOfOrNull { it.updatedAt } ?: 0L,
            ClipboardOplog.readAll().maxOfOrNull { it.ts } ?: 0L,
        )
        observeRemoteTime(persistedMax)
        val now = nextMutationTime()

        // 旧版本曾物理删除分组；把 oplog 中的删除恢复为永久墓碑后再做基线。
        ClipboardOplog.readAll().filter { it.opType == ClipboardOplog.OP_GROUP_DELETE && it.syncId.isNotBlank() }.forEach { op ->
            if (clbGroupDao.getBySyncId(op.syncId) == null) {
                val p = op.group ?: ClipboardOplog.GroupOp("", 0)
                clbGroupDao.insert(ClipboardGroup(name = p.name, sortOrder = p.sortOrder, syncId = op.syncId, updatedAt = op.ts, deleted = true, deviceId = op.deviceId))
                generated++
            }
        }

        // 1. 分组：未建基线的补 GROUP_ADD（已删分组已被物理删除、不会出现在库里，其删除墓碑在 deleteGroup 时已写）
        clbGroupDao.getAllIncludingAll().forEach { g ->
            val existingSyncId = g.syncId.takeIf { it.isNotBlank() }
            val syncId = existingSyncId ?: ClipboardOplog.newSyncId()
            if (existingSyncId == null || g.deviceId.isBlank()) {
                clbGroupDao.setSyncInfo(g.id, syncId, g.updatedAt, g.deviceId.ifBlank { ClipboardOplog.deviceId })
            }
            if (!ClipboardOplog.hasBaselineOp(syncId)) {
                ClipboardOplog.append(
                    ClipboardOplog.OP_GROUP_ADD, syncId,
                    group = ClipboardOplog.GroupOp(g.name, g.sortOrder), ts = g.updatedAt
                )
                generated++
            }
        }

        // 2. 条目
        clbDao.getAllIncludingDeleted().forEach { entry ->
            if (entry.groupId != 0) {
                clbGroupDao.get(entry.groupId)?.syncId?.takeIf { it.isNotBlank() }?.let {
                    if (entry.groupSyncId != it) clbDao.setGroup(entry.id, entry.groupId, it)
                }
            }
            val existingSyncId = entry.syncId.takeIf { it.isNotBlank() }
            val syncId = existingSyncId ?: ClipboardOplog.newSyncId()
            val finalTs = entry
                .let { if (it.updatedAt > 0) it.updatedAt else it.timestamp }
                .let { if (it > 0) it else now }
            if (existingSyncId == null || entry.lastModifiedBy.isBlank() || entry.updatedAt <= 0) {
                clbDao.upsert(entry.copy(syncId = syncId, updatedAt = finalTs,
                    groupSyncId = entry.groupSyncId.ifBlank { clbGroupDao.get(entry.groupId)?.syncId.orEmpty() },
                    lastModifiedBy = entry.lastModifiedBy.ifBlank { ClipboardOplog.deviceId }))
            }

            if (!ClipboardOplog.hasBaselineOp(syncId)) {
                // 从未发过 INSERT 基线：无论是否已删先建基线（保证对端认知该 id / 作为删除前提）
                if (existingSyncId == null) clbDao.setSyncInfo(entry.id, syncId, finalTs)
                ClipboardOplog.append(
                    ClipboardOplog.OP_INSERT, syncId,
                    ClipboardOplog.EntryOp(
                        text = entry.text,
                        pinned = entry.pinned,
                        timestamp = entry.timestamp,
                        type = entry.type,
                        sensitive = entry.sensitive,
                        deleted = false,
                        groupName = groupNameById(entry.groupId),
                        imagePath = entry.imagePath,
                        groupSyncId = entry.groupSyncId.ifBlank { clbGroupDao.get(entry.groupId)?.syncId.orEmpty() },
                        sortOrder = entry.sortOrder,
                    ),
                    ts = finalTs
                )
                generated++
            }
            // 已建基线且条目已删、但未发过删除墓碑 → 补 DELETE（同步删除到对端）
            if (entry.deleted && !ClipboardOplog.hasDeleteOp(syncId)) {
                ClipboardOplog.append(
                    ClipboardOplog.OP_DELETE, syncId,
                    ClipboardOplog.EntryOp(
                        text = entry.text,
                        pinned = entry.pinned,
                        timestamp = entry.timestamp,
                        type = entry.type,
                        sensitive = entry.sensitive,
                        deleted = true,
                        groupName = groupNameById(entry.groupId),
                        imagePath = entry.imagePath,
                        groupSyncId = entry.groupSyncId.ifBlank { clbGroupDao.get(entry.groupId)?.syncId.orEmpty() },
                        sortOrder = entry.sortOrder,
                    ),
                    ts = finalTs
                )
                generated++
            }
        }

        return generated
    }

    /* ===== 导入 / 导出 ===== */

    /** 导出一致性快照；不复制 Room 文件，因此不受 WAL 竞争影响。 */
    suspend fun exportTo(output: java.io.OutputStream): Int = withSyncLock {
        val payload = ClipboardOplog.withTransaction(clbDb) { manualBackupPacketUnlocked() }
        val packageName = org.fcitx.fcitx5.android.BuildConfig.APPLICATION_ID
        val versionName = org.fcitx.fcitx5.android.BuildConfig.VERSION_NAME
        ClipboardExportManager.export(payload.packet, packageName, versionName, output) { key -> payload.images[key]?.invoke() }
    }

    /**
     * 从输入流导入剪切板数据（统一 zip 载体）。
     * 读取便携快照或兼容的旧数据库，按稳定身份和版本合并，不清理本机数据。
     * 返回新增、更新或图片补全的条目与分组数。
     */
    suspend fun importFrom(input: InputStream): Int {
        // Parsing is intentionally outside the lock; malformed/incorrect入口 throws a
        // useful error instead of being reported as a successful zero-row import.
        val imported = ClipboardExportManager.importArchive(input)
        val changed = try { ClipboardManualRestore.merge(imported) } finally { imported.close() }
        updateItemCount()
        return changed
    }

    /** Must run under syncMutex and a Room transaction. It deliberately does not call
     * ClipboardSnapshotStore.capture(), whose network path applies retention purge. */
    private data class ManualBackupPayload(val packet: ClipboardSyncPacket, val images: Map<String, () -> InputStream>)
    private suspend fun manualBackupPacketUnlocked(): ManualBackupPayload {
        val groups = clbGroupDao.getAllIncludingAll()
        val stableGroups = groups.associate { it.id to it.syncId.ifBlank { "legacy:${ClipboardOplog.deviceId}:group:${it.id}" } }
        val byId = groups.associateBy { it.id }
        val images = linkedMapOf<String, () -> InputStream>()
        fun register(key: String, path: String?, embedded: String? = null) {
            val file = path?.takeIf { ClipboardPurge.isPrivateClipboardImage(it) }?.let(::File)?.takeIf { it.isFile }
            when {
                file != null -> images[key] = { file.inputStream() }
                !embedded.isNullOrBlank() -> images[key] = {
                    android.util.Base64InputStream(embedded.byteInputStream(), android.util.Base64.DEFAULT)
                }
                !path.isNullOrBlank() -> error("备份图片原文件已缺失，未完成备份：${File(path).name}")
            }
        }
        val entries = clbDao.getAllIncludingDeleted().map { e ->
            val id = e.syncId.ifBlank { "legacy:${ClipboardOplog.deviceId}:entry:${e.id}" }
            if (e.type.startsWith("image/")) {
                register("e:$id", e.imagePath)
                check(e.deleted || images.containsKey("e:$id")) { "剪贴板图片缺失，未完成备份" }
            }
            SyncEntry(syncId = id, text = e.text, pinned = e.pinned, timestamp = e.timestamp,
                type = e.type, sensitive = e.sensitive, deleted = e.deleted, groupName = byId[e.groupId]?.name.orEmpty(),
                updatedAt = e.updatedAt, deviceId = e.lastModifiedBy,
                groupSyncId = e.groupSyncId.ifBlank { stableGroups[e.groupId].orEmpty() }, sortOrder = e.sortOrder)
        }
        val syncGroups = groups.map { g -> SyncGroup(stableGroups.getValue(g.id), g.name, g.sortOrder, g.updatedAt, g.deleted, g.deviceId) }
        val history = ClipboardOplog.readAll().map { op ->
            val id = ClipboardOplog.revisionId(op)
            val p = op.entry?.let { e ->
                if (e.type.startsWith("image/")) register("h:$id", e.imagePath, e.imageData)
                e.copy(imagePath = null, imageData = null)
            }
            SyncRevision(id, op.syncId, op.ts, op.deviceId, op.opType, p, op.group)
        }
        return ManualBackupPayload(ClipboardSyncPacket(deviceId = ClipboardOplog.deviceId, entries = entries,
            groups = syncGroups, watermarks = allWatermarks(), history = history), images)
    }
    suspend fun nukeTable() = withSyncLock {
        withContext(coroutineContext) {
            clbDb.clearAllTables()
            updateItemCount()
        }
    }
    private var lastClipTimestamp = -1L
    private var lastClipHash = 0

    /**
     * 刚删掉的剪贴板条目「回头又被同一次复制写回来」的拦截表。
     *
     * 【为什么需要】捕获走 `launch {}` 异步写库，删除走面板点按。用户快速「复制 → 删除」时，
     * 复制产生的捕获协程可能还排在锁外，删除先提交；等它拿到锁，`clbDao.find()` 已经查不到
     * 那一行（硬删）或查不到可见行（墓碑），于是当成「新条目」再插一条——用户看到的就是
     * 「删掉的又复活了」。重查剪辑板（recheckPrimaryClip）在进程重建后同样会走这条路。
     *
     * 【判据】文本相同，且（剪贴板时间戳不晚于被删那一条）或（删除发生还不到 5 秒）。
     * 前者覆盖「同一次复制被重查补录」，后者覆盖「连点复制产生的新时间戳」。
     * 真正重新复制一次（时间戳更新且已过窗口）不受影响。
     */
    private val deletedClipGuards = object : LinkedHashMap<String, Pair<Long, Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Long>>?) = size > 32
    }
    /**
     * 兜底窗口：Android 8 以下取不到剪贴板时间戳，靠这段时长认「同一次复制」。
     * 取 1.5 秒而不是更长——用户删完立刻又真的复制一遍同一段文本是合理操作，
     * 窗口太长会把那次正当的复制也挡掉。
     */
    private const val DELETED_CLIP_GUARD_MS = 1_500L
    /** 墓碑兜底的比对窗口：删除时刻比这次复制晚多久之内仍算「同一次已删的复制」。 */
    private const val DELETED_CLIP_TOMBSTONE_WINDOW_MS = 10 * 60 * 1000L

    /**
     * 【撤销删除】被物理删除的条目在内存里留个快照（最多 64 条）。
     * 未同步过的本地条目删除是硬删（行没了），撤销时只能靠这份快照重新插入；
     * 有墓碑的行不受影响，直接走 deleted=0。
     */
    private val deletedSnapshots = object : LinkedHashMap<Int, ClipboardEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ClipboardEntry>?) = size > 64
    }

    private fun clipGuardKey(text: String): String = text.length.toString() + "#" + text.hashCode()

    /** 删除条目时留档：之后同一段文本不要被捕获链再写回来。 */
    private fun rememberDeletedClip(entry: ClipboardEntry) {
        if (entry.type.startsWith("image/")) return
        if (entry.text.isBlank()) return
        synchronized(deletedClipGuards) {
            deletedClipGuards[clipGuardKey(entry.text)] = entry.timestamp to System.currentTimeMillis()
        }
    }

    /** 这次捕获是不是刚被用户删掉的那条（是则不再入库）。 */
    private fun isDeletedClipReplay(text: String, clipTimestamp: Long): Boolean = synchronized(deletedClipGuards) {
        val guard = deletedClipGuards[clipGuardKey(text)] ?: return false
        if (clipTimestamp in 1..guard.first) return true
        System.currentTimeMillis() - guard.second < DELETED_CLIP_GUARD_MS
    }


    /** 应用主动写系统剪贴板（图片发送/粘贴）后抑制重新捕获的截止时刻（毫秒）。 */
    @Volatile private var suppressNextCaptureUntil = 0L
    @Volatile private var suppressNextCaptureUri: Uri? = null
    private const val TRANSIENT_DECRYPTED_CLIPBOARD_ID = Int.MIN_VALUE
    @Volatile private var transientDecryptedClipboardEntry: ClipboardEntry? = null
    private val phraseCipherClipboardEventDeduplicator = MessagePhraseCipherClipboardEventDeduplicator()

    /** Current in-memory clipboard suggestion; the decrypted entry is never added to the database. */
    fun currentClipboardSuggestionEntry(): ClipboardEntry? = activeTransientDecryptedClipboardEntry() ?: lastEntry

    fun hasTransientDecryptedClipboardEntry(): Boolean = activeTransientDecryptedClipboardEntry() != null

    fun consumeClipboardSuggestionText(): String? {
        val transient = transientDecryptedClipboardEntry
        if (transient != null) {
            val entry = activeTransientDecryptedClipboardEntry() ?: return null
            transientDecryptedClipboardEntry = null
            return entry.text
        }
        return lastEntry?.text
    }

    private fun activeTransientDecryptedClipboardEntry(): ClipboardEntry? {
        val entry = transientDecryptedClipboardEntry ?: return null
        val timeout = clipboardItemTimeoutPref.getValue() * 1000L
        if (timeout >= 0L && System.currentTimeMillis() - entry.timestamp >= timeout) {
            clearTransientDecryptedClipboardEntry()
            return null
        }
        return entry
    }

    fun clearTransientDecryptedClipboardEntry() {
        if (transientDecryptedClipboardEntry == null) return
        transientDecryptedClipboardEntry = null
        val empty = ClipboardEntry(id = TRANSIENT_DECRYPTED_CLIPBOARD_ID, text = "")
        onUpdateListeners.snapshot().forEach { runCatching { it.onUpdate(empty) } }
    }

    private fun publishTransientDecryptedClipboardEntry(text: String, sensitive: Boolean) {
        val entry = ClipboardEntry(
            id = TRANSIENT_DECRYPTED_CLIPBOARD_ID,
            text = text,
            timestamp = System.currentTimeMillis(),
            sensitive = sensitive,
            hasBeenSynced = false
        )
        transientDecryptedClipboardEntry = entry
        onUpdateListeners.snapshot().forEach { runCatching { it.onUpdate(entry) } }
    }

    /**
     * 把图片写入系统剪贴板（供跨应用粘贴/发送），并抑制因此触发的重新捕获，
     * 避免应用自己写回的图片又被捕获成一条新记录（产生重复条目）。
     * @return true 表示写入成功。
     */
    fun copyImageToSystemClipboard(imagePath: String, label: String = "clipboard_image"): Boolean {
        val file = File(imagePath)
        if (!file.exists()) return false
        val uri = imageContentUri(imagePath) ?: return false
        val clip = ClipData.newUri(appContext.contentResolver, label, uri)
        suppressNextCaptureUri = uri
        suppressNextCaptureUntil = System.currentTimeMillis() + 3000
        return try {
            clipboardManager.setPrimaryClip(clip)
            true
        } catch (exception: Exception) {
            suppressNextCaptureUntil = 0L
            suppressNextCaptureUri = null
            Timber.w("Failed to copy clipboard image (%s)", exception.javaClass.simpleName)
            false
        }
    }

    override fun onPrimaryClipChanged() {
        val historyEnabled = enabledPref.getValue()
        val autoDecryptEnabled = messagePhraseCipherEnabledPref.getValue()
        if (!MessagePhraseCipherClipboardPolicy.shouldListen(historyEnabled, autoDecryptEnabled)) {
            logPhraseClipboard("clip event ignored: history=$historyEnabled autoDecrypt=$autoDecryptEnabled")
            return
        }
        val clip = try {
            clipboardManager.primaryClip
        } catch (exception: Exception) {
            logPhraseClipboard("clip event primaryClip exception=${exception.javaClass.simpleName}")
            null
        } ?: run {
            logPhraseClipboard("clip event primaryClip unreadable")
            return
        }
        val suppressUri = suppressNextCaptureUri
        if (suppressUri != null) {
            val currentUri = if (clip.itemCount == 1) clip.getItemAt(0).uri else null
            val stillPending = System.currentTimeMillis() < suppressNextCaptureUntil
            suppressNextCaptureUntil = 0L
            suppressNextCaptureUri = null
            if (stillPending && currentUri == suppressUri) {
                logPhraseClipboard("clip event suppressed after matching app image copy")
                return
            }
        }
        logPhraseClipboard("clip event received: items=${clip.itemCount} mimes=${clip.description.mimeTypeCount}")
        if (autoDecryptEnabled && decryptClipboardEntryIfValid(clip)) return
        clearTransientDecryptedClipboardEntry()
        captureClipboardClipInHistory(clip)
    }

    /** Persist an ordinary copy; auto-decrypted ciphertext exits before reaching this method. */
    private fun captureClipboardClipInHistory(clip: ClipData) {
        if (!MessagePhraseCipherClipboardPolicy.shouldStoreHistory(
                enabledPref.getValue(), messagePhraseCipherEnabledPref.getValue(), validCiphertextHandled = false
            )
        ) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val timestamp = clip.description.timestamp
            if (timestamp == lastClipTimestamp) return
            lastClipTimestamp = timestamp
        } else {
            val timestamp = System.currentTimeMillis()
            val hash = clip.hashCode()
            if (timestamp - lastClipTimestamp < 100L && hash == lastClipHash) return
            lastClipTimestamp = timestamp
            lastClipHash = hash
        }
        launch { try {
            ClipboardDelivery.withLock { withSyncLock {
                if (!MessagePhraseCipherClipboardPolicy.shouldStoreHistory(
                        enabledPref.getValue(), messagePhraseCipherEnabledPref.getValue(), validCiphertextHandled = false
                    )
                ) return@withSyncLock
                val imageEntry = captureImageEntry(clip)
                // 【2.8.14 图片不再进 clipboard 表】图片改由内置插件「图片剪贴板」管：
                // 捕获到图就落进 ClipImageStore（文件 + index.json），然后直接返回，
                // 不写库、不记 oplog、不进同步。
                if (imageEntry != null) {
                    runCatching {
                        ClipImageStore.adoptFile(
                            File(imageEntry.imagePath!!),
                            imageEntry.timestamp,
                            imageEntry.type,
                        )
                    }
                    return@withSyncLock
                }
                val rawEntry = ClipboardEntry.fromClipData(clip, transformer) ?: return@withSyncLock
                // 超长文本只保存开头并标注：整行超过 CursorWindow 会让之后所有读库、同步都失败。
                val entry = if (ClipboardSizeLimits.isOversized(rawEntry.text)) {
                    val chars = rawEntry.text.length
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        runCatching { android.widget.Toast.makeText(appContext, "复制的内容过大（$chars 字），剪贴板历史只保存开头部分", android.widget.Toast.LENGTH_LONG).show() }
                    }
                    rawEntry.copy(text = ClipboardSizeLimits.shorten(rawEntry.text))
                } else rawEntry
                if (!entry.type.startsWith("image/") && entry.text.isBlank()) return@withSyncLock
                // 【防复活】刚被用户删掉的那条，捕获链再送进来就不入库。
                // 位置必须在这把锁之内：删除也只在这把锁里发生，两者不会交错判漏。
                if (!entry.type.startsWith("image/") && isDeletedClipReplay(entry.text, clip.description.timestamp)) {
                    Timber.d("clipboard capture skipped: entry was just deleted")
                    return@withSyncLock
                }
                // 【防复活·落库兜底】进程重启后上面的内存表就空了，重查剪贴板仍会把已删除的
                // 那次复制补回来。这里拿墓碑的删除时刻对一次：删除晚于这次复制 = 同一次已删
                // 的复制。基线取条目自己的时间戳，删完再复制一遍（时间戳变新）照常入库。
                if (!entry.type.startsWith("image/")) {
                    val tombstone = clbDao.findDeletedTombstoneByText(entry.text, entry.sensitive)
                    val gap = tombstone?.let { it.updatedAt - entry.timestamp }
                    // 只在「删除就发生在这之后的短时间内」认作同一次复制；不设上界的话，
                    // 多设备同步把逻辑时钟推快会让同一段文本以后再也进不来。
                    if (gap != null && gap > 0L && gap < DELETED_CLIP_TOMBSTONE_WINDOW_MS) {
                        Timber.d("clipboard capture skipped: tombstone is newer than this copy")
                        return@withSyncLock
                    }
                }
                val isImage = entry.type.startsWith("image/") && entry.imagePath != null
                try {
                    val captured = ClipboardOplog.withTransaction(clbDb) {
                    if (!isImage) {
                        clbDao.find(entry.text, entry.sensitive)?.let { old ->
                            val now = nextMutationTime()
                            val stable = old.syncId.ifEmpty { ClipboardOplog.newSyncId() }
                            val updated = old.copy(timestamp = entry.timestamp, syncId = stable,
                                updatedAt = now, lastModifiedBy = ClipboardOplog.deviceId)
                            clbDao.upsert(updated)
                            ClipboardOplog.append(ClipboardOplog.OP_INSERT, stable,
                                entry = entryOp(updated, false), ts = now)
                            return@withTransaction updated
                        }
                    }
                    // 图片条目自动归入默认「图片」分组，便于集中查看
                    val now = nextMutationTime()
                    val entryToInsert = if (isImage) {
                        val groupId = ensureDefaultImageGroupUnlocked()
                        entry.copy(groupId = groupId, groupSyncId = clbGroupDao.get(groupId)?.syncId.orEmpty())
                    } else entry
                    val syncId = ClipboardOplog.newSyncId()
                    val newEntry = entryToInsert.copy(syncId = syncId, updatedAt = now, lastModifiedBy = ClipboardOplog.deviceId, hasBeenSynced = false)
                    val rowId = clbDao.insert(newEntry)
                    // 记录「复制」操作日志（供局域网增量同步）
                    ClipboardOplog.append(
                        ClipboardOplog.OP_INSERT,
                        syncId,
                        ClipboardOplog.EntryOp(
                            text = entryToInsert.text,
                            pinned = entryToInsert.pinned,
                            timestamp = entryToInsert.timestamp,
                            type = entryToInsert.type,
                            sensitive = entryToInsert.sensitive,
                            deleted = false,
                            groupName = groupNameById(entryToInsert.groupId),
                            imagePath = entryToInsert.imagePath,
                            groupSyncId = entryToInsert.groupSyncId,
                            sortOrder = entryToInsert.sortOrder,
                        ),
                        ts = now
                    )
                    removeOutdatedUnlocked()
                    clbDao.get(rowId) ?: newEntry.copy(id = rowId.toInt())
                    }
                    updateLastEntry(captured)
                    updateItemCount()
                    // 【复制后后台自动解析】落库成功后交给 autoParse 链路：
                    // 内部自行严格匹配 + 开关门控 + 异步执行，失败静默，
                    // 绝不影响捕获链本身。跑在独立协程，不占这把同步锁。
                    runCatching { ClipboardAutoParse.onClipCaptured(captured.text) }
                } catch (exception: Exception) {
                    Timber.w("Failed to update clipboard database (%s)", exception.javaClass.simpleName)
                    updateLastEntry(entry)
                }
            } }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (t: Throwable) {
            // 拿同步锁时的恢复步骤失败（例如历史日志损坏）也不能让这次复制悄悄消失或带崩输入法。
            Timber.e(t, "clipboard capture failed before writing")
            ClipboardEntry.fromClipData(clip, transformer)?.let { runCatching { updateLastEntry(it.copy(text = ClipboardSizeLimits.shorten(it.text))) } }
        } }
    }

    /**
     * 输入法每次弹出时补查一次系统剪贴板。部分 ROM（剪贴板权限、省电策略）会漏发
     * OnPrimaryClipChanged，导致复制了却没进历史、也不触发同步。描述里的时间戳去重，
     * 同一次复制不会重复记录；Android 8 以下没有可靠的时间戳，不补查。
     */
    fun recheckPrimaryClip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val clip = runCatching { clipboardManager.primaryClip }.getOrNull() ?: return
        if (clip.description.timestamp == lastClipTimestamp) return
        runCatching { onPrimaryClipChanged() }.onFailure { Timber.w(it, "clipboard recheck failed") }
    }

    private fun logPhraseClipboard(message: String) {
        if (BuildConfig.DEBUG) Timber.tag("PhraseCipherClip").d(message)
    }

    private fun decryptClipboardEntryIfValid(clip: ClipData): Boolean {
        if (clip.itemCount != 1) {
            logPhraseClipboard("decrypt skipped: unsupported itemCount=${clip.itemCount}")
            return false
        }
        val copiedText = clip.getItemAt(0).text?.toString()?.takeIf { it.isNotEmpty() } ?: run {
            logPhraseClipboard("decrypt skipped: item text unavailable")
            return false
        }
        val plaintext = MessagePhraseCipherClipboardPolicy.autoDecryptClipboardText(
            copiedText, messagePhraseCipherKeyPref.getValue(),
            enabled = messagePhraseCipherEnabledPref.getValue()
        ) ?: run {
            logPhraseClipboard("decrypt skipped: not valid ciphertext")
            return false
        }
        val clipTimestamp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) clip.description.timestamp else null
        if (phraseCipherClipboardEventDeduplicator.isDuplicate(copiedText, clipTimestamp, System.currentTimeMillis())) {
            logPhraseClipboard("duplicate valid ciphertext event ignored")
            return true
        }
        val sensitive = ClipboardEntry.fromClipData(clip)?.sensitive ?: false
        publishTransientDecryptedClipboardEntry(plaintext, sensitive)
        android.widget.Toast.makeText(
            appContext, R.string.message_phrase_cipher_clipboard_decrypted, android.widget.Toast.LENGTH_SHORT
        ).show()
        logPhraseClipboard("valid ciphertext decrypted to transient clipboard suggestion")
        return true
    }

    private suspend fun removeOutdated() = ClipboardDelivery.withLock { withSyncLock { ClipboardOplog.withTransaction(clbDb) { removeOutdatedUnlocked() } } }

    private suspend fun removeOutdatedUnlocked() {
        // A replica's local history limit must never silently delete another device's shared data.
        if (syncPrefs.getBoolean("retain_complete_sync_collection", false)) return
        val limit = limitPref.getValue()
        val unpinned = clbDao.getAllUnpinned()
        if (unpinned.size > limit) {
            val last = unpinned
                .sortedBy { it.id }
                .getOrNull(unpinned.size - limit)
            val cutoff = last?.timestamp ?: nextMutationTime()
            // 找出真正超上限需清理的条目 id
            val toRemove = clbDao.findUnpinnedOlderThan(cutoff)
            if (toRemove.isEmpty()) return
            val selected = toRemove.toHashSet()
            val now = nextMutationTime()
            unpinned.filter { it.id in selected }.forEach { deleteEntryUnlocked(it, now) }
            updateItemCount()
        }
    }
    /**
     * 【实验性】宿主插件面板的「导入图片」入口：把外部图片 URI 存入剪贴板库。
     *
     * 【场景】很多 App 无法复制图片（微信/QQ 图片长按只有「转发/收藏」没有复制），
     * 但可以从文件管理器/相册选中。本入口让面板弹系统选择器选图，
     * 宿主读入后落进剪贴板库——之后识图面板经 ctx.clipboardImages 读到的
     * 与「系统复制图片」完全同一条通道，不需要插件做任何区分。
     *
     * 与 [captureImageEntry] 的关系：它只负责「URI → 落盘文件 + 条目」这一步，
     * 不写库（写库在 onPrimaryClipChanged 的捕获链里）。本方法补齐写库：
     * 自动归入「图片」分组、记 oplog、刷新 lastEntry——与系统捕获同一套语义。
     *
     * @return 成功入库的条目（null = 读取失败/不是图片）
     */
    suspend fun importImageFromUri(uri: Uri): ClipboardEntry? = withSyncLock {
        val mime = appContext.contentResolver.getType(uri)
            ?.takeIf { it.startsWith("image/") }
            ?: return@withSyncLock null
        val imageDir = File(appContext.getExternalFilesDir(null), "clipboard_images").apply { mkdirs() }
        val ext = when (mime) {
            "image/png" -> ".png"
            "image/gif" -> ".gif"
            "image/webp" -> ".webp"
            else -> ".jpg"
        }
        val now = System.currentTimeMillis()
        val file = File(imageDir, "import_${now}$ext")
        runCatching {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(file).use { out -> input.copyTo(out) }
            } ?: return@withSyncLock null
        }.getOrElse { return@withSyncLock null }
        if (file.length() == 0L) {
            file.delete()
            return@withSyncLock null
        }
        // 【2.8.14 图片不进 clipboard 表】交给内置「图片剪贴板」插件的数据层
        val name = ClipImageStore.adoptFile(file, now, mime) ?: return@withSyncLock null
        // 调用方只看「是否为 null」判断成功；返回一个不落库的临时对象即可
        ClipboardEntry(text = "图片", timestamp = now, type = mime, imagePath = ClipImageStore.fileOf(name).absolutePath)
    }

    private fun captureImageEntry(clip: android.content.ClipData): ClipboardEntry? {
        return try {
            val desc = clip.description
            if (clip.itemCount < 1) return null
            // 按 MIME 判定是否为图片，而不是看 item.text：
            // 浏览器/应用复制图片时 item.text 常带图片 URL 或 alt 文本，若据此放弃会把图存成链接。
            // 遍历所有 MIME type（某些应用把 text/uri-list 排在 image/* 前面）
            var mime: String? = null
            for (i in 0 until desc.mimeTypeCount) {
                val m = desc.getMimeType(i)
                if (m != null && m.startsWith("image/")) { mime = m; break }
            }
            if (mime == null) return null
            val item = clip.getItemAt(0)
            val uri = item.uri ?: return null
            val imageDir = File(appContext.getExternalFilesDir(null), "clipboard_images").apply { mkdirs() }
            val ext = when (mime) {
                "image/png" -> ".png"
                "image/gif" -> ".gif"
                "image/webp" -> ".webp"
                else -> ".jpg"
            }
            val file = File(imageDir, "${System.currentTimeMillis()}$ext")
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(file).use { out -> input.copyTo(out) }
            } ?: return null
            if (file.length() == 0L) {
                file.delete()
                return null
            }
            ClipboardEntry(
                text = "图片",
                timestamp = clip.timestamp(),
                type = mime,
                imagePath = file.absolutePath,
            )
        } catch (e: Exception) {
            Timber.w("Failed to capture clipboard image (%s)", e.javaClass.simpleName)
            null
        }
    }

}
