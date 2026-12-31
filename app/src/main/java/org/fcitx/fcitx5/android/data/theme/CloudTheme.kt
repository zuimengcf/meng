/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.fcitx.fcitx5.android.plugin.NetProxySettings
import org.json.JSONObject
import java.io.File

/**
 * 云主题（测试性）：从 GitHub Pages 上的主题展示站拉索引 `themes.json`，
 * 按编号（id）取到条目的名称 / 标签 / 下载地址，再从 GitHub 资产下载 `.meng`
 * 并安装。
 *
 * 【为什么不写死任何条目信息】站点的 themes.json 是唯一数据源：编号 → 名称、
 * 标签、下载路径、体积，全部运行时从网络读。app 里只有「站址」和「测试编号」
 * 两个常量，换一站或者换一个测试编号不用改代码。
 */
object CloudTheme {

    /** 主题展示站的根地址（GitHub Pages）。 */
    const val SITE_BASE = "https://zuimengcf.github.io/meng-plugins/"

    /** 索引文件（相对站根）。 */
    const val INDEX_FILE = "themes.json"

    /** 测试用的云主题编号 —— 唯一写死的东西，其余信息全从网络取。 */
    const val TEST_THEME_ID = 101

    /** 站点索引里的一条主题（只取详情/下载用得上的字段）。 */
    data class Entry(
        val id: Int,
        val name: String,
        val category: String = "",
        val tags: List<String> = emptyList(),
        val effect: String = "",
        /** 该条是否内置主题（站点 themes.json 的 builtin 字段 / category=内置） */
        val builtin: Boolean = false,
        /** 相对站根的路径，如 `meng/101-meng_qinghua.meng` */
        val download: String = "",
        val thumb: String = "",
        val downloadSize: Long = 0L,
    ) {
        /** 下载的绝对地址 */
        val downloadUrl: String get() = SITE_BASE + download.trimStart('/')

        /** 缩略图绝对地址 */
        val thumbUrl: String get() = SITE_BASE + thumb.trimStart('/')

        /** 详情页的来源链接（站内锚点） */
        val sourceUrl: String get() = SITE_BASE + "#/theme/" + id
    }

    // ── 索引缓存 ──
    //
    // 【为什么必须缓存】索引（themes.json）是 108 条主题的整份清单，每次进「云主题」
    // 都从网络拉一遍，既慢（首屏要等），又可能因为临时断网变成「正在加载」一片空白——
    // 而用户手上明明已经有上一次的数据。
    //
    // 缓存分两层：
    //   ① 内存：[memIndex] —— 同一次进程内秒回；
    //   ② 磁盘：<filesDir>/cloud_theme/index.json —— 冷启动/重进也能先用旧数据把列表画出来。
    // 是否过期只看「过了多久」（[INDEX_TTL_MS]）。过期了**不直接丢**，而是
    // 先给旧数据（stale-while-revalidate），再由页面决定要不要拉新；
    // 刷新按钮走 [fetchIndex(force = true)]，无视缓存强制拉。

    /** 内存里的索引（键 = 站址+文件名，换站不串味） */
    @Volatile
    private var memIndex: List<Entry>? = null

    /** 内存里那份索引的拉取时间（毫秒），0 = 没有 */
    @Volatile
    private var memIndexAt: Long = 0L

    /** 缓存有效期：12 小时。主题站点不是高频更新的东西，一天两检查足够。 */
    const val INDEX_TTL_MS = 12 * 60 * 60 * 1000L

    /** 磁盘缓存文件（索引的原始 JSON） */
    private val indexFile: File
        get() = File(
            org.fcitx.fcitx5.android.utils.appContext.filesDir,
            "cloud_theme/$INDEX_FILE"
        )

    /** 缓存是不是还新鲜（没过 TTL 且内存里有数据） */
    fun cachedIndexFresh(now: Long = System.currentTimeMillis()): Boolean =
        memIndex != null && now - memIndexAt < INDEX_TTL_MS

    /** 缓存上一次拉取的时间（毫秒），0 = 没有缓存 */
    fun cachedIndexAt(): Long = memIndexAt

    /**
     * 读缓存（不联网）：先内存，再磁盘。什么都没有返回 null。
     *
     * @param allowExpired false = 过期当作没有（默认）；true = 过期也拿旧的先用着
     */
    fun cachedIndex(allowExpired: Boolean = true): List<Entry>? {
        memIndex?.let {
            if (allowExpired || cachedIndexFresh()) return it
        }
        // 磁盘兜底：冷启动时内存是空的
        val raw = runCatching { indexFile.takeIf { it.isFile }?.readText() }.getOrNull() ?: return null
        val at = runCatching {
            val f = File(indexFile.parentFile, "index.at")
            f.takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0L
        }.getOrDefault(0L)
        val parsed = runCatching { parseIndex(raw) }.getOrNull() ?: return null
        memIndex = parsed
        memIndexAt = at
        if (!allowExpired && !cachedIndexFresh()) return null
        return parsed
    }

    /**
     * 取整份索引（IO 线程调用）。网络失败返回 null。
     *
     * @param force false（默认）= 缓存仍新鲜就直接用缓存，不联网；
     *              true = 无视缓存强制联网（刷新按钮走这条）。
     *              无论 force 与否，只要**联网成功**就更新两层缓存。
     */
    fun fetchIndex(force: Boolean = false): List<Entry>? {
        if (!force) {
            cachedIndex(allowExpired = false)?.let { return it }
        }
        val body = httpGet(SITE_BASE + INDEX_FILE, 20000)
        if (body != null) {
            val parsed = runCatching { parseIndex(body) }.getOrNull()
            if (parsed != null && parsed.isNotEmpty()) {
                memIndex = parsed
                memIndexAt = System.currentTimeMillis()
                saveIndexCache(body, memIndexAt)
                return parsed
            }
        }
        // 联网失败：有旧缓存就退回旧的（过期也比一片空白强），没有才算真失败
        return cachedIndex(allowExpired = true)
    }

    private fun saveIndexCache(body: String, at: Long) {
        runCatching {
            val f = indexFile
            f.parentFile?.mkdirs()
            f.writeText(body)
            File(f.parentFile, "index.at").writeText(at.toString())
        }
    }

    /** 清掉两层缓存（测试 / 站点迁移时用） */
    fun clearIndexCache() {
        memIndex = null
        memIndexAt = 0L
        runCatching { indexFile.delete() }
        runCatching { File(indexFile.parentFile, "index.at").delete() }
    }

    private fun parseIndex(body: String): List<Entry>? {
        val root = JSONObject(body)
        val arr = root.optJSONArray("themes") ?: return null
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optInt("id", -1)
            if (id < 0) continue
            val tags = ArrayList<String>()
            o.optJSONArray("tags")?.let { ta ->
                for (j in 0 until ta.length()) {
                    val s = ta.optString(j, "").trim()
                    if (s.isNotEmpty()) tags += s
                }
            }
            out += Entry(
                id = id,
                name = o.optString("name", "").ifEmpty { "云主题 $id" },
                category = o.optString("category", ""),
                tags = tags,
                effect = o.optString("effect", ""),
                builtin = o.optBoolean("builtin", false) ||
                    o.optString("category", "") == "内置",
                download = o.optString("download", ""),
                thumb = o.optString("thumb", ""),
                downloadSize = o.optLong("downloadSize", 0L),
            )
        }
        return out
    }

    /** 取索引里指定编号的那一条。 */
    fun fetchEntry(id: Int): Entry? = fetchIndex()?.firstOrNull { it.id == id }

    /** 把一条云主题的 `.meng` 下到临时文件。 */
    fun download(entry: Entry, dest: File): Boolean = runCatching {
        val bytes = httpGetBytes(entry.downloadUrl, 30000) ?: return@runCatching false
        dest.outputStream().use { it.write(bytes) }
        true
    }.getOrDefault(false)

    /** 下载任意站内资源（缩略图等），给列表页的远程缩略图用。 */
    fun fetchBytes(url: String, timeoutMs: Int = 20000): ByteArray? =
        httpGetBytes(url, timeoutMs)

    // ── 缩略图（缓存，供列表页 / 详情页共用；以后云主题库页面直接复用）────

    /** 内存里已经下到的缩略图（未下载返回 null）。 */
    fun cachedThumb(id: Int): Bitmap? = thumbCache[id]

    /**
     * 下载并解码一张云主题缩略图（带降采样，避免大图 OOM）。
     * 命中缓存直接返回；失败返回 null（下次调用会重试）。
     */
    fun loadThumb(entry: Entry, maxSide: Int = 240, timeoutMs: Int = 15000): Bitmap? {
        thumbCache[entry.id]?.let { return it }
        if (entry.thumb.isBlank()) return null
        val bytes = httpGetBytes(entry.thumbUrl, timeoutMs) ?: return null
        val bmp = runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            while (opts.outWidth / (sample * 2) >= maxSide || opts.outHeight / (sample * 2) >= maxSide) sample *= 2
            val opts2 = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts2)
        }.getOrNull() ?: return null
        thumbCache[entry.id] = bmp
        return bmp
    }

    private val thumbCache = java.util.concurrent.ConcurrentHashMap<Int, Bitmap>()

    private fun httpGet(url: String, timeoutMs: Int): String? =
        httpGetBytes(url, timeoutMs)?.toString(Charsets.UTF_8)

    private fun httpGetBytes(url: String, timeoutMs: Int): ByteArray? = runCatching {
        val conn = NetProxySettings.open(org.fcitx.fcitx5.android.utils.appContext, null, url)
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Meng-InputMethod")
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}
