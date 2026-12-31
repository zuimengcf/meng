/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.webdav

import android.content.Context
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.data.clipboard.ClipboardOplog
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSnapshotStore
import org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncPacket
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 剪贴板**增量条目**同步（第二版，见文档「S1 剪贴板 · 同步详述」）。
 *
 * 为什么单独一条通道：剪贴板是高频数据（复制一次一条），整包上传不可行。
 * 这里只搬「上次水位之后变化的条目」——增量包 = [ClipboardSyncPacket]，
 * 内容只含 `updatedAt > 水位` 的条目 / 分组，合并直接复用
 * [ClipboardSnapshotStore.merge]（LWW + 墓碑 + 图片 remap 全套现成规则）。
 *
 * 远端布局：
 * ```
 * /meng/clipboard/delta-<epochMs>-<deviceId>.enc   ← 一个增量包一个文件
 * ```
 * 拉取按文件名里的时间戳增量（本地游标 `clip_pull_after`），
 * 跳过自己的文件（`deviceId == 本机`），避免自激循环。
 *
 * 水位：`clip_upload_watermark` = 上次推上去的最大 updatedAt。
 * 注意：**删除也进增量包**（墓碑条目的 `deleted=true` 会带出去，
 * 合并时按 DELETE_WINS/LWW 生效）——这是同步语义里「删除会传播」的部分。
 */
object WebDavClipboardDelta {
    private const val TAG = "WebDavClipDelta"
    private const val PREFS = "webdav_sync"
    private const val KEY_UPLOAD_WATERMARK = "clip_upload_watermark"
    private const val KEY_PULL_AFTER = "clip_pull_after"
    private const val REMOTE_DIR = "clipboard"
    private const val FILE_PREFIX = "delta-"

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun prefs(context: Context = appContext) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun uploadWatermark(context: Context): Long =
        prefs(context).getLong(KEY_UPLOAD_WATERMARK, 0L)

    private fun pullAfter(context: Context): Long =
        prefs(context).getLong(KEY_PULL_AFTER, 0L)

    /** 文件名：delta-<epochMs>-<deviceId>.enc（时间戳是纯数字，第一个 '-' 之前就是它）。 */
    private fun fileName(stamp: Long, deviceId: String): String =
        "$FILE_PREFIX$stamp-$deviceId.enc"

    private fun parseStamp(name: String): Long? =
        name.removePrefix(FILE_PREFIX).substringBefore('-').toLongOrNull()

    private fun parseDevice(name: String): String =
        name.removePrefix(FILE_PREFIX).substringAfter('-').removeSuffix(".enc")

    // ---------------- 上传（只推变化条目） ----------------

    /**
     * 收集「上次水位之后变化」的条目 + 分组，加密上传。
     * @return 推送的条目数（0 = 没变化，没上传）
     */
    suspend fun pushChanges(masterPassword: CharArray, context: Context = appContext): Result<Int> = runCatching {
        val client = WebDavSyncStore.client(masterPassword, context)
            ?: error("WebDAV 未配置或主密码不对")
        val since = uploadWatermark(context)

        // 全量快照里筛出变化行：capture 自带锁 + purge + 图片 base64。
        val capture = ClipboardSnapshotStore.capture()
        val packet = capture.packet

        val changedEntries = packet.entries.filter { it.updatedAt > since }
        val changedGroups = packet.groups.filter { it.updatedAt > since }

        if (changedEntries.isEmpty() && changedGroups.isEmpty()) {
            Timber.tag(TAG).d("no clipboard changes since $since")
            return@runCatching 0
        }

        val delta = ClipboardSyncPacket(
            deviceId = ClipboardOplog.deviceId,
            protocolVersion = packet.protocolVersion,
            entries = changedEntries,
            groups = changedGroups,
            // 增量包不带历史/水位线全量；合并只认 entries/groups 的 LWW
            history = emptyList(),
        )
        val plain = json.encodeToString(ClipboardSyncPacket.serializer(), delta)
            .toByteArray(Charsets.UTF_8)
        val enc = WebDavCrypto.encrypt(plain, masterPassword)

        val stamp = System.currentTimeMillis()
        val remoteDir = "meng/$REMOTE_DIR"
        client.ensureDir("meng")
        client.ensureDir(remoteDir)
        val path = "$remoteDir/${fileName(stamp, ClipboardOplog.deviceId)}"
        val code = client.put(path, enc)
        require(code == null) { "上传失败：HTTP $code" }

        val newWatermark = maxOf(
            changedEntries.maxOfOrNull { it.updatedAt } ?: 0L,
            changedGroups.maxOfOrNull { it.updatedAt } ?: 0L,
        )
        prefs(context).edit().putLong(KEY_UPLOAD_WATERMARK, newWatermark).apply()
        Timber.tag(TAG).i("pushed %d entries, %d groups (watermark %d)", changedEntries.size, changedGroups.size, newWatermark)
        changedEntries.size
    }

    // ---------------- 拉取（按游标回放） ----------------

    /**
     * 拉取对端增量包并按游标回放。
     * 跳过自己的文件；每个包走 [ClipboardSnapshotStore.merge]（LWW + 墓碑）。
     * @return 合并的条目数
     */
    suspend fun pullChanges(masterPassword: CharArray, context: Context = appContext): Result<Int> = runCatching {
        val client = WebDavSyncStore.client(masterPassword, context)
            ?: error("WebDAV 未配置或主密码不对")
        val after = pullAfter(context)
        val me = ClipboardOplog.deviceId

        val names = client.listDir("meng/$REMOTE_DIR")
            .filter { it.startsWith(FILE_PREFIX) && it.endsWith(".enc") }
            .mapNotNull { name -> parseStamp(name)?.let { stamp -> name to stamp } }
            .filter { (name, stamp) -> stamp > after && parseDevice(name) != me }
            .sortedBy { it.second }

        if (names.isEmpty()) return@runCatching 0

        var merged = 0
        var maxStamp = after
        for ((name, stamp) in names) {
            val enc = client.get("meng/$REMOTE_DIR/$name") ?: continue
            val plain = WebDavCrypto.decrypt(enc, masterPassword)
            val packet = json.decodeFromString(ClipboardSyncPacket.serializer(), String(plain, Charsets.UTF_8))
            merged += ClipboardSnapshotStore.merge(packet)
            maxStamp = maxOf(maxStamp, stamp)
        }
        prefs(context).edit().putLong(KEY_PULL_AFTER, maxStamp).apply()
        Timber.tag(TAG).i("pulled %d entries from %d delta files", merged, names.size)
        merged
    }

    // ---------------- 状态 ----------------

    data class State(val uploadWatermark: Long, val pullAfter: Long)

    fun state(context: Context = appContext): State =
        State(uploadWatermark(context), pullAfter(context))

    /** 重置游标（重新全量对齐时用）。 */
    fun resetCursors(context: Context = appContext) {
        prefs(context).edit()
            .remove(KEY_UPLOAD_WATERMARK)
            .remove(KEY_PULL_AFTER)
            .apply()
    }

    /** 当前水位文案（UI 用）。 */
    fun stateLabel(context: Context = appContext): String {
        val s = state(context)
        fun fmt(ms: Long) = if (ms <= 0) "—" else
            SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))
        return "上传水位 ${fmt(s.uploadWatermark)} · 拉取游标 ${fmt(s.pullAfter)}"
    }
}