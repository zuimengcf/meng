/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 剪贴板自动解析（复制后后台自动解析，72h 储存）。
 *
 * 【这条链路在做什么】用户在别的应用里复制了一条 X / Pixiv / 微博 作品链接，输入法在
 * 后台就把解析跑完、结果写进梦工厂插件的 72h 储存——之后随时打开「解析历史」
 * 面板即见，不必再粘链接、点解析、等网络。微博 2.11 起加入（站点名 weibo，
 * 作品号是 9–10 位短码或 16–19 位纯数字 mid，插件 wbParseId 同一套判据）。
 *
 * 【安全边界（核心设计约束）】
 * - 插件**永远拿不到原始剪贴板**。宿主只做三件事：严格白名单匹配 → 只把
 *   「站点 + 作品号」交给插件 → 收摘要回写储存。原文（URL 全文）不出宿主；
 * - 匹配是**严格纯链接**：整条剪贴板文本 trim 后必须是单条 URL（无空白、
 *   无引号/书名号/括号包裹），host 必须精确命中白名单。带正文、带 @某人 的
 *   复合复制在这里就被挡掉——那是「宽松捞取」，本功能不做，认不出就不解析；
 * - 开关默认关（dreamworks 插件设置 autoParseClipboard），用户显式开启后整条链路才通电；
 * - 后台联网同样被 NetForwarder 的三层开关与配额管住（声明→全局→插件→配额），
 *   与面板路径同一套门控，不因为是后台就绕过任何一道。
 *
 * 【为什么是独立小引擎而不是复用 PluginHost 的常驻引擎】常驻引擎与面板共享、
 * 调用有同步锁；autoParse 轮次多、可能耗时数十秒，混跑会卡住用户正在看的面板。
 * 这里每次新建独立引擎，用完即弃，不占面板路径，也不进 PluginPipeline 熔断统计
 * （熔断只应反映用户可见的调用，后台静默失败不该把面板停用）。
 */
object ClipboardAutoParse {

    /** 储存条目类型标记：与搜索历史（k=kw）等并存于同一 store.json */
    private const val STORE_KIND = "ap"

    /** store.json 上限：与宿主 applyStore 软约束一致 */
    private const val STORE_LIMIT = 200

    /** 72 小时的毫秒数（插件渲染历史面板时按同一窗口过滤） */
    const val WINDOW_MS = 72L * 3600_000L

    /** 后台解析总预算：最多 4 轮 × 单请求 15s；失败静默，不打扰用户 */
    private const val MAX_ROUNDS = 4
    private const val ROUND_TIMEOUT_MS = 15_000L

    /** 严格白名单：host 必须精确命中（URI 解析出的 host，整体小写后比对） */
    private val ALLOWED_HOSTS = setOf(
        "x.com", "twitter.com", "mobile.twitter.com",
        "fixupx.com", "fxtwitter.com", "vxtwitter.com", "fixvx.com",
        "pixiv.net", "www.pixiv.net",
        // 微博四家（2.11 起；与插件 11_autoparse.js 的 AP_HOSTS 同一张表）
        "m.weibo.cn", "weibo.cn", "weibo.com", "www.weibo.com", "m.weibo.com"
    )

    /** 图床直链单独处理（作品号在文件名里） */
    private const val PXIMG_HOST = "i.pximg.net"
    /** 微博那几家（ALLOWED_HOSTS 的子集）。单列出来只是为了走独立的正则分支。
     *  【主机名与 X 不重叠】所以微博不会被「认成 X」；只有旧代码那种偷懒判法
     *  （isX = 命中白名单且不是 pixiv）会把 /status/<16–19 位纯数字 mid> 这种
     *  少见写法丢进 X 的正则（区间正好 15–25 位数字）而收错。单列就是堵这点边角。 */
    private val WEIBO_HOSTS = setOf(
        "m.weibo.cn", "weibo.cn", "weibo.com", "www.weibo.com", "m.weibo.com"
    )

    /** 严格纯链接里不该出现的字符：空白、引号、书名号、括号、尖括号、方括号 */
    private const val FORBIDDEN_CHARS = " \t\r\n\"'“”‘’《》()（）<>[]"

    /**
     * 严格纯链接匹配：整条文本 = 单条 URL 且 host 在白名单。
     *
     * @return 命中时 Pair(站点, 作品号)，否则 null。
     */
    fun strictMatch(text: String): Pair<String, String>? {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2048) return null
        // 严格：出现任何「URL 不该有」的字符直接判负。一个字符都不放宽。
        for (ch in t) {
            if (FORBIDDEN_CHARS.indexOf(ch) >= 0) return null
        }
        if (!t.startsWith("http://") && !t.startsWith("https://") &&
            !t.startsWith("www.") && !t.startsWith("x.com/") && !t.startsWith("twitter.com/") &&
            !t.startsWith("m.weibo.cn/") && !t.startsWith("weibo.cn/") &&
            !t.startsWith("weibo.com/") && !t.startsWith("m.weibo.com/")
        ) return null
        val candidate = if (t.startsWith("http")) t else "https://$t"
        // URI 解析拿 host：杜绝 user@host、反斜杠绕过这类手写正则的漏洞
        val parsed = runCatching {
            val u = java.net.URI(candidate)
            (u.host ?: "").lowercase() to (u.rawPath ?: "")
        }.getOrElse { return null }
        val host = parsed.first
        val path = parsed.second
        if (host.isEmpty()) return null
        if (host != PXIMG_HOST && host !in ALLOWED_HOSTS) return null
        // ---- 微博：/status/<bid>、/detail/<mid|bid>、/<uid>/<bid>、?id= ----
        // 微博的「作品号」两种形态：短码（9–10 位字母数字，如 QyKfXc9pG）与纯数字
        // mid（16–19 位）。两者都在下面这条正则里收，交给插件 wbParseId 再认一次
        // 形状（宿主只负责切出来，业务识别在插件那边，两边同一套判据）。
        if (host in WEIBO_HOSTS) {
            Regex("/(?:status|detail)/([A-Za-z0-9]{6,20})(?:[/?#]|$)").find(path)?.let {
                return "weibo" to it.groupValues[1]
            }
            // weibo.com/1234567890/N7xYz12Ab（第一段是用户 uid，第二段是 bid）
            Regex("^/\\d{5,20}/([A-Za-z0-9]{6,20})(?:[/?#]|$)").find(path)?.let {
                return "weibo" to it.groupValues[1]
            }
            Regex("[?&](?:id|mid|bid)=([A-Za-z0-9]{6,20})(?:&|#|$)").find(candidate)?.let {
                return "weibo" to it.groupValues[1]
            }
            return null
        }
        // ---- X / 推文：/i/status/123 或 /用户/status/123，status 段紧跟 15–25 位数字 ----
        if (host == "x.com" || host == "twitter.com" || host == "mobile.twitter.com" ||
            host == "fixupx.com" || host == "fxtwitter.com" || host == "vxtwitter.com" || host == "fixvx.com"
        ) {
            Regex("/(?:i/)?status/(\\d{15,25})(?:[/?#]|$)").find(path)?.let {
                return "x" to it.groupValues[1]
            }
            return null
        }
        // ---- Pixiv：/artworks/123、/i/123、?illust_id=123 ----
        if (host == "pixiv.net" || host == "www.pixiv.net") {
            Regex("/artworks/(\\d{5,12})(?:[/?#]|$)").find(path)?.let { return "pixiv" to it.groupValues[1] }
            Regex("/i/(\\d{5,12})(?:[/?#]|$)").find(path)?.let { return "pixiv" to it.groupValues[1] }
            // illust_id 在 query 里，rawPath 不含 query，用完整串兜
            Regex("[?&]illust_id=(\\d{5,12})(?:&|#|$)").find(candidate)?.let { return "pixiv" to it.groupValues[1] }
            return null
        }
        // ---- pximg 图床直链：…/123456_p0.png（与插件 pixivId 第 4 条同形状）----
        if (host == PXIMG_HOST) {
            Regex("/(\\d{5,12})_p\\d+\\.(?:jpg|jpeg|png|gif|webp)$").find(path)?.let {
                return "pixiv" to it.groupValues[1]
            }
        }
        return null
    }

    /**
     * 复制捕获链的入口：异步后台执行，绝不阻塞捕获链。
     *
     * 调用点在 captureClipboardClipInHistory 落库成功之后，历史开关已由捕获链
     * 自己验过，这里不再重复判。门控顺序：严格匹配 → 功能开关 → 插件已启用 → 72h 去重。
     * 任何一步不过就静默退出，用户无感知。
     */
    fun onClipCaptured(text: String) {
        val m = strictMatch(text) ?: return
        val host = org.fcitx.fcitx5.android.plugin.PluginHost
        // 功能开关（默认关）
        if (host.settingOf("dreamworks", "autoParseClipboard", "false") != "true") return
        // 插件必须已安装且被用户启用（与面板入口同一门槛）
        if (!host.isEnabled("dreamworks")) return
        val appCtx = org.fcitx.fcitx5.android.utils.appContext
        // 72h 窗口内同站点+ID 已解析过就跳过（复制多次只解析一次）
        if (hasRecentRecord(appCtx, m.first, m.second)) return
        CoroutineScope(Dispatchers.Default + SupervisorJob()).launch {
            runCatching { runParse(appCtx, m.first, m.second) }
                .onFailure { Timber.w(it, "autoParse failed for %s:%s", m.first, m.second) }
        }
    }

    /** 72h 窗口内同站点+ID 已有记录？（读 store.json，坏了当没有） */
    private fun hasRecentRecord(ctx: Context, site: String, id: String): Boolean {
        val f = java.io.File(java.io.File(ctx.filesDir, "plugins/dreamworks"), "store.json")
        if (!f.isFile) return false
        return runCatching {
            val arr = org.json.JSONArray(f.readText(Charsets.UTF_8))
            val cutoff = System.currentTimeMillis() - WINDOW_MS
            for (i in arr.length() - 1 downTo 0) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("k") == STORE_KIND && o.optString("site") == site &&
                    o.optString("id") == id && o.optLong("ts") >= cutoff
                ) return true
            }
            false
        }.getOrDefault(false)
    }

    /**
     * 后台解析主体：独立 ScriptPlugin 实例 + probe 通道拦截协议。
     *
     * 协议（对齐宿主 dispatch 约定）：独立引擎上调
     * meng.invoke { action:"probe", text:"autoParse:<site>:<id>", ctx:{netResponses:[…]} }。
     * 插件在 probe 分支认出这个前缀后走与面板完全相同的解析状态机，返回
     * {type:"net",...} 指令；宿主跑 net 轮次（execute → 回喂 → 再调），
     * 直到插件返回 {"type":"result","ok":true,"summary":"…","url":"…"}。
     * 结果由**宿主**写 store.json（插件拿到的自始至终只有 site+id）。
     */
    private fun runParse(ctx: Context, site: String, id: String) {
        val dir = java.io.File(ctx.filesDir, "plugins/dreamworks")
        val plugin = org.fcitx.fcitx5.android.plugin.ScriptPlugin.from(dir) ?: return
        try {
            val firstArg = "autoParse:$site:$id"
            var ctxJson = "{}"
            for (round in 0 until MAX_ROUNDS) {
                // callEntry 的等价调用：firstArg 走 text/query，ctxJson 带 netResponses，
                // __action__=probe 由 withActionMarker 同款方式标注
                val ctxWithAction = runCatching {
                    org.json.JSONObject(ctxJson).put("__action__", "probe").toString()
                }.getOrElse { return }
                val out = plugin.autoParseInvoke(firstArg, ctxWithAction) ?: return
                val model = runCatching { org.json.JSONObject(out) }.getOrElse { return }
                when (model.optString("type")) {
                    "result" -> {
                        if (model.optBoolean("ok")) {
                            writeRecord(
                                ctx, site, id,
                                model.optString("summary", "").take(400),
                                model.optString("url", "")
                            )
                        }
                        return
                    }
                    "net" -> {
                        val reqs = org.fcitx.fcitx5.android.plugin.NetForwarder.parseDirective(out)
                            ?: return
                        val resp = org.fcitx.fcitx5.android.plugin.NetForwarder.execute(
                            ctx, "dreamworks", reqs, ROUND_TIMEOUT_MS
                        )
                        val responses = org.json.JSONArray(resp)
                        ctxJson = org.json.JSONObject().put("netResponses", responses).toString()
                        // 字节守卫：历史响应体过大时截短（保 id/status，思路同 shrinkFeedback）
                        if (ctxJson.toByteArray(Charsets.UTF_8).size > 900_000) {
                            clipBodies(responses)
                            ctxJson = org.json.JSONObject().put("netResponses", responses).toString()
                        }
                    }
                    else -> return // 面板 UI 树等其他形状：后台路径不渲染，直接收工
                }
            }
        } finally {
            runCatching { plugin.closeEngine() }
        }
    }

    /** 超预算时把除最后一条外的响应体截短，保 id/status 完整（思路同 shrinkFeedback） */
    private fun clipBodies(responses: org.json.JSONArray) {
        for (i in 0 until responses.length() - 1) {
            val o = responses.optJSONObject(i) ?: continue
            val body = o.optString("body", "")
            if (body.length > 4096) o.put("body", body.take(4096) + "…（已截断）")
        }
    }

    /**
     * 写 72h 储存：同站点+ID 已有记录（含过期的）就刷新时间戳置顶，否则追加；
     * 超上限丢最旧。与宿主 applyStore 同一文件、同一「旧→新」顺序，插件直接读。
     */
    private fun writeRecord(ctx: Context, site: String, id: String, summary: String, url: String) {
        runCatching {
            val f = java.io.File(java.io.File(ctx.filesDir, "plugins/dreamworks"), "store.json")
            val arr = if (f.isFile) runCatching {
                org.json.JSONArray(f.readText(Charsets.UTF_8))
            }.getOrDefault(org.json.JSONArray()) else org.json.JSONArray()
            val now = System.currentTimeMillis()
            val cleaned = org.json.JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("k") == STORE_KIND && o.optString("site") == site && o.optString("id") == id) {
                    continue // 旧的同类记录丢弃（一会儿追加带新时间戳的）
                }
                cleaned.put(o)
            }
            cleaned.put(
                org.json.JSONObject()
                    .put("k", STORE_KIND)
                    .put("site", site)
                    .put("id", id)
                    .put("ts", now)
                    .put("sum", summary)
                    .put("url", url)
            )
            while (cleaned.length() > STORE_LIMIT) cleaned.remove(0)
            f.parentFile?.mkdirs()
            f.writeText(cleaned.toString(), Charsets.UTF_8)
        }
    }
}
