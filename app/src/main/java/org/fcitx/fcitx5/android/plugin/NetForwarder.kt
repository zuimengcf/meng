/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 联网插件转发器（宿主侧，纯转发 + 限额 + 追踪 + 开关）。
 *
 * 设计约定（与「插件全权配置、宿主只转发」对齐）：
 * - 请求完全由插件脚本构造（URL/method/headers/body 全来自插件自己的 settings 与逻辑），
 *   宿主不预设任何 API、不维护白名单、不解析也不改写请求/响应内容；
 * - 引擎本身保持无网络（QuickJS 沙箱不注入任何宿主函数），网络能力 = manifest
 *   声明 "net": true 时，面板管线在渲染循环外代为执行请求并回喂字符串。
 *
 * 三层开关（任一关闭 = 拒绝转发）：
 * 1. 全局网络总开关：宿主设置（input_method_plugins / key "net_forwarder_enabled"），
 *    默认开启；用户可一键掐断所有插件的联网能力（隐私/流量焦虑时的逃生舱）。
 * 2. 插件级开关：插件详情页（宿主存储 key "plugin_<id>_net_enabled"，默认关闭！
 *    与插件总开关一致的手动启用原则：联网是敏感能力，装机后需显式同意）。
 * 3. manifest 声明 net.enabled（默认 true）：插件自身声明有联网需求；未声明 net
 *    字段的插件根本走不到转发器（面板循环 maxNetRounds=0）。
 *
 * 限额（框架层硬约束，防滥用与流量黑洞）：
 * - 单请求超时默认 15s（manifest net.timeoutMs 可调，上限 60s）；
 * - 单请求响应体截断 4MB（小于面板插件放宽后的引擎输入上限 8MB，留 JSON 外层开销）；
 * - 单轮最多 8 个请求、面板渲染循环最多 [NET_ROUNDS_MAX] 轮（见 ScriptPlugin）；
 * - 每插件 60 秒滑动窗口内最多 [QUOTA_WINDOW_REQ] 个请求、[QUOTA_WINDOW_BYTES]
 *   累计下载字节（超出即拒绝，防止插件变成流量黑洞/挖矿代理）。
 *
 * 追踪（详细、可展示、不留内容）：
 * - 每个请求记录：时间戳、插件 id、方法、host+path（含查询串，截断）、状态码、
 *   请求/响应字节数、耗时、错误信息（如有）；
 * - 密钥/请求体/响应体**绝不记录**（内容零观点，只看元数据）；
 * - 内存环形缓冲 [LOG_CAPACITY] 条（FIFO）+ 落盘 files/plugin_net_log.jsonl
 *   （进程重启后仍可回看，最多 [LOG_PERSIST_MAX] 条），详情页与设置页可读；
 * - 每插件累计统计（请求数/失败数/流量），持久化到 SharedPreferences。
 *
 * 线程模型：转发与限额统计在 Dispatchers.Default 上（面板管线后台线程），
 * 日志环形缓冲用 [logLock] 串行写入；宿主 UI 读快照无锁。
 */
object NetForwarder {

    private const val DEFAULT_TIMEOUT_MS = 30_000L
    /** 连接阶段超时（TCP 握手）。
     *
     *  必须与「读取超时」分开设置。原来两者共用同一个 timeoutMs（120s），
     *  于是对端不可达时不是「3 秒失败」，而是硬等两分钟——日志里那条
     *  `api.anysearch.com ✕ Connection timed out ↓0 110733ms` 就是这种空等。
     *
     *  连接阶段对端通常几十毫秒回 SYN-ACK，给 8 秒已经非常宽松
     *  （覆盖弱网、切换基站、IPv6 回退 IPv4 这些正常情况）。
     *  超过 8 秒还没建连，基本可以判定为路由黑洞或对端拒连，
     *  重试比继续等更有意义（见 RETRY_ON_CONNECT_FAILURE）。 */
    private const val CONNECT_TIMEOUT_MS = 8_000L
    /** 连接阶段失败的重试次数（仅重试连接失败，不重试读取超时）。
     *
     *  【为什么不重试读取超时】
     *  readTimeout 对 stream:false 的推理模型等于「允许模型思考多久」，
     *  它超时意味着「模型真的想了这么久还没完」——此时重试会把同一个
     *  昂贵请求再发一遍，钱和等待都翻倍，而且第二次大概率同样超时。
     *  连接失败则不同：它发生在发出任何业务数据之前，对端没收到请求，
     *  重试不会造成重复计费或重复副作用，却能把「瞬时抖动」救回来。
     *
     *  这也是日志里「同一端点 2 秒成功 / 120 秒超时交替出现」的解法：
     *  那不是接口不稳定，是连接层偶发失败后被当成致命错误一路传上去。 */
    private const val RETRY_ON_CONNECT_FAILURE = 2
    /** 重试前的退避基数（毫秒），实际等待 = base * 尝试序号 */
    private const val RETRY_BACKOFF_MS = 400L
    /** 单请求超时上限。
     *
     *  ⚠️ 这个值必须容得下**推理模型的完整生成时间**，因为 `stream:false` 时
     *  `HttpURLConnection.readTimeout` 是「单次读取」超时，而服务端在整个生成
     *  期间一个字节都不发，直到生成完毕才一次性返回。也就是说 readTimeout
     *  实际等于「允许模型思考多久」——给 30s，模型想 31s 就必炸。
     *
     *  原来上限是 60s、AI 插件 manifest 声明 30s，而实测推理型模型（intern 系列）
     *  单次问答就要 15.9~19.8s，加上搜索上下文后 prefill 更慢，很容易越过 30s，
     *  表现就是「搜索成功了，发给模型就 timeout」。搜索慢可以等，模型想得久
     *  不能算失败——它是正常工作，不是卡死。
     *
     *  放到 180s：足够覆盖推理型模型的极端长回答，同时仍有上界防止真挂死。
     *  （真要解决「看不到进度」得改流式，那是另一件事；这轮先让长回答不被误杀。） */
    private const val MAX_TIMEOUT_MS = 180_000L
    /** 响应体截断上限。
     *  必须小于引擎单次调用输入限制（面板插件已放宽到 64MB，见
     *  ScriptPlugin.PANEL_INPUT_LIMIT_BYTES），留出 ctx JSON 外层开销。
     *  原来是 1MB —— 那是按「搜索接口返回几条摘要」估的。但同一个转发器
     *  也要转发 AI 的 chat/completions 响应：推理型模型一条完整回答加上
     *  reasoning_content 轻松超过 1MB（尤其中文，3 字节/字），被截断后
     *  JSON 解析直接失败，插件只能显示「AI 响应无法解析」。
     *  4MB → 32MB：图床/画集插件要取的是**原图**，而原图动辄十几 MB
     *  （实测 wallhaven 单张 16MB、yande.re 7MB、pixiv original 常 10MB+）。
     *  4MB 时代这些图全被截断成半张，且不报错，只是静静地给坏图——
     *  比取不到更糟。32MB 覆盖了主流图站的原图，同时对 64MB 的引擎
     *  预算还留着一半（二进制响应要 base64 膨胀 4/3，32MB → 约 43MB）。 */
    private const val MAX_RESPONSE_BYTES = 32L * 1024 * 1024
    private const val MAX_REQUEST_BYTES = 2L * 1024 * 1024
    private const val MAX_REQUESTS_PER_ROUND = 8
    /** 重定向手动跟随上限：图床/短链两三跳是常态，5 跳足以覆盖，超了多半是环。 */
    private const val MAX_REDIRECTS = 5
    /** 滑动窗口限额：60s 内每插件请求数 / 累计下载字节 */
    private const val QUOTA_WINDOW_MS = 60_000L
    private const val QUOTA_WINDOW_REQ = 30
    /** 20MB → 96MB：与 [MAX_RESPONSE_BYTES] 同步放宽。
     *  窗口限额的本意是「防一个插件在后台无限跑流量」，不是「限制单次取图」。
     *  单条响应上限提到 32MB 后，如果窗口还卡在 20MB，那么取一张 16MB 原图
     *  就会把整个窗口额度吃掉大半，紧接着的第二张直接被拒——用户看到的是
     *  「第一张能显示，点下一页就没反应了」，很难联想到是配额。
     *  96MB ≈ 三张 32MB 满额响应，既容得下连续取图，又不至于让失控的插件
     *  在一分钟内刷出几百 MB。 */
    private const val QUOTA_WINDOW_BYTES = 96L * 1024 * 1024
    /** 请求日志环形缓冲容量（内存热数据；同时落盘，见 appendLogFile） */
    private const val LOG_CAPACITY = 200

    // ===== 单请求描述（来自插件脚本返回的 net 指令）=====
    data class NetRequest(
        val id: String,
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val body: String?,
    )

    // ===== 请求追踪记录（元数据，零内容）=====
    data class NetLogEntry(
        val time: Long,          // epoch ms
        val pluginId: String,
        val method: String,
        val target: String,       // host+path+query（截断），不含协议、不解析查询
        val status: Int,          // HTTP 状态码；0=网络层失败；-1=被限额/开关拒绝
        val reqBytes: Long,
        val respBytes: Long,
        val elapsedMs: Long,
        val error: String?,      // 失败原因（截断），无则 null
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("time", time)
            put("pluginId", pluginId)
            put("method", method)
            put("target", target)
            put("status", status)
            put("reqBytes", reqBytes)
            put("respBytes", respBytes)
            put("elapsedMs", elapsedMs)
            put("error", error ?: JSONObject.NULL)
        }
    }

    /** 每插件累计统计（持久化） */
    data class NetPluginStats(
        val totalRequests: Long = 0,
        val totalFailures: Long = 0,
        val totalBytesDown: Long = 0,
    )

    // ===== 环形日志缓冲（FIFO，内存 + 落盘）=====
    private val logBuffer = ArrayDeque<NetLogEntry>()
    private val logLock = Any()

    // ===== 日志落盘 =====
    // 内存环形缓冲只是热数据；进程重启后原样消失，用户「昨天那次 401 到底发去哪了」
    // 就再也查不到——这正是日志最该有用的时刻。所以每条记录同时追加到文件（JSONL）。
    // 落盘内容与内存一致：只有元数据，绝无密钥/请求体/响应体。
    /** 落盘文件最多保留条数；超出后裁掉最旧的，防止长期运行无限增长 */
    private const val LOG_PERSIST_MAX = 1000
    /** 裁剪后保留的条数（留一点余量，避免每条都触发重写） */
    private const val LOG_PERSIST_KEEP = 600
    private val logFileLock = Any()
    @Volatile private var logLoaded = false

    private fun logFile(): java.io.File =
        java.io.File(org.fcitx.fcitx5.android.utils.appContext.filesDir, "plugin_net_log.jsonl")

    /** 首次读取前把文件里的历史记录灌回内存缓冲（保持旧→新顺序） */
    private fun ensureLogLoaded() {
        if (logLoaded) return
        synchronized(logLock) {
            if (logLoaded) return
            logLoaded = true
            runCatching {
                val f = logFile()
                if (!f.isFile) return@runCatching
                // 只取尾部 LOG_CAPACITY 行：文件可能比内存缓冲大得多
                val lines = f.useLines { it.filter { l -> l.isNotBlank() }.toList() }
                val tail = if (lines.size > LOG_CAPACITY) lines.subList(lines.size - LOG_CAPACITY, lines.size) else lines
                logBuffer.clear()
                for (line in tail) {
                    val e = parseLogLine(line) ?: continue
                    logBuffer.addLast(e)
                }
            }
        }
    }

    private fun parseLogLine(line: String): NetLogEntry? = runCatching {
        val o = JSONObject(line)
        NetLogEntry(
            time = o.optLong("time"),
            pluginId = o.optString("pluginId"),
            method = o.optString("method"),
            target = o.optString("target"),
            status = o.optInt("status"),
            reqBytes = o.optLong("reqBytes"),
            respBytes = o.optLong("respBytes"),
            elapsedMs = o.optLong("elapsedMs"),
            error = if (o.isNull("error")) null else o.optString("error"),
        )
    }.getOrNull()

    /** 追加一条到文件；超出上限则重写保留最近 LOG_PERSIST_KEEP 条 */
    private fun appendLogFile(entry: NetLogEntry) {
        synchronized(logFileLock) {
            runCatching {
                val f = logFile()
                f.appendText(entry.toJson().toString() + "\n", Charsets.UTF_8)
                // 粗粒度裁剪：只在明显超量时才数行重写，避免每次都全文件扫描
                if (f.length() > LOG_PERSIST_BYTES_SOFT) {
                    val lines = f.useLines { it.filter { l -> l.isNotBlank() }.toList() }
                    if (lines.size > LOG_PERSIST_MAX) {
                        val keep = lines.subList(lines.size - LOG_PERSIST_KEEP, lines.size)
                        val tmp = java.io.File(f.parentFile, f.name + ".tmp")
                        tmp.writeText(keep.joinToString("\n") + "\n", Charsets.UTF_8)
                        if (!tmp.renameTo(f)) { tmp.delete(); }
                    }
                }
            }
        }
    }

    /** 文件超过这个字节数才做一次行数统计（每行约 200B，1000 行约 200KB） */
    private const val LOG_PERSIST_BYTES_SOFT = 256L * 1024

    // ===== 每插件滑动窗口限额记账 =====
    private class QuotaWindow {
        val timestamps = ArrayDeque<Long>()
        var bytes = 0L
    }
    private val quotaMap = HashMap<String, QuotaWindow>()
    private val quotaLock = Any()

    // ===== 全局开关（宿主设置，用户可关）=====
    private const val PREFS = "input_method_plugins"
    private const val KEY_GLOBAL = "net_forwarder_enabled"

    /** 全局网络总开关：默认开；关闭时所有插件 net 指令一律拒绝 */
    fun globalEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_GLOBAL, true)

    fun setGlobalEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_GLOBAL, enabled).commit()
    }

    /** 插件级网络开关（插件详情页；默认关——联网是敏感能力，需显式同意） */
    fun pluginEnabled(ctx: Context, pluginId: String): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("plugin_${pluginId}_net_enabled", false)

    fun setPluginEnabled(ctx: Context, pluginId: String, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("plugin_${pluginId}_net_enabled", enabled).commit()
    }

    /**
     * 解析 net 指令里插件自己声明的「等待文案」：`{"type":"net","waiting":"…"}`。
     *
     * 【为什么由插件给文案，而不是宿主写死】等待期有十几秒、界面上只有这一句话可读，
     * 而「到底在等什么」只有插件知道：AI 助手是在等模型生成，贴纸包可能是在拉图包，
     * 词典插件可能在同步词表。宿主一旦把文案写死（曾经就是一句「首次打开要同步插件
     * 插件数据」），在其余场景下说的都是错话。
     *
     * 所以宿主只提供「显示它、并配一个走动的秒表」，文字由插件负责。
     * 插件没声明 → 返回 null，宿主退回一句中性的话（不猜、不假设业务）。
     */
    fun parseWaitingHint(model: String): String? = runCatching {
        val o = JSONObject(model)
        if (o.optString("type") != "net") return null
        o.optString("waiting", "").trim().takeIf { it.isNotEmpty() && it.length <= 200 }
    }.getOrNull()

    /**
     * 解析插件 renderPanel 第一轮返回的 net 指令 JSON：
     * {"type":"net","requests":[{id,method,url,headers,body}],"waiting":"…"}
     * 非法/超量 → null（管线按普通模型继续，插件自己看到空 netResponses 兜底）。
     */
    fun parseDirective(model: String): List<NetRequest>? = runCatching {
        val o = JSONObject(model)
        if (o.optString("type") != "net") return null
        val arr = o.optJSONArray("requests") ?: return null
        if (arr.length() == 0 || arr.length() > MAX_REQUESTS_PER_ROUND) return null
        buildList {
            for (i in 0 until arr.length()) {
                val ro = arr.optJSONObject(i) ?: continue
                val url = ro.optString("url")
                val id = ro.optString("id", "r$i")
                val method = ro.optString("method", "GET").uppercase()
                if (url.isEmpty()) continue
                if (!(url.startsWith("http://") || url.startsWith("https://"))) continue
                val headers = mutableMapOf<String, String>()
                ro.optJSONObject("headers")?.let { hs ->
                    for (key in hs.keys()) {
                        val v = hs.optString(key)
                        if (v.isNotEmpty() && !key.equals("Content-Length", true)) {
                            headers[key] = v
                        }
                    }
                }
                val body = if (ro.has("body") && !ro.isNull("body")) {
                    ro.optJSONObject("body")?.toString()
                        ?: ro.optString("body").take(MAX_REQUEST_BYTES.toInt())
                } else null
                add(NetRequest(id, method, url, headers, body))
            }
        }
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * 执行一批请求，返回 netResponses JSON 数组字符串（喂给 ctx.netResponses）：
     * [{"id":"...","status":200,"body":"..."},{"id":"...","status":0,"error":"..."}]
     * status=0 表示网络层失败或被拒绝（error 字段给原因）；成功时 body 为响应体字符串。
     * 串行执行（单插件不并发打爆对端）；每请求独立限额检查与日志记录。
     */
    fun execute(ctx: Context, pluginId: String, requests: List<NetRequest>, timeoutMs: Long): String {
        val out = JSONArray()
        for (req in requests) {
            out.put(executeOne(ctx, pluginId, req, timeoutMs))
        }
        return out.toString()
    }

    /** 带取消语义的批量执行：面板被新动作接管时可中断未开始的请求。
     *
     *  [isCancelled] 由调用方（面板窗口 / 协程）提供。串行执行下，
     *  每发一个之前先看一次——用户连点时，剩下的请求根本不必发出，
     *  既省流量也省对端计费。 */
    fun execute(
        ctx: Context,
        pluginId: String,
        requests: List<NetRequest>,
        timeoutMs: Long,
        isCancelled: () -> Boolean,
    ): String {
        val out = JSONArray()
        for (req in requests) {
            if (isCancelled()) {
                // 未发出的请求直接标记为取消，保持 id 对齐，插件侧不会错位。
                out.put(
                    JSONObject()
                        .put("id", req.id)
                        .put("status", 0)
                        .put("error", "cancelled")
                        .put("code", "cancelled")
                        .put("hint", hintOf("cancelled"))
                        .put("retryable", false)
                )
                continue
            }
            out.put(executeOne(ctx, pluginId, req, timeoutMs, isCancelled))
        }
        return out.toString()
    }

    private fun executeOne(
        ctx: Context,
        pluginId: String,
        req: NetRequest,
        timeoutMs: Long,
        isCancelled: (() -> Boolean)? = null,
    ): JSONObject {
        val result = JSONObject()
        result.put("id", req.id)
        val target = targetOf(req.url)
        val started = System.nanoTime()
        // 三层开关检查（声明 → 全局 → 插件）
        //
        // 第一层「声明」在沙箱路径上本来是天然成立的（ScriptPlugin 只有在
        // manifest.netEnabled 为真时才会解析 net 指令，否则 maxRounds=0 直接跳过），
        // 但仍然在这里显式写一遍：本函数是 execute 的唯一落点，将来有人从别处
        // 调进来（比如给原生插件开一条转发通道），规则不该依赖调用方记得。
        if (!pluginDeclaredNet(pluginId)) {
            return denied(result, pluginId, req, target, started, "net not declared", "net_not_declared")
        }
        if (!globalEnabled(ctx)) {
            return denied(result, pluginId, req, target, started, "net disabled globally", "net_disabled_global")
        }
        if (!pluginEnabled(ctx, pluginId)) {
            return denied(result, pluginId, req, target, started, "net disabled for plugin", "net_disabled_plugin")
        }
        // 滑动窗口限额
        if (!quotaAllow(pluginId)) {
            return denied(result, pluginId, req, target, started, "quota exceeded", "quota")
        }
        val reqBytes = req.body?.toByteArray(Charsets.UTF_8)?.size?.toLong() ?: 0L
        // 【重定向手动跟随】图床/短链 302 是常态，不跟随会让用户看到空面板。
        // 但不能开 instanceFollowRedirects——那会在 HttpURLConnection 内部再开
        // 连接，我们拿不到引用，异常时泄漏。做法：单跳 attemptOnce 保持不变
        // （每跳连接照常 finally 释放），在这里按 Location 换 URL 重发：
        // 上限 MAX_REDIRECTS 跳防环；303/302/301 到 GET 的语义修正按 RFC；
        // 每跳的 URL 记进 result.redirectedFrom，插件与用户都能看到跳了哪。
        var curUrl = req.url
        var curMethod = req.method
        var curBody = req.body
        var redirects = mutableListOf<String>()
        var attempt = 0
        while (true) {
            val hopReq = if (redirects.isEmpty()) req else NetRequest(
                id = req.id, url = curUrl, method = curMethod, headers = req.headers, body = curBody
            )
            val outcome = attemptOnce(ctx, pluginId, hopReq, timeoutMs, isCancelled)
            // 3xx 且带 Location 且还有跳数额度 → 换 URL 继续（跳出重试判定，直接下一跳）
            if (outcome.status in 300..399 && outcome.location != null && redirects.size < MAX_REDIRECTS) {
                val next = runCatching {
                    java.net.URL(java.net.URL(curUrl), outcome.location).toString()
                }.getOrNull()
                if (next == null || next == curUrl) {
                    // Location 解析失败或自指 → 当终态如实回报，不再跟随
                    redirects.add("(unresolvable: ${outcome.location.take(120)})")
                    quotaRecord(pluginId, outcome.bodyBytes)
                    record(pluginId, req, target, outcome.status, reqBytes, outcome.bodyBytes, started, null)
                    result.put("status", outcome.status).put("body", outcome.body)
                    result.put("redirectedFrom", org.json.JSONArray(redirects))
                    return result
                }
                redirects.add(curUrl)
                curUrl = next
                // 303 一律转 GET；301/302 历史上浏览器也把 POST 转 GET（RFC 9110 认可的现状）
                if (outcome.status == 303 || (outcome.status in 301..302 && curMethod != "GET" && curMethod != "HEAD")) {
                    curMethod = "GET"; curBody = null
                }
                continue
            }
            if (outcome.status > 0) {
                // 拿到 HTTP 状态码（含 4xx/5xx）：请求已经完整往返，重试无意义
                quotaRecord(pluginId, outcome.bodyBytes)
                record(pluginId, req, target, outcome.status, reqBytes, outcome.bodyBytes, started, null)
                result.put("status", outcome.status).put("body", outcome.body)
                // 受控跟随过的跳转链如实回传（首跳后才有）
                if (redirects.isNotEmpty()) result.put("redirectedFrom", org.json.JSONArray(redirects))
                if (outcome.truncated) {
                    result.put("truncated", true)
                    result.put("truncatedAt", outcome.bodyBytes)
                }
                return result
            }
            // 连接阶段失败：可重试且还有额度 → 退避后再来一次
            if (outcome.retryable && attempt < RETRY_ON_CONNECT_FAILURE) {
                attempt++
                // 加抖动：两条渲染链常常在同一时刻失败，若退避时长完全一致，
                // 重试也会撞在同一毫秒，容易被同一个瞬时故障再掐一次。
                val jitter = (0L..250L).random()
                runCatching { Thread.sleep(RETRY_BACKOFF_MS * attempt + jitter) }
                continue
            }
            // 终态失败（读取超时 / 已被中断 / 重试用尽）
            //
            // 【为什么这里要归因】只回 status=0 + 原始异常文本时，界面只能把它显示成
            // 「HTTP 0」——一个根本不存在的状态码。用户看到它既判断不出是权限、没网络、
            // 还是对端拒绝，只能靠猜。实测最常见的一例：宿主没拿到 INTERNET 权限，
            // 异常是 SecurityException，面板显示「HTTP 0」，用户以为是接口坏了。
            // 所以这里统一给出 code（稳定标识，插件可据它决定措辞）+ hint（一句能照着做的话）。
            val fail = classify(ctx, outcome.failure, outcome.error)
            record(pluginId, req, target, 0, reqBytes, 0, started, fail.code + ": " + (outcome.error ?: ""))
            result.put("status", 0)
                .put("error", (outcome.error ?: "unknown").take(200))
                .put("code", fail.code)
                .put("hint", fail.hint)
            // 把「是否值得让用户重试」明确回传：插件据此决定提示语，
            // 而不是把所有失败都显示成同一个「网络错误」。
            // retryable=true 表示这不是致命错误，换个网络环境或稍后再试大概率能成。
            result.put("retryable", outcome.retryable)
            // 已经自动重试过几次，让插件能在提示里说清「试过 2 次都不行」，
            // 而不是让用户以为一次就失败了。
            if (attempt > 0) result.put("attempts", attempt + 1)
            return result
        }
    }

    /**
     * 三层开关拒绝（全局 / 插件 / 限额）的统一出口。
     *
     * 这三种拒绝原来都写成 status=0 + 一句英文内部标识（"net disabled for plugin"），
     * 插件若只按状态码渲染，用户就看到「HTTP 0」。现在一并给出 code 与中文 hint，
     * 面板可以直接显示「这个插件还没允许联网」，而不是让用户去猜。
     */
    private fun denied(
        result: JSONObject,
        pluginId: String,
        req: NetRequest,
        target: String,
        started: Long,
        error: String,
        code: String,
    ): JSONObject {
        record(pluginId, req, target, -1, 0, 0, started, error)
        result.put("status", 0).put("error", error).put("code", code)
            .put("hint", hintOf(code))
            .put("retryable", false)
        return result
    }

    /** 失败归因码 → 给用户看的一句话（可直接上屏，不含技术术语） */
    fun hintOf(code: String): String = when (code) {
        "net_disabled_global" ->
            "联网总开关是关的。到「设置 → 输入法插件 → 联网总开关」打开后重试。"
        "net_disabled_plugin" ->
            "这个插件还没被允许联网。到「插件详情页 → 允许联网」打开后重试。"
        "net_not_declared" ->
            "这个插件没有申请联网，请求已被拦下。它需要在 manifest 里声明 net 才能使用网络" +
                "——这是插件自身的问题，不是设置没开。请向插件作者反馈。"
        "quota" ->
            "触发了单插件限额（每分钟请求数或流量）。等一分钟再试，或降低刷新频率。"
        "no_permission" ->
            "输入法没有联网权限，请求还没发出去。到「系统设置 → 应用 → 输入法 → 权限」" +
                "把网络/联网权限打开，然后重开一次面板。"
        "no_network" ->
            "手机当前没有可用网络（Wi-Fi 与移动数据都没连上）。连上网后重试。"
        "airplane" ->
            "手机在飞行模式或没有信号。关掉飞行模式或换个位置再试。"
        "dns" ->
            "域名解析失败：网络可能被劫持或 DNS 不可用。先试浏览器能不能打开同一网站，" +
                "能打开就是本机的 DNS 问题，换网络或改用系统 DNS 再试。"
        "connect_timeout" ->
            "连接阶段超时（握手没完成，请求没送到对端）。稍后再试；反复出现请检查" +
                "是否有代理、加速器或防火墙在拦这个地址。"
        "read_timeout" ->
            "请求已送达，但对端迟迟不返回。这类超时不会自动重试（重发等于让它重复计费），" +
                "可在插件设置里调大超时，或换个响应更快的服务。"
        "refused" ->
            "对端拒绝连接。接口地址或端口可能不对，或服务没在该地址上监听。"
        "no_route" ->
            "到该地址没有路由（网络不可达）。检查当前网络是否限制了该目标。"
        "tls" ->
            "HTTPS 握手失败（证书问题）。检查地址的 http/https 是否写对，" +
                "或网络中间有设备在拦截加密流量。"
        "stream_cut" ->
            "连接被对端提前掐断。通常是瞬时的，再点一次大概率就能成。"
        "cancelled" ->
            "请求被取消了（面板被新的操作接管，或你连点了几下）。重新发起一次即可。"
        else ->
            "网络请求失败。若刚装好这个插件，先确认「允许联网」已开启；" +
                "若已开启，检查接口地址、密钥以及当前网络是否可用。"
    }

    /**
     * 把一次失败归到具体原因。
     *
     * 顺序有意义：先看安全异常（权限根本没给，后面所有判断都无意义），
     * 再看本机网络状态（无网络时 DNS/超时都是它的下游症状，
     * 只报「域名解析失败」会让用户去改 DNS，白折腾）。
     */
    private fun classify(ctx: Context, kind: Attempt.FailureKind, raw: String?): Failure {
        val msg = (raw ?: "").lowercase()
        val code = when (kind) {
            Attempt.FailureKind.PERMISSION -> "no_permission"
            Attempt.FailureKind.TIMEOUT_CONNECT -> "connect_timeout"
            Attempt.FailureKind.TIMEOUT_READ -> "read_timeout"
            Attempt.FailureKind.DNS -> if (hasNetwork(ctx)) "dns" else "no_network"
            Attempt.FailureKind.REFUSED -> "refused"
            Attempt.FailureKind.NO_ROUTE -> "no_route"
            Attempt.FailureKind.TLS -> "tls"
            Attempt.FailureKind.STREAM_CUT -> "stream_cut"
            Attempt.FailureKind.CANCELLED -> "cancelled"
            Attempt.FailureKind.OTHER -> when {
                // 兜底也从文案里捞一次：有些 ROM 把权限问题包成 IOException 抛上来
                msg.contains("permission denied") || msg.contains("internet permission") ->
                    "no_permission"
                msg.contains("network is unreachable") || msg.contains("enetunreach") ||
                    msg.contains("network unreachable") ->
                    if (hasNetwork(ctx)) "no_route" else "no_network"
                msg.contains("airplane") -> "airplane"
                else -> "unknown"
            }
        }
        return Failure(code, hintOf(code))
    }

    private data class Failure(val code: String, val hint: String)

    /** 本机当前是否有可用网络（无 CONNECTIVITY 权限时按「有」处理，不误判） */
    private fun hasNetwork(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val cap = cm.getNetworkCapabilities(net) ?: return false
        cap.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    /** 单次发送的结果。status>0 表示拿到 HTTP 状态码；status=0 表示网络层失败。 */
    private class Attempt(
        val status: Int = 0,
        val body: String = "",
        val bodyBytes: Long = 0L,
        val truncated: Boolean = false,
        val error: String? = null,
        /** 是否值得再试：仅「连接建立阶段」失败为 true。
         *  读取超时为 false——对端已经在处理，重发等于重复计费。 */
        val retryable: Boolean = false,
        /** 3xx 时对端的 Location 头（原样，可能是相对路径），无则为 null。 */
        val location: String? = null,
        /** 失败归类。**必须在这里定，不能在渲染层靠字符串猜**：
         *  catch 里还拿得到异常对象（类型、cause 链），出去就只剩一句 message 了。 */
        val failure: FailureKind = FailureKind.OTHER,
    ) {
        /**
         * 网络层失败的类别。
         *
         * 这份枚举是「用户能看懂的错误」的骨架：每一类对应的处置动作都不同
         * （给权限 / 连网 / 换DNS / 等一会 / 改地址），所以必须在最接近异常的地方分类，
         * 而不是让每个插件各自去正则匹配 message。
         */
        enum class FailureKind {
            /** 宿主缺失 INTERNET 权限：SecurityException / EACCES */
            PERMISSION,
            /** 连接阶段超时（握手未完成，请求没送达） */
            TIMEOUT_CONNECT,
            /** 读取阶段超时（请求已送达，对端没及时回） */
            TIMEOUT_READ,
            /** 域名解析失败 */
            DNS,
            /** 对端拒绝连接 */
            REFUSED,
            /** 无路由/网络不可达 */
            NO_ROUTE,
            /** TLS/证书握手失败 */
            TLS,
            /** 对端提前关流（连接重置、broken pipe、premature EOF） */
            STREAM_CUT,
            /** 被取消（面板被新动作接管） */
            CANCELLED,
            /** 其余 */
            OTHER,
        }
    }

    /** 真正发一次请求。任何路径都保证连接被释放（finally）。
     *
     *  [cancelled] 用于让「用户又点了别的」时能真正掐断这次请求：
     *  HttpURLConnection 不支持协程取消，只能靠线程中断 + 主动 disconnect。
     *  不掐断的话，被取消的那条链仍会把请求发完、耗时计费，并继续占着连接池
     *  ——这正是「两条链同时失败」的成因之一。 */
    private fun attemptOnce(
        ctx: android.content.Context,
        pluginId: String,
        req: NetRequest,
        timeoutMs: Long,
        cancelled: (() -> Boolean)? = null,
    ): Attempt {
        // conn 必须在 try 外声明：原来它声明在 try 内，catch 拿不到，
        // 于是每次网络异常都跳过 disconnect()，连接既不归还池也不关闭。
        // HttpURLConnection 的连接池是复用的，泄漏的连接会一直占位；
        // 后续请求只能新建，而并发连接数受运营商/中间设备配额限制时
        // 新连接就卡在握手——这正是日志里 "↓0 + 110s" 的形态：
        // 一个字节都没读到，纯粹是在等一个永远建不起来的连接。
        var conn: HttpURLConnection? = null
        // 用来区分「连接阶段失败」与「已连上但读失败」：
        // responseCode 一旦返回过，就说明请求已经到达对端，重试会有副作用。
        var reachedServer = false
        return try {
            // 【代理接入点：插件请求的唯一出口】
            // 代理只挂在这里——宿主自己的剪贴板同步与短链解析不走这条路径，
            // 所以「配错代理」不会顺带弄坏同步。参数判定用 NetProxySettings.proxyFor
            // （已含总开关 + 每插件三态 + 地址合法性），返回 null 即直连。
            val proxyCfg = NetProxySettings.proxyFor(ctx, pluginId)
            val proxy = proxyCfg?.let {
                java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(it.host, it.port))
            }
            val url = URL(req.url)
            conn = (if (proxy != null) url.openConnection(proxy) else url.openConnection())
                as HttpURLConnection
            // 连接超时必须远小于读取超时：
            // - 握手阶段对端通常几十毫秒回 SYN-ACK，等 120s 毫无意义，
            //   只会把「本该 8 秒失败并重试」拖成「硬卡两分钟」；
            // - 读取阶段对 stream:false 的推理模型等于「允许模型思考多久」，
            //   必须给足（见 MAX_TIMEOUT_MS 注释）。
            // 原来两者共用同一个 timeoutMs，是 110s/120s 空等的主要来源之一。
            conn.connectTimeout = CONNECT_TIMEOUT_MS.toInt()
            conn.readTimeout = timeoutMs.toInt().coerceAtLeast(3_000)
            // 转发器直连对端，不参与 HTTP 缓存：useCaches 默认 true 会让
            // 带 GET 的探测请求命中本地缓存，连通性测试因此可能「假成功」。
            conn.useCaches = false
            // 不自动跟随重定向：跟随会在内部再开一个连接，那个连接我们拿不到
            // 引用，一旦异常同样泄漏；而且 3xx 在 API 场景通常意味着地址填错
            // （http→https、漏了 /v1），静默跟随会掩盖配置问题。
            conn.instanceFollowRedirects = false
            conn.requestMethod = req.method.take(16)
            val hasBody = req.body != null &&
                req.method !in setOf("GET", "HEAD", "DELETE", "OPTIONS")
            for ((k, v) in req.headers) conn.setRequestProperty(k, v)
            // 会话 Cookie（v1.6）：插件目录 cookies.json 按 host 存了 WebView 挑战页
            // 通过后的会话（cf_clearance 等）。同 host 请求自动附带，插件不用也不该
            // 自己摸 Cookie 文件——宿主代管，边界清晰：WebView 攒的会话只回喂给
            // 攒它的那个 host，跨域不泄露。
            runCatching {
                val host = java.net.URI(req.url).host
                if (!host.isNullOrEmpty()) {
                    val f = java.io.File(
                        java.io.File(ctx.filesDir, "plugins/$pluginId"), "cookies.json"
                    )
                    if (f.isFile) {
                        val ck = org.json.JSONObject(f.readText(Charsets.UTF_8))
                            .optString(host, "")
                        if (ck.isNotEmpty() && req.headers.keys.none { it.equals("Cookie", true) }) {
                            conn.setRequestProperty("Cookie", ck)
                        }
                    }
                }
            }
            // hasBody 的定义里已经含 req.body != null，这里不再重复判断
            // （重复判断会被编译器报 "Condition is always 'true'"）。
            // 用 val 固定 payload：Smart cast 在闭包里不生效，直接取值最清楚。
            val payload = req.body?.toByteArray(Charsets.UTF_8)
            if (hasBody && payload != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(payload.size)
                conn.outputStream.use { it.write(payload) }
            }
            val status = conn.responseCode
            reachedServer = true
            // 拿到状态码后立刻检查取消：此时请求已经发出，对端已在计费，
            // 但我们仍可以不再读取响应体——省下流量与解析时间，
            // 更重要的是让出连接给下一次点按。
            if (cancelled?.invoke() == true) {
                return Attempt(
                    error = "cancelled",
                    retryable = false,
                    failure = Attempt.FailureKind.CANCELLED,
                )
            }
            val stream = if (status in 200..399) conn.inputStream else conn.errorStream
            // 二进制图片响应（Content-Type: image/*）：直接 base64 成 data URI 回喂。
            // 字符串通道会把字节搅成乱码，插件侧 detectImage 恰好原生认 data URI
            // → 自动走 imageData 直插通道，点按即可上屏。这才是图床 API 的正确出口。
            val ctype = (conn.getHeaderField("Content-Type") ?: "").lowercase()
            if (status in 200..299 && ctype.startsWith("image/")) {
                val raw = conn.inputStream.use { readBoundedBytes(it, MAX_RESPONSE_BYTES) }
                val b64 = android.util.Base64.encodeToString(raw.first, android.util.Base64.NO_WRAP)
                val ext = ctype.removePrefix("image/").substringBefore(';').trim()
                return Attempt(
                    status = status,
                    body = "data:image/${if (ext.isEmpty()) "png" else ext};base64,$b64",
                    bodyBytes = raw.second,
                    truncated = raw.second >= MAX_RESPONSE_BYTES,
                )
            }
            val read = stream?.use { readBounded(it, MAX_RESPONSE_BYTES) }
                ?: Triple("", 0L, false)
            // 3xx：取 Location 供上层手动受控跟随（见 executeOne 的跳转循环）。
            val loc = if (status in 300..399) conn.getHeaderField("Location") else null
            Attempt(status = status, body = read.first, bodyBytes = read.second, truncated = read.third, location = loc)
        } catch (e: Exception) {
            // reachable 的判定：只有「一个字节都没读到且还没拿到状态码」才算连接失败。
            // 这是重试的安全边界：一旦收到过响应头/响应体，对端已经产出结果，
            // 重发就等于让服务端重复计算（推理类接口还重复计费）。
            val msg = e.message ?: e.javaClass.simpleName
            val isTimeout = e is java.net.SocketTimeoutException
            val isConnectFail = e is java.net.ConnectException ||
                e is java.net.NoRouteToHostException ||
                e is java.net.UnknownHostException ||
                e is java.net.SocketException ||
                (isTimeout && e.message?.contains("connect", true) == true)
            // 「对端提前关流」一族：连接建立成功、请求可能已发出，但对端在我们
            // 读到任何响应字节之前就关了连接/TLS。
            // 典型文案：unexpected end of stream on com.android.okhttp.Address@xxx、
            //          Connection reset、Broken pipe、premature EOF。
            // 这类错误 body 从未开始传输，重发是幂等的，正是该重试的场景——
            // 旧逻辑只把 SocketException 等列入，IOException 形态的关流全被判
            // 「不可重试」，于是用户看到一次失败就结束。
            val isStreamCut = e is java.io.IOException && !isConnectFail && run {
                val m = msg.lowercase()
                m.contains("unexpected end of stream") ||
                    m.contains("connection reset") ||
                    m.contains("broken pipe") ||
                    m.contains("premature eof") ||
                    m.contains("eof") ||
                    m.contains("stream was reset")
            }
            // 只有「一个响应字节都没拿到」才允许重试，见上面的安全边界说明。
            val retryable = !reachedServer && (isConnectFail || isStreamCut)
            Attempt(
                error = msg,
                retryable = retryable,
                failure = failureKindOf(e, isTimeout, isConnectFail, isStreamCut),
            )
        } finally {
            // 成功、失败、被中断——任何路径都必须释放。
            // 放 finally 而不是成功路径，是为了让 readBounded 将来改成抛异常时
            // 也不会漏关（漏关就是前面那个「连接池被占满」的故障）。
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * 异常 → 失败类别。
     *
     * 【为什么在 catch 里做，而不是渲染层做】只有这里是「异常对象的最后一站」：
     * 出了这个函数就只剩一句 message 字符串，cause 链、异常类型全丢了。
     * 而权限缺失恰好最需要看类型——它抛的是 SecurityException（或包在
     * RuntimeException 里的 EACCES），message 可能是
     * "NetworkOnMainThread"、"Permission denied" 甚至完全无关的文案，
     * 只凭字符串判断会漏，最终又退化成「HTTP 0」。
     *
     * 判定顺序：权限 → 取消 → 证书 → DNS → 拒连 → 无路由 → 超时（分连接/读取）→ 关流。
     * 权限放第一位，是因为它一旦成立，后面所有判断都无意义。
     */
    private fun failureKindOf(
        e: Exception,
        isTimeout: Boolean,
        isConnectFail: Boolean,
        isStreamCut: Boolean,
    ): Attempt.FailureKind {
        // 顺着 cause 链找 SecurityException / 权限字样（最多 5 层，防环）
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur is SecurityException) return Attempt.FailureKind.PERMISSION
            val m = (cur.message ?: "").lowercase()
            if (m.contains("permission denied") || m.contains("eacces") ||
                m.contains("internet permission") || m.contains("connect failed: eperm")
            ) return Attempt.FailureKind.PERMISSION
            cur = cur.cause
            depth++
        }
        if (e is javax.net.ssl.SSLException ||
            e is java.security.cert.CertificateException ||
            e.cause is javax.net.ssl.SSLException
        ) return Attempt.FailureKind.TLS
        if (e is java.net.UnknownHostException) return Attempt.FailureKind.DNS
        if (e is java.net.ConnectException) return Attempt.FailureKind.REFUSED
        if (e is java.net.NoRouteToHostException) return Attempt.FailureKind.NO_ROUTE
        if (isTimeout) {
            // 握手阶段 vs 读取阶段：两者的处置完全相反（前者重试有意义，
            // 后者重发等于让对端重复计费），不能合并成「超时」一句。
            return if (e.message?.contains("connect", true) == true) {
                Attempt.FailureKind.TIMEOUT_CONNECT
            } else {
                Attempt.FailureKind.TIMEOUT_READ
            }
        }
        if (isStreamCut) return Attempt.FailureKind.STREAM_CUT
        val m = (e.message ?: "").lowercase()
        if (m.contains("network is unreachable") || m.contains("enetunreach")) {
            return Attempt.FailureKind.NO_ROUTE
        }
        return Attempt.FailureKind.OTHER
    }
    /** 从 URL 提取 host+path+query（截断 200 字符）作为追踪目标——元数据，不碰内容 */
    private fun targetOf(url: String): String {
        return runCatching {
            val u = URL(url)
            val t = (u.host ?: "") + (u.path ?: "") +
                (u.query?.let { "?$it" } ?: "")
            t.take(200)
        }.getOrDefault(url.take(200))
    }

    // ===== 宿主代发的插件请求：统一的权限与审计出口 =====

    /**
     * 宿主替某个插件发一次 HTTP 之前的**唯一放行入口**。
     *
     * 【为什么需要它】插件联网有两道开关——全局 `net_forwarder_enabled` 与插件级
     * `plugin_<id>_net_enabled`（默认关闭）。但那只拦得住沙箱里发出的 `net` 指令。
     * 宿主里凡是「某个插件声明了能力 → 宿主替它发请求」的功能，如果不显式经过这里，
     * 就拥有了一个**绕过用户授权**的网络出口：用户以为关掉了插件联网，实际上自己的
     * IP 仍在往外连。
     *
     * 短链展开（[ShortLinkResolver]）就是这样一个功能：manifest 里 `shortLink:true`
     * 一句声明，宿主就在粘贴前发 HEAD 请求。它曾经直接 `URL.openConnection()`，
     * 吃 APK 的 INTERNET 权限，与插件层的两道开关毫无关系。
     *
     * 【口径】凡是「因插件而产生、目标是外网」的请求，一律经由本函数判定，
     * 拒绝时按 [REJECTED]（-1）落一条日志，与沙箱插件的拒绝记录同形——
     * 这样用户在一次日志里就能看到「谁的请求、被什么挡下的」。
     *
     * @return true = 允许发出；false = 被开关拒绝，调用方必须安静放弃（不重试、不报错）
     */
    fun authorizeHostRequest(ctx: Context, pluginId: String): Boolean {
        // 【第一道：这个插件到底有没有申请过联网】manifest 里的 `net` 声明是插件
        // 向宿主提出的申请。没申请就一律不发——哪怕用户曾把 plugin_<id>_net_enabled
        // 置成 true（例如旧版本装过、或手改过偏好），也不能凭一个残留的开关值
        // 就给它开网络。开关是「同意」，声明是「申请」，缺一不可。
        if (!pluginDeclaredNet(pluginId)) return false
        return globalEnabled(ctx) && pluginEnabled(ctx, pluginId)
    }

    /**
     * 该插件是否在 manifest 里声明了联网（`net.enabled`）。
     *
     * 【为什么「查不到」按 false 处理】插件未安装、解析失败、或 manifest 里没有 net
     * 字段，三种情况都取不到「已申请」的证据。这里不能宽容——一次误判为 true
     * 就是一个无授权的网络出口，而误判为 false 最多是功能不工作（用户会发现并来问）。
     */
    fun pluginDeclaredNet(pluginId: String): Boolean = runCatching {
        PluginHost.snapshot().any { it.manifest.id == pluginId && it.manifest.netEnabled }
    }.getOrDefault(false)

    /**
     * 记录一条**被拒绝**的宿主代发请求。
     *
     * 走与沙箱插件完全相同的日志与统计通道，只是请求没有真的发出：
     * `status` 用 [-1]（与 [denied] 同一个值，日志页据此显示为「被拒绝」）、
     * 字节数为 0。用户在「插件联网」页能看见它，也能在插件使用统计里看出
     * 「这个插件试过发请求但没被授权」。
     */
    fun recordHostRequestRejected(pluginId: String, url: String, reason: String) {
        val started = System.nanoTime()
        runCatching {
            record(
                pluginId = pluginId,
                req = NetRequest(id = "host", method = "HEAD", url = url, headers = emptyMap(), body = null),
                target = targetOf(url),
                status = -1,
                reqBytes = 0,
                respBytes = 0,
                startedNanos = started,
                error = reason,
            )
        }
    }

    /**
     * 记录一条**已发出**的宿主代发请求。
     *
     * 【为什么要由调用方回报状态码】宿主代发的请求（如短链 HEAD 探针）不读 body、
     * 只看到第一个 3xx 的 Location 就停，形态与沙箱插件的转发不同，无法复用
     * [executeOne] 的内部记账。[record] 只关心「谁、打到哪、什么结果、多久」，
     * 这四个字段宿主角色的调用方都拿得到，所以直接开放这一层，而不是复制一套统计。
     */
    fun recordHostRequest(
        pluginId: String,
        url: String,
        method: String,
        status: Int,
        reqBytes: Long,
        respBytes: Long,
        startedNanos: Long,
        error: String?,
    ) {
        runCatching {
            record(
                pluginId = pluginId,
                req = NetRequest(id = "host", method = method, url = url, headers = emptyMap(), body = null),
                target = targetOf(url),
                status = status,
                reqBytes = reqBytes,
                respBytes = respBytes,
                startedNanos = startedNanos,
                error = error,
            )
        }
    }



    /** 记录一条请求日志（环形缓冲 FIFO）+ 持久化累计统计 */
    private fun record(
        pluginId: String, req: NetRequest, target: String,
        status: Int, reqBytes: Long, respBytes: Long,
        startedNanos: Long, error: String?,
    ) {
        val elapsed = (System.nanoTime() - startedNanos) / 1_000_000
        val entry = NetLogEntry(
            time = System.currentTimeMillis(),
            pluginId = pluginId,
            method = req.method,
            target = target,
            status = status,
            reqBytes = reqBytes,
            respBytes = respBytes,
            elapsedMs = elapsed,
            error = error?.take(120),
        )
        synchronized(logLock) {
            ensureLogLoaded()
            logBuffer.addLast(entry)
            while (logBuffer.size > LOG_CAPACITY) logBuffer.removeFirst()
        }
        // 落盘（独立锁，不拖住 UI 的快照读取）；失败不影响转发主流程
        appendLogFile(entry)
        // 累计统计（持久化）：失败 = 网络层失败/被拒绝(status<=0) 或 5xx
        runCatching {
            val appCtx = org.fcitx.fcitx5.android.utils.appContext
            val sp = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val req0 = sp.getLong("plugin_${pluginId}_net_req", 0L)
            val fail0 = sp.getLong("plugin_${pluginId}_net_fail", 0L)
            val down0 = sp.getLong("plugin_${pluginId}_net_down", 0L)
            sp.edit()
                .putLong("plugin_${pluginId}_net_req", req0 + 1)
                .putLong("plugin_${pluginId}_net_fail", fail0 + if (status !in 200..499) 1L else 0L)
                .putLong("plugin_${pluginId}_net_down", down0 + respBytes)
                .commit()
        }
    }

    /** 日志快照（最新在前，最多 count 条）——UI 读取 */
    fun logSnapshot(count: Int = 50): List<NetLogEntry> {
        ensureLogLoaded()
        return synchronized(logLock) { logBuffer.toList().asReversed().take(count) }
    }

    /** 某插件的日志快照 */
    fun logSnapshotOf(pluginId: String, count: Int = 20): List<NetLogEntry> {
        ensureLogLoaded()
        return synchronized(logLock) { logBuffer.filter { it.pluginId == pluginId }.asReversed().take(count) }
    }

    /** 清空全部请求日志（内存 + 落盘文件）。只在用户主动点「清空请求日志」时调用。 */
    fun clearLog() {
        synchronized(logLock) {
            ensureLogLoaded()
            logBuffer.clear()
        }
        synchronized(logFileLock) {
            runCatching { logFile().delete() }
        }
    }

    /** 持久化累计统计读取 */
    fun statsOf(ctx: Context, pluginId: String): NetPluginStats {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return NetPluginStats(
            totalRequests = sp.getLong("plugin_${pluginId}_net_req", 0L),
            totalFailures = sp.getLong("plugin_${pluginId}_net_fail", 0L),
            totalBytesDown = sp.getLong("plugin_${pluginId}_net_down", 0L),
        )
    }

    /**
     * 从备份写回累计统计（数据管理页的「恢复」用）。
     *
     * 【为什么是覆盖】累计统计说的是「这台设备上这个插件联网过几次」。
     * 恢复的语义是「把这台设备的状态变成备份里那台的样子」，所以是覆盖：
     * 叠加上去会得到一个既不属于这台也不属于那台的数，比不恢复更糊涂。
     */
    fun importStats(ctx: Context, pluginId: String, s: NetPluginStats) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("plugin_${pluginId}_net_req", s.totalRequests)
            .putLong("plugin_${pluginId}_net_fail", s.totalFailures)
            .putLong("plugin_${pluginId}_net_down", s.totalBytesDown)
            .apply()
    }

    // ===== 滑动窗口限额 =====

    /** 检查并预占一个请求名额（时间窗滑动 + 请求数检查；字节在响应后补记） */
    private fun quotaAllow(pluginId: String): Boolean = synchronized(quotaLock) {
        val now = System.currentTimeMillis()
        val w = quotaMap.getOrPut(pluginId) { QuotaWindow() }
        while (w.timestamps.isNotEmpty() && now - w.timestamps.first() > QUOTA_WINDOW_MS) {
            w.timestamps.removeFirst()
        }
        if (w.timestamps.size >= QUOTA_WINDOW_REQ) return false
        if (w.bytes >= QUOTA_WINDOW_BYTES) return false
        w.timestamps.addLast(now)
        true
    }

    /** 响应到达后补记流量字节（失败/拒绝不记） */
    private fun quotaRecord(pluginId: String, bytes: Long) = synchronized(quotaLock) {
        val w = quotaMap.getOrPut(pluginId) { QuotaWindow() }
        w.bytes += bytes
        if (w.bytes > QUOTA_WINDOW_BYTES) {
            w.bytes = QUOTA_WINDOW_BYTES // 封顶，窗口时间戳滑出后自然复位
        }
    }

    /** 有界读取：最多 maxBytes，超出截断（不抛异常）；返回 (内容, 实际字节, 是否被截断)。
     *
     *  **为什么必须回报「是否被截断」**：响应体一旦被切，JSON 就不完整，
     *  插件侧 JSON.parse 会直接抛异常。如果宿主不标记，插件分不清
     *  「对端返回了空结果」和「我收到的这条被截断了」——前者该降级、
     *  后者该告诉用户换个更短的问法。之前没有这个标记，插件只能
     *  catch 后返回空串，搜索内容整个丢掉，界面上还会显示「命中 0 条」，
     *  看起来像搜索没搜到，实际是内容在半路被切了。
     *
     *  另外：截断点可能切在一个多字节 UTF-8 字符中间，会让解码出现
     *  替换字符（�）。这里向前回退到字符边界，保证截断后的文本仍是
     *  合法 UTF-8。 */
    /** 字节版受限读取（图片等二进制响应用，不做 UTF-8 解码）。 */
    private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Long): Pair<ByteArray, Long> {
        val baos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        input.use { ins ->
            while (total < maxBytes) {
                val n = ins.read(buf)
                if (n < 0) break
                baos.write(buf, 0, n)
                total += n
            }
        }
        return Pair(baos.toByteArray(), total)
    }
    private fun readBounded(input: java.io.InputStream, maxBytes: Long): Triple<String, Long, Boolean> {
        val baos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        var truncated = false
        input.use { ins ->
            while (total < maxBytes) {
                val n = ins.read(buf)
                if (n < 0) break
                if (total + n > maxBytes) {
                    baos.write(buf, 0, (maxBytes - total).toInt())
                    total = maxBytes
                    truncated = true
                    break
                }
                baos.write(buf, 0, n)
                total += n
            }
            // 恰好读满上限时不能直接判定为截断：可能响应体正好这么大，后面就是 EOF。
            // 多读一个字节确认——否则正常响应会被误挂「内容不完整」的提示，
            // 反而让用户以为是故障。
            if (!truncated && total >= maxBytes) {
                truncated = ins.read() >= 0
            }
        }
        var bytes = baos.toByteArray()
        if (truncated) bytes = trimToUtf8Boundary(bytes)
        return Triple(String(bytes, Charsets.UTF_8), bytes.size.toLong(), truncated)
    }

    /** 截断点若落在多字节字符中间，回退到上一个完整字符边界。
     *  UTF-8 续字节形如 10xxxxxx；从尾部回退，最多 3 字节即可对齐。 */
    private fun trimToUtf8Boundary(bytes: ByteArray): ByteArray {
        var end = bytes.size
        // 回退末尾的所有续字节（最多 3 个），再检查起始字节声明的长度
        var i = end - 1
        var steps = 0
        while (i >= 0 && steps < 4 && (bytes[i].toInt() and 0xC0) == 0x80) { i--; steps++ }
        if (i < 0) return bytes
        val lead = bytes[i].toInt() and 0xFF
        val need = when {
            lead < 0x80 -> 1
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> 1
        }
        // 该字符完整则无需裁剪
        if (i + need <= end) return bytes
        end = i
        return bytes.copyOfRange(0, end)
    }

    fun clampTimeout(requested: Long?): Long = when {
        requested == null || requested <= 0 -> DEFAULT_TIMEOUT_MS
        requested > MAX_TIMEOUT_MS -> MAX_TIMEOUT_MS
        else -> requested
    }
}