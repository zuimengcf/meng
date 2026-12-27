/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import org.fcitx.fcitx5.android.plugin.NetForwarder
import org.fcitx.fcitx5.android.utils.appContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 网络层：把一次 HTTP 请求交给宿主的 [NetForwarder] 走。
 *
 * ## 为什么不自已开 HttpURLConnection
 *
 * 宿主对脚本插件有整套联网治理：[NetForwarder] 里排着三层开关（manifest 声明
 * → 全局总开关 → 插件级开关）、滑动窗口配额（60s/30 次、96MB）、重定向手动
 * 跟随、连接重试、日志记账、代理设置。原生插件若是自己 `openConnection`，
 * 这些全部绕过去——用户在「插件联网」页看到的是零请求、零流量、零记录，
 * 却有一股流量在跑。那既不可审计也不可关闭。
 *
 * 走宿主这条路，代价只是多一次 JSON 序列化；换来的是：
 *   ① 用户关掉「AI 助手」的联网开关，这里立刻全部失败（且给出可读原因）；
 *   ② 每次模型请求都在联网日志里看得见；
 *   ③ 超时/重试/重定向的行为与脚本版完全一致。
 *
 * ## 为什么每次只发一个请求
 *
 * 脚本版的 net 指令是「批量」语义（一次返回多个 requests，宿主依次发）。
 * 智能体循环是「想→发一次→看结果→再想」的串行节奏，一次只需要一个响应。
 * 批量接口这里只用来跑一次单元素数组。
 */
internal object AiNet {

    /** 一次响应的统一样子（与宿主 netResponses 的字段对齐） */
    data class Resp(
        val id: String,
        val status: Int,
        val body: String,
        val error: String? = null,
        val code: String? = null,
        val hint: String? = null,
    ) {
        val ok: Boolean get() = status in 200..299

        /** 能不能「换一家重试」（网络层失败 / 408 / 429 / 5xx） */
        val retryable: Boolean get() =
            !ok && (status == 0 || status == 408 || status == 429 || status in 500..599)
    }

    /**
     * 发一个请求。任何异常都在这里变成 status=0 的响应 —— 调用方只需判 status，
     * 不用到处 try/catch。
     */
    fun request(
        id: String,
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        timeoutMs: Long = AiConst.HTTP_TIMEOUT_MS,
    ): Resp {
        if (url.isBlank()) {
            AiLog.log("NET", "跳过 $id：接口地址为空")
            return Resp(id, 0, "", error = "接口地址为空", code = "bad_url")
        }
        return try {
            val started = System.currentTimeMillis()
            val req = NetForwarder.NetRequest(id = id, method = method, url = url, headers = headers, body = body)
            val raw = NetForwarder.execute(appContext, AiConst.PLUGIN_ID, listOf(req), timeoutMs)
            val arr = JSONArray(raw)
            val o = arr.optJSONObject(0) ?: return Resp(id, 0, "", error = "无响应")
            val resp = Resp(
                id = o.optString("id", id),
                status = o.optInt("status", 0),
                body = o.optString("body", ""),
                error = o.optString("error", "").ifEmpty { null },
                code = o.optString("code", "").ifEmpty { null },
                hint = o.optString("hint", "").ifEmpty { null },
            )
            // 记「发了什么请求、拿到什么码」——URL 已脱 query、body 只记长度不记内容
            AiLog.log(
                "NET",
                "→ $id ${method.uppercase()} ${AiLog.maskUrl(url)}" +
                    " 请求体=${body?.length ?: 0}字" +
                    " ⇒ ${resp.status}" +
                    (resp.code?.let { " code=$it" } ?: "") +
                    (resp.error?.let { " err=${AiLog.brief(it, 40)}" } ?: "") +
                    " 回包=${resp.body.length}字 ${System.currentTimeMillis() - started}ms"
            )
            resp
        } catch (e: Throwable) {
            AiLog.log("NET", "✗ $id ${method.uppercase()} ${AiLog.maskUrl(url)} 异常: ${AiLog.brief(e.message ?: e.javaClass.simpleName, 60)}")
            Resp(id, 0, "", error = e.message ?: e.javaClass.simpleName, code = "exception")
        }
    }

    /**
     * POST 一个 JSON 体并解析成 [JSONObject]。
     * @return null = 请求失败或响应不是 JSON（原因写进 [outError]）
     */
    fun postJson(
        id: String,
        url: String,
        headers: Map<String, String>,
        payload: JSONObject,
        timeoutMs: Long = AiConst.HTTP_TIMEOUT_MS,
    ): JSONObject? {
        val r = request(id, "POST", url, headers, payload.toString(), timeoutMs)
        if (r.status != 200) return null
        return runCatching { JSONObject(r.body) }.getOrNull()
    }

    /**
     * 失败原因的说人话版本。
     *
     * 【为什么不用 resp.error 直出】宿主给的 error 是给开发者看的（"timeout"、
     * "connect failed"）。用户看到这串英文不知该做什么。而网络类问题就那几种，
     * 能说清「该查什么」比说清「发生了什么」有用得多。
     */
    fun describe(r: Resp): String = buildString {
        if (r.code == "net_disabled_plugin") {
            append("AI 助手的「允许联网」开关没开。")
            append("\n路径：插件列表 → AI 助手 → 允许联网开关打开。")
            return@buildString
        }
        if (r.code == "net_disabled_global") {
            append("输入法的插件联网总开关没开。")
            append("\n路径：设置 → 插件 → 插件联网 → 打开总开关。")
            return@buildString
        }
        if (r.code == "quota") {
            append("一分钟内请求太频繁，宿主拦下了这一个。等半分钟再试。")
            return@buildString
        }
        val low = (r.error ?: "").lowercase()
        when {
            r.status != 0 -> append("服务端返回 ${r.status}。")
                .append(if (r.body.isNotBlank()) "\n" + r.body.take(300) else "")
            low.contains("timeout") -> append("请求超时。模型响应慢或网络不稳，稍后再试。")
            low.contains("unknownhost") || low.contains("nodename nor servname") ->
                append("域名解析失败。检查网络是否连通、接口地址的域名有没有拼错。")
            low.contains("connection refused") ->
                append("对端拒绝连接。端口可能不对，或服务没在这个地址上监听。" +
                    "自建服务（如 Ollama）请确认地址与端口。")
            low.contains("ssl") || low.contains("certificate") || low.contains("tls") ->
                append("TLS/证书握手失败。可能是接口地址 http/https 不匹配，或中间有设备拦截。")
            else -> append("网络请求失败：").append(r.error ?: "未知原因")
        }
    }.toString()
}
