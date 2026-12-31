/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai
import org.json.JSONArray
import org.json.JSONObject
/**
 * 面板总调度：就是 plugin.js 里 `renderPanel` 的那个位置。
 *
 * ## 与脚本版的根本不同
 *
 * 脚本版的 renderPanel 是一台「阶段机」：每一轮只能返回 `{type:"net",...}`
 * 让宿主代发请求，然后宿主再把响应回喂给下一轮。所以那份代码里到处是
 * 「这个响应回来了吗 → 回来了就走到下一阶段」。
 *
 * 原生版**自己能把请求发完再返回**。所以这里没有阶段判断，只有：
 *   收到 action → 算出结果 → 返回最终 UI 树
 * 中间那层 `{type:"net"}` 协议整个消失了。
 *
 * ## 关键词前缀 / 命令入口
 *
 * 关键词（`ss xxx` / `ai xxx`）与命令（`.问` / `.搜`）必须在首屏之前判：
 * 用户写了 ss 就是想搜，先给他看一遍功能入口等于把前缀等于没写。
 * 命令优先于关键词（ctx.cmdAction 存在就不再看前缀）。
 */
internal object AiPanel {
    // ===== commit 构造 =====
    fun featureCommit(feature: String): String =
        AiConst.ACTION_PREFIX + JSONObject().put("feature", feature).toString()
    fun actCommit(act: String): String =
        AiConst.ACTION_PREFIX + JSONObject().put("act", act).toString()
    fun actCommit(act: String, idx: Int = -1, extra: JSONObject? = null): String {
        val o = JSONObject().put("act", act)
        if (idx >= 0) o.put("idx", idx)
        if (extra != null) for (k in extra.keys()) o.put(k, extra.opt(k))
        return AiConst.ACTION_PREFIX + o.toString()
    }
    // ===== 入口 =====
    /**
     * 面板入口。
     *
     * @param onProgress 等待文案回调（宿主的带秒表等待动画）
     */
    fun panelModel(query: String?, ctxJson: String?, onProgress: ((String?) -> Unit)?): String? {
        val rawQuery = (query ?: "").trim()
        val ctx = runCatching { JSONObject(ctxJson ?: "") }.getOrNull() ?: JSONObject()
        val action = ctx.optJSONObject("action")
        val cmdAction = ctx.optString("cmdAction", "")
        val arg = ctx.optString("arg", "")
        var cfg = AiSettings.load().withActiveProfile()
        var q = rawQuery
        // ── 关键词 / 命令：必须在首屏之前 ──
        val kw = AiScreens.cmdActionToKw(cmdAction, arg) ?: AiScreens.parseKeyword(q, cfg)
        var kwTag = ""
        if (kw != null) {
            q = kw.text
            cfg = AiUi.withSearchOverride(cfg, kw.forceSearch)
            kwTag = kw.label
        }
        // ── 首屏（无 action）──
        if (action == null) {
            if (kw != null) return runFeature("chat", q, cfg, kwTag, onProgress)
            return AiScreens.entryScreen(q, AiContext.clipboardText(), cfg).toString()
        }
        // ── act 子屏 ──
        action.optString("act", "").let { act ->
            if (act.isNotEmpty()) return actScreen(act, action, q, cfg, onProgress)
        }
        // ── 功能 ──
        val feature = action.optString("feature", "")
        if (feature.isEmpty()) return AiUi.err("未知动作").toString()
        // 「图片剪贴板 → 识图」：点名要识哪张图（img = 文件名）。
        // 不带 img 就是原来的行为（读最近 N 张）。
        val onlyName = action.optString("img", "")
        if (feature == "vision" && onlyName.isNotEmpty()) {
            return runVision(q, cfg, onProgress, onlyName)
        }
        return runFeature(feature, q, cfg, kwTag, onProgress)
    }
    // ===== act 分派 =====
    private fun actScreen(
        act: String, action: JSONObject, q: String, cfg: AiSettings,
        onProgress: ((String?) -> Unit)?,
    ): String {
        return when (act) {
            "back" -> AiScreens.entryScreen(q, AiContext.clipboardText(), cfg).toString()
            // ── 任务中心 ──
            "tasks" -> AiTasks.screen().toString()
            "taskView" -> AiTasks.viewScreen(action.optLong("id", 0L))
            "taskStop" -> {
                val id = action.optLong("id", 0L)
                AiTasks.stop(id)
                AiTasks.screen().toString()
            }
            "tasksClear" -> {
                AiTasks.clearEnded()
                AiTasks.screen().toString()
            }
            "allSettings" -> AiScreens.allSettingsScreen(cfg).toString()
            "defaultPrompts" -> AiScreens.defaultPromptsScreen(cfg).toString()
            "history" -> AiScreens.historyScreen(cfg).toString()
            "histDetail" -> AiScreens.histDetailScreen(action.optInt("idx", 0)).toString()
            "histClear" -> { AiContext.clearHistory(); AiScreens.historyScreen(cfg).toString() }
            "memClear" -> {
                // 清空全部记忆（会话 + 长期事实）。只清模型上下文，不动用户可查的历史存档。
                AiMemory.clearSession("chat"); AiMemory.clearSession("dict")
                AiMemory.clearSession("reply"); AiMemory.clearSession("polish")
                AiMemory.clearSession("vision")
                AiMemory.clearFacts()
                AiScreens.allSettingsScreen(cfg).toString()
            }
            "metrics" -> AiEval.metricsScreen().toString()
            "metricsClear" -> {
                AiEval.clear()
                AiEval.metricsScreen().toString()
            }
            "runLog" -> AiLog.screen().toString()
            "logClear" -> {
                AiLog.clear()
                AiLog.screen().toString()
            }
            "pickProvider" -> AiScreens.pickProviderScreen(cfg).toString()
            "pickSearch" -> AiScreens.pickSearchScreen(cfg).toString()
            "pickImgProvider" -> AiScreens.pickImgProviderScreen(cfg).toString()
            "listImgModels" -> AiScreens.listImgModelsScreen(cfg).toString()
            "imgParam" -> AiScreens.imgParamScreen(cfg, action.optString("key", "")).toString()
            "pickStyle" -> AiScreens.pickStyleScreen(cfg).toString()
            "profiles" -> AiScreens.profilesScreen(cfg).toString()
            "pickFallback" -> AiScreens.fallbackPickScreen(cfg).toString()
            "enhance" -> AiScreens.enhanceScreen(cfg).toString()
            "listModels" -> listModelsScreen(cfg, onProgress).toString()
            "probe" -> probeScreen(cfg, onProgress).toString()
            // 插件树里点按「回喂原插件」的格子：重跑该工具，显示下一屏的原始面板。
            "pluginNext" -> pluginNextScreen(action, cfg, onProgress)
            else -> AiScreens.entryScreen(q, AiContext.clipboardText(), cfg).toString()
        }
    }
    // ===== 插件树「续跳」屏 =====
    /**
     * 用户点了透传插件树里的一个「回喂原插件」格子（act=pluginNext）。
     *
     * 【为什么单独做一个屏而不进智能体】模型已经答完话了，用户此刻是在**操作**
     * 其它插件（选分类、翻页），不是继续跟 AI 对话。直接调 [ToolRegistry.invoke]
     * 拿到下一屏的原始面板树原样渲染即可——不摊平、不经过模型。
     */
    private fun pluginNextScreen(
        action: JSONObject, cfg: AiSettings, onProgress: ((String?) -> Unit)?,
    ): String {
        val tool = action.optString("tool", "")
        val args = action.optString("args", "")
        if (tool.isEmpty()) return AiUi.err("未知插件工具").toString()
        onProgress?.invoke("正在打开「${tool.take(20)}」…")
        val r = org.fcitx.fcitx5.android.plugin.ToolRegistry.invoke(tool, args)
        if (r.models.isEmpty()) {
            // 没有原始树可渲染（工具不存在/没开放/返回非面板）→ 把摊平文本当正文展示
            return AiUi.grid1(listOf(
                AiUi.cell("🔌 插件面板"),
                AiUi.cell(r.text.take(3000)),
                AiUi.cell("← 返回", actCommit("back")),
            )).toString()
        }
        return AiUi.tabs(listOf(
            "面板" to embedModel(r.models.first()),
            "说明" to AiUi.grid1(listOf(
                AiUi.cell(r.text.take(1000)),
                AiUi.cell("← 返回", actCommit("back")),
            )),
        )).toString()
    }

    /**
     * 把其它插件的 UI 树原样包装成 AI 面板可渲染的节点。
     *
     * 【为什么不用 embed 节点】宿主渲染器只认 label/grid/tabs/image，不认任何
     * 自定义节点。这里直接返回插件树本身——它本来就是宿主认的形态。
     * 唯一做的处理是给根节点包一层 grid，保证它在 AI 面板的页签 body 里
     * 有明确容器（body 支持 grid/tabs/label 三种根）。
     */
    private fun embedModel(m: JSONObject): JSONObject {
        val type = m.optString("type", "label")
        return when (type) {
            "grid", "tabs" -> m
            else -> {
                // image 或 label 根：包成单格 grid 便于宿主统一渲染
                val arr = JSONArray().put(m)
                JSONObject().put("type", "grid").put("cols", 1).put("cells", arr)
            }
        }
    }
    // ===== 功能分派（Skills 注册表） =====
    // 6 个功能全部注册成 Skill 对象：分派不再写死在 when 里，
    // 加功能=注册一个对象，删功能=去掉一行注册。
    // 注册进 object AiSkills（注册表是单例，与本插件「面板可并发重渲染」的
    // 现实匹配：注册必须只发生一次，否则后注册的覆盖前面的同 id 条目也无害，
    // 但重复注册本身说明分派处写漏了防重）。
    private val TAG_OF = mapOf(
        "chat" to "对话", "dict" to "词典", "reply" to "回复", "polish" to "润色",
    )

    init {
        for (f in listOf("chat", "dict", "reply", "polish")) {
            AiSkills.register(object : AiSkills.Skill {
                override val id = f
                override val label = TAG_OF[f] ?: f
                override fun run(
                    q: String, cfg: AiSettings, kwTag: String,
                    onProgress: ((String?) -> Unit)?,
                ) = runText(f, q, cfg, kwTag, onProgress)
            })
        }
        AiSkills.register(object : AiSkills.Skill {
            override val id = "vision"
            override val label = "识图"
            override fun run(
                q: String, cfg: AiSettings, kwTag: String,
                onProgress: ((String?) -> Unit)?,
            ) = runVision(q, cfg, onProgress)
        })
        AiSkills.register(object : AiSkills.Skill {
            override val id = "imagegen"
            override val label = "生图"
            override fun run(
                q: String, cfg: AiSettings, kwTag: String,
                onProgress: ((String?) -> Unit)?,
            ) = runImageGen(q, cfg, onProgress)
        })
    }

    private fun runFeature(
        feature: String, q: String, cfg: AiSettings, kwTag: String,
        onProgress: ((String?) -> Unit)?,
    ): String {
        val s = AiSkills.byId(feature) ?: return AiUi.err("未知功能：$feature").toString()
        return s.run(q, cfg, kwTag, onProgress)
    }
    // ===== 文本类功能（对话 / 词典 / 回复 / 润色）=====
    private fun runText(
        feature: String, q: String, cfg: AiSettings, kwTag: String,
        onProgress: ((String?) -> Unit)?,
    ): String {
        // 剪贴板读取已封堵（AiContext.clipboardText 恒空）：回复功能改为读**输入框**里的文本。
        // 「回复」现在和其它功能同源——用户得自己把要回复的那段放进输入框（粘贴/输入）。
        val clipboard = ""
        val feat = featureDef(feature, cfg, q, clipboard)
            ?: return AiUi.err("未知功能：$feature").toString()
        val tag = kwTag.ifEmpty { feat.tag }
        AiLog.log(
            "PANEL",
            "功能=$feature($tag) 输入=${AiLog.brief(feat.text, 14)}" +
                " 端点=${AiLog.maskUrl(cfg.aiEndpoint())} 模型=${cfg.model()}" +
                " 联网=${cfg.useSearch()} 工具=${cfg.agentToolsOn()}"
        )
        if (feat.text.isEmpty()) {
            return AiUi.err(
                if (feature == "reply") "输入框为空。先把要回复的那段放进输入框（粘贴或输入），再点「回复」。"
                else "输入框为空。先输入内容再打开本功能。"
            ).toString()
        }
        // 联网搜索这一类工具（web_search / read_page）由「联网搜索」开关单独控制；
        // 它与「智能体允许调工具」互不相干（后者见下）。
        val withSearch = cfg.useSearch() && feature != "polish"
        // ── 链接直抓：输里带了链接就不搜，直接抓正文 ──
        var directUrl = ""
        if (withSearch && cfg.extractOn()) {
            val cand = AiSearch.firstUrlIn(feat.text)
            if (cand.isNotEmpty() && AiSearch.extractEndpoint(cfg).isNotBlank()) directUrl = cand
        }
        // ── 智能体主循环 ──
        // 这里有两个互不相干的开关，别再合成一个：
        //   · withSearch —— 只关「联网搜索」这一类工具（web_search / read_page），
        //     由「联网搜索」开关说了算；
        //   · toolsOn —— 能不能调任何工具，由「智能体允许调工具」说了算（润色不参与）。
        // 以前 toolsOn = useSearch && …：关掉联网，对话连插件工具都用不了，
        // 直接退化成纯问答 —— 那就不叫智能体了。关联网只是少了搜索这一类工具，
        // 对话本身仍该是「想 → 调工具 → 看结果 → 再想」。
        // 本轮新会话：清掉上一轮「插件工具返回的格子」，避免模型猜到旧的选项
        org.fcitx.fcitx5.android.plugin.ToolRegistry.clearSession()
        // 系统提示词 = 功能原有提示 + 人设（独立文件 persona.md）+ 插件工具表
        // 人设排在工具表之前：基调要先立起来，工具列表只是能力清单。
        val toolList = if (cfg.agentToolsOn() && feature != "polish")
            org.fcitx.fcitx5.android.plugin.ToolRegistry.describeForPrompt() else ""
        // 桌宠原生工具：门控 = 桌宠模式 + 允许 AI 操控 + 当前主题带互动包（三者都在
        // PetTools.gateOpen 里）。门控关着就既不给提示词、也不给 function 声明。
        val withPet = cfg.agentToolsOn() && feature != "polish" &&
            org.fcitx.fcitx5.android.input.enhance.PetTools.gateOpen()
        val petList = if (withPet) org.fcitx.fcitx5.android.input.enhance.PetTools.describeForPrompt() else ""
        val allToolList = listOf(toolList, petList).filter { it.isNotEmpty() }.joinToString("\n\n")
        // 一个工具都不给（既没联网也没插件工具）就别下发 tools：
        // 空列表可能被网关回 400，也省的模型白花一轮去调一个注定失败的工具。
        val toolsOn = (withSearch || allToolList.isNotEmpty()) && cfg.agentToolsOn() && feature != "polish"
        val persona = cfg.personaBlock()
        val system = cfg.withFormat(feat.system)
            .let { if (persona.isEmpty()) it else it + "\n\n" + persona }
            .let { if (allToolList.isEmpty()) it else it + "\n\n" + allToolList }
        // ── 记忆注入 ──
        // 会话记忆：同一功能跨面板重开，把上一轮的问答作为上下文带给模型（不是本轮，
        // 而是「此前你俩聊过」）。长期事实：从对话沉淀的用户偏好/事实，注入 system。
        // 长期事实按与当前问题的相关度召回（不是线性取前 N）——问「写歌」时
        // 「喜欢日文歌」会排到「住在北京」前面，更容易被模型用上。
        val memSession = if (cfg.memSessionOn()) AiMemory.session(feature) else emptyList()
        val memFacts = if (cfg.memLongOn()) AiMemory.factsBlock(cfg, feat.text) else ""
        val sysWithMem = if (memFacts.isNotEmpty()) system + "\n\n" + memFacts else system
        // ── Runtime：同功能单飞闸 ──
        // 宿主点按新格子只能 cancel 协程、cancel 不了阻塞中的网络请求：
        // 等待动画期间再点一下功能入口，会并行跑两条智能体循环、双计费。
        // 在插件侧上一道闸：同功能正在跑就拒绝第二次。
        if (!AiRuntime.tryEnter(feature)) {
            return AiUi.err("「$tag」正在执行中，请等这一轮跑完再点。").toString()
        }
        val t0 = System.currentTimeMillis()
        // ── 任务登记 ──
        // 这一次执行登记为一条任务：等待页可能被关/被顶掉，任务中心必须能找到它；
        // 跑完的 model 由 task 持有，「打开看过」在 AiTasks.viewScreen 标记已读。
        val task = AiTasks.begin(feature, tag, feat.text)
        var outcome = AiAgent.run(
            cfg = cfg,
            system = sysWithMem,
            userText = feat.text,
            toolsOn = toolsOn,
            withSearch = withSearch,
            withPet = withPet,
            onWait = { hint -> onProgress?.invoke(hint) },
            prioUrl = directUrl,
            history = memSession,
        )
        // 用户在任务中心点了「停止」：这一轮被 interrupt 后 AiAgent 会带回部分结果或
        // 「cancelled」——按取消收尾，不再做 Reflection 重试。
        val cancelled = Thread.currentThread().isInterrupted
        // ── Reflection：硬失败自动重试一次 ──
        // 只重「报错且零正文」：模型连一个字都没给（网络闪断/限流瞬时故障），
        // 上一次的请求数几乎全部白花，重跑一次值得。已有部分正文的不重
        // （半成品也比双倍费用值），用户手动再点即可。
        var retried = false
        if (!cancelled && cfg.agentRetryOn() && outcome.error != null && outText(outcome).isEmpty()) {
            onProgress?.invoke("请求失败，正在重试一次…")
            outcome = AiAgent.run(
                cfg = cfg,
                system = sysWithMem,
                userText = feat.text,
                toolsOn = toolsOn,
                withSearch = withSearch,
                withPet = withPet,
                onWait = { hint -> onProgress?.invoke(hint) },
                prioUrl = directUrl,
                history = memSession,
            )
            retried = true
        }
        val elapsed = System.currentTimeMillis() - t0
        AiRuntime.exit(feature)
        AiLog.log(
            "PANEL",
            "完成=$feature 成功=${outcome.error == null && outText(outcome).isNotEmpty()}" +
                " 轮次=${outcome.rounds} 工具=${outcome.toolCalls} 重试=$retried" +
                " tokens=${outcome.totalTokens} ${elapsed}ms" +
                (outcome.error?.let { " 错=${AiLog.brief(it, 60)}" } ?: "")
        )
        // ── Evaluation：每次执行落一条客观数据 ──
        // ok 口径与结果页一致：有正文才算成功；报错/空文本都算失败。
        AiEval.record(
            feature = feature,
            ok = outcome.error == null && outText(outcome).isNotEmpty(),
            rounds = outcome.rounds, toolCalls = outcome.toolCalls,
            ms = elapsed, tokens = outcome.totalTokens,
        )
        // ── 记忆回写 ──
        // 会话：本轮问答附加进会话；事实：若本轮透露出用户偏好/事实则沉淀。
        if (cfg.memSessionOn()) {
            AiMemory.appendSession(feature, feat.text, outText(outcome), cfg)
        }
        AiMemory.extractFacts(feature, feat.text, outText(outcome), cfg)
        val resultModel = resultScreen(feature, tag, feat, outcome, cfg, directUrl, retried).toString()
        // ── 任务收尾 ──
        // 结果永远由任务持有：等待页若被关/被顶掉（渲染链被 cancel），
        // 这里生成的 resultModel 用户根本看不到——任务中心的未读标记就是给这种
        // 情况兜底的。正常返回时它直接作为本次 panelModel 渲染，同时标记未读，
        // 用户「已经看过」的那一刻（viewScreen）才清。
        AiTasks.finish(task.id, resultModel, if (cancelled) "cancelled" else null)
        return resultModel
    }
    // ===== 功能定义 =====
    data class Feat(val system: String, val text: String, val tag: String)
    private fun featureDef(feature: String, cfg: AiSettings, q: String, clipboard: String): Feat? =
        when (feature) {
            "chat" -> Feat(cfg.chatSystemPrompt(), q, "对话")
            "dict" -> Feat(cfg.withFormat(cfg.dictPrompt()), q, "词典")
            // 回复：读输入框（原读剪贴板，已封堵）
            "reply" -> Feat(cfg.withFormat(cfg.replySystemPrompt()), q, "回复")
            "polish" -> Feat(cfg.withFormat(cfg.polishPrompt()), q, "润色")
            else -> null
        }
    /** 记忆回写用的干净文本：剥包装、剥 Markdown（与结果页同一口径）。 */
    private fun outText(out: AiAgent.Outcome): String {
        if (out.text.isEmpty()) return ""
        var t = AiUi.stripWrap(out.text)
        return t
    }
    // ===== 结果页 =====
    /**
     * 结果页：把智能体的 Outcome 翻译成面板 UI。
     *
     * 页签与旧版一致：结果 / 正文 / 原文 / 检索 /（来源）/（用量）。
     * 差别在于「检索」页现在还多了一行「🤖 智能体：调工具 N 次」——
     * 这次是真多轮，用户有权知道模型自己搜了几次、读了哪几个站。
     */
    private fun resultScreen(
        feature: String, tag: String, feat: Feat, out: AiAgent.Outcome,
        cfg: AiSettings, directUrl: String,
        /** Reflection：这次结果是「失败后自动重试」拿到的（检索页注明，不隐瞒） */
        retried: Boolean = false,
    ): JSONObject {
        if (out.error != null && out.text.isEmpty()) {
            return AiUi.err("请求失败：" + out.error)
        }
        var text = AiUi.stripWrap(out.text)
        if (!cfg.mdSyntax()) text = AiUi.stripMarkdown(text)
        val leak = AiUi.looksLikeThinking(out.text) || AiUi.looksLikeThinking(text)
        if (leak) {
            return AiUi.err(
                "模型返回的是思考过程而非答案。\n" +
                    "常见原因：最大回复 token 太小，思维链把配额吃光。\n" +
                    "当前 max_tokens=${cfg.maxTokens()}，可在「插件设置 → AI 助手」调高" +
                    "（推理型模型建议 ≥2048）。"
            )
        }
        if (text.isEmpty()) {
            return AiUi.err("AI 没有返回内容。")
        }
        val cells = ArrayList<JSONObject>()
        // 联网状态提示：只在没开搜索、且只对「对话」出现（界面负责，不让模型说）
        if (tag == "对话" && !cfg.useSearch()) {
            cells.add(AiUi.cell("🌐 联网搜索未开启，以下回答仅基于模型已有知识，可能不含最新信息。"))
        }
        cells.add(AiUi.cell("⇄ 替换输入框全文", AiConst.REPLACE_PREFIX + text))
        cells.add(AiUi.cell("↳ 改为插入到光标处", text))
        cells.add(AiUi.cell("📋 复制完整回答（${text.length} 字）", AiConst.CLIP_PREFIX + text))
        // ── 页签 ──
        val tabs = ArrayList<Pair<String, JSONObject>>()
        tabs.add((tag + "结果") to AiUi.grid1(cells))
        // 图片页：插件工具（如 .壁纸）抓回来的图。模型只看文本，用户要看图。
        if (out.images.isNotEmpty()) {
            val ic = ArrayList<JSONObject>()
            ic.add(AiUi.cell("共 ${out.images.size} 张图（点图看大图）"))
            for (im in out.images.take(12)) ic.add(im)
            tabs.add("图片" to AiUi.grid(if (out.images.size > 1) 2 else 1, ic))
        }
        // 插件页：其它插件返回的完整面板 UI 树原样透传给宿主渲染。
        // 这是「总返回插件要万能」的关键——不摊平、不丢卡片/标题/链接/WebView，
        // 宿主 PluginPanelRenderer 对 label/grid/tabs/image 原生渲染。
        // 嵌套 tabs 是宿主 renderBody 支持的二级分类，每个模型一个子页。
        if (out.models.isNotEmpty()) {
            val subTabs = ArrayList<Pair<String, JSONObject>>()
            subTabs.add("说明" to AiUi.grid1(listOf(
                AiUi.cell("共 ${out.models.size} 个插件面板，以下为其它插件返回的原始界面（可点开链接/复制/看大图）"),
            )))
            out.models.forEachIndexed { i, m ->
                subTabs.add("面板 ${i + 1}" to embedModel(m))
            }
            tabs.add("插件" to AiUi.tabs(subTabs))
        }
        tabs.add("正文" to AiUi.label(text.take(2000), 15))
        tabs.add("原文" to AiUi.label(feat.text.take(500), 14))
        // 检索透明度：智能体调了什么工具、搜了什么
        val trace = StringBuilder()
        trace.append("🔍 原问题：").append(feat.text.take(120))
        trace.append(if (cfg.useSearch()) "\n🌐 联网：已开启（模型自主决定是否使用工具）"
        else "\n🌐 联网：未开启（仅用模型自身知识）")
        if (directUrl.isNotEmpty()) trace.append("\n🔗 直接抓取：").append(directUrl)
        if (retried) trace.append("\n🔁 首次请求失败（网络/限流类瞬时故障），已自动重试一次")
        if (out.rounds > 1) trace.append("\n🔄 推理轮次：").append(out.rounds).append(" 轮")
        if (out.toolCalls > 0) trace.append("\n🛠 工具调用：").append(out.toolCalls).append(" 次")
        for (s in out.steps) trace.append("\n　· ").append(s)
        if (out.items.isNotEmpty()) trace.append("\n📄 共命中 ").append(out.items.size).append(" 条搜索结果")
        tabs.add("检索" to AiUi.label(trace.toString(), 13))
        // 来源页：只在开了引用且有搜索结果时出现
        if (cfg.citationsOn() && out.items.isNotEmpty()) {
            val citeCells = ArrayList<JSONObject>()
            citeCells.add(AiUi.cell("以下 ${out.items.size} 条为本回答的检索来源（点按打开链接，长按复制地址）"))
            out.items.forEachIndexed { i, it ->
                citeCells.add(AiUi.cell(
                    "[${i + 1}] ${it.title}\n${it.url}",
                    // 点按打开浏览器（外链），不再只复制；仍可长按看地址
                    AiConst.OPEN_URL_PREFIX + it.url
                ))
            }
            tabs.add("来源" to AiUi.grid1(citeCells))
        }
        // 检索结果页：把原始搜索结果摊开
        if (out.items.isNotEmpty()) {
            val rawCells = ArrayList<JSONObject>()
            rawCells.add(AiUi.cell("本次检索原始结果（${out.items.size} 条，点按打开链接）"))
            out.items.forEachIndexed { i, it ->
                rawCells.add(AiUi.cell(
                    "${i + 1}. ${it.title}: ${it.snippet}",
                    AiConst.OPEN_URL_PREFIX + it.url
                ))
            }
            tabs.add("检索结果" to AiUi.grid1(rawCells))
        }
        // 用量页：区分「API 报的」与「本地估算」
        if (cfg.tokensOn()) {
            val lines = ArrayList<String>()
            val total = out.totalTokens
            if (out.usageReported && total > 0) {
                lines.add("🪙 用量（接口返回，账单口径）")
                lines.add("　输入 ${out.promptTokens} · 输出 ${out.completionTokens} · 合计 $total token")
                val money = AiUi.formatCost(AiUi.costOf(cfg, out.promptTokens, out.completionTokens))
                if (money.isNotEmpty()) lines.add("　$money（按你填的单价估算，接口不返回价格）")
                else lines.add("　费用未估算：插件设置里填「输入/输出单价」后可按 token 折算")
            } else {
                // 本地估算：按字符数折算（约 /1.6）
                val outChars = text.length
                val inChars = feat.system.length + feat.text.length
                val est = { n: Int -> if (n > 0) maxOf(1, (n / 1.6).toInt()) else 0 }
                val ep = est(inChars)
                val ec = est(outChars)
                lines.add("🪙 用量（本地估算，接口未返回 usage）")
                lines.add("　约 ${ep + ec} token（输入约 $ep / 输出约 $ec）")
                lines.add("　按字符数折算，与真实计费可能差 20%~40%；该端点不返回 usage。")
                val money = AiUi.formatCost(AiUi.costOf(cfg, ep, ec))
                if (money.isNotEmpty()) lines.add("　$money（估算的估算，仅供量级参考）")
            }
            lines.add("功能：$tag · 模型：${cfg.model()} · 轮次 ${out.rounds} · 工具 ${out.toolCalls} 次")
            tabs.add("用量" to AiUi.label(lines.joinToString("\n"), 14))
        }
        // 历史留存：直接写 store.json（不等宿主代劳），与脚本版同一份文件
        val limit = cfg.historyLimit()
        if (limit > 0) {
            val item = JSONObject()
                .put("t", System.currentTimeMillis())
                .put("feature", tag)
                .put("model", cfg.model())
                .put("q", feat.text.take(2000))
                .put("a", text.take(6000))
            if (out.totalTokens > 0) item.put("usage", "${out.totalTokens} token")
            AiContext.appendHistory(item, limit)
        }
        return AiUi.tabs(tabs)
    }
    // ===== 识图 =====
    private fun runVision(
        q: String, cfg: AiSettings, onProgress: ((String?) -> Unit)?,
        /** 指定要识的图片文件名（空 = 读剪贴板最近几张） */
        onlyName: String = "",
    ): String {
        // 【识图只能点图】必须带 img（图片剪贴板里那张图的文件名）——手机端
        // 「进图片剪贴板 → 点某张图的『识图』」这条链会带上它。不再有「不带 img
        // 就读剪贴板库最新两张」的旁路：那等于面板一打开就白拿用户的图。
        val imgs = if (onlyName.isNotEmpty()) {
            listOfNotNull(AiContext.imageDataUrlByName(onlyName))
        } else {
            emptyList()
        }
        if (imgs.isEmpty()) {
            return AiUi.err(
                if (onlyName.isEmpty()) "没指定要识哪张图。\n进「图片剪贴板」插件 → 点那张图的「识图」。"
                else "这张图读不出来了（可能已被删除）。\n回「图片剪贴板」重新挑一张。"
            ).toString()
        }
        val url = cfg.aiEndpoint()
        if (url.isBlank()) {
            return AiUi.err("AI 接口地址为空，无法识图。\n请到插件设置检查「AI 接口地址」。").toString()
        }
        onProgress?.invoke("正在识别图片…")
        val body = AiImage.buildVisionBody(cfg, imgs, q.ifEmpty { "请描述这张图片的内容" })
        val r = AiNet.request("ai", "POST", url, AiModel.authHeaders(cfg), body.toString())
        if (r.status != 200) {
            return AiUi.err("识图请求失败：" + describeFail(r)).toString()
        }
        val reply = AiModel.parseReply(r.body)
        reply.error?.let { return AiUi.err("识图失败：$it").toString() }
        var text = AiUi.stripWrap(reply.text)
        if (!cfg.mdSyntax()) text = AiUi.stripMarkdown(text)
        if (text.isEmpty()) return AiUi.err("模型没有返回图片描述。").toString()
        val feat = Feat("", q.ifEmpty { "（识图）" }, "识图")
        val out = AiAgent.Outcome(
            text = reply.text, rounds = 1,
            promptTokens = reply.promptTokens, completionTokens = reply.completionTokens,
            totalTokens = reply.totalTokens, usageReported = reply.usageReported,
        )
        return resultScreen("vision", "识图", feat, out, cfg, "").toString()
    }
    // ===== 生图 =====
    private fun runImageGen(q: String, cfg: AiSettings, onProgress: ((String?) -> Unit)?): String {
        val prompt = q.trim()
        if (prompt.isEmpty()) {
            return AiUi.err("输入框为空。先输入要画的内容（如「一只戴帽子的橘猫」）再打开生图。").toString()
        }
        // ── 第一轮：用对话模型把一句话补成视觉描述（开关开着 + 稿子短）──
        var finalPrompt = prompt
        if (AiImage.imgPromptRefineEnabled(cfg) && AiImage.shouldOptimizeImagePrompt(prompt)) {
            val chatUrl = cfg.aiEndpoint()
            if (chatUrl.isNotBlank()) {
                onProgress?.invoke("正在整理画面描述…")
                val body = JSONObject()
                    .put("model", cfg.model())
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", AiImage.IMG_PROMPT_REFINE_SYSTEM))
                        .put(JSONObject().put("role", "user").put("content", prompt)))
                    .put("stream", false)
                    .put("temperature", 0.6)
                    .put("max_tokens", 800)
                val r = AiNet.request("imgprompt", "POST", chatUrl, AiModel.authHeaders(cfg), body.toString())
                finalPrompt = AiImage.refinedImagePrompt(r, prompt)
            }
        }
        // ── 第二轮：生图 ──
        val genUrl = AiImage.imageGenEndpoint(cfg)
            ?: return AiUi.err(
                "AI 接口地址为空，无法生图。\n" +
                    "生图端点 = AI 地址去掉 /chat/completions 后接 /images/generations。"
            ).toString()
        onProgress?.invoke(
            if (finalPrompt != prompt) "正在按优化后的描述生成图片…" else "正在生成图片…"
        )
        val genBody = AiImage.buildImageGenBody(cfg, finalPrompt)
        val r = AiNet.request("imagegen", "POST", genUrl, AiImage.imageGenHeaders(cfg), genBody.toString())
        val promptNote = if (finalPrompt != prompt) listOf(
            AiUi.cell("　↳ 已用 AI 优化描述（原话：「${prompt.take(40)}${if (prompt.length > 40) "…" else ""}」）")
        ) else emptyList()
        if (r.status == 0) {
            return AiUi.err(
                "生图请求失败（网络层）：${r.error ?: "未知"}\n" +
                    "生图端点 = AI 地址去掉 /chat/completions 后接 /images/generations。\n" +
                    "注意：不是所有提供商都有生图端点（如 DeepSeek 没有）。"
            ).toString()
        }
        if (r.status != 200) {
            var gem = ""
            runCatching {
                val gd = JSONObject(r.body)
                gem = gd.optJSONObject("error")?.let { e ->
                    e.optString("message", "").ifEmpty { e.optString("msg", "") }
                } ?: gd.optString("message", "")
            }.onFailure { gem = r.body.take(120) }
            return AiUi.err(
                "生图接口 HTTP ${r.status}" + (if (gem.isNotEmpty()) "\n服务端：$gem" else "") +
                    "\n常见：模型名不支持生图、余额不足、该提供商无生图端点。"
            ).toString()
        }
        val gen = AiImage.parseImageGen(r.body)
        if (gen.error.isNotEmpty()) return AiUi.err(gen.error).toString()
        if (gen.url.isNotEmpty()) {
            val cells = ArrayList<JSONObject>()
            cells.add(AiUi.cell("🖼️ 生图完成，对端只返回了链接（未返回图片数据）："))
            cells.add(AiUi.cell(gen.url, gen.url))
            cells.add(AiUi.cell("想让图片直接插到输入框：换支持 b64_json 的生图端点。"))
            cells.addAll(promptNote)
            return AiUi.grid1(cells).toString()
        }
        // b64_json：内联图片格子（宿主解码缩略图 + 点按落盘直插）
        val cells = ArrayList<JSONObject>()
        cells.add(AiUi.cell("🖼️ 生图完成，点按图片 = 插入输入框"))
        cells.add(JSONObject().put("imageData", gen.b64).put("imageExt", gen.ext))
        cells.add(AiUi.cell("（目标 App 不支持直插时自动弹分享，可保存到相册）"))
        cells.addAll(promptNote)
        val root = AiUi.grid1(cells)
        // 生成成功才清空输入框（按这一帧里到底有没有图判断，而不是各分支自己记得挂）
        if (cfg["clearAfterGen"] == "true") root.put("autoClear", true)
        return root.toString()
    }
    // ===== 模型列表 / 连通性测试 =====
    private fun listModelsScreen(cfg: AiSettings, onProgress: ((String?) -> Unit)?): JSONObject {
        val url = cfg.aiEndpoint()
        if (url.isBlank()) {
            return AiUi.grid1(listOf(
                AiUi.cell("❌ 当前提供商没有可用的接口地址，无法拉取模型列表。"),
                AiUi.cell("　（「自定义」「Ollama」需要先在插件设置里填地址）"),
                AiUi.cell("← 返回", actCommit("back")),
            ))
        }
        onProgress?.invoke("正在拉取模型列表…")
        val base = url.replace(Regex("/chat/completions$", RegexOption.IGNORE_CASE), "")
        val r = AiNet.request("models", "GET", base + "/models", AiModel.authHeaders(cfg), null)
        val cur = cfg.model()
        val cells = ArrayList<JSONObject>()
        if (r.status == 0) {
            cells.add(AiUi.cell("❌ 拉取模型列表失败：${r.error ?: "网络错误"}"))
            AiNet.describe(r).split("\n").forEach { cells.add(AiUi.cell("　$it")) }
        } else if (r.status != 200) {
            var em = ""
            runCatching {
                val d = JSONObject(r.body)
                em = d.optJSONObject("error")?.let { e ->
                    e.optString("message", "").ifEmpty { e.optString("msg", "") }
                } ?: d.optString("message", "")
            }
            val hint = when (r.status) {
                401 -> "（密钥无效）"
                404 -> "（该商不提供 /models 接口，请手动填模型名）"
                else -> ""
            }
            cells.add(AiUi.cell("❌ 拉取失败（HTTP ${r.status}）$hint"))
            if (em.isNotEmpty()) cells.add(AiUi.cell("　服务端：${AiUi.preview(em, 100)}"))
        } else {
            val list = parseModelList(r.body)
            if (list.isEmpty()) {
                cells.add(AiUi.cell("⚠️ 接口返回了空列表，请手动填模型名。"))
            } else {
                cells.add(AiUi.cell("共 ${list.size} 个可用模型，点按即切换："))
                for (m in list.take(40)) {
                    cells.add(AiUi.cell((if (m == cur) "✓ " else "　") + m, AiUi.setOne("aiModel", m)))
                }
                if (list.size > 40) cells.add(AiUi.cell("　（仅显示前 40 个，共 ${list.size} 个）"))
            }
        }
        cells.add(AiUi.cell("← 返回（当前 $cur）", actCommit("back")))
        return AiUi.grid1(cells)
    }
    private fun parseModelList(body: String): List<String> {
        val d = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val arr = d.optJSONArray("data") ?: d.optJSONArray("models") ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val it = arr.opt(i)
            val name = when (it) {
                is String -> it
                is JSONObject -> it.optString("id", "").ifEmpty {
                    it.optString("name", "").ifEmpty { it.optString("model", "") }
                }
                else -> ""
            }
            if (name.isNotEmpty()) out.add(name)
        }
        return out.toList()
    }
    /** 连通性测试：真实发一次最小请求，看实际发往哪、回什么 */
    private fun probeScreen(cfg: AiSettings, onProgress: ((String?) -> Unit)?): JSONObject {
        val url = cfg.aiEndpoint()
        if (url.isBlank()) {
            return AiUi.grid1(listOf(
                AiUi.cell("❌ 接口地址为空，无法测试。"),
                AiUi.cell("　「自定义」「Ollama」需先在插件设置里填地址。"),
                AiUi.cell("← 返回", actCommit("allSettings")),
            ))
        }
        onProgress?.invoke("正在测试连接…")
        val body = JSONObject()
            .put("model", cfg.model())
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
            .put("max_tokens", 1)
        val r = AiNet.request("panel-probe", "POST", url, AiModel.authHeaders(cfg), body.toString())
        val cells = ArrayList<JSONObject>()
        cells.add(AiUi.cell("测试地址：$url"))
        cells.add(AiUi.cell("模型：${cfg.model()}"))
        if (r.status == 200) {
            val reply = AiModel.parseReply(r.body)
            if (reply.error != null) {
                cells.add(AiUi.cell("⚠️ 接口通，但回包里带错：${reply.error}"))
            } else {
                cells.add(AiUi.cell("✅ 连通：HTTP 200，服务端正常应答"))
                cells.add(AiUi.cell("　回包含：${if (reply.text.isNotEmpty()) "正文" else "空正文"}" +
                    (if (reply.reasoning.isNotEmpty()) " / 思考内容" else "")))
            }
        } else if (r.status == 0) {
            cells.add(AiUi.cell("❌ 请求未发出/未完成"))
            AiNet.describe(r).split("\n").forEach { cells.add(AiUi.cell("　$it")) }
        } else {
            cells.add(AiUi.cell("❌ HTTP ${r.status}"))
            cells.add(AiUi.cell("　服务端：${AiUi.preview(r.body, 200)}"))
        }
        cells.add(AiUi.cell("← 返回", actCommit("allSettings")))
        return AiUi.grid1(cells)
    }
    /** 失败统一描述（网络 / HTTP） */
    private fun describeFail(r: AiNet.Resp): String =
        if (r.status == 0) AiNet.describe(r)
        else "HTTP ${r.status}\n" + r.body.take(400)
}
