/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import org.fcitx.fcitx5.android.plugin.PluginHost
import org.json.JSONObject
import java.util.Calendar

/**
 * AI 助手的配置视图：把 48 个设置项读成一个不可变对象。
 *
 * ## 为什么读 PluginHost.settingOf 而不是自带存储
 *
 * 原生版**沿用原外链插件同一个 id**（`ai-assistant`），而宿主设置是按
 * `plugin_<id>_<key>` 存的。所以 `PluginHost.settingOf("ai-assistant", key, default)`
 * 读到的就是用户升级前存的值——一份配置都不用迁移，48 项原样生效。
 *
 * ## 为什么一次读全量
 *
 * 一次面板渲染里要读几十个键（端点、密钥、模型、提示词、开关…）。逐个
 * `settingOf` 要跨 SharedPreferences 拿 30 多次；这层做一次快照，之后所有
 * 派生逻辑（端点/模型/提示词）都从同一个快照算，也顺便避免「同一个渲染
 * 里两次读设置拿到不一致的值」（用户恰好在这一刻点了设置页）。
 */
class AiSettings(private val raw: Map<String, String>) {
    operator fun get(key: String): String = raw[key].orEmpty()
    fun bool(key: String, def: Boolean): Boolean {
        val v = raw[key]
        return when {
            v == null -> def
            v == "true" -> true
            v == "false" -> false
            else -> def
        }
    }
    /** 开关型设置的判据：不等于 "false" 就算开（未设置、脏值、空串都当开）。
     *  与脚本版 `settings.x !== "false"` 逐字对齐 —— 改这一句会让老用户的手感变。 */
    fun boolLoose(key: String): Boolean = raw[key] != "false"

    // ===== 模型端点 =====

    /** 端点：用户填了就用用户的（自动补 /chat/completions），否则按提供商取内置。 */
    fun aiEndpoint(): String {
        val rawUrl = get("aiUrl").trim()
        if (rawUrl.isNotEmpty()) return normalizeAiUrl(rawUrl)
        return when (get("aiProvider").ifEmpty { "deepseek" }) {
            "zhipu" -> "https://open.bigmodel.cn/api/paas/v4/chat/completions"
            "doubao" -> "https://ark.cn-beijing.volces.com/api/v3/chat/completions"
            "moonshot" -> "https://api.moonshot.cn/v1/chat/completions"
            "openai" -> "https://api.openai.com/v1/chat/completions"
            "mistral" -> "https://api.mistral.ai/v1/chat/completions"
            "groq" -> "https://api.groq.com/openai/v1/chat/completions"
            "openrouter" -> "https://openrouter.ai/api/v1/chat/completions"
            "together" -> "https://api.together.xyz/v1/chat/completions"
            "grok" -> "https://api.x.ai/v1/chat/completions"
            // Claude / Gemini 原生协议非 OpenAI 兼容，必须用户自填兼容网关；
            // Ollama 的 localhost 指向手机自己；custom 没填地址——三者一律空串报错，
            // 绝不静默落到 deepseek（那只会得到一个莫名其妙的 401）。
            "claude", "gemini", "ollama", "custom" -> ""
            "deepseek" -> "https://api.deepseek.com/v1/chat/completions"
            else -> "https://api.deepseek.com/v1/chat/completions"
        }
    }

    /** 端点是不是缺配置（界面上要标出来） */
    fun endpointMissing(): Boolean {
        if (get("aiUrl").trim().isNotEmpty()) return false
        return get("aiProvider").ifEmpty { "deepseek" } in
            setOf("custom", "ollama", "claude", "gemini")
    }

    fun model(): String {
        val m = get("aiModel").trim()
        if (m.isNotEmpty()) return m
        return PROVIDER_DEFAULT_MODEL[get("aiProvider").ifEmpty { "deepseek" }] ?: "deepseek-flash"
    }

    /** 最大回复 token：用户可调的区间为 2000..15000（低于 2000 会被推理模型的思维链吃光） */
    fun maxTokens(): Int {
        val n = get("aiMaxTokens").trim().toIntOrNull() ?: 0
        if (n <= 0) return 15000
        return n.coerceIn(2000, 15000)
    }

    fun apiKey(): String {
        var k = get("aiKey").trim()
        // 用户可能把 "Bearer xxx" 整个粘进来，剥掉前缀避免 "Bearer Bearer xxx"
        if (k.startsWith("Bearer ", true)) k = k.substring(7).trim()
        return k
    }

    // ===== 各功能提示词 =====

    fun chatSystemPrompt(): String {
        val p = get("chatPrompt").trim().ifEmpty { DEFAULT_CHAT_RULES }
        return "当前时间：" + formatNow() + "\n" + p + "\n" + chatSearchRule() + "\n" + formatRules()
    }

    fun dictPrompt(): String = get("dictPrompt").trim().ifEmpty { DEFAULT_DICT_PROMPT }

    fun polishPrompt(): String {
        val style = get("polishStyle").ifEmpty { "通用" }
        if (style == "custom") {
            return get("polishCustomPrompt").trim().ifEmpty { POLISH_BASE_PROMPT }
        }
        val extra = POLISH_STYLES[style].orEmpty()
        return if (extra.isEmpty()) POLISH_BASE_PROMPT else POLISH_BASE_PROMPT + "\n" + extra
    }

    fun replySystemPrompt(): String {
        val base = get("replyPrompt").trim()
        return if (base.isEmpty()) REPLY_INPUT_NOTE else base + "\n" + REPLY_INPUT_NOTE
    }

    /**
     * 联网状态对应的规则段：必须按真实状态生成，否则提示词自相矛盾。
     *
     * 【以前这里是「强制搜索」的又说】原文写「实时信息已经为你检索好并附在问题里，
     * 直接据此回答」——那是**旧管道**（先搜完再把结果塞进 system）才成立的话。
     * 现在是智能体：搜不搜、搜什么由模型自己决定，答案里根本没有预置的检索结果。
     * 再留着那句话，模型就会凭「已经检索好」去编，或者反过来因为找不到那段结果而胡猜。
     * 所以改成事实：**你可以用 web_search 工具去搜**，想用就调，不想用就直接答。
     */
    private fun chatSearchRule(): String = if (useSearch()) {
        "④需要实时信息（新闻/价格/天气/版本/赛事/今年发生的事）或你不确定时，" +
            "可以调用 web_search 工具搜索（必要时再用 read_page 读原文）；" +
            "不需要就不必搜，直接回答。不要在回答里描述检索过程。"
    } else {
        "④直接用你已有的知识回答，不要在回答里提「联网搜索」「检索」等字眼，" +
            "也不要建议用户开启任何功能——需要的引导由界面负责。"
    }

    /** 人设正文（文件 → 设置项 → assets 默认，取第一个非空的） */
    fun personaText(): String = AiPersona.text(get("personaDoc"))

    /** 人设段落（供 system 注入；无人设时为空串） */
    fun personaBlock(): String {
        val t = personaText()
        if (t.isEmpty()) return ""
        return "【人设】以下是你的身份、性格与说话方式，回答时始终以此为基调（与回答规则冲突时以回答规则为准）：\n" + t
    }
    /** 追加到 system 末尾的输出格式规则（空串 = 不加） */
    fun formatRules(): String {
        val rules = ArrayList<String>()
        // 用户自定义增强放最前：它定的是「回答长什么样」的基调，
        // 格式规则只是具体约束，顺序反了基调会被格式条款压住。
        val ep = get("enhancePrompt").trim()
        if (ep.isNotEmpty()) rules.add("【回答增强】" + ep)
        if (!mdSyntax()) {
            rules.add(
                "【输出格式】纯文本，不要使用任何 Markdown 语法：" +
                    "不要用 **加粗**、*斜体*、`反引号`、# 标题、- 或 * 列表符号、> 引用、表格。" +
                    "需要分点时用「1. 2. 3.」或自然分段。"
            )
        }
        if (citationsOn()) {
            rules.add(
                "【引用标注】若下方提供了网络搜索结果，请在用到某条信息的句子末尾" +
                    "用方括号数字标注来源（如 [1]）；只标注真正用到的条目，不要凭空编号。" +
                    "若没有搜索结果，则不要标注任何编号。"
            )
        }
        return rules.joinToString("\n")
    }

    /** 把格式规则拼到系统提示词末尾 */
    fun withFormat(systemPrompt: String): String {
        val extra = formatRules()
        return if (extra.isEmpty()) systemPrompt else systemPrompt + "\n" + extra
    }

    // ===== 开关 =====
    fun useSearch(): Boolean = get("useSearch") == "true"
    fun mdSyntax(): Boolean = boolLoose("mdSyntax")
    fun citationsOn(): Boolean = get("withCitations") == "true"
    fun extractOn(): Boolean = get("extractContent") == "true"
    fun tokensOn(): Boolean = get("showTokens") == "true"
    fun refineOn(): Boolean = boolLoose("refineQuery")
    fun kwSsOn(): Boolean = boolLoose("kwSS")
    fun kwAiOn(): Boolean = boolLoose("kwAI")
    fun historyLimit(): Int = get("historyLimit").trim().toIntOrNull() ?: 100

    /** 智能体最大推理轮次（用户可调 6/8/12；无效值回 12） */
    fun agentMaxRounds(): Int {
        val n = get("agentMaxRounds").trim().toIntOrNull() ?: 0
        if (n <= 0) return 12
        return n.coerceIn(6, 12)
    }

    /** 智能体允许调工具（关=模型只用自身知识，不做任何工具调用） */
    fun agentToolsOn(): Boolean = get("agentTools") != "false"

    /** 失败自动重试一次（Reflection：报错且零正文时重跑一轮智能体） */
    fun agentRetryOn(): Boolean = get("agentRetry") != "false"

    /** 长期事实记忆（开=把用户偏好/事实注入 system） */
    fun memLongOn(): Boolean = get("memLong") != "false"
    /** 会话记忆（开=同一功能跨面板重开保留上下文） */
    fun memSessionOn(): Boolean = get("memSession") != "false"

    // ===== 配置槽（多套「商+地址+密钥+模型」）=====

    fun profiles(): Profiles {
        val rawJson = get("aiProfiles").trim()
        if (rawJson.isEmpty()) return Profiles("0", emptyList())
        return try {
            val d = JSONObject(rawJson)
            // items 是宿主当前写法，slots 是 1.1.x 旧写法，两者都读
            val arr = d.optJSONArray("items") ?: d.optJSONArray("slots") ?: return Profiles("0", emptyList())
            val slots = ArrayList<ProfileSlot>()
            for (i in 0 until minOf(arr.length(), 9)) {
                val s = arr.optJSONObject(i) ?: JSONObject()
                slots.add(
                    ProfileSlot(
                        name = s.optString("name", "配置${i + 1}").take(20),
                        provider = s.optString("provider", "").trim(),
                        url = s.optString("url", "").trim(),
                        key = s.optString("key", "").trim(),
                        model = s.optString("model", "").trim(),
                    )
                )
            }
            val a = d.optString("active", "0").trim().toIntOrNull() ?: 0
            val active = if (a in slots.indices) a else 0
            Profiles(active.toString(), slots)
        } catch (e: Throwable) {
            Profiles("0", emptyList())
        }
    }

    /**
     * 把当前激活槽的值覆盖到扁平设置上（返回一份新视图）。
     *
     * 【逐字段回落】槽里没填的项继续用旧扁平值：用户「只填了 key 没填 model」时
     * 不能把旧 model 弄丢。脚本版就是这个语义，这里照搬。
     */
    fun withActiveProfile(): AiSettings {
        val pf = profiles()
        if (pf.slots.isEmpty()) return this
        val s = pf.slots.getOrNull(pf.active.toIntOrNull() ?: 0) ?: return this
        val merged = LinkedHashMap(raw)
        if (s.provider.isNotEmpty()) merged["aiProvider"] = s.provider
        if (s.url.isNotEmpty()) merged["aiUrl"] = s.url
        if (s.key.isNotEmpty()) merged["aiKey"] = s.key
        if (s.model.isNotEmpty()) merged["aiModel"] = s.model
        return AiSettings(merged)
    }

    /**
     * 返回一份「改了几个键」的副本，原对象不动。
     *
     * 【为什么需要它】搜索池的每一家是「provider + url + key」三个键的组合，
     * 构造请求/解析响应时要用「把这一家覆盖到整份配置上」的视图。而 [AiSettings]
     * 是不可变的，没有覆盖就得在新的地方重建一份，那两处派生逻辑就分散了。
     */
    fun override(patch: Map<String, String>): AiSettings {
        val m = LinkedHashMap(raw)
        for ((k, v) in patch) m[k] = v
        return AiSettings(m)
    }

    data class Profiles(val active: String, val slots: List<ProfileSlot>)
    data class ProfileSlot(
        val name: String, val provider: String, val url: String,
        val key: String, val model: String,
    )

    companion object {
        fun load(pluginId: String = AiConst.PLUGIN_ID): AiSettings {
            val m = LinkedHashMap<String, String>()
            for (key in ALL_KEYS) {
                m[key] = PluginHost.settingOf(pluginId, key, "")
            }
            return AiSettings(m)
        }

        /** 全部设置键：一次快照要读哪些键。与 manifest 的 48 项一一对应。 */
        private val ALL_KEYS = listOf(
            "aiProvider", "aiUrl", "aiKey", "aiModel", "aiMaxTokens", "aiProfiles", "fallbackSlot",
            "useSearch", "searchProvider", "searchPool", "searchStrategy", "searchKey", "searchUrl",
            "refineQuery", "extractContent",
            "mdSyntax", "withCitations", "showTokens", "aiPriceIn", "aiPriceOut",
            "polishStyle", "polishCustomPrompt", "chatPrompt", "dictPrompt", "replyPrompt", "enhancePrompt",
            "personaDoc",
            "clipboardImage", "visionMaxImages", "visionPrompt",
            "imageGenProvider", "imageGenUrl", "imageGenKey", "imageGenModel", "imageGenSize",
            "imageGenN", "imageGenQuality", "imageGenStyle", "imageGenWatermark", "imageGenPromptExtend",
            "imageGenSeed", "imageGenOptimizePrompt", "clearAfterGen", "imageGenNegative",
            "imageGenSizeCustom", "imageGenExtra",
            "historyLimit", "kwSS", "kwAI",
            "agentMaxRounds", "agentTools",
            "agentRetry",
            "memLong", "memSession",
        )

        /** 把用户填的地址规范化成完整 chat/completions 端点。 */
        fun normalizeAiUrl(url: String): String {
            var u = url.trim()
            if (u.isEmpty()) return ""
            // 去掉查询串/锚点与尾斜杠：端点判定只看路径
            u = u.replace(Regex("[?#].*$"), "").trimEnd('/')
            if (Regex("/chat/completions$", RegexOption.IGNORE_CASE).containsMatchIn(u)) return u
            // base_url 形式：路径最后一段是版本号（v1 / v2 / v1beta…）
            if (Regex("/v\\d+[a-z]*$", RegexOption.IGNORE_CASE).containsMatchIn(u)) return "$u/chat/completions"
            return u
        }

        fun formatNow(): String {
            val c = Calendar.getInstance()
            val wd = listOf("日", "一", "二", "三", "四", "五", "六")[c.get(Calendar.DAY_OF_WEEK) - 1]
            val pad = { n: Int -> if (n < 10) "0$n" else "$n" }
            val off = c.get(Calendar.ZONE_OFFSET) / 3600000
            val tz = (if (off >= 0) "UTC+" else "UTC") + off
            return "${c.get(Calendar.YEAR)}年${c.get(Calendar.MONTH) + 1}月${c.get(Calendar.DAY_OF_MONTH)}日 " +
                "星期$wd ${pad(c.get(Calendar.HOUR_OF_DAY))}:${pad(c.get(Calendar.MINUTE))}（$tz）"
        }
    }
}

// ===== 提示词与常量（与脚本版逐字一致，改一处就是改语义）=====

internal val POLISH_STYLES: Map<String, String> = mapOf(
    "通用" to "",
    "正式" to "风格要求：正式书面语。使用规范书面措辞，适合公文、报告、正式邮件；避免口语化表达、语气词与网络用语。",
    "商务" to "风格要求：商务专业。措辞精炼有力，适合提案、汇报、方案；多用结构化表述，突出重点与价值。",
    "口语" to "风格要求：口语自然。像日常说话一样轻松自然，可用语气词，句子短，适合聊天消息。",
    "文雅" to "风格要求：文雅书面。措辞考究、不卑不亢，书面雅致但不过分古奥，适合正式书信与文章。",
    "文艺" to "风格要求：文艺细腻。散文式表达，善用意象与通感，节奏舒缓，有画面感。",
    "简洁" to "风格要求：极简凝练。删除一切冗余字词，短句优先，一词能达意不用两句。",
    "营销" to "风格要求：营销文案。有卖点、有感染力，节奏明快，善用短句与设问，激发行动欲。",
    "学术" to "风格要求：学术规范。术语准确、表述严谨，逻辑连接词规范，适合论文与学术报告。",
)

internal const val POLISH_BASE_PROMPT =
    "你是文字润色专家。对输入的文本进行润色：保持原意不变，让表达更流畅、用词更精准。" +
        "只输出润色后的文字，不要任何解释或前后缀，不要解释你的思考过程，不要用代码块包裹。"

internal const val DEFAULT_CHAT_RULES =
    "你是实用的中文 AI 助手，通过输入法面板为用户答疑。回答规则：①直接给结论，按需要补充要点，" +
        "不用客套开场白；②回答要简短，两三句话说明白即可，用户可以继续输入追问；" +
        "③涉及时效性信息（新闻、价格、版本、赛事等）时，说明知识可能不是最新。"

/**
 * 「回复」功能无论用户填没填，都会拼上的那一段输入说明（面板「默认提示词」页要展示它）。
 *
 * 【已改口径】剪贴板读取已封堵（见 AiContext.clipboardText）：回复的输入现在是
 * **用户自己放进输入框的那段文本**，不再是从剪贴板历史里捞出来的多段拼接。
 */
internal const val REPLY_INPUT_NOTE =
    "【输入说明】下面是用户要你回复的那段文本（他自己放进输入框的）。" +
        "请把它当作对方发来的消息，直接给出得体的回复。"
internal const val DEFAULT_DICT_PROMPT =
    "你是权威词典。对输入的词语或概念给出简洁、准确的解释：先用一句话给出核心定义，再用一句话补充必要说明。" +
        "语言精炼，尽量简短，使用中文。只输出释义本身，不要加开场白或结束语，" +
        "不要解释你的思考过程，不要用代码块包裹。"

internal val PROVIDER_LABEL: Map<String, String> = mapOf(
    "deepseek" to "DeepSeek", "zhipu" to "智谱 GLM", "doubao" to "豆包", "moonshot" to "Kimi",
    "ollama" to "Ollama", "openai" to "OpenAI", "claude" to "Claude", "gemini" to "Gemini",
    "grok" to "Grok", "mistral" to "Mistral", "groq" to "Groq", "openrouter" to "OpenRouter",
    "together" to "Together", "custom" to "自定义",
)

internal val PROVIDER_DEFAULT_MODEL: Map<String, String> = mapOf(
    "deepseek" to "deepseek-flash", "zhipu" to "glm-4.7-flash", "doubao" to "",
    "moonshot" to "kimi-k3", "ollama" to "qwen2.5:7b", "openai" to "gpt-5.1-mini",
    "claude" to "claude-sonnet-4-5", "gemini" to "gemini-2.5-flash", "grok" to "grok-4-fast",
    "mistral" to "mistral-small-latest", "groq" to "llama-3.3-70b-versatile",
    "openrouter" to "openai/gpt-5.1-mini",
    "together" to "meta-llama/Llama-3.3-70B-Instruct-Turbo", "custom" to "",
)

internal val SEARCH_LABEL: Map<String, String> = mapOf(
    "anysearch" to "AnySearch", "bocha" to "博查", "zhipu" to "智谱搜索", "metaso" to "秘塔",
    "deepseek" to "DeepSeek 搜索", "searxng" to "SearXNG", "tavily" to "Tavily",
    "brave" to "Brave Search", "serper" to "Serper（Google）", "exa" to "Exa",
    "firecrawl" to "Firecrawl", "jina" to "Jina 搜索", "custom" to "自定义", "none" to "不联网",
)

internal val SEARCH_NEEDS_KEY: Set<String> = setOf(
    "bocha", "zhipu", "metaso", "deepseek", "tavily", "brave", "serper", "exa", "firecrawl", "jina",
)

internal object AiConst {
    const val PLUGIN_ID = "ai-assistant"
    const val VERSION = "3.1"

    // 宿主私用区通道前缀（必须与 PluginPanelWindow 的常量逐字符一致）
    const val ACTION_PREFIX = "\uE002ACTION\uE002"
    const val SETTINGS_PREFIX = "\uE003SETTING\uE003"
    const val REPLACE_PREFIX = "\uE000REPLACE\uE000"
    const val CLIP_PREFIX = "\uE016CLIP\uE016"
    const val IMPORT_PREFIX = "\uE007IMPORT\uE007"
    /** 打开外链（http/https）；窗口层分流到浏览器，与 PluginPanelWindow.OPEN_URL_PREFIX 一致 */
    const val OPEN_URL_PREFIX = "\uE00FOPENURL\uE00F"
    /**
     * 跳到「图片剪贴板」插件面板（OPEN_PLUGIN 通道）。
     *
     * 识图的唯一入口：用户先看到自己的图片，再自己点某张图的「识图」。
     * 前缀与 PluginPanelWindow.OPEN_PLUGIN_PREFIX 逐字符一致。
     */
    const val OPEN_CLIP_IMAGES = "\uE014OPENPLUGIN\uE014clip-images"

    // 搜索上下文预算：8 条 × 500 字，够交叉印证又不把上下文烧光
    const val SEARCH_MAX_ITEMS = 8
    const val SEARCH_SNIPPET_KEEP = 500
    const val EXTRACT_KEEP_CHARS = 6000
    const val EXTRACT_TOTAL_CHARS = 7000

    /** 剪贴板读取窗口与上限（与宿主 ScriptPlugin 的同名常量保持一致） */
    const val CLIPBOARD_WINDOW_MS = 10 * 60 * 1000L
    const val CLIPBOARD_MAX_CHARS = 32 * 1024
    const val CLIPBOARD_ENTRY_SCAN_LIMIT = 200
    const val CLIPBOARD_IMAGE_MAX_COUNT = 2
    const val CLIPBOARD_IMAGE_MAX_EDGE = 1024

    /** 智能体最大推理轮次。
     *
     * 【为什么不受 NET_ROUNDS_MAX=5 限制】那是宿主给**脚本**插件的防轰炸上限
     * （脚本每轮只能发一次 net 指令、由宿主代为转发）。原生版自己发请求、自己
     * 管循环，轮次由这里定。12 轮 ≈ 「改写→搜→读→再看→再搜→答」全走完还有富余，
     * 又不会让一次提问跑掉几十次请求。 */
    const val AGENT_MAX_ROUNDS = 12

    /** 单次 HTTP 超时（毫秒）。模型响应慢，给 120s，与脚本版 manifest.net.timeoutMs 一致。 */
    const val HTTP_TIMEOUT_MS = 120_000L
}
