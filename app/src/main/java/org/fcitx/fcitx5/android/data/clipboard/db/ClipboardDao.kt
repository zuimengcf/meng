/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard.db

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ClipboardDao {
    @Query("UPDATE clipboard SET syncExposurePending=1 WHERE syncId=:syncId AND hasBeenSynced=0")
    suspend fun markExposurePending(syncId: String)

    @Query("UPDATE clipboard SET hasBeenSynced=1, syncExposurePending=0 WHERE syncId=:syncId")
    suspend fun markDelivered(syncId: String)

    /**
     * 对等同步专用：一次与对端成功交换后，把本机全部带 syncId 的条目记为「已共享」。
     *
     * 旧房间模式靠对端回执逐条置位（[markDelivered]）；对等同步没有回执，
     * 而 [hasBeenSynced] 又是删除墓碑的判据（[ClipboardDeletionPolicy.needsTombstone]）——
     * 不置位就会把「删过的条目」当未共享的本地行硬删掉，删除永远传不出去。
     */
    @Query("UPDATE clipboard SET hasBeenSynced=1, syncExposurePending=0 WHERE syncId<>''")
    suspend fun markAllShared()

    @Insert
    suspend fun insert(clipboardEntry: ClipboardEntry): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: ClipboardEntry)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET pinned=:pinned WHERE id=:id")
    suspend fun updatePinStatus(id: Int, pinned: Boolean)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET text=:text WHERE id=:id")
    suspend fun updateText(id: Int, text: String)

    /** 跨设备同步收到图片二进制时，为缺失图片的条目补写本地图片路径。 */
    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET imagePath=:imagePath WHERE id=:id")
    suspend fun updateImagePath(id: Int, imagePath: String)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET timestamp=:timestamp WHERE id=:id")
    suspend fun updateTime(id: Int, timestamp: Long)

    @Query("SELECT COUNT(*) FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0")
    suspend fun itemCount(): Int

    /** 按跨设备同步主键定位条目（局域网合并用；多设备各自 id 不同，须以 syncId 定位）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE syncId=:syncId AND syncId<>'' LIMIT 1")
    suspend fun getBySyncId(syncId: String): ClipboardEntry?

    /** 更新某条目的 syncId 与最终变更时间。 */
    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET syncId=:syncId, updatedAt=:updatedAt WHERE id=:id")
    suspend fun setSyncInfo(id: Int, syncId: String, updatedAt: Long)

    /** 更新某条目的变更时间（同步导出、编辑、分组等所用）。 */
    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET updatedAt=:updatedAt WHERE id=:id")
    suspend fun touchUpdatedAt(id: Int, updatedAt: Long)

    /** 记录某条数据最后被哪台设备修改（多设备同步区分用）。 */
    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET lastModifiedBy=:deviceId WHERE id=:id")
    suspend fun setLastModifiedBy(id: Int, deviceId: String)

    /**
     * 增量扫描用的轻量投影（[ClipboardSyncTokenRow]）：**不读 text 全文**（一条可能几百 KB），
     * `LENGTH()` 在 SQLite 走记录头元数据，代价 O(1)。全表只取 token 所需的几列，
     * 引擎只对 token 变了的 key 调 [getBySyncId] 读完整行。
     */
    @Query("SELECT syncId, deleted, pinned, sensitive, sortOrder, updatedAt, lastModifiedBy, groupSyncId, LENGTH(text) AS textLength, CASE WHEN imagePath IS NULL THEN NULL ELSE LENGTH(imagePath) END AS imagePathLength, LENGTH(type) AS typeLength FROM ${ClipboardEntry.TABLE_NAME} WHERE syncId<>''")
    suspend fun getSyncTokens(): List<ClipboardSyncTokenRow>
    /** 一次性给空白 syncId 的旧数据补主键（返回补了多少行）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE syncId=''")
    suspend fun getLegacyNoSyncId(): List<ClipboardEntry>
    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET syncId=:syncId, updatedAt=:updatedAt, hasBeenSynced=1 WHERE id=:id AND syncId=''")
    suspend fun backfillSyncId(id: Int, syncId: String, updatedAt: Long): Int

    /** 读取本机所有非删除条目（含 deleted=0/1，供同步导出完整列表）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME}")
    suspend fun getAllIncludingDeleted(): List<ClipboardEntry>

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE id=:id AND deleted=0 LIMIT 1")
    suspend fun get(id: Int): ClipboardEntry?

    /** 按 id 取行，不区分 deleted（撤销删除时判断该行还在不在：墓碑 vs 已物理删除）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE id=:id LIMIT 1")
    suspend fun getAny(id: Int): ClipboardEntry?

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE rowId=:rowId AND deleted=0 LIMIT 1")
    suspend fun get(rowId: Long): ClipboardEntry?

    @Query("SELECT EXISTS(SELECT 1 FROM ${ClipboardEntry.TABLE_NAME} WHERE pinned=0 AND deleted=0)")
    suspend fun haveUnpinned(): Boolean

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE pinned=0 AND deleted=0")
    suspend fun getAllUnpinned(): List<ClipboardEntry>

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY pinned DESC, timestamp DESC")
    fun allEntries(): PagingSource<Int, ClipboardEntry>

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0")
    suspend fun getAll(): List<ClipboardEntry>

    /** 全量读取未删除条目，与键盘面板 allEntries() 完全一致的排序：置顶优先，其次时间倒序。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY pinned DESC, timestamp DESC")
    suspend fun getAllSorted(): List<ClipboardEntry>

    /** 按时间倒序读取（最新在上，不做置顶优先）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY timestamp DESC")
    suspend fun getAllByTimeDesc(): List<ClipboardEntry>

    /**
     * 时间窗口内的最近**文本**条目（带 LIMIT，排除图片）。
     *
     * 【为什么把窗口和类型都下推到 SQL】原来的消费方式是
     * `getAllByTimeDesc()` 全表读进内存，再在 Kotlin 里 filter 掉窗口外的、
     * 图片的、敏感的、空的。面板每次渲染都要走一遍，于是「打开面板」的耗时
     * 随剪贴板历史线性增长——而窗口外的行一条都用不上。
     *
     * 若只把窗口下推、仍把「排除图片」留在内存里，就会出现新的偏差：
     * 窗口内图片一多，[limit] 会先把文本条目挤出去，表现为「刚复制的文字没进面板」。
     * 所以类型条件也一并放进 WHERE，让 LIMIT 作用在「文本集合」上。
     *
     * 窗口两端都要卡：[now] 是上界。跨设备同步可能带来未来时间戳的条目，
     * 只写 `timestamp>=cutoff` 会把它们当成「最近」排到最前面注入——
     * 原实现用 `(now - timestamp) in 0..WINDOW` 排除掉了这类行，这里保持一致。
     *
     * 【为什么传 cutoff 而不是传 now 与 windowMs】写成 `timestamp>=:now-:windowMs`
     * 虽然 Room 也能解析（参数名到 `-` 为止），但它依赖参数名边界规则，
     * 读代码的人第一眼容易误以为是个叫 `now-` 的参数。两个显式边界更直白。
     */
    @Query(
        "SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 " +
            "AND timestamp>=:cutoff AND timestamp<=:now " +
            "AND type NOT LIKE 'image/%' ORDER BY timestamp DESC LIMIT :limit"
    )
    suspend fun getRecentTextSince(cutoff: Long, now: Long, limit: Int): List<ClipboardEntry>

    /**
     * 时间窗口内的最近**图片**条目（带 LIMIT，类型条件下推到 SQL）。
     *
     * 【为什么要单独一条】图片消费方只要最近 1~2 张，而窗口内可能绝大部分是文本条目。
     * 若先按时间取一批再在 Kotlin 里筛 `type LIKE 'image/%'`，文本一多就会把真正的图片
     * 挤出 LIMIT 范围——表现为「刚复制的图却没进面板」。把类型条件下推，LIMIT 直接
     * 作用在图片集合上，语义才正确。窗口两端的原因同 [getRecentTextSince]。
     */
    @Query(
        "SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 " +
            "AND timestamp>=:cutoff AND timestamp<=:now " +
            "AND type LIKE 'image/%' ORDER BY timestamp DESC LIMIT :limit"
    )
    suspend fun getRecentImagesSince(cutoff: Long, now: Long, limit: Int): List<ClipboardEntry>

    /** 按时间正序读取（最旧在上）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY timestamp ASC")
    suspend fun getAllByTimeAsc(): List<ClipboardEntry>

    /** 按更新时间倒序读取（最近变更/最近操作过的在顶）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY updatedAt DESC, timestamp DESC")
    suspend fun getAllByUpdatedAtDesc(): List<ClipboardEntry>

    /** 按文本字典序读取（忽略大小写，其次时间倒序）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY text COLLATE NOCASE ASC, timestamp DESC")
    suspend fun getAllByTextAsc(): List<ClipboardEntry>

    /** 图片优先（图片在最前，其余按时间倒序）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY (type LIKE 'image/%') DESC, timestamp DESC")
    suspend fun getAllByImageFirst(): List<ClipboardEntry>

    /** 纯文本优先（文本在最前，图片靠后，其余按时间倒序）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY (type LIKE 'image/%') ASC, timestamp DESC")
    suspend fun getAllByTextFirst(): List<ClipboardEntry>

    /** 按自定义拖拽顺序 sortOrder（越大越靠前，其次时间倒序）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 ORDER BY sortOrder DESC, timestamp DESC")
    suspend fun getAllBySortOrder(): List<ClipboardEntry>

    /** 批量更新条目排序位置（拖动排序用）。 */
    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET sortOrder=:sortOrder WHERE id=:id")
    suspend fun updateSortOrder(id: Int, sortOrder: Long)

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE text=:text AND sensitive=:sensitive AND deleted=0 LIMIT 1")
    suspend fun find(text: String, sensitive: Boolean = false): ClipboardEntry?
    /**
     * 同一段文本最近的一条删除墓碑。
     *
     * 【用来干什么】`find` 只查 `deleted=0`，所以「复制 → 删除」之后那段文本在可见表里
     * 已经不存在了，捕获链（尤其是进程重启后的补查）会把它当成新条目再插一条——用户看到
     * 的就是删掉的条目又回来了。这里给捕获链一把对照尺：墓碑的 `updatedAt` 晚于剪贴板
     * 自带的复制时间戳，说明这次复制发生在删除之前，属于同一次已删除的复制，不入库；
     * 用户之后真的重新复制一遍（时间戳更新）则照常入库。
     */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE text=:text AND sensitive=:sensitive AND deleted=1 ORDER BY updatedAt DESC LIMIT 1")
    suspend fun findDeletedTombstoneByText(text: String, sensitive: Boolean): ClipboardEntry?

    /** 供导入使用：按 id 覆盖式写入一条条目（用于恢复完整记录） */
    @Query("DELETE FROM ${ClipboardEntry.TABLE_NAME} WHERE id=:id")
    suspend fun deleteById(id: Int)

    @Query("SELECT id FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0")
    suspend fun findAllIds(): IntArray

    @Query("SELECT id FROM ${ClipboardEntry.TABLE_NAME} WHERE pinned=0 AND deleted=0")
    suspend fun findUnpinnedIds(): IntArray

    /** 查找超上限应被自动清理的未置顶未删除条目（timestamp 早于 cutoff）。 */
    @Query("SELECT id FROM ${ClipboardEntry.TABLE_NAME} WHERE pinned=0 AND deleted=0 AND timestamp<:cutoff")
    suspend fun findUnpinnedOlderThan(cutoff: Long): IntArray

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET deleted=1 WHERE id in (:ids)")
    suspend fun markAsDeleted(vararg ids: Int)

    /** 批量更新多条目的变更时间（删除/恢复墓碑用，保证删除在合并中“较新者胜”）。 */
    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET updatedAt=:updatedAt WHERE id in (:ids)")
    suspend fun touchUpdatedAt(ids: IntArray, updatedAt: Long)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET DELETED=1 WHERE timestamp<:timestamp AND pinned=0 AND deleted=0")
    suspend fun markUnpinnedAsDeletedEarlierThan(timestamp: Long)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET deleted=0 WHERE id in (:ids) AND deleted=1")
    suspend fun undoDelete(vararg ids: Int)

    @Query("DELETE FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=1")
    suspend fun realDelete()

    /** 物理删除“已删除”的墓碑。带 syncId 的墓碑须保留（供同步传播删除，避免对端复活），故只清无 syncId 的本地残留。 */
    @Query("DELETE FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=1 AND syncId=''")
    suspend fun realDeleteLocalOnly()

    /** 读取全部带 syncId 的删除墓碑（多设备确认后按水位线清理用）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=1 AND syncId<>''")
    suspend fun getDeletedTombstones(): List<ClipboardEntry>

    /** Deleted rows older than the retention window; their sync tombstone is retained in oplog. */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=1 AND updatedAt<=:cutoff")
    suspend fun findDeletedBefore(cutoff: Long): List<ClipboardEntry>

    /** 保留墓碑行及其同步元数据，只剥离已过期删除内容。 */
    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET text='', imagePath=NULL, pinned=0 WHERE id IN (:ids) AND deleted=1")
    suspend fun redactDeletedContent(ids: List<Int>)

    /* ===== 搜索（额外配置，快速寻找） ===== */

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 AND text LIKE '%' || :query || '%' ORDER BY pinned DESC, timestamp DESC")
    fun search(query: String): PagingSource<Int, ClipboardEntry>

    /** 搜索并返回完整列表（供全屏搜索结果页直接展示）。 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 AND text LIKE '%' || :query || '%' ORDER BY pinned DESC, timestamp DESC")
    suspend fun searchAll(query: String): List<ClipboardEntry>

    /* ===== 分组（额外配置，快速寻找） ===== */

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET groupId=:groupId, groupSyncId=:groupSyncId WHERE id=:id")
    suspend fun setGroup(id: Int, groupId: Int, groupSyncId: String = "")

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET groupSyncId=:groupSyncId WHERE id=:id")
    suspend fun setGroupSyncId(id: Int, groupSyncId: String)

    @Query("UPDATE ${ClipboardEntry.TABLE_NAME} SET groupId=0, groupSyncId='' WHERE groupId=:groupId")
    suspend fun clearGroup(groupId: Int)

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 AND groupId=:groupId ORDER BY pinned DESC, timestamp DESC")
    fun entriesInGroup(groupId: Int): PagingSource<Int, ClipboardEntry>

    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 AND groupId=0 ORDER BY pinned DESC, timestamp DESC")
    fun ungroupedEntries(): PagingSource<Int, ClipboardEntry>

    @Query("SELECT COUNT(*) FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 AND groupId=:groupId")
    suspend fun countInGroup(groupId: Int): Int

    /** 搜索限定在某分组内 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 AND groupId=:groupId AND text LIKE '%' || :query || '%' ORDER BY pinned DESC, timestamp DESC")
    fun searchInGroup(groupId: Int, query: String): PagingSource<Int, ClipboardEntry>

    /** 在未分组中搜索 */
    @Query("SELECT * FROM ${ClipboardEntry.TABLE_NAME} WHERE deleted=0 AND groupId=0 AND text LIKE '%' || :query || '%' ORDER BY pinned DESC, timestamp DESC")
    fun searchUngrouped(query: String): PagingSource<Int, ClipboardEntry>
}
