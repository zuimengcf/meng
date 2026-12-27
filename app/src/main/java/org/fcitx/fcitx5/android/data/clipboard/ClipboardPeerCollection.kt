/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.clipboard

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonPrimitive
import io.localsync.core.ConflictPolicy
import io.localsync.core.IncrementalCollection
import io.localsync.core.Units
import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardSyncTokenRow

/**
 * 剪贴板 ↔ localsync 的桥梁：把一条剪贴板记录拆成若干「合并单元」（按字段 LWW），
 * 以 [ClipboardEntry.syncId] 作为跨设备稳定主键。
 *
 * 设计要点：
 * - 不带 `id`（本地自增）与图片二进制，只同步内容与属性；
 * - `deleted` 作为普通 unit 同步（合并在框架层做，策略 DELETE_WINS 与旧语义对齐）；
 * - 写回走 [ClipboardDelivery.withLock]，避免与本地复制 / 删除并发。
 *
 * 与旧快照协议（`ClipboardSyncPacket`）对齐的几条安全约束：
 * - **删除只发元数据**：`deleted=true` 的条目正文 / 置顶 / 图片一律清空后再编码（旧代码的 `deleteTs` 分支）；
 * - **超长文本确定性截断**：对端发来 >384K 字符时按 [ClipboardSizeLimits.shorten] 截断，
 *   否则写库后整表读不出来（`SQLiteBlobTooBigException`，一条卡死之后同步全废）；
 * - **落地即视为已共享**：置 `hasBeenSynced=true`，否则 `ClipboardDeletionPolicy.needsTombstone`
 *   恒为 false，本地删除会被硬删、永远传不出去；
 * - **`updatedAt` / `lastModifiedBy` 一并同步**：`ClipboardReceiptStore` 的版本 token
 *   由这两个字段派生，不同步则对端的回执永远对不上。
 *
 * ### 增量扫描（[IncrementalCollection]）
 *
 * 旧实现每 5 秒 `snapshot()` 读全表再逐条哈希——「带宽增量、扫描全量」。
 * 现在改走 token：[tokens] 只做一次轻量投影查询（[org.fcitx.fcitx5.android.data.clipboard.db.ClipboardDao.getSyncTokens]，
 * 不读 text 全文，见 [ClipboardSyncTokenRow] 的推导），引擎只对 token 变化 / 新出现 / 消失的
 * key 调 [load] 读完整行并 diff。
 *
 * 消失判定注意：**被 [ClipboardSizeLimits] 之外的原因排出行不算删除**——这里所有带 syncId 的行
 * 都参与同步（旧数据已在 [ClipboardManager] 启动时回填 syncId），所以快照 = 全部 `syncId<>''` 行，
 * `retainsMissing` 保持默认 false 即可。
 */
class ClipboardPeerCollection : IncrementalCollection {
    override val name: String = COLLECTION
    override val policy: ConflictPolicy = ConflictPolicy.DELETE_WINS

    override fun tokens(): Map<String, String> = runBlocking {
        runCatching {
            ClipboardManager.syncDao().getSyncTokens().associate { it.syncId to it.token() }
        }.getOrDefault(emptyMap())
    }

    /** 引擎只对 token 变化的 key 调这个：按 syncId 精确读行。 */
    override fun load(keys: Collection<String>): Map<String, Units> = runBlocking {
        ClipboardDelivery.withLock {
            val dao = ClipboardManager.syncDao()
            val out = LinkedHashMap<String, Units>()
            for (key in keys) {
                val e = dao.getBySyncId(key) ?: continue
                out[key] = toUnits(e)
            }
            out
        }
    }

    /** 全量兜底（引擎首次建库 / 强制扫描时用）：与 [tokens] 同一筛选口径。 */
    override fun snapshot(): Map<String, Units> = runBlocking {
        ClipboardDelivery.withLock {
            val dao = ClipboardManager.syncDao()
            val out = LinkedHashMap<String, Units>()
            for (e in dao.getAllIncludingDeleted()) {
                if (e.syncId.isBlank()) continue
                out[e.syncId] = toUnits(e)
            }
            out
        }
    }

    override fun upsert(key: String, units: Units): Boolean = runBlocking {
        ClipboardDelivery.withLock {
            val dao = ClipboardManager.syncDao()
            val local = dao.getBySyncId(key)
            val base = local ?: ClipboardEntry(text = "", syncId = key)
            val merged = applyUnits(base, units).let { normalize(it, base) }
                .copy(
                    syncId = key,
                    // 对端已经拿到这条：落地即「已共享」。不置位的话删除不会留墓碑（见类注释）。
                    hasBeenSynced = true,
                    syncExposurePending = false,
                )
            dao.upsert(merged)
            ClipboardManager.refreshItemCountInternal()
            true
        }
    }

    override fun delete(key: String) {
        runBlocking {
            ClipboardDelivery.withLock {
                val dao = ClipboardManager.syncDao()
                val local = dao.getBySyncId(key) ?: return@withLock
                // 墓碑同样要清正文（对端删除时会把 `deleted` 发过来，这里只补落一条空壳墓碑）。
                dao.upsert(local.copy(deleted = true, text = "", pinned = false, imagePath = null))
                ClipboardManager.refreshItemCountInternal()
            }
        }
    }

    private fun toUnits(e: ClipboardEntry): Units = LinkedHashMap<String, JsonElement>().apply {
        // 删除后的条目只发元数据：正文 / 置顶 / 图片不离开本机。
        put(UNIT_TEXT, primitive(if (e.deleted) "" else e.text))
        put(UNIT_TYPE, primitive(e.type))
        put(UNIT_PINNED, JsonPrimitive(!e.deleted && e.pinned))
        put(UNIT_DELETED, JsonPrimitive(e.deleted))
        put(UNIT_SENSITIVE, JsonPrimitive(e.sensitive))
        put(UNIT_TIMESTAMP, JsonPrimitive(e.timestamp))
        put(UNIT_SORT_ORDER, JsonPrimitive(e.sortOrder))
        put(UNIT_IMAGE, if (e.deleted) JsonNull.INSTANCE else (e.imagePath?.let { JsonPrimitive(it) } ?: JsonNull.INSTANCE))
        put(UNIT_GROUP, if (e.deleted) primitive("") else primitive(e.groupSyncId))
        put(UNIT_UPDATED_AT, JsonPrimitive(e.updatedAt))
        put(UNIT_LAST_MODIFIED_BY, primitive(e.lastModifiedBy))
    }

    private fun applyUnits(base: ClipboardEntry, units: Units): ClipboardEntry = base.copy(
        text = units[UNIT_TEXT]?.takeIf { it.isJsonPrimitive }?.asString ?: base.text,
        type = units[UNIT_TYPE]?.takeIf { it.isJsonPrimitive }?.asString ?: base.type,
        pinned = units[UNIT_PINNED]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: base.pinned,
        deleted = units[UNIT_DELETED]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: base.deleted,
        sensitive = units[UNIT_SENSITIVE]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: base.sensitive,
        timestamp = units[UNIT_TIMESTAMP]?.takeIf { it.isJsonPrimitive }?.asLong ?: base.timestamp,
        sortOrder = units[UNIT_SORT_ORDER]?.takeIf { it.isJsonPrimitive }?.asLong ?: base.sortOrder,
        imagePath = when (val v = units[UNIT_IMAGE]) {
            null -> base.imagePath
            is JsonNull -> null
            is JsonPrimitive -> v.asString
            else -> base.imagePath
        },
        groupSyncId = units[UNIT_GROUP]?.takeIf { it.isJsonPrimitive }?.asString ?: base.groupSyncId,
        updatedAt = units[UNIT_UPDATED_AT]?.takeIf { it.isJsonPrimitive }?.asLong ?: base.updatedAt,
        lastModifiedBy = units[UNIT_LAST_MODIFIED_BY]?.takeIf { it.isJsonPrimitive }?.asString ?: base.lastModifiedBy,
    )

    /**
     * 落地前的归一化，处理两条「字段级 LWW 拼出矛盾记录」的情况：
     *
     * 1. `deleted=true` 却带着正文：整条按删除处理（删掉正文、置顶、图片），
     *    与 `toUnits` 的编码口径一致，避免对端把已删条目的正文重新带回来；
     * 2. 文本超过 [ClipboardSizeLimits.MAX_TEXT_CHARS]：走确定性截断
     *    （同一段原文在任何设备上得到同样结果，不会来回覆盖）。
     */
    private fun normalize(incoming: ClipboardEntry, local: ClipboardEntry?): ClipboardEntry {
        if (incoming.deleted) {
            return incoming.copy(text = "", pinned = false, imagePath = null, groupSyncId = "")
        }
        val text = if (ClipboardSizeLimits.isOversized(incoming.text)) {
            ClipboardSizeLimits.shorten(incoming.text)
        } else incoming.text
        // 本地没有这条、且对端发来的是空壳（非删除）——留空条目没意义，直接返回原样即可。
        return if (text == incoming.text) incoming else incoming.copy(text = text)
    }

    private fun primitive(v: String): JsonElement = JsonPrimitive(v)

    companion object {
        const val COLLECTION = "clipboard"
        const val UNIT_TEXT = "text"
        const val UNIT_TYPE = "type"
        const val UNIT_PINNED = "pinned"
        const val UNIT_DELETED = "deleted"
        const val UNIT_SENSITIVE = "sensitive"
        const val UNIT_TIMESTAMP = "timestamp"
        const val UNIT_SORT_ORDER = "sortOrder"
        const val UNIT_IMAGE = "imagePath"
        const val UNIT_GROUP = "groupSyncId"
        const val UNIT_UPDATED_AT = "updatedAt"
        const val UNIT_LAST_MODIFIED_BY = "lastModifiedBy"

        /** [ClipboardSyncTokenRow] 的判别列集合，管理页/文档核对用。 */
        fun tokenColumns(): String =
            "updatedAt, lastModifiedBy, deleted, pinned, sensitive, sortOrder, groupSyncId, len(text), len(imagePath), len(type)"
    }
}