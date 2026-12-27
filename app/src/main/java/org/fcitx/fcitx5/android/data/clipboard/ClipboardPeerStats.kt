/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.clipboard

import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import timber.log.Timber

/**
 * 对等同步的「一次同步结果」统计。
 *
 * 对等同步没有快照包，只有「同步前 / 同步后」两次本地表的指纹，
 * 所以这里用同样的 `ClipboardSyncStats` 结构做一次前后对比——让
 * 「最近同步结果」与通知栏那条结果通知继续可用（`ClipboardSyncNotifications` 从没人 publish 起一直是空的）。
 *
 * 口径与旧实现保持一致：
 * - 删除的条目不算「新增」；
 * - 「编辑」= 同步前已存在、同步后仍在、但内容指纹变了；
 * - 详情不写正文，`ClipboardSyncNotificationStore.sanitize` 还会再抹一次。
 */
internal object ClipboardPeerStats {

    /** 同步前的本地表快照：syncId -> 内容指纹（不含正文原文）。 */
    fun snapshot(): Map<String, String> = runBlocking {
        runCatching {
            ClipboardManager.syncDao().getAllIncludingDeleted()
                .filter { it.syncId.isNotBlank() }
                .associate { it.syncId to fingerprint(it) }
        }.getOrDefault(emptyMap())
    }

    /**
     * 对比前后快照并发布结果。只统计「可见变化」；没有变化时 `record` 自己会丢弃。
     * @param before [snapshot] 的返回值
     */
    fun publish(before: Map<String, String>, role: String = "对等同步") {
        runCatching {
            val after = runBlocking { ClipboardManager.syncDao().getAllIncludingDeleted() }
                .filter { it.syncId.isNotBlank() }
                .associateBy { it.syncId }
            val beforeVisible = before.filterKeys { !before.getValue(it).startsWith("D:") }
            val afterVisible = after.filterValues { !it.deleted }

            val added = afterVisible.values.filter { it.syncId !in beforeVisible }
                .map { change(it, "新增") }
            val deleted = beforeVisible.keys
                .filter { after[it]?.deleted == true }
                .map { ClipboardSyncChange(it, "删除", "剪切板条目") }
            val updated = afterVisible.values.mapNotNull { e ->
                val was = beforeVisible[e.syncId] ?: return@mapNotNull null
                if (was != fingerprint(e)) change(e, "编辑") else null
            }
            val total = afterVisible.size
            val stats = ClipboardSyncStats(
                added = added.size,
                mergedExisting = beforeVisible.keys.count { it in afterVisible },
                updated = updated.size,
                deleted = deleted.size,
                totalAfter = total,
                addedDetails = added,
                updatedDetails = updated,
                deletedDetails = deleted,
            )
            ClipboardSyncNotifications.record(stats, role)
        }.onFailure { Timber.w(it, "peer sync stats failed") }
    }

    /**
     * 条目指纹：把「值得报告变化」的字段压成一行字符串。
     * 用 `D:` 前缀标记删除，避免与普通内容冲突。
     */
    private fun fingerprint(e: ClipboardEntry): String =
        if (e.deleted) "D:${e.updatedAt}"
        else listOf(
            e.text.hashCode().toString(), e.pinned.toString(), e.timestamp.toString(),
            e.type, e.sensitive.toString(), e.groupSyncId, e.sortOrder.toString(),
            e.updatedAt.toString(),
        ).joinToString("|")

    private fun change(e: ClipboardEntry, action: String): ClipboardSyncChange =
        ClipboardSyncChange(
            syncId = e.syncId,
            action = action,
            preview = when {
                e.sensitive -> "敏感内容（不显示）"
                e.type.startsWith("image/") -> "图片条目"
                else -> e.text.replace("\\s+".toRegex(), " ").let { if (it.length > 80) it.take(80) + "…" else it }
            },
        )
}