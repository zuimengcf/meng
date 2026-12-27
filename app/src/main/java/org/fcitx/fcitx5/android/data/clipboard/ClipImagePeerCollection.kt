/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import com.google.gson.JsonPrimitive
import io.localsync.core.ConflictPolicy
import io.localsync.core.IncrementalCollection
import io.localsync.core.Units
import org.fcitx.fcitx5.android.utils.appContext

/**
 * 图片剪贴板插件（`clip-images`）的**索引** ↔ localsync 的桥梁。
 *
 * 为什么索引单独走集合、而不跟图片文件一起走文件夹同步：
 * 图片文件（`images/<名>`）按内容寻址、各管各的，文件级 LWW 就够了；
 * 但索引 `index.json` 是**一个文件装着全部记录**——把它当文件同步，两台设备各加一张图时
 * 后同步的那份会整份盖掉前一份，先加的那张索引就永远丢了。所以这里把索引拆成
 * 「一张图一条记录」，让 localsync 按 key 逐条合并。
 *
 * - key = 图片文件名（`173...jpg`，本身带时间戳，跨设备唯一）；
 * - 每个字段一个 unit（ts/w/h/pinned/mime），按字段 LWW；
 * - 图片文件缺失时条目仍保留在索引里（[ClipImageStore.list] 会在界面上跳过），
 *   文件由 `folder:plugin-clip-images` 的块同步补到，两条路都到了才可见。
 *
 * ### 增量扫描（[IncrementalCollection]）
 *
 * 索引本身是个小 JSON 文件（每条 5 个标量字段），`tokens()` 直接读元数据，
 * 以「全部标量字段拼接」当 token；`upsert` 后字段必变、token 必变，符合约定。
 * （宿主剪贴板集合的 token 用 `updatedAt` 做主导，这里没有对应列，用全字段拼接替代。）
 */
class ClipImagePeerCollection : IncrementalCollection {

    override val name: String = COLLECTION
    override val policy: ConflictPolicy = ConflictPolicy.DELETE_WINS

    override fun tokens(): Map<String, String> =
        ClipImageStore.readMeta(appContext).associate { im ->
            im.name to tokenOf(im)
        }

    /** 引擎只对 token 变化的 key 调这个；读的是元数据（不查图片文件是否存在）。 */
    override fun load(keys: Collection<String>): Map<String, Units> {
        val all = ClipImageStore.readMeta(appContext).associateBy { it.name }
        val out = LinkedHashMap<String, Units>()
        for (key in keys) all[key]?.let { out[key] = unitsOf(it) }
        return out
    }

    /** 全量兜底（引擎首次建库 / 强制扫描时用）：与 [tokens] 同一筛选口径（不检查文件存在）。 */
    override fun snapshot(): Map<String, Units> =
        ClipImageStore.readMeta(appContext).associate { im ->
            im.name to unitsOf(im)
        }

    override fun upsert(key: String, units: Units): Boolean {
        if (key.isEmpty()) return false
        val prev = ClipImageStore.readMeta(appContext).firstOrNull { it.name == key }
        val im = ClipImageStore.Image(
            name = key,
            ts = (units[UNIT_TS] as? JsonPrimitive)?.asLong ?: prev?.ts ?: 0L,
            w = (units[UNIT_W] as? JsonPrimitive)?.asInt ?: prev?.w ?: 0,
            h = (units[UNIT_H] as? JsonPrimitive)?.asInt ?: prev?.h ?: 0,
            pinned = (units[UNIT_PINNED] as? JsonPrimitive)?.asBoolean ?: prev?.pinned ?: false,
            mime = (units[UNIT_MIME] as? JsonPrimitive)?.asString ?: prev?.mime ?: "image/jpeg",
        )
        ClipImageStore.putMeta(im, appContext)
        return true
    }

    override fun delete(key: String) {
        ClipImageStore.removeMeta(key, appContext)
    }

    private fun tokenOf(im: ClipImageStore.Image): String =
        "${im.ts}:${im.w}:${im.h}:${if (im.pinned) 1 else 0}:${im.mime}"

    private fun unitsOf(im: ClipImageStore.Image): Units = LinkedHashMap<String, com.google.gson.JsonElement>().apply {
        put(UNIT_TS, JsonPrimitive(im.ts))
        put(UNIT_W, JsonPrimitive(im.w))
        put(UNIT_H, JsonPrimitive(im.h))
        put(UNIT_PINNED, JsonPrimitive(im.pinned))
        put(UNIT_MIME, JsonPrimitive(im.mime))
    }

    companion object {
        const val COLLECTION = "clip-images.index"
        const val UNIT_TS = "ts"
        const val UNIT_W = "w"
        const val UNIT_H = "h"
        const val UNIT_PINNED = "pinned"
        const val UNIT_MIME = "mime"
    }
}