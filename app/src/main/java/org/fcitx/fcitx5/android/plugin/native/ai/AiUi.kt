/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai
import org.json.JSONArray
import org.json.JSONObject
/**
 * 面板 UI 树的构造原语 + 纯函数工具（文本清洗 / 价格 / 关键词）。
 *
 * ## UI 树只有三种节点
 *
 * 宿主 PluginPanelRenderer 认的就三种 node：`label` / `grid` / `tabs`（见
 * PluginPanelRenderer.kt）。别的一律不认——多写一个字段只会变成脏数据。
 * `cols` 铗 1..12，缺省 6。（本插件全部用 cols=1 的单列清单）
 *
 * ## 与脚本版的字面一致
 *
 * 这里的 stripMarkdown / stripWrap / looksLikeThinking / preview 与 plugin.js
 * 同名函数**逐条正则对齐**。它们是输出清洗的最后一关，改一条就会改变
 * 「用户看到什么」——旧的手感就变了。
 */
internal object AiUi {
    // ===== UI 树原语 =====
    fun cell(text: String, commit: String = ""): JSONObject =
        JSONObject().put("text", text).put("commit", commit)
    /** 说明行（不可点）：commit 留空，点按无副作用 */
    fun note(text: String): JSONObject = cell(text, "")
    fun grid(cols: Int, cells: List<JSONObject>): JSONObject =
        JSONObject().put("type", "grid").put("cols", cols).put("cells", JSONArray(cells))
    fun grid1(cells: List<JSONObject>): JSONObject = grid(1, cells)
    fun label(text: String, size: Int = 14): JSONObject =
        JSONObject().put("type", "label").put("text", text).put("size", size)
    fun tabs(tabs: List<Pair<String, JSONObject>>): JSONObject {
        val arr = JSONArray()
        for ((l, b) in tabs) arr.put(JSONObject().put("label", l).put("body", b))
        return JSONObject().put("type", "tabs").put("tabs", arr)
    }
    // ===== 错误屏 =====
    fun err(msg: String): JSONObject = grid1(
        listOf(cell("❌ $msg"), cell("← 关闭面板重开可返回功能列表"))
    )
    /** 带预览的错误屏：内容拿到了但不能自动写进输入框（如被 max_tokens 截断） */
    fun errWithPreview(msg: String, previewText: String, label: String?): JSONObject = grid1(
        listOf(
            cell("❌ $msg"),
            cell("—— ${label ?: "内容预览"}（不可自动写入）——"),
            cell(previewText.take(800)),
            cell("← 关闭面板重开可返回功能列表"),
        )
    )
    // ===== 写设置的 commit 快捷方式 =====
    fun setOne(key: String, value: String): String = AiContext.settingsCommit(key to value)
    fun setMany(vararg pairs: Pair<String, String>): String = AiContext.settingsCommit(*pairs)
    // ===== 文本工具 =====
    /** 取前 n 字（空白归一），超长加省略号。首屏格子文案用它。 */
    fun preview(s: String?, n: Int): String {
        val t = (s ?: "").replace(Regex("\\s+"), " ")
        return if (t.length > n) t.take(n) + "…" else t
    }
    /**
     * 剥掉 Markdown 标记（mdSyntax=关 时走这里）。
     * 上屏目标多是聊天框/搜索框，**加粗**、### 标题、- 列表符号都是噪音。
     * 与脚本版 stripMarkdown 逐条正则对齐；改一条 = 改输出。
     */
    fun stripMarkdown(text: String): String {
        var t = text
        if (t.isEmpty()) return t
        t = Regex("```[a-zA-Z0-9_+-]*\\s*\\n?([\\s\\S]*?)```").replace(t) { m ->
            m.groupValues[1].replace(Regex("\\n+$"), "")
        }
        t = Regex("`([^`\\n]+)`").replace(t, "\$1")
        t = Regex("\\*\\*([^*\\n]+)\\*\\*").replace(t, "\$1")
        t = Regex("__([^_\\n]+)__").replace(t, "\$1")
        t = Regex("(^|[\\s(])\\*([^*\\n]+)\\*(?=[\\s).,，。！？]|$)").replace(t, "\$1\$2")
        t = Regex("^\\s{0,3}#{1,6}\\s+", RegexOption.MULTILINE).replace(t, "")
        t = Regex("^(\\s*)[-*+]\\s+", RegexOption.MULTILINE).replace(t, "\$1· ")
        t = Regex("^\\s{0,3}>\\s?", RegexOption.MULTILINE).replace(t, "")
        t = Regex("^\\s{0,3}([-*_])\\1{2,}\\s*$", RegexOption.MULTILINE).replace(t, "")
        t = Regex("\\[([^\\]\\n]+)\\]\\(([^)\\n]+)\\)").replace(t, "\$1")
        t = Regex("\\n{3,}").replace(t, "\\n\\n")
        return t.trim()
    }
    /**
     * 清掉模型爱加的包装：markdown 代码块、「以下是…：」开场、结尾客套句。
     * 只剥壳，不删正文。
     */
    fun stripWrap(text: String): String {
        var t = text.trim()
        Regex("```[a-zA-Z]*\\s*\\n([\\s\\S]*?)\\n?```").find(t)?.let { t = it.groupValues[1].trim() }
        t = Regex("^`+|`+$").replace(t, "").trim()
        t = Regex("^```[a-zA-Z]*\\s*$", RegexOption.MULTILINE).replace(t, "").trim()
        t = Regex("^(好的[，,。]?\\s*)?(以下是|下面是|这就为你)[^\\n]{0,20}[：:]\\s*\\n?").replace(t, "").trim()
        t = Regex(
            "[。！!]?\\s*(希望(对你|这|我的回答)?有(所)?帮助[！!。]?|以上[，,]?\\s*希望[^\\n]*|如需(更多|进一步)[^\\n]{0,30})\\s*$"
        ).replace(t, "").trim()
        return t
    }
    /** 这段 content 是不是「思维链而非答案」 */
    fun looksLikeThinking(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (Regex("^(thinking|thought|analyze|analysis|reasoning|思考|分析|推理)", RegexOption.IGNORE_CASE)
                .containsMatchIn(t)
        ) return true
        if (Regex("\\b(analyze|formulate|determine|identify|output)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(t) &&
            Regex("^\\s*\\d+[.、)）]", RegexOption.MULTILINE).containsMatchIn(t)
        ) return true
        return false
    }
    // ===== 价格 =====
    /** 单价（元/百万 token）。留空或非法 → null（不报价，绝不编价格） */
    fun priceOf(cfg: AiSettings, out: Boolean): Double? {
        val raw = (if (out) cfg["aiPriceOut"] else cfg["aiPriceIn"]).trim()
        val v = raw.toDoubleOrNull() ?: return null
        return if (v < 0) null else v
    }
    /** 金额格式化：<=0 给「≈ ¥0」，小于一分四位小数，否则按量级取位 */
    fun formatCost(cost: Double?): String {
        if (cost == null) return ""
        if (cost <= 0) return "≈ ¥0"
        if (cost < 0.01) return "≈ ¥" + "%.4f".format(cost)
        if (cost < 1) return "≈ ¥" + "%.3f".format(cost)
        return "≈ ¥" + "%.2f".format(cost)
    }
    /** 费用估算（单价 × token / 1e6）；两项单价都没填 → null */
    fun costOf(cfg: AiSettings, prompt: Int, completion: Int): Double? {
        val pin = priceOf(cfg, false)
        val pout = priceOf(cfg, true)
        if (pin == null && pout == null) return null
        var cost = 0.0
        if (pin != null) cost += prompt * pin / 1e6
        if (pout != null) cost += completion * pout / 1e6
        return cost
    }
    // ===== 历史留存条数轮换 =====
    /** 0→20→50→100→200→500→0（面板不能弹选择框，只能轮换） */
    fun nextHistoryLimit(cur: String): String {
        val order = listOf("0", "20", "50", "100", "200", "500")
        val i = order.indexOf(cur.ifEmpty { "100" })
        return order[((if (i < 0) 2 else i) + 1) % order.size]
    }
    // ===== 端点来源 / 模型不匹配检测 =====
    /** 端点来源：'custom-url' | 内置商名 | 'missing' */
    fun aiEndpointSource(cfg: AiSettings): String {
        if (cfg["aiUrl"].trim().isNotEmpty()) return "custom-url"
        val p = cfg["aiProvider"].ifEmpty { "deepseek" }
        if (p in setOf("custom", "ollama", "claude", "gemini")) return "missing"
        return p
    }
    private val MODEL_PREFIX: Map<String, Regex> = mapOf(
        "deepseek" to Regex("^deepseek", RegexOption.IGNORE_CASE),
        "zhipu" to Regex("^glm", RegexOption.IGNORE_CASE),
        "doubao" to Regex("^(doubao|ep-)", RegexOption.IGNORE_CASE),
        "moonshot" to Regex("^(kimi|moonshot)", RegexOption.IGNORE_CASE),
        "openai" to Regex("^(gpt-|o1|o3|o4|chatgpt)", RegexOption.IGNORE_CASE),
        "claude" to Regex("^claude", RegexOption.IGNORE_CASE),
        "gemini" to Regex("^(gemini|models/gemini)", RegexOption.IGNORE_CASE),
        "grok" to Regex("^grok", RegexOption.IGNORE_CASE),
        "mistral" to Regex("^(mistral|codestral|pixtral|ministral|open-mistral|open-mixtral)", RegexOption.IGNORE_CASE),
        "groq" to Regex("^(llama|mixtral|gemma|qwen|deepseek|whisper)", RegexOption.IGNORE_CASE),
    )
    private val AGGREGATORS = setOf("openrouter", "together", "groq", "ollama", "custom")
    /**
     * 模型名与所选提供商是不是明显不匹配（provider=zhipu 但模型名 deepseek-chat）。
     * 首屏只在这种「肯定 404」的情况下才多占一行。
     */
    fun modelMismatch(cfg: AiSettings): String? {
        val m = cfg["aiModel"].trim()
        val prov = cfg["aiProvider"].ifEmpty { "deepseek" }
        if (m.isEmpty()) return null
        val own = MODEL_PREFIX[prov]
        if (own == null || own.containsMatchIn(m)) return null
        if (prov in AGGREGATORS) return null
        for ((k, re) in MODEL_PREFIX) {
            if (k == prov || k in AGGREGATORS) continue
            if (re.containsMatchIn(m)) {
                val suggest = PROVIDER_DEFAULT_MODEL[prov].orEmpty()
                val extra = if (prov == "claude" || prov == "gemini")
                    "注意：${PROVIDER_LABEL[prov]} 原生协议不是 OpenAI 兼容，还需填兼容网关地址。" else ""
                return "当前提供商是「$prov」，但模型名「$m」属于「$k」。" +
                    (if (suggest.isNotEmpty()) "建议改成「$suggest」。" else "请填该商自己的模型名。") +
                    extra + "路径：插件列表 → AI 助手 → 插件设置"
            }
        }
        return null
    }
    /** 关键词/命令强制覆写联网开关（返回副本，不改用户真实设置） */
    fun withSearchOverride(cfg: AiSettings, force: Boolean): AiSettings =
        cfg.override(mapOf("useSearch" to if (force) "true" else "false"))
    // ===== 时间显示 =====
    /** 历史列表用的短时间：M-d HH:mm */
    fun shortTime(ts: Long): String {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ts }
        val p = { n: Int -> if (n < 10) "0$n" else "$n" }
        return "${c.get(java.util.Calendar.MONTH) + 1}-${c.get(java.util.Calendar.DAY_OF_MONTH)} " +
            "${p(c.get(java.util.Calendar.HOUR_OF_DAY))}:${p(c.get(java.util.Calendar.MINUTE))}"
    }
    /** 历史详情用的长时间：yyyy-M-d HH:mm */
    fun longTime(ts: Long): String {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ts }
        val p = { n: Int -> if (n < 10) "0$n" else "$n" }
        return "${c.get(java.util.Calendar.YEAR)}-${c.get(java.util.Calendar.MONTH) + 1}-" +
            "${c.get(java.util.Calendar.DAY_OF_MONTH)} " +
            "${p(c.get(java.util.Calendar.HOUR_OF_DAY))}:${p(c.get(java.util.Calendar.MINUTE))}"
    }
}
