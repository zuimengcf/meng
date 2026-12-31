/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai
import org.json.JSONObject
/**
 * 智能体主循环：模型想 → 调工具 → 看结果 → 再想，直到它给出答案。
 *
 * ## 与旧版（脚本）的根本差别
 *
 * 旧版是一条固定管道：[改写] → 搜索 → [抽正文] → 问答。四步写死在代码里，
 * 用户问了什么、模型想不想搜、要搜几次，全都不参与决定。它实际上不是「联网问答」，
 * 而是「总要先搜一下再问」。
 *
 * 这里反过来：**搜不搜、搜什么、要不要读原文、读几篇，由模型自己决定**。
 * 宿主只提供两个工具（web_search / read_page）并如实把结果回给它。
 *
 * ## 为什么能做得比脚本版深
 *
 * 脚本版跑的是宿主定的 net 指令循环，一轮只能发一次请求、总轮次硬上限 5
 * （ScriptPlugin.NET_ROUNDS_MAX）。本实现自己发请求、自己数轮次（[AiConst.AGENT_MAX_ROUNDS]），
 * 不用那个预算 —— 这正是「升级为智能体」得以成立的结构前提。
 *
 * ## 三个不变量（改代码前必读）
 *
 *  ① **每次调工具都回一条 tool 消息**。模型给出了 N 个 tool_call，就必须
 *     回 N 条 role=tool（哪怕报错、哪怕参数为空）。否则下一轮请求可能被拒
 *     （OpenAI 兼容协议要求 tool_call 必须被回应），或模型陷入「以为没执行」重复调。
 *  ② **轮次有硬上限**。模型可能循环调同一个工具永远不停。到上限就收尾并把已有
 *     结果当成最终回复（不能无限循环，也不能把已花掉的十次请求白丢）。
 *  ③ **进度文案来自工具名，不编造内容**。宿主看得见的只有「在搜什么、在抓哪个站」，
 *     就只说这两件事；不去猜模型在想什么（猜错就是替它说谎）。
 */
internal object AiAgent {

    /** 连续多少次 web_search 没结果后，就封死搜索（用户定的规则：第二次没结果就放弃）。
     *  只封 web_search；read_page 抓正文不限。 */
    private const val SEARCH_EMPTY_LIMIT = 2

    /** 智能体跑完的成果 */
    data class Outcome(
        /** 最终答复（已清洗；可能为空） */
        val text: String,
        /** 错误（非空时 text 可能为空） */
        val error: String? = null,
        /** 本次用到过的搜索结果（给引用来源页用） */
        val items: List<AiSearch.Item> = emptyList(),
        /** 一共调了几次工具 */
        val toolCalls: Int = 0,
        /** 一共跑几轮模型 */
        val rounds: Int = 0,
        /** 做过的事（界面上可以列出来，让用户知道这次回答了什么东西） */
        val steps: List<String> = emptyList(),
        /** 插件工具返回的图片格（交结果页画「图片」页签） */
        val images: List<org.json.JSONObject> = emptyList(),
        /** 其它插件返回的完整面板 UI 树（原样透传给结果页「插件」页签） */
        val models: List<org.json.JSONObject> = emptyList(),
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val totalTokens: Int = 0,
        val usageReported: Boolean = false,
    )

    /** 跑一次智能体会话。
     *
     * @param system   系统提示词
     * @param userText 用户这句话（已把必要上下文拼好）
     * @param toolsOn  允许调工具吗（false：不给模型任何工具，纯问答）
     * @param withSearch 连不连联网搜索工具（web_search / read_page）。
     *                 这个由「联网搜索」开关单独控制，与插件工具互不影响：
     *                 关联网时对话仍是智能体，只是能用的工具少了搜索这一类。
     * @param onWait   即将发网络请求时的文案回调（面板的带秒表等待动画）
     */
    fun run(
        cfg: AiSettings,
        system: String,
        userText: String,
        toolsOn: Boolean,
        withSearch: Boolean = true,
        /** 连不连桌宠原生工具（门控：桌宠模式 + AI 操控 + 主题带互动包，由调用方算好） */
        withPet: Boolean = false,
        onWait: ((String) -> Unit)? = null,
        /** 能提前知道用户给了链接：直接抓不比搜准，还省两轮 */
        prioUrl: String = "",
        /** 会话记忆：同一功能此前几轮的问答（作为上下文，非本轮）。 */
        history: List<AiModel.Msg> = emptyList(),
    ): Outcome {
        val msgs = ArrayList<AiModel.Msg>()
        // 会话记忆在最前：它是「更早的对话」，应最先进入上下文；
        // 本轮 user 在其后，模型先读旧、再读新，衔接自然。
        if (history.isNotEmpty()) msgs.addAll(history)
        msgs.add(AiModel.Msg("user", userText))
        val startedAt = System.currentTimeMillis()
        AiLog.log(
            "AGENT",
            "▶ 开始：用户=${AiLog.brief(userText, 14)} 历史=${history.size}条" +
                " tools=$toolsOn 搜索=$withSearch 上限=${cfg.agentMaxRounds()}轮" +
                " 模型=${cfg.model()} 直抓=${if (prioUrl.isNotEmpty()) AiLog.maskUrl(prioUrl) else "无"}"
        )
        val steps = ArrayList<String>()
        val allItems = ArrayList<AiSearch.Item>()
        val allImages = ArrayList<JSONObject>()
        val allModels = ArrayList<JSONObject>()
        var toolCalls = 0
        var rounds = 0
        /* 连续多少次 web_search 没有结果。到 [SEARCH_EMPTY_LIMIT] 就封死搜索：
           模型常会在「搜不到」时不断换关键词再搜，一轮一轮烧到轮次上限也不肯答。
           只封 web_search；read_page 抓正文不限（抓取是用户给了链接后的确定动作）。 */
        val emptySearches = intArrayOf(0)
        var sumPrompt = 0
        var sumCompletion = 0
        var sumTotal = 0
        var usageReported = false
        var lastText = ""

        // ── 智能体轮次上限：由设置控制（用户可调 6/8/12），默认 12。
        val maxRounds = cfg.agentMaxRounds()
        // 【取消信号】宿主 cancel 渲染链 / 任务中心 stop 都会 interrupt 承载线程。
        // 纯阻塞代码里唯一可见的取消信号就是它——轮次边界检查，够了：
        // 每轮一次模型请求，砍掉一轮就省一整轮的费用。InterruptedException 被宿主
        // 网络层吞成 status=0 的场景，靠这里兜住。

        // 若用户直接贴了链接（且开了联网与抽正文），帮它把正文先抓了。
        // 不这样，「这篇讲了什么」会先搜一轮（搜到同题材别页），
        // 而链接本身就是最精确的定位。这是旧版的「链接直抓」逻辑，
        // 这里改成「先把正文当输入交给模型」—— 比让模型自己调 read_page 省一轮。
        val preUrl = if (toolsOn && withSearch && cfg.extractOn()) prioUrl else ""
        if (preUrl.isNotEmpty()) {
            onWait?.invoke("正在读取网页正文…")
            val page = AiSearch.fetchPage(cfg, preUrl)
            if (page.isNotEmpty()) {
                msgs.add(AiModel.Msg("user", "【已抓取的网页正文】\n$page"))
                steps.add("读取了网页")
            }
        }

        while (rounds < maxRounds) {
            // 取消：轮次边界检查（线程被 interrupt = 用户停了这个任务）
            if (Thread.currentThread().isInterrupted) {
                AiLog.log("AGENT", "⏹ 收到停止信号：第 $rounds 轮边界放弃，已有正文=${lastText.length}字")
                return Outcome(
                    text = lastText, error = if (lastText.isEmpty()) "cancelled" else null,
                    items = allItems, toolCalls = toolCalls, rounds = rounds, steps = steps,
                    images = allImages, models = allModels,
                    promptTokens = sumPrompt, completionTokens = sumCompletion, totalTokens = sumTotal,
                    usageReported = usageReported,
                )
            }
            rounds++
            onWait?.invoke(if (rounds == 1) "正在思考…" else "正在思考…（第 $rounds 轮）")
            val reply = AiModel.chat(
                cfg, system, msgs,
                withTools = toolsOn, withSearch = withSearch, withPet = withPet,
            )
            if (reply.error != null) {
                AiLog.log(
                    "AGENT", "✗ 第 $rounds 轮模型失败：${AiLog.brief(reply.error, 60)} 已有正文=${lastText.length}字" +
                        " 已调工具=$toolCalls 次 ${System.currentTimeMillis() - startedAt}ms"
                )
                // 前面几轮已经拿到部分答复时保留它，别因为最后一轮报错就白干
                return Outcome(
                    text = lastText, error = if (lastText.isEmpty()) reply.error else null,
                    items = allItems, toolCalls = toolCalls, rounds = rounds, steps = steps,
                    images = allImages, models = allModels,
                    promptTokens = sumPrompt, completionTokens = sumCompletion, totalTokens = sumTotal,
                    usageReported = usageReported,
                )
            }
            sumPrompt += reply.promptTokens
            sumCompletion += reply.completionTokens
            sumTotal += reply.totalTokens
            if (reply.usageReported) usageReported = true
            if (reply.text.isNotEmpty()) lastText = reply.text

            // 没有工具调用 → 这就是最终答复，循环结束
            if (reply.toolCalls.isEmpty()) {
                AiLog.log(
                    "AGENT",
                    "✓ 结束：$rounds 轮 工具=$toolCalls 次 答复=${reply.text.length}字" +
                        " tokens=$sumPrompt+$sumCompletion=$sumTotal" +
                        " ${System.currentTimeMillis() - startedAt}ms"
                )
                return Outcome(
                    text = reply.text.ifEmpty { lastText }, error = null,
                    items = allItems, toolCalls = toolCalls, rounds = rounds, steps = steps,
                    images = allImages, models = allModels,
                    promptTokens = sumPrompt, completionTokens = sumCompletion, totalTokens = sumTotal,
                    usageReported = usageReported,
                )
            }

            // 有工具调用：把这条 assistant 消息（带 tool_calls）记进历史，
            // 再逐个执行，按顺序回 tool 消息。
            // ⚠️ 必须带 toolCalls 一起存：下一轮的 tool 消息要挂在带同 id 的
            // assistant 消息后面，否则网关回 400。
            msgs.add(AiModel.assistantWithCalls(reply.text, reply.toolCalls))
            for (call in reply.toolCalls) {
                toolCalls++
                val out = execTool(cfg, call, steps, allItems, allImages, allModels, onWait, emptySearches)
                msgs.add(AiModel.Msg("tool", out, toolCallId = call.id, name = call.name))
            }
        }

        // 到轮次上限：把已有的答复当结果（可能是上一轮中的半成品）
        AiLog.log(
            "AGENT", "⚠ 到达轮次上限 $maxRounds：工具=$toolCalls 次 已有正文=${lastText.length}字" +
                " ${System.currentTimeMillis() - startedAt}ms"
        )
        return Outcome(
            text = lastText.ifEmpty { "工具调用已达上限（$maxRounds 轮），未能得出答案。可以简改问题再试一次。" },
            error = null, items = allItems, toolCalls = toolCalls, rounds = rounds, steps = steps,
            images = allImages, models = allModels,
            promptTokens = sumPrompt, completionTokens = sumCompletion, totalTokens = sumTotal,
            usageReported = usageReported,
        )
    }

    /**
     * 执行一个工具调用，返回要回给模型的文本。
     *
     * 【为什么永远返回字符串而不是抛异常】工具失败也是「给模型的反馈」。
     * 模型看到「没搜到 / 参数不对」后会换个说法再试——这比分分钟中断整个会话好。
     * 真正该终止的只有「网络开关没开」这类环境性错误，那也在文本里写明。
     */
    private fun execTool(
        cfg: AiSettings,
        call: AiModel.ToolCall,
        steps: MutableList<String>,
        allItems: MutableList<AiSearch.Item>,
        allImages: MutableList<JSONObject>,
        allModels: MutableList<JSONObject>,
        onWait: ((String) -> Unit)?,
        emptySearches: IntArray,
    ): String {
        // 工具调用的「名字 + 参数摘要 + 结果长度」——参数原文不落盘（可能含剪贴板/图片）
        val t0 = System.currentTimeMillis()
        // 取消：正在执行的工具也停（这一层是「同一条线程」，读标志即可）
        if (Thread.currentThread().isInterrupted) {
            return "任务已被用户停止。不要再调用工具，直接结束。"
        }
        val out = execToolBody(cfg, call, steps, allItems, allImages, allModels, onWait, emptySearches)
        AiLog.log(
            "TOOL",
            "${call.name} 参数=${AiLog.brief(call.args, 24)} ⇒ 回给模型 ${out.length}字" +
                " (${System.currentTimeMillis() - t0}ms)"
        )
        return out
    }

    private fun execToolBody(
        cfg: AiSettings,
        call: AiModel.ToolCall,
        steps: MutableList<String>,
        allItems: MutableList<AiSearch.Item>,
        allImages: MutableList<JSONObject>,
        allModels: MutableList<JSONObject>,
        onWait: ((String) -> Unit)?,
        emptySearches: IntArray,
    ): String {
        return when (call.name) {
            "web_search" -> {
                /* 【连续空搜索封顶】模型搜不到会不停换词再搜，烧到轮次上限也不肯答。
                   连续 [SEARCH_EMPTY_LIMIT] 次没结果后，直接不允许再搜：
                   回一条明确的「停止搜索，用已有信息作答」，不让它继续试。
                   read_page 抓正文不受这个限制（用户给了链接就是要抓）。 */
                if (emptySearches[0] >= SEARCH_EMPTY_LIMIT) {
                    return "已经连续 $SEARCH_EMPTY_LIMIT 次搜索没有结果，搜索通道已关闭。" +
                        "不要再调用 web_search，请根据已有的信息直接回答用户；" +
                        "确实没有相关信息就如实说明没查到。"
                }
                val q = AiModel.argOf(call.args, "query")
                if (q.isEmpty()) return "参数错误：query 为空。请给一个包含关键词的 query。"
                onWait?.invoke("正在搜索「${q.take(16)}${
                    if (q.length > 16) "…" else ""
                }」…")
                val r = search(cfg, q)
                if (!r.ok) {
                    emptySearches[0]++
                    if (emptySearches[0] >= SEARCH_EMPTY_LIMIT) {
                        return "搜索没有结果（${r.reason}）。这已经是连续第 ${emptySearches[0]} 次空搜索，" +
                            "搜索通道已关闭：不要再换关键词重试，请直接根据已有信息回答用户。"
                    }
                    return "搜索没有结果（${r.reason}）。这已是第 ${emptySearches[0]} 次空搜索" +
                        "（再连续 $SEARCH_EMPTY_LIMIT 次空搜索就会停止搜索）。" +
                        "可以换个更具体的关键词再试一次，或直接根据自己的知识回答。"
                }
                // 有结果：把连续空计数复位（用户的新问题/新线索，之前没搜到不代表现在没戏）
                emptySearches[0] = 0
                allItems.addAll(r.items)
                steps.add("搜索：$q（${r.items.size} 条）")
                r.contextText()
            }
            "read_page" -> {
                val u = AiModel.argOf(call.args, "url")
                if (u.isEmpty()) return "参数错误：url 为空。请给一个 http/https 开头的地址。"
                if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) {
                    return "参数错误：url 必须以 http:// 或 https:// 开头。"
                }
                val ep = AiSearch.extractEndpoint(cfg)
                if (ep.isBlank()) {
                    return "当前搜索提供商不支持抓取网页正文。请根据已有搜索结果回答。"
                }
                val host = runCatching { java.net.URI(u).host }.getOrNull() ?: u
                onWait?.invoke("正在读取 $host …")
                val page = AiSearch.fetchPage(cfg, u)
                if (page.isEmpty()) return "没能抓到 $u 的正文（可能需要登录，或该页面不支持抽取）。请根据搜索结果回答。"
                steps.add("读取：$host")
                page
            }
            else -> if (org.fcitx.fcitx5.android.input.enhance.PetTools.isPetTool(call.name)) {
                // 桌宠原生工具（pet_*）：不是插件命令，走宿主内置的桌宠状态机。
                // 门控在 PetTools.invoke 里再查一次（桌宠模式 + AI 操控 + 主题带互动包）。
                onWait?.invoke("正在操控桌宠…")
                val r = org.fcitx.fcitx5.android.input.enhance.PetTools.invoke(call.name, call.args)
                steps.add("桌宠：${call.name}")
                r
            } else if (call.name == "call_plugin") {
                val tool = AiModel.argOf(call.args, "tool")
                val a = AiModel.argOf(call.args, "args")
                if (tool.isEmpty()) return "参数错误：tool 为空。请填系统提示词「可用工具」表里的工具名。"
                onWait?.invoke("正在用工具「${tool.take(20)}」…")
                val r = org.fcitx.fcitx5.android.plugin.ToolRegistry.invoke(tool, a)
                if (r.images.isNotEmpty()) allImages.addAll(r.images)
                if (r.models.isNotEmpty()) allModels.addAll(r.models)
                if (r.step.isNotEmpty()) steps.add(r.step)
                r.text
            } else "未知工具：${call.name}。可用工具：web_search、read_page、call_plugin" +
                    "（若桌宠工具可用，还有 pet_status / pet_move / pet_mood / pet_satiety / pet_persona / pet_say / pet_action）。"
        }
    }

    /**
     * 发一次搜索（支持搜索池的负载分摊与失败顺延）。
     *
     * 【为什么把池逻辑放这里】它是「一次搜索怎么落到单个请求」的调度：选哪家、
     * 失败了换哪家。对上面的循环而言它就是一次「给 q 要结果」，不该关⼼池。
     */
    private fun search(cfg: AiSettings, q: String): AiSearch.Result {
        val pool = AiSearch.parsePool(cfg)
        if (pool.isEmpty()) {
            val req = AiSearch.buildRequest(cfg, q) ?: return AiSearch.Result(emptyList(), "no-provider")
            AiLog.log("SEARCH", "搜索（无池） q=${AiLog.brief(q, 16)} ${AiLog.maskUrl(req.url)}")
            return fire(cfg, req, cfg)
        }
        // 池：先把顺序定下（order=按池序，否则随机），失败就换下一家。
        val order = if (cfg["searchStrategy"] == "order") pool.indices.toList() else pool.indices.shuffled()
        var lastReason = "no-hits"
        for (i in order) {
            val eff = AiSearch.withPool(cfg, pool[i])
            val req = AiSearch.buildRequest(eff, q) ?: continue
            AiLog.log(
                "SEARCH",
                "搜索 q=${AiLog.brief(q, 16)} 家=${pool[i].provider} ${AiLog.maskUrl(req.url)}"
            )
            val res = fire(eff, req, eff)
            if (res.ok) return res
            lastReason = res.reason
            AiLog.log("SEARCH", "搜索失败 reason=$lastReason（${if (isRecoverable(lastReason)) "换下一家" else "不重试"}）")
            // 只有「对端此刻的状态」类失败才值得换一家（网络/超时/限流/5xx）；
            // 密钥错/参数错换一家只是把同一个错误再发一遍，还会掩盖真因。
            if (!isRecoverable(lastReason)) break
        }
        return AiSearch.Result(emptyList(), lastReason)
    }

    private fun fire(eff: AiSettings, req: AiSearch.Req, parseCfg: AiSettings): AiSearch.Result {
        val r = AiNet.request(req.id, req.method, req.url, req.headers, req.body)
        if (r.status != 200) {
            val why = if (r.status == 0) (r.code ?: "net") else "http-${r.status}"
            return AiSearch.Result(emptyList(), why)
        }
        return AiSearch.parse(parseCfg, r.body)
    }

    /** 这次搜索失败值得换下一家吗（只认 408/429/5xx/网络层失败） */
    private fun isRecoverable(reason: String): Boolean =
        reason == "net" || reason == "empty-body" || reason == "bad-json" ||
            reason.startsWith("http-408") || reason.startsWith("http-429") ||
            (reason.startsWith("http-5"))
}
