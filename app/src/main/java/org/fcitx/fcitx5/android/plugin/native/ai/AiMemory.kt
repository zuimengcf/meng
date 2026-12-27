/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 记忆系统：会话记忆（session.json）+ 长期事实记忆（memory.json）+ 压缩。
 *
 * ## 为什么需要这层
 *
 * 旧版（脚本版 / 原生首版）每次面板重开，[AiAgent.run] 的 `msgs` 都是空的——
 * 模型不记得上一轮说过什么。用户问「帮我写首诗」，得到回答，关掉面板，
 * 再问「改得再伤感一点」，模型不知道「哪首诗」。
 *
 * 本层补两件事：
 *
 * ① **会话记忆**（[session]）：同一功能（对话/词典/回复/润色）跨面板重开保留上下文。
 *    存在插件目录 session.json，每功能一条。用户问完关面板再开，模型仍记得。
 *
 * ② **长期事实记忆**（[facts]）：从对话问答里沉淀「用户偏好 / 事实」，
 *    注入 system 提示词。用户说「我喜欢日文歌」下次问相关话题时模型直接知道。
 *
 * ## 压缩策略（记忆的核心难点）
 *
 * 会话消息无限堆积会烧光上下文预算。策略是「**折叠最旧的，保留最近的**」：
 *
 * - 每条会话最多存 [SESSION_MAX_MSGS] 条原始消息；
 * - 超出时，把最旧的 [SESSION_COMPRESS_AT] 条**压缩成一条摘要**（[compressToSummary]）；
 * - 摘要优先用**模型自己总结**（能保语义），模型不可用时退化为「首句 + 字数」的
 *   纯文本截断——绝不粗暴丢弃，也绝不让一次提问烧掉全部预算。
 *
 * ## 为什么用两个文件而不是塞进 store.json
 *
 * store.json 是**用户可查看的历史**（Q&A 存档，历史页逐条展示），语义是「存档」。
 * session.json / memory.json 是**模型上下文的内部状态**，用户不需要逐条翻。
 * 分开后：清历史（histClear）只清存档，不清模型记忆——两者是不同用途。
 */
internal object AiMemory {

    /** 会话文件（与 store.json 同目录：files/plugins/ai-assistant/） */
    private fun sessionFile(): File = File(AiContext.pluginDir(), "session.json")
    private fun memoryFile(): File = File(AiContext.pluginDir(), "memory.json")

    // ===== 会话记忆 =====

    /** 每条会话最多保留的原始消息条数（超出即压缩）。 */
    private const val SESSION_MAX_MSGS = 16
    /** 压缩时折叠的旧消息条数（保留 SESSION_MAX_MSGS - 这个数 条新消息）。 */
    private const val SESSION_COMPRESS_AT = 8
    /** 单条会话消息最多存多少字（防超大图/长文把文件撑爆）。 */
    private const val MSG_MAX_CHARS = 4000

    /**
     * 读一条会话（某功能的历史消息 + 既有摘要）。
     *
     * @param feature 功能名（chat/dict/reply/polish/vision…）
     * @return 消息列表（可直接喂给 [AiModel.Msg]）；空 = 无会话。
     */
    fun session(feature: String): List<AiModel.Msg> {
        val f = sessionFile()
        if (!f.isFile) return emptyList()
        return runCatching {
            val d = JSONObject(f.readText(Charsets.UTF_8))
            val s = d.optJSONObject(feature) ?: return@runCatching emptyList()
            val msgs = ArrayList<AiModel.Msg>()
            // 摘要在前（压缩后它代表「更早的对话」，应最先进入上下文）
            val summary = s.optString("summary", "").trim()
            if (summary.isNotEmpty()) msgs.add(AiModel.Msg("user", "【更早对话摘要】$summary"))
            val arr = s.optJSONArray("msgs") ?: return@runCatching msgs
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val role = m.optString("role", "")
                val content = m.optString("content", "")
                if (role.isEmpty() || content.isEmpty()) continue
                msgs.add(AiModel.Msg(role, content.take(MSG_MAX_CHARS)))
            }
            msgs
        }.getOrDefault(emptyList())
    }

    /**
     * 把一次对话（本轮 user + assistant 往返）写进会话，并触发压缩。
     *
     * @param feature 功能名
     * @param userText 用户这句话
     * @param answer   模型答复
     * @param cfg      设置（压缩时可能要用模型，取端点/密钥）
     */
    fun appendSession(feature: String, userText: String, answer: String, cfg: AiSettings) {
        val f = sessionFile()
        val d = runCatching {
            if (f.isFile) JSONObject(f.readText(Charsets.UTF_8)) else JSONObject()
        }.getOrDefault(JSONObject())
        val s = d.optJSONObject(feature) ?: JSONObject()
        // 既有摘要 + 既有消息
        var summary = s.optString("summary", "")
        val msgs = ArrayList<JSONObject>()
        s.optJSONArray("msgs")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { msgs.add(it) }
            }
        }
        // 本轮往返
        if (userText.isNotBlank()) msgs.add(
            JSONObject().put("role", "user").put("content", userText.take(MSG_MAX_CHARS))
        )
        if (answer.isNotBlank()) msgs.add(
            JSONObject().put("role", "assistant").put("content", answer.take(MSG_MAX_CHARS))
        )
        // 压缩：超过上限 → 把最旧的一批折叠进摘要
        if (msgs.size > SESSION_MAX_MSGS) {
            val folded = msgs.take(msgs.size - (SESSION_MAX_MSGS - SESSION_COMPRESS_AT))
            val rest = msgs.drop(folded.size)
            val newSummary = compressToSummary(summary, folded, cfg)
            // 摘要非空才更新；为空（模型失败）则保留旧摘要
            if (newSummary.isNotEmpty()) summary = newSummary
            msgs.clear()
            msgs.addAll(rest)
        }
        val out = JSONObject().put("msgs", JSONArray(msgs)).put("t", System.currentTimeMillis())
        if (summary.isNotEmpty()) out.put("summary", summary)
        d.put(feature, out)
        writeQuiet(sessionFile(), d)
    }

    /** 清掉某功能的会话（用户显式「清记忆」时）。 */
    fun clearSession(feature: String) {
        val f = sessionFile()
        if (!f.isFile) return
        runCatching {
            val d = JSONObject(f.readText(Charsets.UTF_8))
            if (d.has(feature)) {
                d.remove(feature)
                if (d.length() == 0) f.delete() else writeQuiet(f, d)
            }
        }
    }

    /**
     * 压缩：把最旧的若干条消息折叠成一条摘要。
     *
     * 优先用模型总结（保语义、且与对话同模型同一口径）；模型不可用（无端点/无密钥/
     * 请求失败）时退化为「首句 + 总字数」的纯文本——绝不丢弃，也绝不阻塞对话。
     */
    private fun compressToSummary(
        oldSummary: String, folded: List<JSONObject>, cfg: AiSettings,
    ): String {
        if (folded.isEmpty()) return oldSummary
        val text = buildString {
            if (oldSummary.isNotEmpty()) append(oldSummary).append('\n')
            for (m in folded) {
                val role = m.optString("role", "")
                val c = m.optString("content", "").replace(Regex("\\s+"), " ").trim()
                if (c.isEmpty()) continue
                when (role) {
                    "user" -> append("问：").append(c.take(300)).append('\n')
                    "assistant" -> append("答：").append(c.take(300)).append('\n')
                }
            }
        }.trim()
        if (text.isEmpty()) return oldSummary

        // 用模型总结（短摘要，一次小请求）
        val url = cfg.aiEndpoint()
        if (url.isNotBlank() && cfg.apiKey().isNotBlank()) {
            val body = JSONObject()
                .put("model", cfg.model())
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put(
                        "content",
                        "你是对话记忆压缩器。把下面这段「更早的问答」压缩成一句不超过 120 字的摘要，" +
                            "保留用户提到的关键事实、偏好、正在做的事。只输出摘要本身，不要任何前后缀。"
                    ))
                    .put(JSONObject().put("role", "user").put("content", text.take(3000))))
                .put("stream", false)
                .put("temperature", 0.3)
                .put("max_tokens", 200)
            val r = AiNet.request("memsum", "POST", url, AiModel.authHeaders(cfg), body.toString())
            if (r.status == 200) {
                val reply = AiModel.parseReply(r.body)
                if (reply.error == null && reply.text.isNotBlank()) {
                    return reply.text.trim().take(400)
                }
            }
        }
        // 模型不可用：纯文本退化（首句 + 字数），仍保留信息
        val first = text.lineSequence().firstOrNull()?.take(80) ?: ""
        return "（此前对话 ${
            folded.size
        } 条：$first…）"
    }

    // ===== 长期事实记忆 =====

    /** 长期记忆最多保留的事实条数。 */
    private const val FACTS_MAX = 20
    /** 单条事实最长字数。 */
    private const val FACT_MAX_CHARS = 160
    /** 每次注入 system 的事实条数上限（按相关度取前 N，避免喧宾夺主）。 */
    private const val FACTS_INJECT_MAX = 8

    /**
     * 从一次问答里提取「可长期记住的事实 / 偏好」并落盘。
     *
     * 提取规则（保守，宁少勿错）：
     * - 只处理短问（≤60 字）与短答（≤200 字）——长对话难以抽事实；
     * - 问题须含个人化线索（我/喜欢/我叫/我是/我的/常/平时/最）；
     * - 答案里取核心句（≤[FACT_MAX_CHARS] 字）。
     */
    fun extractFacts(feature: String, userText: String, answer: String, cfg: AiSettings) {
        if (feature != "chat") return // 只有对话沉淀事实；词典/润色是任务型，不记
        val q = userText.trim()
        val a = answer.trim()
        if (q.isEmpty() || a.isEmpty()) return
        if (q.length > 60 || a.length > 200) return
        if (!PERSONAL_HINT.containsMatchIn(q)) return
        val fact = a.replace(Regex("\\s+"), " ").trim().take(FACT_MAX_CHARS)
        if (fact.length < 6) return

        val f = memoryFile()
        val d = runCatching {
            if (f.isFile) JSONObject(f.readText(Charsets.UTF_8)) else JSONObject()
        }.getOrDefault(JSONObject())
        val arr = d.optJSONArray("facts") ?: JSONArray()
        // 去重：内容相同只更新时间
        var found = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("text", "") == fact) {
                o.put("t", System.currentTimeMillis())
                found = true
                break
            }
        }
        if (!found) {
            val o = JSONObject().put("text", fact).put("t", System.currentTimeMillis())
            arr.put(o)
        }
        // 裁剪：按时间保留最近 FACTS_MAX 条（简单移除最旧）
        while (arr.length() > FACTS_MAX) {
            var oldestIdx = 0
            var oldestT = Long.MAX_VALUE
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i)?.optLong("t", 0L) ?: 0L
                if (t < oldestT) { oldestT = t; oldestIdx = i }
            }
            arr.remove(oldestIdx)
        }
        d.put("facts", arr).put("updated", System.currentTimeMillis())
        writeQuiet(memoryFile(), d)
    }

    /** 读长期事实记忆，拼成一段注入 system 的文本（空串 = 无记忆）。
     *
     * 【相关性召回】不再线性取前 8 条，而是按与 [query] 的**关键词相关度**排序，
     * 取最相关的前 [FACTS_INJECT_MAX] 条。这样用户问「写首歌」时，长期记忆里
     * 「喜欢日文歌」会比「住在北京」更靠前、更可能被模型用上。
     *
     * 打分用轻量词频（[scoreRelevance]），不需要 embedding——单设备场景、零外部依赖、
     * 毫秒级；宁可召回不准也不额外调模型。
     *
     * @param query 当前用户问题（用于相关度排序；空 = 只按时间取最新）
     */
    fun factsBlock(cfg: AiSettings, query: String = ""): String {
        if (!cfg.memLongOn()) return ""
        val f = memoryFile()
        if (!f.isFile) return ""
        val d = runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull() ?: return ""
        val arr = d.optJSONArray("facts") ?: return ""
        if (arr.length() == 0) return ""
        // 收集 (text, score)：query 非空则按相关度，否则按时间新→旧
        val scored = ArrayList<Pair<String, Int>>()
        val qNorm = query.replace(Regex("\\s+"), "").lowercase()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i)?.optString("text", "")?.trim() ?: continue
            if (t.isEmpty()) continue
            val score = if (qNorm.isNotEmpty()) scoreRelevance(t, qNorm) else 0
            scored.add(Pair(t, score))
        }
        if (scored.isEmpty()) return ""
        // 排序：query 非空按相关度降序；query 空按原顺序（时间序，arr 本身已按插入序）
        if (qNorm.isNotEmpty()) scored.sortByDescending { it.second }
        val sb = StringBuilder("【关于用户，你已记住】")
        var n = 0
        for ((t, _) in scored) {
            sb.append("\n- ").append(t.take(FACT_MAX_CHARS))
            n++
            if (n >= FACTS_INJECT_MAX) break // 最多注入前 N 条（相关度最高的）
        }
        return if (n == 0) "" else sb.toString()
    }

    /**
     * 轻量相关度：问题里出现的「关键词」在事实里命中多少。
     *
     * 取问题里的中文词/英文词（长度≥2），统计它们在事实文本中出现的次数；
     * 全部命中词越多、越靠前，分数越高。不处理同义/近义（那是 embedding 的活），
     * 只做「字面重叠」——在输入法场景已能区分「写歌」与「住址」这类不同话题。
     */
    private fun scoreRelevance(fact: String, qNorm: String): Int {
        val factNorm = fact.replace(Regex("\\s+"), "").lowercase()
        if (factNorm.isEmpty()) return 0
        // 提取问题里的词：中文字符串段 + 英文数字段
        val tokens = Regex("[a-z0-9]{2,}|[\\u4e00-\\u9fff]{2,}").findAll(qNorm).map { it.value }.toList()
        if (tokens.isEmpty()) return 0
        var score = 0
        for (tk in tokens) {
            if (tk.length < 2) continue
            // 每个词在事实里命中给分；长词权重略高
            if (factNorm.contains(tk)) score += (1 + tk.length / 2)
        }
        return score
    }

    /** 清掉全部长期记忆（用户显式操作）。 */
    fun clearFacts() {
        memoryFile().delete()
    }

    /** 个人化线索：问题里含这些才算「可能透露出用户信息」。 */
    private val PERSONAL_HINT: Regex = Regex(
        "(我喜欢|我爱|我最|我叫|我是|我的|我常|我平时|我最近|我每天|我最喜欢|我讨厌|我住在|我在|我喜欢听|我喜欢看|我喜欢用)",
        RegexOption.IGNORE_CASE,
    )

    // ===== 磁盘 =====

    private fun writeQuiet(f: File, o: JSONObject) {
        try {
            f.parentFile?.mkdirs()
            f.writeText(o.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
            // 写失败不影响对话（记忆是增强，不是依赖）
        }
    }
}
