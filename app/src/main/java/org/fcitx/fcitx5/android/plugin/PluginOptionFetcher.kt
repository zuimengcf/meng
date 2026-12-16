/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 动态选项拉取器：把 manifest 里 optionsFrom 描述的请求发出去，解析成可点的列表。
 *
 * 【为什么这是宿主能力而不是插件能力】
 * 设置页是宿主画的，选项也在宿主的对话框里选。插件脚本跑在设置页之外（settings 型
 * 插件根本没有 renderPanel），没法参与这个对话框。所以「拉选项列表」这件事只能由
 * 宿主做——但**拉什么、怎么解析**仍由插件在 manifest 里声明，宿主不理解业务。
 *
 * 【安全边界】
 * - 只发 GET，不接受别的动词（设置页拉列表没有写操作的理由）；
 * - 只读 JSON 文本，不执行任何脚本；
 * - 超时由 manifest 声明（1~60s，解析时已夹取）；
 * - 失败一律降级成「可手填」，绝不把用户卡死在设置页里。
 */
object PluginOptionFetcher {

    /** 单次响应体上限：音色表通常几十 KB，100KB 已极宽松 */
    private const val MAX_BODY_BYTES = 100 * 1024

    /** 一个可选项：[value] 存进设置，[label] 给人看 */
    data class Option(val value: String, val label: String)

    /** 拉取结果：成功给列表，失败给可读原因（调用方会退回手填） */
    sealed interface Result {
        data class Ok(val options: List<Option>) : Result
        data class Fail(val reason: String) : Result
    }

    /**
     * 执行拉取。
     *
     * [resolve] 把 `{设置键}` 占位换成该设置当前的值——音色列表要跟着「引擎代码」
     * 走，token 头要跟着「访问 token」走，都靠这一步。
     *
     * ⚠️ 阻塞调用，必须放在后台线程（设置页用 Thread + 主线程回投）。
     */
    fun fetch(src: PluginOptionSource, resolve: (String) -> String): Result {
        val url = substitute(src.url, resolve)
        if (url.isBlank()) return Result.Fail("地址为空")
        // 【联网权限】这是「因插件而产生的请求」（插件设置项声明的动态选项拉取）。
        // 虽然请求由宿主发出、URL 也写在 manifest 里，但访问的地址、鉴权头都来自
        // 插件声明——它是插件能力的延伸，必须过插件联网的两道开关。
        // 未授权时返回可读的失败原因，设置页会把这句话直接显示给用户。
        val appCtx = org.fcitx.fcitx5.android.utils.appContext
        if (!NetForwarder.authorizeHostRequest(appCtx, src.pluginId)) {
            runCatching {
                NetForwarder.recordHostRequestRejected(src.pluginId, url, "net disabled for plugin")
            }
            return Result.Fail(NetForwarder.hintOf("net_disabled_plugin"))
        }
        var conn: HttpURLConnection? = null
        val started = System.nanoTime()
        return try {
            conn = (NetProxySettings.open(appCtx, src.pluginId, url) as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = src.timeoutMs.toInt()
                readTimeout = src.timeoutMs.toInt()
                setRequestProperty("Accept", "application/json")
                src.headers.forEach { (k, v) ->
                    val hv = substitute(v, resolve)
                    // 空值不发：没填 token 就不该带一个空的鉴权头
                    if (hv.isNotEmpty()) setRequestProperty(k, hv)
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val body = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }
                }.getOrNull().orEmpty()
                NetForwarder.recordHostRequest(
                    src.pluginId, url, "GET", code, 0, 0, started, "HTTP $code"
                )
                Result.Fail("HTTP $code ${brief(body)}".trim())
            } else {
                val body = conn.inputStream.bufferedReader().use { r ->
                    val sb = StringBuilder()
                    val buf = CharArray(8192)
                    var cut = false
                    while (true) {
                        val n = r.read(buf)
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                        if (sb.length > MAX_BODY_BYTES) { cut = true; break }
                    }
                    if (cut) null else sb.toString()
                } ?: run {
                    NetForwarder.recordHostRequest(
                        src.pluginId, url, "GET", code, 0, MAX_BODY_BYTES.toLong(), started, "响应过大"
                    )
                    return Result.Fail("响应过大")
                }
                NetForwarder.recordHostRequest(
                    src.pluginId, url, "GET", code, 0, body.length.toLong(), started, null
                )
                parse(body, src)
            }
        } catch (e: Exception) {
            runCatching {
                NetForwarder.recordHostRequest(
                    src.pluginId, url, "GET", 0, 0, 0, started, e.message?.take(120)
                )
            }
            Result.Fail(e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    /** 把响应 JSON 按声明解析成选项列表 */
    private fun parse(body: String, src: PluginOptionSource): Result {
        val root = runCatching { JSONObject(body) }.getOrNull()
        // 【200 也可能是失败】mtts 这类服务对「引擎不存在」这类逻辑错误照样回 200，
        // 错误信息放在 body 的 error 字段里：
        //   {"error":"引擎 gtts 不存在","available":["microsoft",...]}
        // 不先看 error 的话，下面会报「响应里没有 voices」——用户完全看不懂，
        // 而这句 error 已经把该改什么写清楚了。
        if (root != null && root.has("error")) {
            return Result.Fail(brief(body))
        }
        val arr: JSONArray = when {
            src.list.isEmpty() -> runCatching { JSONArray(body) }.getOrNull()
                ?: return Result.Fail("响应不是 JSON 数组")
            else -> root?.optJSONArray(src.list)
                ?: return Result.Fail("响应里没有 ${src.list}（${brief(body)}）".trim())
        }
        val out = ArrayList<Option>(arr.length())
        for (i in 0 until arr.length()) {
            // 字符串项：值就是它自己
            val asStr = arr.optString(i, "")
            if (asStr.isNotEmpty() && (arr.optJSONObject(i) == null)) {
                out.add(Option(asStr, asStr))
                continue
            }
            val o = arr.optJSONObject(i) ?: continue
            val value = if (src.valueField.isEmpty()) o.toString()
            else o.optString(src.valueField, "")
            if (value.isEmpty()) continue
            val label = when {
                src.labelField.isNotEmpty() && o.optString(src.labelField, "").isNotEmpty() ->
                    o.optString(src.labelField, "")
                src.labelFallbackField.isNotEmpty() &&
                    o.optString(src.labelFallbackField, "").isNotEmpty() ->
                    o.optString(src.labelFallbackField, "")
                else -> value
            }
            // 显示文字里带上值本身：同名不同 id 的发音人（各语言都有 Xiaoxiao）才分得清
            out.add(Option(value, if (label == value) label else "$label（$value）"))
        }
        // 去重（同 value 只留第一条）：上游列表偶尔有重复 id
        val seen = HashSet<String>()
        val uniq = out.filter { seen.add(it.value) }
        if (uniq.isEmpty()) {
            // 空列表也可能是「服务端有话要说」：sherpa 没装模型时回
            //   {"engine":"sherpa","count":0,"voices":[],"hint":"先到 设置 → Sherpa 模型下载 装一个"}
            // 只说「列表为空」等于把唯一的指引扔了。
            val hint = root?.optString("hint").orEmpty()
            return Result.Fail(
                if (hint.isNotBlank()) "列表为空 —— $hint" else "列表为空"
            )
        }
        return Result.Ok(uniq)
    }

    /** `{key}` → 该设置当前值；未知键原样保留（可能是 URL 里的正常花括号以外内容） */
    private fun substitute(tpl: String, resolve: (String) -> String): String {
        if (!tpl.contains('{')) return tpl
        val sb = StringBuilder()
        var i = 0
        while (i < tpl.length) {
            val c = tpl[i]
            if (c == '{') {
                val close = tpl.indexOf('}', i + 1)
                if (close > i + 1) {
                    val key = tpl.substring(i + 1, close)
                    // 只替换「像设置键」的占位（字母数字下划线），避免误伤 JSON 片段
                    if (key.matches(Regex("^[A-Za-z_][A-Za-z0-9_]*$"))) {
                        sb.append(resolve(key))
                        i = close + 1
                        continue
                    }
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    /** 错误体摘要：压成一行、截断 */
    private fun brief(body: String): String {
        if (body.isBlank()) return ""
        // 【hint 必须一起显示】mtts 这类服务的错误响应是两个字段：
        //   {"error":"未授权：缺少或错误的令牌",
        //    "hint":"请求头填 X-Auth-Token: <令牌>…；令牌见 App 设置 → HTTP 网关"}
        // 只取 error 的话用户只看到「未授权」，不知道去哪儿拿令牌——
        // 提示的价值全在 hint 里，丢掉它等于让用户卡在一个没有出口的对话框。
        val o = runCatching { JSONObject(body) }.getOrNull()
        if (o != null) {
            val err = o.optString("error")
            val hint = o.optString("hint")
            val msg = when {
                err.isNotEmpty() && hint.isNotEmpty() -> "$err —— $hint"
                err.isNotEmpty() -> err
                hint.isNotEmpty() -> hint
                else -> ""
            }
            if (msg.isNotEmpty()) return msg.replace(Regex("\\s+"), " ").trim().take(300)
        }
        return body.replace(Regex("\\s+"), " ").trim().take(160)
    }
}