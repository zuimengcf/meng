/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import org.json.JSONArray
import org.json.JSONObject

/**
 * 模型协议层：OpenAI 兼容的 chat/completions 请求怎么搭、回包怎么读。
 *
 * ## 为什么只有这一种协议
 *
 * 原插件的 14 家提供商里，除 Claude/Gemini 原生协议外全都可以走
 * `/chat/completions`（两家不兼容的，原插件就要求用户填「兼容网关」地址）。
 * 智能体要的是 **tool_calls**，而 tool_calls 是 OpenAI 兼容协议里的字段——
 * 这个约束能在所有 14 家上成立（只要网关转发），是同一条代码路径跑通的。
 */
internal object AiModel {

    /** 一条对话消息（只拓展开压两面：发出去用 JSON、读回来当数据） */
    data class Msg(
        val role: String,
        val content: String,
        val toolCallId: String = "",
        val name: String = "",
        val toolCalls: List<ToolCall> = emptyList(),
    ) {
        fun toJson(): JSONObject {
            val o = JSONObject().put("role", role).put("content", content)
            if (toolCallId.isNotEmpty()) o.put("tool_call_id", toolCallId)
            if (name.isNotEmpty()) o.put("name", name)
            if (toolCalls.isNotEmpty()) {
                o.put("tool_calls", JSONArray().also { arr ->
                    for (c in toolCalls) {
                        arr.put(
                            JSONObject()
                                .put("id", c.id)
                                .put("type", "function")
                                .put(
                                    "function", JSONObject()
                                        .put("name", c.name)
                                        .put("arguments", c.args)
                                )
                        )
                    }
                })
            }
            return o
        }
    }

    /**
     * assistant 消息带 tool_calls 的序列化。
     *
     * 【不把 tool_calls 写进请求 = 下一轮被拒】OpenAI 兼容协议要求角色为 tool 的消息
     * 必须在它前面有一条带对应 id 的 assistant.tool_calls。只发 role/content 而不发
     * tool_calls 的话，网关会回 400（"messages with role 'tool' must be a response to
     * a preceding message with 'tool_calls'"）。而且错不在工具那一句，在追溯不到的上一条。
     */
    fun assistantWithCalls(content: String, calls: List<ToolCall>): Msg =
        Msg("assistant", content, toolCalls = calls)

    /** 模型要调的一个工具 */
    data class ToolCall(val id: String, val name: String, val args: String)

    /** 一次模型回复的可读视图 */
    data class Reply(
        val text: String,
        val reasoning: String = "",
        val toolCalls: List<ToolCall> = emptyList(),
        val finish: String = "",
        val error: String? = null,
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val totalTokens: Int = 0,
        val usageReported: Boolean = false,
    ) {
        val truncated: Boolean get() = finish == "length"
    }

    /**
     * 智能体可用的工具声明（OpenAI function calling 格式）。
     *
     * 【为什么只有两个】工具越多、模型越容易乱调。搜索与抓正文是「回答需要外部
     * 信息」时唯一能补上信息缺口的两步：一是找（谁在说这个），二是读（原文怎么说）。
     * 光有搜索没有抓取，搜到的只有摘要（几百字）；光有抓取没有搜索，用户得自己给链接。
     */
    fun toolSchema(withSearch: Boolean = true, withPet: Boolean = false): JSONArray = JSONArray().apply {
        // 联网工具（web_search / read_page）只在「联网搜索」开着、且有可用搜索源时才给。
        // 关了还给，模型就会去调一个注定失败的 web_search，白烧一轮。
        if (withSearch) {
            put(
            JSONObject()
                .put("type", "function")
                .put(
                    "function", JSONObject()
                        .put("name", "web_search")
                        .put("description", "联网搜索。当问题涉及时事、价格、天气、新闻、版本、赛事、今年发生的事，或你不确定的事实时调用。返回多条搜索结果的标题、链接与摘要。")
                        .put(
                            "parameters", JSONObject()
                                .put("type", "object")
                                .put(
                                    "properties", JSONObject().put(
                                        "query", JSONObject()
                                            .put("type", "string")
                                            .put("description", "搜索关键词。用简洁的关键词，不要写完整句子；保留地名、时间、专有名词。")
                                    )
                                )
                                .put("required", JSONArray().put("query"))
                        )
                )
        )
        put(
            JSONObject()
                .put("type", "function")
                .put(
                    "function", JSONObject()
                        .put("name", "read_page")
                        .put("description", "抓取一个网页的正文。当搜索结果只看摘要不够、或用户直接给了链接时调用。返回正文纯文本（已截断到可读长度）。")
                        .put(
                            "parameters", JSONObject()
                                .put("type", "object")
                                .put(
                                    "properties", JSONObject().put(
                                        "url", JSONObject()
                                            .put("type", "string")
                                            .put("description", "要抓取的网页地址（http/https 开头）")
                                    )
                                )
                                .put("required", JSONArray().put("url"))
                        )
                )
        )
        }
        put(
            JSONObject()
                .put("type", "function")
                .put(
                    "function", JSONObject()
                        .put("name", "call_plugin")
                        .put(
                            "description",
                            "调用输入法里已安装的插件命令。用户想用某个插件功能（搜图、翻译、算汇率、看天气、解析链接等）时用它。" +
                                "一次给全参数：tool 填系统提示词「可用工具」表里的工具名，args 填自然语言参数" +
                                "（等同用户在输入框敲「.命令 参数」）。插件自己会把中文转成站点写法，不要自己编英文 tag。"
                        )
                        .put(
                            "parameters", JSONObject()
                                .put("type", "object")
                                .put(
                                    "properties", JSONObject()
                                        .put(
                                            "tool", JSONObject()
                                                .put("type", "string")
                                                .put("description", "工具名，必须来自系统提示词的「可用工具」表，例如 dreamworks_girl。")
                                        )
                                        .put(
                                            "args", JSONObject()
                                                .put("type", "string")
                                                .put("description", "参数原文（自然语言即可），例如「圣诞节动漫少女」。没有参数就填空串。")
                                        )
                                )
                                .put("required", JSONArray().put("tool").put("args"))
                        )
                )
        )
        // 桌宠原生工具：只在「桌宠模式 + 允许 AI 操控桌宠 + 当前主题带互动包」三件都成立时声明。
        // 门控关着还给声明，模型就会去调一个注定被拒的工具，白烧一轮（与搜索同一判断）。
        if (withPet) {
            for (t in org.fcitx.fcitx5.android.input.enhance.PetTools.TOOLS) {
                val props = JSONObject()
                for ((k, v) in t.params) {
                    props.put(k, JSONObject().put("type", v.first).put("description", v.second))
                }
                val params = JSONObject()
                    .put("type", "object")
                    .put("properties", props)
                if (t.required.isNotEmpty()) {
                    params.put("required", JSONArray().apply { t.required.forEach { put(it) } })
                }
                put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function", JSONObject()
                                .put("name", t.name)
                                .put("description", t.desc)
                                .put("parameters", params)
                        )
                )
            }
        }
    }

    /**
     * 构造一轮模型请求。
     *
     * @param system  系统提示词
     * @param messages 历史消息（已含 user / assistant / tool 三种角色）
     * @param withTools 本轮要不要带工具声明（工具不可用时（未开搜索）就不给模型
     *                  这个选项：它就不会去调，也不会浪费一个 turn 去意识到「用不了」）
     */
    fun buildBody(
        cfg: AiSettings,
        system: String,
        messages: List<Msg>,
        withTools: Boolean,
        maxTokens: Int = cfg.maxTokens(),
        /** 是否连联网搜索/读正文一起给（关=只给插件工具，模型就不会调一个注定失败的搜索） */
        withSearch: Boolean = true,
        /** 是否连桌宠原生工具一起给（门控：桌宠模式 + AI 操控 + 主题带互动包） */
        withPet: Boolean = false,
    ): JSONObject {
        val msgs = JSONArray()
        if (system.isNotBlank()) msgs.put(JSONObject().put("role", "system").put("content", system))
        for (m in messages) msgs.put(m.toJson())
        val body = JSONObject()
            .put("model", cfg.model())
            .put("messages", msgs)
            .put("stream", false)
            .put("temperature", 0.7)
            .put("max_tokens", maxTokens)
        if (withTools) {
            body.put("tools", toolSchema(withSearch, withPet))
            // auto：让模型自己决定调不调。它不知道要搜就会直接答，
            // 这比总是强制调工具好（「今天心情不好」这种不需要搜索）。
            body.put("tool_choice", "auto")
        }
        return body
    }

    fun authHeaders(cfg: AiSettings): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Content-Type"] = "application/json"
        val k = cfg.apiKey()
        if (k.isNotEmpty()) h["Authorization"] = "Bearer $k"
        return h
    }

    /**
     * 发一轮模型请求并解析回包。
     *
     * 【为什么把回包解析得这么细】模型返回的失败形态比 HTTP 错误多：
     *   - HTTP 200 + `error` 字段（网关常这么干）
     *   - content 为空但 reasoning_content 有内容（推理模型 thinking 没分离）
     *   - finish_reason=length（max_tokens 被思维链吃光，答案一个字没有）
     * 这三种如果不分辨，用户看到的都是「空白」或「莫名其妙」，无从定位。
     */
    fun chat(
        cfg: AiSettings, system: String, messages: List<Msg>, withTools: Boolean,
        /** 连不连联网工具（web_search / read_page）一起给 */
        withSearch: Boolean = true,
        /** 连不连桌宠原生工具（pet_*）一起给 */
        withPet: Boolean = false,
    ): Reply {
        val url = cfg.aiEndpoint()
        if (url.isBlank()) {
            return Reply("", error = "AI 接口地址为空。\n路径：插件列表 → AI 助手 → 插件设置 → 「AI 接口地址」。")
        }
        val body = buildBody(cfg, system, messages, withTools, withSearch = withSearch, withPet = withPet)
        val r = AiNet.request("ai", "POST", url, authHeaders(cfg), body.toString())
        if (r.status != 200) {
            val msg = if (r.status == 0) AiNet.describe(r) else "HTTP ${r.status}\n" + r.body.take(400)
            AiLog.log(
                "MODEL",
                "✗ 模型请求失败 status=${r.status} model=${cfg.model()}" +
                    " 消息数=${messages.size}+system 工具=${withTools}/搜索=$withSearch" +
                    " 原因=${AiLog.brief(msg.lines().firstOrNull() ?: "", 60)}"
            )
            return Reply("", error = httpErrorHint(r.status, r.body) ?: msg)
        }
        val rep = parseReply(r.body, cfg)
        AiLog.log(
            "MODEL",
            "✓ 模型回包 model=${cfg.model()} 消息数=${messages.size}+system" +
                " 正文=${rep.text.length}字 思考=${rep.reasoning.length}字" +
                (if (rep.toolCalls.isNotEmpty()) " 工具调用=${rep.toolCalls.joinToString(",") { it.name }}" else "") +
                (if (rep.finish.isNotEmpty()) " finish=${rep.finish}" else "") +
                " tokens=${rep.promptTokens}+${rep.completionTokens}=${rep.totalTokens}" +
                (if (rep.usageReported) "" else "(未报)") +
                (rep.error?.let { " 错=${AiLog.brief(it, 60)}" } ?: "")
        )
        return rep
    }

    /** 常见 HTTP 码的说人话提示（与原插件文案一致） */
    private fun httpErrorHint(status: Int, body: String): String? = when (status) {
        401, 403 -> "密钥无效或无权限（HTTP $status）。\n路径：插件列表 → AI 助手 → 插件设置 → 「AI 密钥」。\n" + body.take(200)
        402 -> "账户余额不足（HTTP 402）。请到服务商控制台充值。"
        404 -> "接口地址不对（HTTP 404）。检查「AI 接口地址」是否包含 /v1，以及模型名是否写对。\n" + body.take(200)
        429 -> "请求被限流（HTTP 429）。稍等半分钟再试。"
        else -> null
    }

    fun parseReply(body: String, cfg: AiSettings? = null): Reply {
        if (body.isBlank()) return Reply("", error = "模型回包为空")
        val d = runCatching { JSONObject(body) }.getOrNull()
            ?: return Reply("", error = "模型回包不是合法 JSON（可能被网关截断）")
        d.optJSONObject("error")?.let { e ->
            val m = e.optString("message", "").ifEmpty { e.optString("msg", "") }
                .ifEmpty { e.toString() }
            return Reply("", error = m)
        }
        val ch = d.optJSONArray("choices")?.optJSONObject(0) ?: return Reply("", error = "回包没有 choices")
        val m = ch.optJSONObject("message") ?: JSONObject()
        val text = m.optString("content", "").trim()
        val reasoning = m.optString("reasoning_content", "").ifEmpty { m.optString("reasoning", "") }.trim()
        val calls = ArrayList<ToolCall>()
        m.optJSONArray("tool_calls")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val fn = c.optJSONObject("function") ?: continue
                val name = fn.optString("name", "")
                if (name.isEmpty()) continue
                calls.add(ToolCall(c.optString("id", "call$i"), name, fn.optString("arguments", "{}")))
            }
        }
        val usage = d.optJSONObject("usage")
        return Reply(
            text = text,
            reasoning = reasoning,
            toolCalls = calls,
            finish = ch.optString("finish_reason", ""),
            promptTokens = usage?.optInt("prompt_tokens", 0) ?: 0,
            completionTokens = usage?.optInt("completion_tokens", 0) ?: 0,
            totalTokens = usage?.optInt("total_tokens", 0) ?: 0,
            usageReported = usage != null,
        )
    }

    /**
     * 把工具调用参数里的 `query` 取出来。
     * 模型给的 arguments 有时是 json、有时带 markdown 围栏。抽不出来就返回空串，
     * 由调用方当作「参数不对」回给模型。
     */
    fun argOf(args: String, key: String): String {
        val s = args.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val o = runCatching { JSONObject(s) }.getOrNull() ?: return ""
        return o.optString(key, "").trim()
    }
}
