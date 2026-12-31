/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
/**
 * 面板各屏：首屏 / 历史 / 全部设置 / act 子屏（选提供商 / 配置槽 / 托底 / 走向）。
 *
 * ## 移植原则
 *
 * 与 plugin.js 的 entryScreen / historyScreen / allSettingsScreen / actScreen
 * 等函数**逐条对应**：文案、格子顺序、✓ 标记、commit 值保持一致。
 * 用户看习惯了的东西，换个实现方式就不该变样。
 *
 * ## 为什么 native 版本能砍掉一半分支
 *
 * 脚本版每屏要看 netResponses 的 id 判断「现在是哪一轮」（renderPanel 里的
 * aiResp / searchResp / refineResp…），因为它的每轮渲染都必须先返回「我要发请求」
 * 再由宿主回喂。原生插件自己能把请求发完再返回结果，所以这里没有
 * 「响应回来了吗」这类判断——上去就是终态。
 */
internal object AiScreens {
    // ===== 关键词前缀 / 命令动作 =====
    /**
     * 输入框开头的关键词前缀（ss / ai）。返回 null 或 Keyword。
     *
     * 匹配规则：前缀 + 一个空格 + 任意内容；空格只吃一个（多余空格属于要搜的内容）；
     * 大小写不敏感；全角空格也认。开关关掉的前缀返回 null——原文原样走下去，
     * 绝不只关搜索却把文字吃掉。
     */
    fun parseKeyword(raw: String?, cfg: AiSettings): Keyword? {
        val s = raw ?: ""
        val lead = s.replace(Regex("^[\\s\\u3000]+"), "")
        val m = Regex("^(ss|ai)[ \\u3000]([\\s\\S]*)$", RegexOption.IGNORE_CASE).find(lead) ?: return null
        val kw = m.groupValues[1].lowercase()
        val on = if (kw == "ss") cfg.kwSsOn() else cfg.kwAiOn()
        if (!on) return null
        val text = m.groupValues[2].replace(Regex("^[\\s\\u3000]+|[\\s\\u3000]+$"), "")
        if (text.isEmpty()) return null
        return if (kw == "ss") Keyword("chat", text, "搜索", true)
        else Keyword("chat", text, "问 AI", false)
    }
    /** 宿主透传的命令动作（ask/search）→ 关键词对象。命令优先于关键词。 */
    fun cmdActionToKw(cmdAction: String?, text: String?): Keyword? {
        val a = (cmdAction ?: "").lowercase()
        val body = (text ?: "").replace(Regex("^[\\s\\u3000]+|[\\s\\u3000]+$"), "")
        if (a.isEmpty() || body.isEmpty()) return null
        return when (a) {
            "search" -> Keyword("chat", body, "搜索", true)
            "ask" -> Keyword("chat", body, "问 AI", false)
            else -> null
        }
    }
    data class Keyword(val feature: String, val text: String, val label: String, val forceSearch: Boolean)
    // ===== 首屏 =====
    /**
     * 首屏：只放「正在打字时要做的事」。
     *
     *   A. 功能入口（对话/词典/回复/润色/识图/生图/导入图片）
     *   B. 三个高频切换（联网 / 换模型 / 润色文风）
     *
     * 其余（token、提示词、托底、密钥）全部收在「全部设置」与 App 设置页。
     * 判断标准只有一条：这次打字过程中会不会再改一次？
     */
    fun entryScreen(query: String, clipboard: String, cfg: AiSettings): JSONObject {
        val hasAiKey = cfg["aiKey"].trim().isNotEmpty() || cfg["aiProvider"] == "ollama"
        val style = cfg["polishStyle"].ifEmpty { "通用" }
        val styleLabel = if (style == "custom") "自定义" else style
        val useSearch = cfg.useSearch()
        val spKey = cfg["searchProvider"]
        val poolSize = AiSearch.parsePool(cfg).size
        val spLabel = if (poolSize > 0)
            "池 $poolSize 家·" + (if (cfg["searchStrategy"] == "order") "按顺序" else "随机分摊")
        else SEARCH_LABEL[spKey] ?: spKey
        val spMissKey = poolSize == 0 && spKey in SEARCH_NEEDS_KEY && cfg["searchKey"].trim().isEmpty()
        val model = cfg.model()
        val provKey = cfg["aiProvider"].ifEmpty { "deepseek" }
        val provLabel = PROVIDER_LABEL[provKey] ?: provKey
        val cells = ArrayList<JSONObject>()
        // ── A. 功能入口 ──
        // 任务中心：只在「有任务进行中」或「有未读结果」时才出现——
        // 没有任务时这个入口整条隐藏，不占首页版面（用户口径：没东西就别显示）。
        val runN = AiTasks.runningCount()
        val unreadN = AiTasks.unreadCount()
        if (runN > 0 || unreadN > 0) {
            cells.add(
                AiUi.cell(
                    when {
                        runN > 0 && unreadN > 0 -> "🔄 $runN 个任务进行中 · 🔔 $unreadN 条新结果　点此查看"
                        runN > 0 -> "🔄 $runN 个任务进行中　点此查看 / 停止"
                        else -> "🔔 $unreadN 条新结果　点此查看"
                    },
                    AiPanel.actCommit("tasks")
                )
            )
        }
        cells.add(AiUi.cell(
            if (query.isNotEmpty()) "💬 对话·智能体：问「${AiUi.preview(query, 14)}」" else "💬 对话·智能体（输入框为空）",
            AiPanel.featureCommit("chat")
        ))
        cells.add(AiUi.cell(
            if (query.isNotEmpty()) "📖 词典：查「${AiUi.preview(query, 14)}」" else "📖 词典（输入框为空）",
            AiPanel.featureCommit("dict")
        ))
        // 剪贴板通道已封堵（见 AiContext.clipboardText）：回复改成读**输入框**里的文本，
        // 不再自动拿用户复制过的东西。
        cells.add(AiUi.cell(
            if (query.isNotEmpty()) "💬 回复：分析输入框「${AiUi.preview(query, 14)}」"
            else "💬 回复（输入框为空，先粘贴/输入要回复的那段）",
            AiPanel.featureCommit("reply")
        ))
        cells.add(AiUi.cell(
            if (query.isNotEmpty()) "✨ 润色【$styleLabel】输入框全文"
            else "✨ 润色【$styleLabel】（输入框为空）",
            AiPanel.featureCommit("polish")
        ))
        // ── 识图：**入口改成「先进图片剪贴板，再挑一张识图」** ──
        //
        // 【为什么不再直接读剪贴板库】原来这里点下去就自动把图片剪贴板里最新两张
        // 拿去识图——用户不知道发了哪张、也不知道有没有发。现在改成两步：
        //   点这里 → 打开图片剪贴板插件 → 用户自己点某张图的「识图」
        //   → 那条通道只带**那一张**文件名过来（AiContext.imageDataUrlByName）。
        // 没有「整库注入」的旁路，也就没有「面板一渲染就白拿两张图」。
        cells.add(AiUi.cell(
            "👁️ 识图：进图片剪贴板挑一张 → 点「识图」",
            AiConst.OPEN_CLIP_IMAGES
        ))
        cells.add(AiUi.cell(
            if (query.isNotEmpty()) "🎨 生图：画「${AiUi.preview(query, 14)}」"
            else "🎨 生图（输入框为空，先输入要画的内容）",
            AiPanel.featureCommit("imagegen")
        ))
        cells.add(AiUi.cell("📥 导入图片：从相册 / 文件管理器选（存入剪贴板库）", AiConst.IMPORT_PREFIX))
        // ── B. 高频切换 ──
        cells.add(AiUi.cell(
            (if (useSearch) "🌐 联网：开" else "🌐 联网：关") +
                (if (spKey.isNotEmpty() && spKey != "none") "（$spLabel）" else "") +
                (if (spMissKey) " ⚠️缺密钥" else "") +
                (if (useSearch) "　点此关" else "　点此开"),
            AiUi.setOne("useSearch", if (useSearch) "false" else "true")
        ))
        val pf = cfg.profiles()
        val activeIdx = pf.active.toIntOrNull() ?: 0
        val slotName = pf.slots.getOrNull(activeIdx)?.name ?: ""
        cells.add(AiUi.cell(
            "🧠 " + (if (slotName.isNotEmpty()) "$slotName · " else "") + provLabel +
                (if (model.isNotEmpty()) " · $model" else "（模型名未填）") + "　点此换",
            AiPanel.actCommit(if (pf.slots.isNotEmpty()) "profiles" else "pickProvider")
        ))
        cells.add(AiUi.cell(
            "✏️ 润色风格：$styleLabel　点此换",
            AiPanel.actCommit("pickStyle")
        ))
        // ── 只在会阻断使用时才提醒 ──
        if (!hasAiKey) cells.add(AiUi.cell("⚠️ 未填 AI 密钥 → 插件设置里填「AI 密钥」"))
        if (AiUi.aiEndpointSource(cfg) == "missing") {
            cells.add(AiUi.cell(
                if (cfg["aiProvider"] == "ollama")
                    "⚠️ Ollama 未填地址 → 填电脑局域网 IP（如 192.168.1.10:11434）"
                else "⚠️ 自定义提供商未填接口地址 → 插件设置里填完整端点"
            ))
        }
        AiUi.modelMismatch(cfg)?.let { cells.add(AiUi.cell("⚠️ $it")) }
        // ── 历史记录入口 ──
        val histN = AiContext.history().length()
        cells.add(AiUi.cell(
            "📚 历史记录" + (if (histN > 0) "（$histN 条）" else "（空）") + "　点此查看",
            AiPanel.actCommit("history")
        ))
        cells.add(AiUi.cell(
            "⚙ 全部设置（密钥 / token / 搜索 / 引用 / 提示词 / 托底）",
            AiPanel.actCommit("allSettings")
        ))
        cells.add(AiUi.cell("v" + AiConst.VERSION + " · 首屏只放常改项，其余在设置页"))
        return AiUi.grid1(cells)
    }
    // ===== 历史记录 =====
    fun historyScreen(cfg: AiSettings): JSONObject {
        val hist = AiContext.history()
        val cells = ArrayList<JSONObject>()
        if (hist.length() == 0) {
            cells.add(AiUi.cell("📚 历史记录为空"))
            cells.add(AiUi.cell("每次拿到 AI 回答会自动存一条（问题/回答/模型/时间）。"))
            cells.add(AiUi.cell("← 返回", AiPanel.actCommit("back")))
            return AiUi.grid1(cells)
        }
        cells.add(AiUi.cell("📚 共 ${hist.length()} 条（倒序，最新在前）　点条目看详情"))
        for (i in hist.length() - 1 downTo 0) {
            val h = hist.optJSONObject(i) ?: continue
            val ts = AiUi.shortTime(h.optLong("t", 0L))
            val q = h.optString("q", "")
            val a = h.optString("a", "")
            val model = h.optString("model", "")
            cells.add(AiUi.cell(
                "▸ $ts ${h.optString("feature", "")}" + (if (model.isNotEmpty()) " · $model" else "") +
                    "\n　问：${q.take(24)}" + (if (q.length > 24) "…" else "") +
                    "\n　答：${a.take(40)}" + (if (a.length > 40) "…" else ""),
                AiPanel.actCommit("histDetail", idx = i)
            ))
        }
        cells.add(AiUi.cell("🗑 清空历史记录", AiPanel.actCommit("histClear")))
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("back")))
        return AiUi.grid1(cells)
    }
    fun histDetailScreen(idx: Int): JSONObject {
        val hist = AiContext.history()
        val h = hist.optJSONObject(idx) ?: return historyScreen(AiSettings.load().withActiveProfile())
        val cells = ArrayList<JSONObject>()
        cells.add(AiUi.cell(
            "📚 ${AiUi.longTime(h.optLong("t", 0L))} · ${h.optString("feature", "")} · ${h.optString("model", "")}"
        ))
        cells.add(AiUi.cell("【问题】" + h.optString("q", "")))
        cells.add(AiUi.cell("【回答】" + h.optString("a", "")))
        if (h.optString("usage", "").isNotEmpty()) cells.add(AiUi.cell("【用量】" + h.optString("usage", "")))
        cells.add(AiUi.cell("← 返回历史", AiPanel.actCommit("history")))
        return AiUi.grid1(cells)
    }
    // ===== 默认提示词一览 =====
    /**
     * 每个提示词设置的「默认值」原文。
     *
     * 用户此前只能看到设置页里一个空白输入框 + 一句「留空用内置默认」——
     * 默认到底写了什么完全看不见，也就没法判断要不要改。这里把它摊开。
     */
    fun defaultPromptsScreen(cfg: AiSettings): JSONObject {
        val cells = ArrayList<JSONObject>()
        cells.add(AiUi.cell("📝 内置默认提示词（设置页留空时生效）"))
        cells.add(AiUi.cell(
            "对话提示词（chatPrompt）" +
                (if (cfg["chatPrompt"].isNotEmpty()) " · 你现在填了自定义，下面这份不生效" else "") +
                "\n" + DEFAULT_CHAT_RULES
        ))
        cells.add(AiUi.cell(
            "词典提示词（dictPrompt）" +
                (if (cfg["dictPrompt"].isNotEmpty()) " · 你现在填了自定义，下面这份不生效" else "") +
                "\n" + DEFAULT_DICT_PROMPT
        ))
        cells.add(AiUi.cell(
            "润色提示词基础（polishPrompt）" +
                (if (cfg["polishStyle"] == "custom" && cfg["polishCustomPrompt"].isNotEmpty())
                    " · 你现在填了自定义，下面这份不生效" else "") +
                "\n" + POLISH_BASE_PROMPT
        ))
        val styleKeys = POLISH_STYLES.keys.filter { it != "custom" }
        if (styleKeys.isNotEmpty()) {
            val sb = StringBuilder("润色分风格附加语（选了哪个风格，就在基础提示后接哪段）")
            for (k in styleKeys) sb.append("\n· ").append(k).append("：").append(POLISH_STYLES[k].orEmpty())
            cells.add(AiUi.cell(sb.toString()))
        }
        cells.add(AiUi.cell(
            "回复提示词（replyPrompt）—— 无论你填没填，每次都会自动拼上这一段" +
                "\n" + REPLY_INPUT_NOTE
        ))
        cells.add(AiUi.cell(
            "识图提示词（visionPrompt）" +
                (if (cfg["visionPrompt"].isNotEmpty()) " · 你现在填了自定义，下面这份不生效" else "") +
                "\n" + AiImage.DEFAULT_VISION_PROMPT
        ))
        cells.add(AiUi.cell(
            "人设（persona.md，APK 自带那份）\n" + AiPersona.defaultText().ifEmpty { "（读取失败）" }
        ))
        cells.add(AiUi.cell("回答增强提示词（enhancePrompt）\n默认留空：不加任何基调要求。"))
        cells.add(AiUi.cell(
            "　以上都是「内置于代码」的默认值：\n" +
                "　要改就到「插件列表 → AI 助手 → 插件设置」对应项里写，\n" +
                "　写了自己那份就不再用默认。"
        ))
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("allSettings")))
        return AiUi.grid1(cells)
    }
    // ===== 全部设置一览 =====
    fun allSettingsScreen(cfg: AiSettings): JSONObject {
        val cells = ArrayList<JSONObject>()
        val prov = cfg["aiProvider"].ifEmpty { "deepseek" }
        val spKey = cfg["searchProvider"]
        val useSearch = cfg.useSearch()
        val refineOn = cfg.refineOn()
        val mdKeep = cfg.mdSyntax()
        val citeOn = cfg.citationsOn()
        val tokOn = cfg.tokensOn()
        val mt = cfg.maxTokens()
        val style = cfg["polishStyle"].ifEmpty { "通用" }
        val pf = cfg.profiles()
        val activeIdx = (pf.active.toIntOrNull() ?: 0).coerceAtLeast(0)
        val fbWant = cfg["fallbackSlot"].trim().toIntOrNull() ?: 0
        val slotName = pf.slots.getOrNull(activeIdx)?.name ?: ""
        // ── ① 模型与密钥 ──
        cells.add(AiUi.cell("① 模型与密钥"))
        cells.add(AiUi.cell("提供商：${PROVIDER_LABEL[prov] ?: prov}　点此更换", AiPanel.actCommit("pickProvider")))
        cells.add(AiUi.cell("模型名：${cfg.model().ifEmpty { "（未填）" }}　点此拉列表选", AiPanel.actCommit("listModels")))
        cells.add(AiUi.cell("接口地址：${cfg.aiEndpoint().ifEmpty { "（未配 → 无法请求）" }}"))
        cells.add(AiUi.cell("密钥：" + if (cfg["aiKey"].isNotEmpty()) "已填（…${cfg["aiKey"].takeLast(4)}）" else "未填"))
        cells.add(AiUi.cell(
            "最大回复 token：$mt　点此切（2000→3000→4000）",
            AiUi.setOne("aiMaxTokens", (if (mt >= 4000) 2000 else if (mt >= 3000) 4000 else 3000).toString())
        ))
        cells.add(AiUi.cell("　推理型模型思维链很吃配额；低于 2000 常常「只有思考、没有正文」。"))
        // ── ② 多配置与托底 ──
        cells.add(AiUi.cell("② 多配置与托底"))
        cells.add(AiUi.cell(
            "配置槽：" + (if (pf.slots.isNotEmpty()) "${pf.slots.size} 套 · 当前「$slotName」" else "未启用（用上面这套）") +
                "　点此管理",
            AiPanel.actCommit("profiles")
        ))
        cells.add(AiUi.cell(
            "托底：" + (if (fbWant > 0 && pf.slots.getOrNull(fbWant - 1) != null)
                "「${pf.slots[fbWant - 1].name}」（主配置失败时切它）" else "未启用（失败直接报错）") + "　点此指定",
            AiPanel.actCommit("pickFallback")
        ))
        cells.add(AiUi.cell("　托底只切你指定的那一个，绝不自动往后顺延——避免替你花钱。"))
        // ── ③ 联网搜索 ──
        cells.add(AiUi.cell("③ 联网搜索"))
        cells.add(AiUi.cell(
            (if (useSearch) "✓ " else "　") + "联网搜索：" + (if (useSearch) "开" else "关"),
            AiUi.setOne("useSearch", if (useSearch) "false" else "true")
        ))
        cells.add(AiUi.cell("搜索提供商：${SEARCH_LABEL[spKey] ?: "未选"}　点此更换", AiPanel.actCommit("pickSearch")))
        val pool = AiSearch.parsePool(cfg)
        cells.add(AiUi.cell(
            "搜索池：" + if (pool.isNotEmpty())
                "${pool.size} 家 · " + (if (cfg["searchStrategy"] == "order")
                    "按顺序（失败换下一家）" else "随机分摊（负载均衡）")
            else "未配（在插件设置「③ 联网搜索」里填）"
        ))
        cells.add(AiUi.cell("搜索密钥：" + if (cfg["searchKey"].isNotEmpty()) "已填" else "未填（AnySearch/SearXNG 可留空）"))
        cells.add(AiUi.cell("搜索地址：" + cfg["searchUrl"].ifEmpty {
            if (spKey == "anysearch") "默认 api.anysearch.com" else "（未填）"
        }))
        cells.add(AiUi.cell(
            (if (refineOn) "✓ " else "　") + "AI 优化搜索词：" + (if (refineOn) "开" else "关"),
            AiUi.setOne("refineQuery", if (refineOn) "false" else "true")
        ))
        cells.add(AiUi.cell("　开：长句先改写成检索式（多一轮，慢十几秒）；短句自动跳过。"))
        // ── ④ 回答增强 ──
        cells.add(AiUi.cell("④ 回答增强"))
        cells.add(AiUi.cell(
            (if (mdKeep) "✓ " else "　") + "保留 Markdown：" + (if (mdKeep) "开" else "关（纯文本）"),
            AiUi.setOne("mdSyntax", if (mdKeep) "false" else "true")
        ))
        cells.add(AiUi.cell("　关 ＝ 自动剥掉 **加粗**、标题、列表符号，适合直接粘进聊天框。"))
        cells.add(AiUi.cell(
            (if (citeOn) "✓ " else "　") + "联网引用编号：" + (if (citeOn) "开" else "关"),
            AiUi.setOne("withCitations", if (citeOn) "false" else "true")
        ))
        cells.add(AiUi.cell("　开：回答标注 [1][2]，结果页多「来源」页可核对原始链接。"))
        cells.add(AiUi.cell(
            (if (tokOn) "✓ " else "　") + "token 计数与费用：" + (if (tokOn) "开" else "关"),
            AiUi.setOne("showTokens", if (tokOn) "false" else "true")
        ))
        cells.add(AiUi.cell("　开：结果页多「用量」页，显示 token 与估算金额。"))
        val pinAll = AiUi.priceOf(cfg, false)
        val poutAll = AiUi.priceOf(cfg, true)
        cells.add(AiUi.cell(
            "输入单价：" + (pinAll?.let { "$it 元/百万" } ?: "未填") +
                " · 输出单价：" + (poutAll?.let { "$it 元/百万" } ?: "未填")
        ))
        cells.add(AiUi.cell(
            if (pinAll == null && poutAll == null)
                "　两项都未填 → 用量页只报 token，不报金额（不编价格）。"
            else "　用量页金额 = 单价 × token 的估算值（接口不返回价格）。"
        ))
        cells.add(AiUi.cell("　↳ 单价是文本项，到插件设置「④ 回答增强」里改。"))
        // ── ⑤ 润色与提示词 ──
        cells.add(AiUi.cell("⑤ 润色与提示词"))
        cells.add(AiUi.cell("润色风格：" + (if (style == "custom") "自定义" else style) + "　点此换", AiPanel.actCommit("pickStyle")))
        cells.add(AiUi.cell("自定义润色提示词：" + (if (cfg["polishCustomPrompt"].isNotEmpty()) "已填（${cfg["polishCustomPrompt"].length} 字）" else "未填")))
        cells.add(AiUi.cell("对话提示词：" + (if (cfg["chatPrompt"].isNotEmpty()) "自定义（${cfg["chatPrompt"].length} 字）" else "默认")))
        cells.add(AiUi.cell("词典提示词：" + (if (cfg["dictPrompt"].isNotEmpty()) "自定义（${cfg["dictPrompt"].length} 字）" else "默认")))
        cells.add(AiUi.cell("回复提示词：" + (if (cfg["replyPrompt"].isNotEmpty()) "自定义（${cfg["replyPrompt"].length} 字）" else "默认")))
        val ep = cfg["enhancePrompt"].trim()
        cells.add(AiUi.cell("回答增强提示词：" + (if (ep.isNotEmpty()) "已填（${ep.length} 字）" else "未填（只用内置规则）")))
        cells.add(AiUi.cell("　↑ 注入所有功能的 system 末尾；「先给结论」「多用例子」这类偏好\n　写这里，不必每次在输入框重复。与 ④ 的三个开关互补。"))
        cells.add(AiUi.cell(
            "👀 看内置默认提示词到底写了什么（对话/词典/润色/回复/识图/人设）",
            AiPanel.actCommit("defaultPrompts")
        ))
        cells.add(AiUi.cell("　地址/密钥/提示词是长文本，面板没有输入框 → 到\n　「插件列表 → AI 助手 → 插件设置」里改。"))
        cells.add(AiUi.cell("　↳ 打开连通性测试（真实发一次请求，看实际发往哪）", AiPanel.actCommit("probe")))
        // ── ⑥ 图片 ──
        cells.add(AiUi.cell("⑥ 图片（实验性）"))
        // 「读剪贴板图片」这个开关已删：整库读图的通道没了，开关留着只会骗人。
        // 图片现在只能从「图片剪贴板」点某张图的「识图」送出去。
        cells.add(AiUi.cell("识图入口：图片剪贴板 → 点某张图的「识图」（不再整库读图）"))
        val vMax = visionMaxImages(cfg)
        cells.add(AiUi.cell("识图张数：$vMax 张　点此切（1 ↔ 2）", AiUi.setOne("visionMaxImages", if (vMax >= 2) "1" else "2")))
        cells.add(AiUi.cell("　2 张 = 可对比/找不同，但按张计费；1 张 = 只发最新那张，省一半。"))
        cells.add(AiUi.cell("识图提示词：" + (if (cfg["visionPrompt"].isNotEmpty()) "自定义（${cfg["visionPrompt"].length} 字）" else "默认")))
        val imgProv = imgProviderKey(cfg)
        cells.add(AiUi.cell(
            "生图提供商：${IMG_PROVIDER[imgProv]?.label ?: imgProv}　点此换",
            AiPanel.actCommit("pickImgProvider")
        ))
        cells.add(AiUi.cell("生图模型：${resolveImageGenModel(cfg)}　点此选常用", AiPanel.actCommit("listImgModels")))
        cells.add(AiUi.cell("生图端点：${imageGenEndpoint(cfg) ?: "（未配 → 无法生图）"}"))
        cells.add(AiUi.cell("生图密钥：" + if (cfg["imageGenKey"].isNotEmpty()) "单独填了" else "复用 AI 密钥"))
        val opt = imgPromptRefineEnabled(cfg)
        cells.add(AiUi.cell(
            (if (opt) "✓ " else "　") + "生图前用 AI 优化提示词：" + (if (opt) "开" else "关"),
            AiUi.setOne("imageGenOptimizePrompt", if (opt) "off" else "on")
        ))
        cells.add(AiUi.cell("　开：一句话先补成画面描述（外观/环境/构图/光线）再画；\n　超 80 字的详细提示词不改写；优化失败一律退回原话，不会画不出图。"))
        for (pk in IMG_PARAM_DEFS.keys) {
            cells.add(AiUi.cell("${imgParamRowText(pk, cfg)}　点此选", AiPanel.actCommit("imgParam", extra = JSONObject().put("key", pk))))
        }
        cells.add(AiUi.cell("随机种子：" + (cfg["imageGenSeed"].trim().ifEmpty { "未填（每次都不一样）" }) + "　↳ 到设置页改"))
        cells.add(AiUi.cell("反向提示词：" + (if (cfg["imageGenNegative"].trim().isNotEmpty()) "已填（${cfg["imageGenNegative"].length} 字）" else "未填") + "　↳ 到设置页改"))
        if (cfg["imageGenExtra"].trim().isNotEmpty() || cfg["imageGenSizeCustom"].trim().isNotEmpty()) {
            cells.add(AiUi.cell("　↳ 检测到旧版「额外参数 / 自定义尺寸」有值，仍会生效；想清掉去设置页清空。"))
        }
        cells.add(AiUi.cell("　↳ 生图地址/密钥/模型名是长文本 → 到插件设置「⑥ 图片」组改。"))
        // ── ⑦ 历史记录 ──
        val histLimit = cfg["historyLimit"].ifEmpty { "100" }
        cells.add(AiUi.cell("⑦ 历史记录"))
        cells.add(AiUi.cell(
            "留存条数：" + (if (histLimit == "0") "关闭" else "$histLimit 条") + "　点此切",
            AiUi.setOne("historyLimit", AiUi.nextHistoryLimit(histLimit))
        ))
        cells.add(AiUi.cell("　每次拿到 AI 回答自动存一条（问题/回答/模型/时间），存插件目录，升级不丢。"))
        // ── ⑧ 关键词前缀 ──
        val ssOn = cfg.kwSsOn()
        val aiOn = cfg.kwAiOn()
        cells.add(AiUi.cell("⑧ 关键词前缀"))
        cells.add(AiUi.cell(
            (if (ssOn) "✓ " else "　") + "「ss 内容」直接搜索：" + (if (ssOn) "开" else "关"),
            AiUi.setOne("kwSS", if (ssOn) "false" else "true")
        ))
        cells.add(AiUi.cell(
            (if (aiOn) "✓ " else "　") + "「ai 内容」直接问 AI：" + (if (aiOn) "开" else "关"),
            AiUi.setOne("kwAI", if (aiOn) "false" else "true")
        ))
        cells.add(AiUi.cell("　开：输入框以「前缀 + 一个空格」开头就直接跑，无视联网开关；\n　关：这两个词当普通文字，内容一个字都不少。"))
        cells.add(AiUi.cell("　用法不再写在首屏了（常驻提示会被无视），只在插件设置这一组里。"))
        // ── ⑨ 智能体 ──
        val agentRounds = cfg.agentMaxRounds()
        val agentToolsOn = cfg.agentToolsOn()
        cells.add(AiUi.cell("⑨ 智能体"))
        cells.add(AiUi.cell(
            (if (agentToolsOn) "✓ " else "　") + "允许调工具：" + (if (agentToolsOn) "开" else "关"),
            AiUi.setOne("agentTools", if (agentToolsOn) "false" else "true")
        ))
        cells.add(AiUi.cell("　开：模型可自主调用 web_search / read_page / 插件工具（需联网搜索已开）。"))
        val agentRetry = cfg.agentRetryOn()
        cells.add(AiUi.cell(
            (if (agentRetry) "✓ " else "　") + "失败自动重试一次：" + (if (agentRetry) "开" else "关"),
            AiUi.setOne("agentRetry", if (agentRetry) "false" else "true")
        ))
        cells.add(AiUi.cell("　开：请求报错且零正文时自动重跑一次（网络闪断/限流常能救回，只重一次）。"))
        cells.add(AiUi.cell(
            "最大推理轮次：$agentRounds 轮　点此切（6 ↔ 8 ↔ 12）",
            AiUi.setOne("agentMaxRounds", if (agentRounds >= 12) "6" else if (agentRounds >= 8) "12" else "8")
        ))
        cells.add(AiUi.cell("　越高越能深入检索（改写→搜→读→再搜→答），但一次提问的请求数与费用也越高。"))
        // ── ⑩ 记忆 ──
        val memLong = cfg.memLongOn()
        val memSession = cfg.memSessionOn()
        val sessN = runCatching { AiMemory.session("chat").size }.getOrDefault(0)
        val factN = runCatching {
            val f = File(AiContext.pluginDir(), "memory.json")
            if (f.isFile) JSONObject(f.readText(Charsets.UTF_8)).optJSONArray("facts")?.length() ?: 0 else 0
        }.getOrDefault(0)
        cells.add(AiUi.cell("⑩ 记忆（实验性）"))
        cells.add(AiUi.cell(
            (if (memSession) "✓ " else "　") + "会话记忆：" + (if (memSession) "开" else "关") +
                (if (sessN > 0) "（对话会话 $sessN 条）" else ""),
            AiUi.setOne("memSession", if (memSession) "false" else "true")
        ))
        cells.add(AiUi.cell("　开：同一功能关面板再开，模型记得上一轮聊过什么；超限自动压缩为摘要。"))
        cells.add(AiUi.cell(
            (if (memLong) "✓ " else "　") + "长期事实记忆：" + (if (memLong) "开" else "关") +
                (if (factN > 0) "（已记 $factN 条）" else ""),
            AiUi.setOne("memLong", if (memLong) "false" else "true")
        ))
        cells.add(AiUi.cell("　开：从对话里沉淀用户偏好/事实（如「喜欢日文歌」），下次问相关话题直接知道。"))
        cells.add(AiUi.cell("🗑 清空全部记忆（会话 + 事实）", AiPanel.actCommit("memClear")))
        // ── ⑪ 执行统计 ──
        val runN = AiEval.runs().size
        cells.add(AiUi.cell("⑪ 执行统计"))
        cells.add(AiUi.cell(
            (if (runN > 0) "📊 已记录 $runN 次执行（成功率 / 轮次 / 耗时 / token）" else "📊 尚无执行记录") + "　点此查看",
            AiPanel.actCommit("metrics")
        ))
        cells.add(AiUi.cell("　每次对话/词典/回复/润色自动记一条；只记数字不记内容，最多留 200 条。"))
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("back")))
        return AiUi.grid1(cells)
    }
    // ===== act 子屏 =====
    fun pickProviderScreen(cfg: AiSettings): JSONObject {
        val cur = cfg["aiProvider"].ifEmpty { "deepseek" }
        val cells = ArrayList<JSONObject>()
        for ((k, label) in PROVIDER_LABEL) {
            cells.add(AiUi.cell(
                (if (k == cur) "✓ " else "　") + "$label（$k）",
                // 换商必须同时清模型名：否则上一家的模型名会跟着走到新商，直接 404
                AiUi.setMany("aiProvider" to k, "aiModel" to "")
            ))
        }
        cells.add(AiUi.cell("← 返回（当前 ${PROVIDER_LABEL[cur] ?: cur}）", AiPanel.actCommit("back")))
        return AiUi.grid1(cells)
    }
    fun pickSearchScreen(cfg: AiSettings): JSONObject {
        val cur = cfg["searchProvider"]
        val cells = ArrayList<JSONObject>()
        for ((k, label) in SEARCH_LABEL) {
            cells.add(AiUi.cell(
                (if (k == cur) "✓ " else "　") + "$label（$k）",
                if (k == "none") AiUi.setOne("searchProvider", k)
                // 选了具体提供商就顺手打开联网开关——「选了却忘了开」是最高频的困惑
                else AiUi.setMany("searchProvider" to k, "useSearch" to "true")
            ))
        }
        cells.add(AiUi.cell("　「自定义」在插件设置填地址；搜索池（多家负载均衡）也在那里配"))
        val ps = AiSearch.parsePool(cfg)
        val curText = if (ps.isNotEmpty())
            "池 ${ps.size} 家·" + (if (cfg["searchStrategy"] == "order") "按顺序" else "随机分摊")
        else SEARCH_LABEL[cur] ?: "未选"
        cells.add(AiUi.cell("← 返回（当前 $curText）", AiPanel.actCommit("back")))
        return AiUi.grid1(cells)
    }
    fun pickImgProviderScreen(cfg: AiSettings): JSONObject {
        val icur = imgProviderKey(cfg)
        val cells = ArrayList<JSONObject>()
        for ((k, def) in IMG_PROVIDER) {
            cells.add(AiUi.cell(
                (if (k == icur) "✓ " else "　") + "${def.label}（$k）",
                // 换生图商时清空生图模型名与地址：留着上一家的必然 404。只动 imageGen* 三键
                AiUi.setMany("imageGenProvider" to k, "imageGenModel" to "", "imageGenUrl" to "")
            ))
        }
        cells.add(AiUi.cell("　「复用 AI 配置」= 用对话那套的地址与密钥，只把 /chat/completions"))
        cells.add(AiUi.cell("　换成 /images/generations。选了具体商会用该商默认端点。"))
        cells.add(AiUi.cell("← 返回（当前 ${IMG_PROVIDER[icur]?.label ?: icur}）", AiPanel.actCommit("allSettings")))
        return AiUi.grid1(cells)
    }
    fun listImgModelsScreen(cfg: AiSettings): JSONObject {
        val mcur = cfg["imageGenModel"].trim()
        val ipk = imgProviderKey(cfg)
        val preset = IMG_PRESET_MODELS[ipk].orEmpty()
        val cells = ArrayList<JSONObject>()
        cells.add(AiUi.cell("── ${IMG_PROVIDER[ipk]?.label ?: ipk} 常用生图模型（点按即切换）──"))
        if (preset.isEmpty()) {
            cells.add(AiUi.cell("　该选项没有预置模型名（复用 AI 配置 / 自定义）→ 用 AI 那个模型名，"))
            cells.add(AiUi.cell("　或到插件设置「⑥ 图片 → 生图模型名」手填。"))
        }
        for (m in preset) {
            cells.add(AiUi.cell((if (m == mcur) "✓ " else "　") + m, AiUi.setOne("imageGenModel", m)))
        }
        cells.add(AiUi.cell("　留空 = 用该商默认生图模型（当前会发：${resolveImageGenModel(cfg)}）", AiUi.setOne("imageGenModel", "")))
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("allSettings")))
        return AiUi.grid1(cells)
    }
    fun imgParamScreen(cfg: AiSettings, key: String): JSONObject {
        val def = IMG_PARAM_DEFS[key] ?: return AiUi.err("未知的生图参数：$key")
        val cur = imgParamValue(key, cfg)
        val cells = ArrayList<JSONObject>()
        cells.add(AiUi.cell("生图${def.label}（当前：$cur）"))
        for (item in def.values) {
            cells.add(AiUi.cell((if (item.v == cur) "✓ " else "　") + item.t, AiUi.setOne(key, item.v)))
        }
        if (key == "imageGenSize") {
            cells.add(AiUi.cell("　各家支持的尺寸范围不同，被拒就换回 1024×1024 再试。"))
        }
        if (key == "imageGenQuality" || key == "imageGenStyle" ||
            key == "imageGenWatermark" || key == "imageGenPromptExtend"
        ) {
            cells.add(AiUi.cell("　该字段不是每家都认：选「不发送」就完全不写进请求体。"))
        }
        cells.add(AiUi.cell("← 返回生图设置", AiPanel.actCommit("allSettings")))
        return AiUi.grid1(cells)
    }
    fun pickStyleScreen(cfg: AiSettings): JSONObject {
        val cur = cfg["polishStyle"].ifEmpty { "通用" }
        val cells = ArrayList<JSONObject>()
        for (st in POLISH_STYLES.keys) {
            cells.add(AiUi.cell((if (st == cur) "✓ " else "　") + st, AiUi.setOne("polishStyle", st)))
        }
        cells.add(AiUi.cell(
            (if (cur == "custom") "✓ " else "　") + "自定义（在插件设置里写提示词）",
            AiUi.setOne("polishStyle", "custom")
        ))
        cells.add(AiUi.cell("← 返回（当前 ${if (cur == "custom") "自定义" else cur}）", AiPanel.actCommit("back")))
        return AiUi.grid1(cells)
    }
    fun profilesScreen(cfg: AiSettings): JSONObject {
        val pf = cfg.profiles()
        val active = (pf.active.toIntOrNull() ?: 0)
        val fbWant = cfg["fallbackSlot"].trim().toIntOrNull() ?: 0
        val cells = ArrayList<JSONObject>()
        cells.add(AiUi.cell("── 模型配置（点按切换）──"))
        if (pf.slots.isEmpty()) {
            val cur = if (cfg["aiKey"].trim().isNotEmpty()) "已填密钥" else "未填密钥"
            cells.add(AiUi.cell(
                "✓ 默认配置（${PROVIDER_LABEL[cfg["aiProvider"].ifEmpty { "deepseek" }] ?: "?"} · $cur）"
            ))
            cells.add(AiUi.cell(
                "＋ 把当前设置存为第一个配置",
                AiUi.setOne("aiProfiles", JSONObject()
                    .put("active", "0")
                    .put("items", JSONArray().put(slotFromCurrent(cfg, "主配置")))
                    .toString())
            ))
            cells.add(AiUi.cell("　（之后可在设置页修改密钥，再回来「覆盖当前配置」）"))
            cells.add(AiUi.cell("← 返回", AiPanel.actCommit("back")))
            return AiUi.grid1(cells)
        }
        for (i in pf.slots.indices) {
            val s = pf.slots[i]
            val isActive = i == active
            val isFallback = fbWant == i + 1
            val k = s.key.trim()
            val keyHint = if (k.isNotEmpty()) "密钥…${k.takeLast(4)}" else "无密钥"
            cells.add(AiUi.cell(
                (if (isActive) "✓ " else "　") + "${i + 1}. ${s.name}" + (if (isFallback) " ⛑托底" else "") +
                    "\n　　${PROVIDER_LABEL[s.provider] ?: s.provider} · ${s.model.ifEmpty { "默认模型" }} · $keyHint",
                profilesCommit(pf.slots, i)
            ))
        }
        cells.add(AiUi.cell("── 管理 ──"))
        // 另存为新配置（上限 9 槽）
        if (pf.slots.size < 9) {
            val newSlots = pf.slots + slotFromCurrentRaw(cfg, "配置${pf.slots.size + 1}")
            cells.add(AiUi.cell("＋ 把当前设置另存为新配置", profilesCommit(newSlots, newSlots.size - 1)))
        } else {
            cells.add(AiUi.cell("＋ 把当前设置另存为新配置（已到 9 槽上限）"))
        }
        // 覆盖激活槽
        val slots2 = pf.slots.toMutableList()
        val actName = pf.slots.getOrNull(active)?.name ?: "?"
        slots2[active.coerceIn(0, pf.slots.size - 1)] = slotFromCurrentRaw(cfg, actName)
        cells.add(AiUi.cell("⟳ 用当前设置覆盖「$actName」", profilesCommit(slots2, active)))
        // 删除激活槽（至少留一个）
        if (pf.slots.size > 1) {
            val slots3 = pf.slots.toMutableList()
            slots3.removeAt(active.coerceIn(0, pf.slots.size - 1))
            cells.add(AiUi.cell(
                "🗑 删除「$actName」",
                profilesCommit(slots3, minOf(active, slots3.size - 1))
            ))
        }
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("back")))
        return AiUi.grid1(cells)
    }
    private fun profilesCommit(slots: List<AiSettings.ProfileSlot>, active: Int): String =
        AiUi.setOne("aiProfiles", JSONObject()
            .put("active", active.toString())
            .put("items", JSONArray().also { arr -> for (s in slots) arr.put(slotToJson(s)) })
            .toString())
    private fun slotToJson(s: AiSettings.ProfileSlot): JSONObject = JSONObject()
        .put("name", s.name).put("provider", s.provider)
        .put("url", s.url).put("key", s.key).put("model", s.model)
    private fun slotFromCurrentRaw(cfg: AiSettings, name: String): AiSettings.ProfileSlot =
        AiSettings.ProfileSlot(
            name = name, provider = cfg["aiProvider"].ifEmpty { "deepseek" },
            url = cfg["aiUrl"].trim(), key = cfg["aiKey"].trim(), model = cfg["aiModel"].trim()
        )
    private fun slotFromCurrent(cfg: AiSettings, name: String): JSONObject = slotToJson(slotFromCurrentRaw(cfg, name))
    fun fallbackPickScreen(cfg: AiSettings): JSONObject {
        val pf = cfg.profiles()
        val active = pf.active.toIntOrNull() ?: 0
        val fbWant = cfg["fallbackSlot"].trim().toIntOrNull() ?: 0
        val cells = ArrayList<JSONObject>()
        cells.add(AiUi.cell("── 托底配置（主配置失败时切给它）──"))
        cells.add(AiUi.cell(
            (if (fbWant == 0) "✓ " else "　") + "不启用托底（失败直接报错）",
            AiUi.setOne("fallbackSlot", "0")
        ))
        if (pf.slots.isEmpty()) {
            cells.add(AiUi.cell("　还没有多个配置。先到「模型配置」里保存配置。"))
        } else {
            for (i in pf.slots.indices) {
                val s = pf.slots[i]
                val isActive = i == active
                cells.add(AiUi.cell(
                    (if (fbWant == i + 1) "✓ " else "　") + "${i + 1}. ${s.name}" +
                        (if (isActive) "（当前使用中，不能选）" else " · ${s.model.ifEmpty { "默认模型" }}"),
                    if (isActive) "" else AiUi.setOne("fallbackSlot", (i + 1).toString())
                ))
            }
        }
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("back")))
        return AiUi.grid1(cells)
    }
    fun enhanceScreen(cfg: AiSettings): JSONObject {
        val mdKeep = cfg.mdSyntax()
        val citeOn = cfg.citationsOn()
        val tokOn = cfg.tokensOn()
        val cells = ArrayList<JSONObject>()
        cells.add(AiUi.cell("── 回答增强（点按切换）──"))
        cells.add(AiUi.cell(
            (if (mdKeep) "✓ " else "　") + "Markdown 语法：" + (if (mdKeep) "保留" else "已改为纯文本") +
                "\n　　" + (if (mdKeep) "模型输出保留 **加粗**、列表等标记。适合想保留排版时。"
            else "已剥掉加粗/标题/列表符号，直接可粘贴到聊天框。"),
            AiUi.setOne("mdSyntax", if (mdKeep) "false" else "true")
        ))
        cells.add(AiUi.cell(
            (if (citeOn) "✓ " else "　") + "联网引用：" + (if (citeOn) "开" else "关") +
                "\n　　" + (if (citeOn) "回答里标注 [1][2] 来源编号，结果页附「来源」页可查原始链接。"
            else "回答不带来源编号。开启后能核对答案出处。"),
            AiUi.setOne("withCitations", if (citeOn) "false" else "true")
        ))
        cells.add(AiUi.cell(
            (if (tokOn) "✓ " else "　") + "token 计数：" + (if (tokOn) "开" else "关") +
                "\n　　" + (if (tokOn) "结果页显示本次消耗（含推理模型的思考 token）。"
            else "不显示消耗统计。开启可看清每次提问花多少。"),
            AiUi.setOne("showTokens", if (tokOn) "false" else "true")
        ))
        cells.add(AiUi.cell("　（三项互不影响，可任意组合；设置立即生效并持久保存）"))
        val pin = AiUi.priceOf(cfg, false)
        val pout = AiUi.priceOf(cfg, true)
        cells.add(AiUi.cell("── 费用结算（本地估算）──"))
        cells.add(AiUi.cell("输入单价：" + (pin?.let { "$it 元 / 百万 token" } ?: "未填（不报价）")))
        cells.add(AiUi.cell("输出单价：" + (pout?.let { "$it 元 / 百万 token" } ?: "未填（不报价）")))
        cells.add(AiUi.cell("　接口只回 token 数、不回价格，金额是我们按单价自己算的。\n　两项都留空 → 用量页只显示 token，不编价格。\n　↳ 单价是长文本项，到插件设置「④ 回答增强」里改。"))
        cells.add(AiUi.cell(
            if (pin == null && pout == null) "　（现在开 token 计数只会看到用量，看不到金额）"
            else "　（现在开 token 计数能在用量页看到 token + 估算金额）"
        ))
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("back")))
        return AiUi.grid1(cells)
    }
}
