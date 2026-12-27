/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.Context
import android.graphics.BitmapFactory
import org.fcitx.fcitx5.android.utils.appContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 图片剪贴板插件（内置原生插件 `clip-images`）的**数据层**。
 *
 * ## 它是什么
 *
 * 图片不再是剪贴板表里的一行。它是这个插件自己的数据：
 *   - 图片文件：`files/plugins/clip-images/images/<时间戳>.<ext>`
 *   - 索引：`files/plugins/clip-images/index.json`（时间、宽高、置顶）
 *
 * 放在插件目录下有两个现成好处：
 *   1. `PluginFs.resolveInRoots(ctx, "clip-images", "images/x.jpg")` 直接能解析，
 *      面板渲染器的 `{image:"images/x.jpg"}` 格子天然可用（点击即图片直插）；
 *   2. `res/xml/filepaths.xml` 的 `plugins` 路径已经覆盖它，FileProvider
 *      出 uri（分享/预览）不需要再改配置。
 *
 * ## 为什么宿主也用它
 *
 * 新图片的采集仍由宿主 [ClipboardManager] 监听系统剪贴板完成——
 * 它只负责「把字节落成文件 + 记一条索引」，**不再写 clipboard 表**。
 * 老数据迁移（[migrateLegacyFromClipboard]）也在这里。
 */
object ClipImageStore {

    /** 插件 id（与 [org.fcitx.fcitx5.android.plugin.native.ClipImagePlugin] 一致） */
    const val PLUGIN_ID = "clip-images"

    /** 单张图片的元数据 */
    data class Image(
        val name: String,
        val ts: Long,
        val w: Int = 0,
        val h: Int = 0,
        val pinned: Boolean = false,
        val mime: String = "image/jpeg",
    )

    private fun pluginDir(ctx: Context = appContext): File =
        File(ctx.filesDir, "plugins/$PLUGIN_ID").apply { mkdirs() }

    fun imageDir(ctx: Context = appContext): File =
        File(pluginDir(ctx), "images").apply { mkdirs() }

    private fun indexFile(ctx: Context = appContext): File = File(pluginDir(ctx), "index.json")

    fun fileOf(name: String, ctx: Context = appContext): File = File(imageDir(ctx), name)

    // ---- 索引读写 ----

    /** 界面用：只列图片文件还在的条目，置顶在前 */
    @Synchronized
    fun list(ctx: Context = appContext): List<Image> =
        sort(readMeta(ctx).filter { fileOf(it.name, ctx).isFile })

    /**
     * 读索引里的全部条目，**不检查图片文件是否在**。
     *
     * 【为什么单独有这个】同步时条目与图片文件是两条路到的（元数据走集合、字节走文件夹）。
     * 若拿 [list] 的结果去写回索引，文件还没到的那几条会被当成「文件没了」从索引里抹掉，
     * 等文件到了也不会再出现——一次正常的同步就把对端的图删成了孤儿。
     */
    @Synchronized
    fun readMeta(ctx: Context = appContext): List<Image> {
        val out = ArrayList<Image>()
        val f = indexFile(ctx)
        if (!f.isFile) return out
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "")
                if (name.isEmpty()) continue
                out += Image(
                    name = name,
                    ts = o.optLong("ts", 0L),
                    w = o.optInt("w", 0),
                    h = o.optInt("h", 0),
                    pinned = o.optBoolean("pinned", false),
                    mime = o.optString("mime", "image/jpeg"),
                )
            }
        }
        return out
    }

    /** 同步用：按 name 写入（存在则替换，不存在则追加），其余条目原样保留。 */
    @Synchronized
    fun putMeta(im: Image, ctx: Context = appContext) {
        val all = readMeta(ctx).toMutableList()
        val i = all.indexOfFirst { it.name == im.name }
        if (i >= 0) all[i] = im else all += im
        write(ctx, all)
    }

    /** 同步用：删掉一条索引（图片文件由文件夹集合那边同步删除）。 */
    @Synchronized
    fun removeMeta(name: String, ctx: Context = appContext) {
        val all = readMeta(ctx)
        val kept = all.filterNot { it.name == name }
        if (kept.size != all.size) write(ctx, kept)
    }

    /** 置顶在前，其余按时间倒序 */
    fun sort(list: List<Image>): List<Image> =
        list.sortedWith(compareByDescending<Image> { it.pinned }.thenByDescending { it.ts })

    @Synchronized
    private fun write(ctx: Context, list: List<Image>) {
        val arr = JSONArray()
        list.forEach { im ->
            arr.put(
                JSONObject()
                    .put("name", im.name).put("ts", im.ts)
                    .put("w", im.w).put("h", im.h)
                    .put("pinned", im.pinned).put("mime", im.mime)
            )
        }
        runCatching { indexFile(ctx).writeText(arr.toString()) }
    }

    // ---- 增删改 ----

    fun extOf(mime: String): String = when (mime) {
        "image/png" -> ".png"
        "image/gif" -> ".gif"
        "image/webp" -> ".webp"
        else -> ".jpg"
    }

    fun mimeOfName(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        else -> "image/jpeg"
    }

    /** 读文件宽高（只读头，不解码像素） */
    private fun dimsOf(f: File): Pair<Int, Int> = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, o)
        o.outWidth to o.outHeight
    }.getOrDefault(0 to 0)

    /**
     * 把一个已落盘的文件登记进图片库（文件会被**移动**到插件目录）。
     * 返回登记后的名字；失败返回 null。
     */
    @Synchronized
    fun adoptFile(src: File, ts: Long, mime: String, ctx: Context = appContext): String? {
        if (!src.isFile || src.length() == 0L) return null
        val dir = imageDir(ctx)
        var name = "${ts}${extOf(mime)}"
        var n = 1
        while (File(dir, name).exists()) { name = "${ts}_${n++}${extOf(mime)}" }
        val dst = File(dir, name)
        val moved = runCatching {
            if (!src.renameTo(dst)) {
                src.inputStream().use { i -> FileOutputStream(dst).use { o -> i.copyTo(o) } }
            }
            true
        }.getOrDefault(false)
        if (!moved || !dst.isFile) return null
        runCatching { if (src.exists()) src.delete() }
        val (w, h) = dimsOf(dst)
        val all = list(ctx).toMutableList()
        all += Image(name = name, ts = ts, w = w, h = h, mime = mime)
        write(ctx, all)
        return name
    }

    @Synchronized
    fun delete(name: String, ctx: Context = appContext) {
        if (name.isEmpty()) return
        runCatching { fileOf(name, ctx).delete() }
        write(ctx, list(ctx).filterNot { it.name == name })
    }

    @Synchronized
    fun deleteMany(names: Collection<String>, ctx: Context = appContext) {
        val set = names.toSet()
        if (set.isEmpty()) return
        set.forEach { runCatching { fileOf(it, ctx).delete() } }
        write(ctx, list(ctx).filterNot { it.name in set })
    }

    @Synchronized
    fun setPinned(name: String, pinned: Boolean, ctx: Context = appContext) {
        write(ctx, list(ctx).map { if (it.name == name) it.copy(pinned = pinned) else it })
    }

    /** 最近的图片文件（时间倒序），给「识图」面板读 */
    fun recentFiles(limit: Int, ctx: Context = appContext): List<File> =
        list(ctx).take(limit.coerceAtLeast(0)).map { fileOf(it.name, ctx) }.filter { it.isFile }

    // ---- 老数据迁移 ----

    /**
     * 把 clipboard 表里的老图片行搬进插件：
     *   ① 文件移动到插件 images/（原位 clipboard_images/ 里的残留随后清理）；
     *   ② 写索引；
     *   ③ 删除 clipboard 表里这些行；
     *   ④ 强行取消分组：清 groupId/groupSyncId，删掉 clipboard_group 表全部行。
     * 幂等：再跑一遍没有可搬的行，什么也不做。
     *
     * @return 搬过来的张数
     */
    @Synchronized
    fun migrateLegacyFromClipboard(ctx: Context = appContext): Int {
        var moved = 0
        runCatching {
            val db = ClipboardManager.syncDatabase().openHelper.writableDatabase
            val rows = ArrayList<Triple<Int, String, Long>>()
            db.query("SELECT id, imagePath, timestamp FROM clipboard WHERE type LIKE 'image/%' AND imagePath IS NOT NULL AND imagePath <> ''")
                .use { c ->
                    while (c.moveToNext()) {
                        rows += Triple(c.getInt(0), c.getString(1), c.getLong(2))
                    }
                }
            rows.forEach { (id, path, ts) ->
                val f = File(path)
                if (f.isFile && f.length() > 0L) {
                    // 直接搬到插件目录（adoptFile 会移动文件）
                    val name = adoptFile(f, ts, mimeGuessFromExt(f))
                    if (name != null) moved++
                }
                runCatching { db.execSQL("DELETE FROM clipboard WHERE id = ?", arrayOf<Any>(id)) }
            }
            // 残留的空壳图片行（文件不存在）也清掉
            runCatching { db.execSQL("DELETE FROM clipboard WHERE type LIKE 'image/%'") }
            // 强行取消分组：所有剩余条目归回未分组，分组表清空
            runCatching { db.execSQL("UPDATE clipboard SET groupId = 0, groupSyncId = ''") }
            runCatching { db.execSQL("DELETE FROM clipboard_group") }
            // 旧目录里已经没人引用的文件清掉
            val legacyDir = ctx.getExternalFilesDir(null)?.let { File(it, "clipboard_images") }
                ?: return@runCatching
            legacyDir.listFiles()?.forEach { runCatching { it.delete() } }
        }
        return moved
    }

    private fun mimeGuessFromExt(f: File): String = mimeOfName(f.name)

    /**
     * 一次性迁移（升级后第一次启动跑一次）：搬老图片 + 清分组。
     *
     * 用 SharedPreferences 的 `clip_images_migrated_v1` 打标记，只跑一次——
     * 分组清空如果每次启动都跑，会把同步拉回来的分组也删掉，成了持续破坏。
     */
    @Synchronized
    fun migrateIfNeeded(ctx: Context = appContext): Int {
        val prefs = ctx.getSharedPreferences("clip_images_migrate", Context.MODE_PRIVATE)
        if (prefs.getBoolean("migrated_v1", false)) return 0
        val moved = migrateLegacyFromClipboard(ctx)
        runCatching { prefs.edit().putBoolean("migrated_v1", true).apply() }
        return moved
    }
}
