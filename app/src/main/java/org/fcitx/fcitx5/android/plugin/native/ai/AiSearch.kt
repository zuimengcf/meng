/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 搜索层：12 家搜索提供商的请求构造、响应解析、正文抽取。
 *
 * ## 为什么每家都要单独写
 *
 * 这几家的差异是三处同时不同，不是「换个地址」能通用的：
 *   ① 认证：Bearer / x-api-key / X-Subscription-Token / api_key 放 body
 *   ② 入参：query+max_results / q+count / urls 数组 / query+numResults
 *   ③ 响应：results[] / web.results[] / organic[] / data.web[] / webPages.value[]
 * 少对任何一处，用户切过去就是「静默 0 条」。
 *
 * ## 为什么解析要返回「为什么空」
 *
 * 三种完全不同的失败以前被归为一类：
 *   ① 对端确实没搜到（该少给参考）
 *   ② 响应体被截断，内容是残缺 JSON（解析必然失败）
 *   ③ 各家字段结构变了
 * 一律当「命中 0 条」，AI 拿不到任何检索信息只能拿旧知识硬答。
 * 所以结果带 reason：调用方能知道到底错在哪。
 */
internal object AiSearch {

    /** 一条搜索结果 */
    data class Item(val title: String, val url: String, val snippet: String)

    /** 搜索结果：除了文本还告诉调用方为什么不空/为什么空 */
    data class Result(val items: List<Item>, val reason: String = "") {
        val ok: Boolean get() = items.isNotEmpty()
        /** 拼成给模型看的上下文（带编号，便于按引用标注） */
        fun contextText(): String = items.mapIndexed { i, it ->
            val head = it.title.ifBlank { it.url }
            val tail = it.url.takeIf { u -> u.isNotBlank() && u != head }?.let { "\n$it" } ?: ""
            "[${i + 1}] $head$tail\n${it.snippet}"
        }.joinToString("\n\n")
    }

    // ---------- 单家端点 ----------

    /** 该家必须填密钥吗（界面上要标出来） */
    fun needsKey(provider: String): Boolean = provider in SEARCH_NEEDS_KEY

    /** 搜索池条目 */
    data class PoolEntry(val provider: String, val url: String, val key: String, val name: String)

    /**
     * 解析搜索池。两种格式都认：
     *   - 新：宿主 profiles 序列化的 JSON `{"active":"0","items":[{"provider":..,"url":..,"key":..}]}`
     *   - 旧：每行 `提供商|地址|密钥`（1.13 早期版本存下的值）
     * JSON 坏了就当没配池—— 退回单选提供商，不能让整条链挂掉。
     */
    fun parsePool(cfg: AiSettings): List<PoolEntry> {
        val raw = cfg["searchPool"]
        if (raw.isBlank()) return emptyList()
        val t = raw.trim()
        if (t.startsWith("{")) {
            val d = runCatching { JSONObject(t) }.getOrNull() ?: return emptyList()
            val arr = d.optJSONArray("items") ?: d.optJSONArray("slots") ?: return emptyList()
            val out = ArrayList<PoolEntry>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val p = it.optString("provider", "").trim()
                if (p.isEmpty() || p == "none" || !SEARCH_LABEL.containsKey(p)) continue
                out.add(PoolEntry(p, it.optString("url", "").trim(), it.optString("key", "").trim(), it.optString("name", "").trim()))
            }
            return out
        }
        val out = ArrayList<PoolEntry>()
        for (line in t.split("\n")) {
            val s = line.trim()
            if (s.isEmpty() || s.startsWith("#")) continue
            val seg = s.split("|")
            val p = seg.getOrNull(0).orEmpty().trim()
            if (p.isEmpty() || p == "none" || !SEARCH_LABEL.containsKey(p)) continue
            out.add(PoolEntry(p, seg.getOrNull(1).orEmpty().trim(), seg.getOrNull(2).orEmpty().trim(), ""))
        }
        return out
    }

    /** 池条目覆盖到一份配置副本上（不动原 settings） */
    fun withPool(cfg: AiSettings, e: PoolEntry): AiSettings {
        val raw = LinkedHashMap<String, String>()
        // 通过公开 API 拿不到 raw map，只能重新拼：用索引器写不进去，
        // 所以这里用一个包装：把 provider/url/key 三项换掉的 AiSettings。
        // 实现上借 AiSettings 的构造器（同包内可见的 internal 方法 loadFrom）。
        return cfg.override(
            mapOf(
                "searchProvider" to e.provider,
                "searchUrl" to e.url.ifEmpty { cfg["searchUrl"] },
                "searchKey" to e.key.ifEmpty { cfg["searchKey"] },
            )
        )
    }

    // ---------- 构造请求 ----------

    /** 一个待发的搜索请求 */
    data class Req(val id: String, val method: String, val url: String, val headers: Map<String, String>, val body: String?)

    /**
     * 构造搜索请求。返回 null 表示这家缺 E配置（如 Tavily 没填密钥），
     * 调用方据此报「缺密钥」而不是「没搜到」。
     */
    fun buildRequest(cfg: AiSettings, query: String): Req? {
        if (query.isBlank()) return null
        val p = cfg["searchProvider"].ifEmpty { "anysearch" }
        if (p == "none") return null
        val key = cfg["searchKey"].trim()
        val url = cfg["searchUrl"].trim()
        val jsonHdr = linkedMapOf("Content-Type" to "application/json")

        fun bearer(): Map<String, String> = jsonHdr.toMutableMap().also { if (key.isNotEmpty()) it["Authorization"] = "Bearer $key" }

        when (p) {
            "anysearch", "custom" -> {
                if (p == "custom" && url.isEmpty()) return null
                return Req("search", "POST", url.ifEmpty { "https://api.anysearch.com/v1/search" }, bearer(),
                    JSONObject().put("query", query).put("max_results", AiConst.SEARCH_MAX_ITEMS).put("format", "markdown").toString())
            }
            "bocha" -> return Req("search", "POST", "https://api.bochaai.com/v1/web-search", bearer(),
                JSONObject().put("query", query).put("summary", true).put("count", 5).toString())
            "zhipu" -> return Req("search", "POST", "https://open.bigmodel.cn/api/paas/v4/web_search", bearer(),
                JSONObject().put("search_query", query).put("search_engine", "search_std").put("count", 5).toString())
            "metaso" -> return Req("search", "POST", "https://metaso.cn/api/v1/search", bearer(),
                JSONObject().put("q", query).put("scope", "webpage").put("size", 5).put("includeSummary", false).toString())
            "deepseek" -> return Req("search", "POST", "https://api.deepseek.com/v1/tools/search", bearer(),
                JSONObject().put("query", query).put("count", 5).put("need_content", false).toString())
            "searxng" -> {
                if (url.isEmpty()) return null
                val q = URLEncoder.encode(query, "UTF-8")
                return Req("search", "GET", url.trimEnd('/') + "/search?q=$q&format=json", emptyMap(), null)
            }
            "tavily" -> {
                if (key.isEmpty()) return null
                val u = url.ifEmpty { "https://api.tavily.com/search" }
                return Req("search", "POST", u, jsonHdr,
                    JSONObject().put("api_key", key)
                        .put("query", if (query.length < 5) query.padEnd(5, ' ') else query)
                        .put("max_results", AiConst.SEARCH_MAX_ITEMS)
                        .put("search_depth", "basic").put("include_answer", false).put("include_raw_content", false).toString())
            }
            "brave" -> {
                if (key.isEmpty()) return null
                val u = url.ifEmpty { "https://api.search.brave.com/res/v1/web/search" }
                val sep = if (u.contains("?")) "&" else "?"
                return Req("search", "GET",
                    u + sep + "q=" + URLEncoder.encode(query, "UTF-8") + "&count=" + AiConst.SEARCH_MAX_ITEMS + "&text_decorations=false",
                    mapOf("Accept" to "application/json", "X-Subscription-Token" to key), null)
            }
            "serper" -> {
                if (key.isEmpty()) return null
                val u = url.ifEmpty { "https://google.serper.dev/search" }
                return Req("search", "POST", u, mapOf("X-API-KEY" to key, "Content-Type" to "application/json"),
                    JSONObject().put("q", query).put("num", AiConst.SEARCH_MAX_ITEMS).toString())
            }
            "exa" -> {
                if (key.isEmpty()) return null
                val u = url.ifEmpty { "https://api.exa.ai/search" }
                return Req("search", "POST", u, mapOf("x-api-key" to key, "Content-Type" to "application/json"),
                    JSONObject().put("query", query).put("type", "auto").put("numResults", AiConst.SEARCH_MAX_ITEMS)
                        .put("contents", JSONObject().put("text", true).put("highlights", true)).toString())
            }
            "firecrawl" -> {
                if (key.isEmpty()) return null
                val u = url.ifEmpty { "https://api.firecrawl.dev/v1/search" }
                return Req("search", "POST", u, bearer(),
                    JSONObject().put("query", query).put("sources", JSONArray().put("web")).put("limit", AiConst.SEARCH_MAX_ITEMS).toString())
            }
            "jina" -> {
                val u = url.ifEmpty { "https://s.jina.ai" }.trimEnd('/')
                val h = LinkedHashMap<String, String>()
                h["Accept"] = "text/plain"
                if (key.isNotEmpty()) h["Authorization"] = "Bearer $key"
                return Req("search", "GET", u + "/" + URLEncoder.encode(query, "UTF-8"), h, null)
            }
        }
        return null
    }

    // ---------- 解析响应 ----------

    /** 常见业务错误（HTTP 200 + 自定义字段表示失败）的识别人话 */
    private fun bizError(provider: String, d: JSONObject): String {
        d.optJSONObject("error")?.let { e ->
            val m = e.optString("message", "").ifEmpty { e.optString("msg", "") }.ifEmpty { e.optString("code", "") }
            if (m.isNotEmpty()) return m
        }
        val code = d.optString("code", "").ifEmpty { d.optString("errCode", "") }
        if (code.isNotEmpty() && code != "0" && code != "200") {
            val m = d.optString("message", "").ifEmpty { d.optString("errMsg", "") }.ifEmpty { d.optString("msg", "") }
            if (m.isNotEmpty()) return m
        }
        d.optString("message", "").takeIf { it.isNotBlank() && provider == "bocha" }?.let {
            if (it.contains("Invalid", true) || it.contains("error", true)) return it
        }
        return ""
    }

    private fun str(o: JSONObject?, vararg keys: String): String {
        if (o == null) return ""
        for (k in keys) {
            val v = o.optString(k, "")
            if (v.isNotBlank()) return v.trim()
        }
        return ""
    }

    private fun clip(s: String): String {
        val t = s.replace(Regex("\\s+"), " ").trim()
        return if (t.length <= AiConst.SEARCH_SNIPPET_KEEP) t else t.take(AiConst.SEARCH_SNIPPET_KEEP) + "…"
    }

    /**
     * 解析搜索响应。
     * @return 结果（items 可能为空，reason 说明为什么）
     */
    fun parse(cfg: AiSettings, body: String): Result {
        if (body.isBlank()) return Result(emptyList(), "empty-body")
        val p = cfg["searchProvider"].ifEmpty { "anysearch" }

        // Jina 是唯一一家直接吐 Markdown 纯文本的
        if (p == "jina") {
            val raw = body.replace("\r\n", "\n")
            if (Regex("^\\s*\\w*(Error|Exception)\\s*[:：]").containsMatchIn(raw)) {
                return Result(emptyList(), "api-error:" + raw.lineSequence().first().take(80))
            }
            val lines = raw.split("\n").asSequence().map {
                it.trim().replace(Regex("^#{1,6}\\s*"), "").replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), "").trim()
            }.filter { it.length >= 3 }.take(AiConst.SEARCH_MAX_ITEMS).map {
                Item("", "", if (it.length > AiConst.SEARCH_SNIPPET_KEEP) it.take(AiConst.SEARCH_SNIPPET_KEEP) + "…" else it)
            }.toList()
            return if (lines.isEmpty()) Result(emptyList(), "no-hits") else Result(lines)
        }

        val d = runCatching { JSONObject(body) }.getOrNull() ?: return Result(emptyList(), "bad-json")
        val biz = bizError(p, d)
        if (biz.isNotEmpty()) return Result(emptyList(), "api-error:$biz")

        val items = ArrayList<Item>()
        fun stampOf(o: JSONObject?): String =
            str(o, "published_at", "published_date", "publishedDate", "publish_date", "datePublished", "date", "page_age")

        fun push(title: String, content: String, url: String, pub: String) {
            val t = title.trim()
            val c = clip(content)
            if (t.isEmpty() && c.isEmpty()) return
            val head = if (pub.isBlank()) "" else "[$pub] "
            items.add(Item(head + t, url.trim(), c))
        }

        val arr: JSONArray? = when (p) {
            "anysearch", "custom" -> d.optJSONObject("data")?.optJSONArray("results") ?: d.optJSONArray("results")
            "bocha" -> d.optJSONObject("data")?.optJSONObject("webPages")?.optJSONArray("value")
            "zhipu" -> d.optJSONArray("search_result")
            "metaso" -> d.optJSONArray("webpages")
            "deepseek" -> d.optJSONArray("results")
            "searxng" -> d.optJSONArray("results")
            "tavily" -> d.optJSONArray("results")
            "brave" -> d.optJSONObject("web")?.optJSONArray("results")
            "serper" -> d.optJSONArray("organic")
            "exa" -> d.optJSONArray("results")
            "firecrawl" -> {
                val a = d.optJSONObject("data")?.optJSONArray("web") ?: JSONArray()
                val b = d.optJSONObject("data")?.optJSONArray("news") ?: JSONArray()
                JSONArray().also { out -> for (i in 0 until a.length()) out.put(a.opt(i)); for (i in 0 until b.length()) out.put(b.opt(i)) }
            }
            else -> d.optJSONArray("results")
        }

        if (arr != null) {
            for (i in 0 until minOf(arr.length(), AiConst.SEARCH_MAX_ITEMS)) {
                val o = arr.optJSONObject(i) ?: continue
                // 各家字段名不同；取更长的那份正文（markdown 版常是 snippet 的 2 倍）
                val content = when (p) {
                    "bocha" -> str(o, "summary", "snippet")
                    "metaso" -> str(o, "snippet", "content")
                    "deepseek" -> str(o, "summary", "snippet")
                    "tavily" -> str(o, "content", "raw_content")
                    "brave" -> str(o, "description")
                    "serper" -> str(o, "snippet")
                    "exa" -> {
                        val hlArr = o.optJSONArray("highlights")
                        val hl = if (hlArr != null) (0 until hlArr.length()).joinToString(" … ") { hlArr.optString(it, "") } else str(o, "highlights")
                        val tx = str(o, "text")
                        if (tx.length >= hl.length) tx else hl
                    }
                    "firecrawl" -> str(o, "markdown", "description")
                    else -> str(o, "content", "snippet")
                }
                val titleKeys = if (p == "bocha" || p == "metaso" || p == "deepseek") arrayOf("name", "title") else arrayOf("title")
                push(str(o, *titleKeys), content, str(o, "url", "link"), stampOf(o))
            }
        }
        if (items.isEmpty()) {
            val e = d.optJSONObject("error")
            if (e != null) {
                val em = str(e, "message", "msg")
                return Result(emptyList(), "api-error:" + em.take(80))
            }
            return Result(emptyList(), "no-hits")
        }
        return Result(items)
    }

    // ---------- 正文抽取 ----------

    /** 该家是否支持正文抽取；返回抽取端点或空串 */
    fun extractEndpoint(cfg: AiSettings): String {
        val p = cfg["searchProvider"].ifEmpty { "anysearch" }
        val url = cfg["searchUrl"].trim()
        if (p == "deepseek") {
            if (url.isNotEmpty() && Regex("/tools/search$", RegexOption.IGNORE_CASE).containsMatchIn(url.trimEnd('/'))) {
                return url.trimEnd('/').replace(Regex("/search$", RegexOption.IGNORE_CASE), "/fetch")
            }
            return "https://api.deepseek.com/v1/tools/fetch"
        }
        if (p == "tavily") {
            val u = url.ifEmpty { "https://api.tavily.com/search" }.trimEnd('/')
            if (Regex("/extract$", RegexOption.IGNORE_CASE).containsMatchIn(u)) return u
            return u.replace(Regex("/search$", RegexOption.IGNORE_CASE), "") + "/extract"
        }
        if (p != "anysearch" && p != "custom") return ""
        var base = url.ifEmpty { "https://api.anysearch.com/v1/search" }.trimEnd('/')
        if (Regex("/v1/search$", RegexOption.IGNORE_CASE).containsMatchIn(base)) {
            return base.replace(Regex("/search$", RegexOption.IGNORE_CASE), "/extract")
        }
        if (Regex("/v1$", RegexOption.IGNORE_CASE).containsMatchIn(base)) return "$base/extract"
        if (base.contains("api.tavily.com", ignoreCase = true)) {
            return base.replace(Regex("/search$", RegexOption.IGNORE_CASE), "").replace(Regex("/v1/extract$", RegexOption.IGNORE_CASE), "") + "/extract"
        }
        return "$base/v1/extract"
    }

    /**
     * 抓一页正文。
     *
     * 【三家包正文的位置不同】AnySearch 在 `d.data`，DeepSeek fetch 直接放顶层，
     * Tavily 放 `d.results[]`。只读 d.data 会把 DeepSeek 的正文读成空串，
     * 抽过了、也返回 200、就是没内容 —— 这种错最难查。
     *
     * @return 正文（带标题与链接）；抓不到返回空串
     */
    fun fetchPage(cfg: AiSettings, url: String): String {
        val ep = extractEndpoint(cfg)
        if (ep.isBlank()) return ""
        val p = cfg["searchProvider"].ifEmpty { "anysearch" }
        val key = cfg["searchKey"].trim()
        val hdr = LinkedHashMap<String, String>()
        hdr["Content-Type"] = "application/json"
        if (key.isNotEmpty()) hdr["Authorization"] = "Bearer $key"

        val payload = when (p) {
            "tavily" -> JSONObject().put("urls", JSONArray().put(url)).also { if (key.isNotEmpty()) it.put("api_key", key) }
            "deepseek" -> JSONObject().put("url", url).put("format", "markdown")
            else -> JSONObject().put("url", url)
        }
        val r = AiNet.request("extract", "POST", ep, hdr, payload.toString())
        if (r.status != 200) return ""
        val d = runCatching { JSONObject(r.body) }.getOrNull() ?: return ""

        // Tavily：{ results:[{url, raw_content, content}] }
        d.optJSONArray("results")?.let { rs ->
            val sb = StringBuilder()
            var total = 0
            for (i in 0 until rs.length()) {
                val tr = rs.optJSONObject(i) ?: continue
                var content = str(tr, "raw_content", "content")
                if (content.isEmpty()) continue
                content = content.replace(Regex("\\n{3,}"), "\n\n").trim()
                if (content.length > AiConst.EXTRACT_KEEP_CHARS) content = content.take(AiConst.EXTRACT_KEEP_CHARS) + "\n…（正文过长已截断）"
                if (total + content.length > AiConst.EXTRACT_TOTAL_CHARS) {
                    val room = AiConst.EXTRACT_TOTAL_CHARS - total
                    if (room <= 0) break
                    content = content.take(room) + "\n…（总预算已满，后续正文略）"
                }
                total += content.length
                sb.append("【正文】").append(str(tr, "url")).append("\n").append(content).append("\n\n")
            }
            return sb.toString().trim()
        }

        val data = d.optJSONObject("data").takeIf { it != null && (str(it, "content", "title").isNotEmpty()) } ?: d
        var content = str(data, "content")
        if (content.isEmpty()) return ""
        content = content.replace(Regex("\\n{3,}"), "\n\n").trim()
        if (content.length > AiConst.EXTRACT_KEEP_CHARS) content = content.take(AiConst.EXTRACT_KEEP_CHARS) + "\n…（正文过长已截断）"
        val title = str(data, "title")
        val pageUrl = str(data, "url")
        return "【正文】$title  $pageUrl\n$content"
    }

    /**
     * 从文本里揪出第一个 http(s) 链接（末尾标点吃掉：中文句子里的「https://a.com/x。」很常见）。
     */
    fun firstUrlIn(text: String): String {
        val m = Regex("https?://[^\\s<>\"'\\u3000，。；：！？（）【】「」《》]+", RegexOption.IGNORE_CASE).find(text) ?: return ""
        return m.value.trimEnd('。', '，', '、', '；', '：', '！', '？', ',', '.', ';', ':', '!', '?', ')', ']', '）', '】', '」', '》')
    }

    /** 从搜索结果里挑要抓正文的 URL（跳过图片/压缩包等二进制） */
    fun extractTargets(items: List<Item>): List<String> {
        val out = ArrayList<String>()
        for (it in items) {
            val u = it.url
            if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) continue
            if (Regex("\\.(png|jpe?g|gif|webp|svg|zip|rar|7z|mp[34]|avi|mov|pdf)(\\?|#|$)", RegexOption.IGNORE_CASE).containsMatchIn(u)) continue
            if (!out.contains(u)) out.add(u)
            if (out.size >= 1) break
        }
        return out
    }
}
