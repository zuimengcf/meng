/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.utils.appContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 上下文层：宿主注入到脚本里的那些 ctx 字段，原生版自己取。
 *
 * ## 为什么这层必须有
 *
 * 脚本版的 ctx 是宿主 [ScriptPlugin.panelModel] 逐项填的：settings / store /
 * clipboard / clipboardImages / formats… 原生插件不走那条路，这些字段不会出现
 * 在它的参数里（它收到的 ctxJson 只有宿主透传的 action / cmd 这类调用入参）。
 *
 * 所以那几项「宿主替脚本查好」的东西得自己取。取法全部沿用脚本版同一条宿主 API
 * （同一个 [ClipboardManager]、同一个 store.json 路径），两版看到的数据才一致。
 */
internal object AiContext {

    /** 插件目录（store.json 与用户素材都在这里；与脚本版同路径） */
    fun pluginDir(): File = File(File(appContext.filesDir, "plugins"), AiConst.PLUGIN_ID)

    /**
     * 历史记录（store.json）。
     *
     * 【为什么读同一份文件】用户在脚本版攒下的历史记录不能在升级后消失。
     * 存盘位置与格式完全一致（顶层 JSON 数组，每项 {t,feature,model,q,a,...}）。
     */
    fun history(): JSONArray {
        val f = File(pluginDir(), "store.json")
        if (!f.isFile) return JSONArray()
        return runCatching { JSONArray(f.readText(Charsets.UTF_8)) }.getOrDefault(JSONArray())
    }

    /**
     * 把一条记录写进历史（并裁到 historyLimit 条）。
     *
     * 【为什么写回而不是发 STORE commit】写回是宿主的事（脚本版靠 commit 前缀让宿主代劳）；
     * 原生版自己在宿主进程里，直接写磁盘才是常规做法，也少一条“模型里夹带指令”的曲折。
     *
     * @return true = 写成功
     */
    fun appendHistory(entry: JSONObject, limit: Int): Boolean {
        if (limit <= 0) return false
        val arr = history()
        arr.put(entry)
        while (arr.length() > limit) arr.remove(0)
        return try {
            val dir = pluginDir()
            dir.mkdirs()
            File(dir, "store.json").writeText(arr.toString(), Charsets.UTF_8)
            true
        } catch (e: Throwable) {
            false
        }
    }

    fun clearHistory(): Boolean = try {
        File(pluginDir(), "store.json").delete()
        true
    } catch (e: Throwable) {
        false
    }

    /**
     * 剪贴板文本：**已永久封堵，恒为空**。
     *
     * 【为什么整段删掉读取逻辑】AI 助手是模型驱动的，只要上下文里能塞进剪贴板内容，
     * 模型就可能把它带出去（提示词注入、联网搜索的查询参数、工具参数……）。上加
     * 「开关」只能关住一条路，读的历史表、系统 primaryClip 都还在。彻底的做法是把
     * 出口焊死：本方法不再碰 [ClipboardManager]，也不再碰系统剪贴板，永远返回空串。
     * 不再留 Boolean 开关——开关能被脚本宿主/设置项重新打开，等于没封。
     */
    fun clipboardText(): String = ""

    /** 兼容旧调用点：剪贴板文本通道已封堵（永远为空）。 */
    fun clipboardTextBlocked(): Boolean = true

    /**
     * 最近的**图片剪贴板**图片（data URL，最多 [AiConst.CLIPBOARD_IMAGE_MAX_COUNT] 张）。
     *
     * 【为什么改读 ClipImageStore】宿主 2.8.14 起图片不再进 clipboard 表，改由内置
     * 「图片剪贴板」插件（clip-images / [ClipImageStore]）管理：捕获到图即落文件 +
     * index.json。旧实现读 `getRecentImagesSince`（查 clipboard 表）已读不到任何图片，
     * 识图因此长期空转。这里改为读 [ClipImageStore.recentFiles]——与图片剪贴板同源，
     * 系统复制图 / 导入图 / 分享图 / 同步图全部覆盖。
     *
     * 【为什么是 data URL】模型接口的 image_url 字段接受 data URL；而插件是宿主内
     * 进程里的 Kotlin，它能直接读文件、能 Base64，没必要再绕道。
     * 缩到长边 1024、JPEG 质量 80，一张约 200KB——两张仍远低于请求体预算。
     */
    /**
     * 指定名字的一张图片（图片剪贴板里的文件名）→ 缩放后的 data URL。
     *
     * 用于「图片剪贴板 → 识图」这条链：用户在详情页点「识图」时，要发的必然是
     * **那一张**，而不是最近两张（[clipboardImages] 的默认行为）。
     * 名字不存在/读不出来一律返回 null，由调用方决定退回默认。
     */
    fun imageDataUrlByName(name: String): String? {
        if (name.isEmpty()) return null
        return runCatching {
            dataUrl(org.fcitx.fcitx5.android.data.clipboard.ClipImageStore.fileOf(name))
        }.getOrNull()
    }
    fun clipboardImages(): List<String> {
        return runCatching {
            org.fcitx.fcitx5.android.data.clipboard.ClipImageStore
                .recentFiles(AiConst.CLIPBOARD_IMAGE_MAX_COUNT)
                .mapNotNull { f -> dataUrl(f) }
        }.getOrDefault(emptyList())
    }

    /** 图片文件 → 缩放后的 JPEG data URL。两段式采样避免 OOM。 */
    private fun dataUrl(file: File): String? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= AiConst.CLIPBOARD_IMAGE_MAX_EDGE ||
            bounds.outHeight / (sample * 2) >= AiConst.CLIPBOARD_IMAGE_MAX_EDGE
        ) sample *= 2
        val decoded = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return@runCatching null
        val maxEdge = maxOf(decoded.width, decoded.height)
        val scaled = if (maxEdge > AiConst.CLIPBOARD_IMAGE_MAX_EDGE) {
            val ratio = AiConst.CLIPBOARD_IMAGE_MAX_EDGE.toFloat() / maxEdge
            Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * ratio).toInt().coerceAtLeast(1),
                (decoded.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        } else decoded
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        "data:image/jpeg;base64,$b64"
    }.getOrNull()

    /**
     * 写设置的 commit 串（走宿主通用 SETTINGS 通道，与脚本版一样）。
     *
     * @param pairs 一串 key/value
     */
    fun settingsCommit(vararg pairs: Pair<String, String>): String {
        val arr = JSONArray()
        for ((k, v) in pairs) arr.put(JSONObject().put("key", k).put("value", v))
        return AiConst.SETTINGS_PREFIX + JSONObject().put("set", arr).toString()
    }

    /** 回喂面板重渲染的 commit（走 ACTION 通道） */
    fun actionCommit(json: JSONObject): String = AiConst.ACTION_PREFIX + json.toString()
}
