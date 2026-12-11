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
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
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
                Result.Fail("HTTP $code ${brief(body)}".trim())
            } else {
                val body = conn.inputStream.bufferedReader().use { r ->
                    val sb = StringBuilder()
                    val buf = CharArray(8192)
                    while (true) {
                        val n = r.read(buf)
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                        if (sb.length > MAX_BODY_BYTES) return Result.Fail("响应过大")
                    }
                    sb.toString()
                }
                parse(body, src)
            }
        } catch (e: Exception) {
            Result.Fail(e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    /** 把响应 JSON 按声明解析成选项列表 */
    private fun parse(body: String, src: PluginOptionSource): Result {
        val root = runCatching { JSONObject(body) }.getOrNull()
        val arr: JSONArray = when {
            src.list.isEmpty() -> runCatching { JSONArray(body) }.getOrNull()
                ?: return Result.Fail("响应不是 JSON 数组")
            else -> root?.optJSONArray(src.list) ?: return Result.Fail("响应里没有 ${src.list}")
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
        if (uniq.isEmpty()) return Result.Fail("列表为空")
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
        val fromJson = runCatching {
            JSONObject(body).optString("error").takeIf { it.isNotEmpty() }
        }.getOrNull()
        return (fromJson ?: body).replace(Regex("\\s+"), " ").trim().take(120)
    }
}