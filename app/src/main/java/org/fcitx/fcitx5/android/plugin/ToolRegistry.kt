/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.json.JSONArray
import org.json.JSONObject
import org.fcitx.fcitx5.android.input.picker.PluginPanelWindow

/**
 * 把插件命令（commands.json 里那 55 条）注册成 AI 可调用的工具。
 *
 * ## 为什么不另写一份「工具表」
 *
 * 工具就是命令。用户敲 `.壁纸 圣诞节` 能出图、`.翻译 hello` 能翻译——这些能力
 * 宿主早就有了（[CommandRouter] + [PluginHost.panelModelOf]）。另建一张表意味着
 * 两处要一直对齐（谁被停用、谁改了名、谁新装了包），迟早会分叉。
 *
 * 所以这里**只做两件事**：从 `PluginHost.snapshot()` 现读出「哪些命令现在能用」，
 * 以及把一次工具调用翻译成一次面板渲染。谁能用、叫什么名字——口径完全沿用
 * [CommandRouter] 那一套（插件 Enabled / action=panel / ui≠free / 命令未停用）。
 *
 * ## 为什么工具名带插件前缀
 *
 * 同名命令会被 [CommandRouter] 判冲突、双方作废。工具名同理不能裸用命令名：
 * 还要避免与内置的 `web_search` / `read_page` 撞。所以用 `<pluginId>_<action>` 的
 * 扁平形式（`dreamworks_girl`、`telebox_calc`），稳定、ASCII、不需要模型猜。
 *
 * ## 为什么只有一个参数
 *
 * 插件命令的参数本来就是「一段自由文本」（`Parsed.rest`）。硬造结构化 schema
 * 需要改 55 条 commands.json，而且模型对「字符串里怎么传参」理解并不比一句话差。
 * 一个 `args` 就够：模型给自然语言，插件自己会剥、会认。
 *
 * ## 一次调用会发生什么
 *
 * `PluginHost.panelModelOf(pluginId, args, ctxJson)` 会跑完插件内部的「返回 net → 宿主
 * 代发 → 再渲染」循环（[ScriptPlugin] 那边最多 5 轮），直到产出 UI 树或轮次耗尽。
 * 这里把 UI 树摊平成文本回给模型，并把其中的图片格收集起来交还给面板层渲染。
 *
 * ## 续跳（同一工具 + 上一次的选项原文）
 *
 * 插件面板是状态机（选源 → 选分类 → 抓图）。模型看到的只有文字，要它说「选 3 号」
 * 没有依据。所以上一次返回的每个可点格子原文都记在这个工具名下：下一次调用把
 * 某格原文当作 args 传进来，就能命中该格的 commit（ACTION JSON），原样作为
 * `action` 送去下一屏。这样「一次性给全参数」与「多跳下钻」都能用同一个参数表达。
 */
internal object ToolRegistry {

    /** 一个可用的插件命令工具 */
    data class PluginTool(
        /** 扁平工具名：`dreamworks_girl` */
        val name: String,
        val pluginId: String,
        /** 命令主名（`.壁纸` 的「壁纸」） */
        val cmd: String,
        /** 命令声明的动作（`ctx.cmdAction`） */
        val action: String,
        /** 中文见面名（`壁纸`） */
        val label: String,
        /** 一句话用途（`按分类随机出图`） */
        val hint: String,
    ) {
        /** 人类可读的一句话（注入系统提示词用） */
        fun brief(): String = if (hint.isNotEmpty()) "$name · $label：$hint" else "$name · $label"
    }

    /** 一次工具调用的结果 */
    data class Result(
        /** 回给模型的文本（已摊平、已截断） */
        val text: String,
        /** 本次返回里的图片格（交面板层渲染，不进文本） */
        val images: List<JSONObject> = emptyList(),
        /** 本次调用的步骤说明（进智能体的 steps） */
        val step: String = "",
        /** 其它插件返回的完整面板 UI 树（原样透传给宿主渲染，不摊平） */
        val models: List<JSONObject> = emptyList(),
    )

    /** 上次各工具返回的格子（原文 → commit），用于「同工具再传原文」续跳 */
    private val lastCells = HashMap<String, LinkedHashMap<String, String>>()
    private val lastModels = HashMap<String, JSONObject>()

    /** 清掉续跳缓存（每次新的对话/功能入口时调用，避免上一轮的选项串进这一轮） */
    fun clearSession() {
        synchronized(lastCells) {
            lastCells.clear()
            lastModels.clear()
        }
    }

    /**
     * 开放给 AI 的工具白名单（只列工具名，写法 = `<pluginId>_<action||name>`）。
     *
     * 【为什么是白名单而不是黑名单】
     * 插件是用户可以随时装的第三方包，黑名单永远漏（新装一个就自动进表，模型可能拿它
     * 干出意料之外的事）。白名单的意思是「没被点名的一律不给 AI」，装新插件默认是安全的，
     * 想放开再往这里加一行。
     *
     * 【筛选口径】只收「args 真有意义 + 无副作用」的命令：
     * - 排除 `ai-assistant` 自己两条（模型调它 = 递归套娃：`.问` 又进一次智能体）
     * - 排除纯菜单（`dreamworks_menu` / `telebox_help`）——返回一堆命令名，模型没有收益
     * - 排除纯图片/触发码面板（`stickers_tieba` / `juxueli` / `wanxiang_assistant`）——无 args
     * - 排除只读历史（`dreamworks_ahist`）——无 args
     * - `text-to-file`（写文件到用户目录）与 `todo`（写待办数据）经用户明确要求放开：
     *   模型生成的文件名/待办格式比用户手敲的准，副作用由用户事后可删可改兜底。
     */
    private val WHITELIST: Set<String> = hashSetOf(
        // ── 梦工厂（dreamworks）──
        "dreamworks_girl",     // 按分类/关键词出图（重点；无 arg 时是第一屏选源）
        "dreamworks_weather",
        "dreamworks_unit",
        "dreamworks_web",
        "dreamworks_parse",
        "dreamworks_x",
        "dreamworks_fx_rate",
        "dreamworks_fx_crypto",
        "dreamworks_fx_stock",
        "dreamworks_fx_cmdty",
        // ── TeleBox：计算与文本变换（纯本地，秒出）──
        "telebox_calc",
        "telebox_pangu",
        "telebox_b64e", "telebox_b64d",
        "telebox_urle", "telebox_urld",
        "telebox_rev", "telebox_zhijiao", "telebox_mode",
        "telebox_crazy4", "telebox_diss", "telebox_fadian", "telebox_yinglish",
        "telebox_bin",
        // ── TeleBox：出图 ──
        "telebox_jupai", "telebox_httpcat", "telebox_quote",
        // ── TeleBox：联网查（只读）──
        "telebox_javdb",
        "telebox_weather", "telebox_hitokoto", "telebox_ip", "telebox_moyu",
        "telebox_epic", "telebox_news", "telebox_rate",
        "telebox_bizhi", "telebox_zpr", "telebox_cosplay",
        // ── 其它插件 ──
        "translate_panel", "smart_dict_panel", "smart_phrases_panel",
        "barcode_panel", "art_symbols_panel", "api_console_panel",
        "text_to_file_panel",  // 用户要求放开：写文件（.导出）
        "todo_panel",          // 用户要求放开：待办（.待办）
    )

    /** 不按白名单的全部可成工具的命令（供「未开放」提示用） */
    private fun rawAll(): List<PluginTool> {
        val out = ArrayList<PluginTool>()
        for (info in PluginHost.snapshot()) {
            val m = info.manifest
            if (m.action != "panel") continue
            if (info.state != PluginState.Enabled) continue
            if (m.ui == "free") continue
            for (c in m.commands) {
                if (PluginHost.commandDisabled(m.id, c.name)) continue
                val key = if (c.action.isNotEmpty()) c.action else c.name
                val name = m.id + "_" + key.replace(Regex("[^A-Za-z0-9_]"), "_")
                out.add(PluginTool(name, m.id, c.name, c.action, c.displayLabel, c.hint))
            }
        }
        return out
    }

    /** 现在有哪些插件命令能当工具用（顺序：插件注册序 × 命令声明序，且必须在白名单里） */
    fun all(): List<PluginTool> = rawAll().filter { it.name in WHITELIST }

    /** 注入系统提示词的精简工具表（一行一条；参数说明从简，因为它只有 args） */
    fun describeForPrompt(): String {
        val tools = all()
        if (tools.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("【可用工具：输入法插件命令】调用方式：call_plugin(tool=工具名, args=参数原文)。")
        sb.append("args 会被当成「用户在输入框里敲的 .命令 参数」里的参数段交给插件，")
        sb.append("请用自然语言给（例如「圣诞节动漫少女」），不要自己编英文 tag——插件自己会转换。\n")
        for (t in tools) sb.append("- ").append(t.brief()).append('\n')
        return sb.toString()
    }

    /** 按工具名查（模型可能给大小写不一的名字） */
    fun find(name: String): PluginTool? {
        val n = name.trim().lowercase()
        return all().firstOrNull { it.name.lowercase() == n || it.cmd.lowercase() == n }
    }

    /**
     * 调一次工具：等同用户敲 `.命令 args`，再把面板摊平成文本。
     *
     * 失败（无此工具 / 插件被停用 / 模型返回空）一律返回可读文本，不抛。
     */
    fun invoke(toolName: String, args: String): Result {
        val t = find(toolName)
            ?: run {
                // 命令存在但不在白名单里 → 说清是「没开放」，别让模型以为工具名写错了
                val raw = rawAll().firstOrNull {
                    it.name.lowercase() == toolName.trim().lowercase()
                }
                if (raw != null) return Result(
                    "工具 $toolName（${raw.label}）没有向 AI 开放，请换一个工具或直接让用户用命令「.${raw.cmd}」。"
                )
                return Result(
                    "没有这个工具：$toolName。可用：" +
                        all().joinToString("、") { it.name }.ifEmpty { "（当前没有可用的插件工具）" }
                )
            }
        val ctx = JSONObject()
        var step = ""
        val cached = synchronized(lastCells) { lastCells[t.name]?.get(args.trim()) }
        if (cached != null && cached.startsWith(AiAction.PREFIX)) {
            // 续跳：args 命中了上一次返回里某个格子的原文 → 用它自己的 commit 走到下一屏
            val act = runCatching { JSONObject(cached.removePrefix(AiAction.PREFIX)) }.getOrNull()
            if (act != null) {
                ctx.put("action", act)
                step = "工具 ${t.name}：点「$args」"
            }
        }
        if (!ctx.has("action")) {
            ctx.put("cmd", t.cmd)
            if (t.action.isNotEmpty()) ctx.put("cmdAction", t.action)
            ctx.put("cmdTyped", t.cmd)
            ctx.put("arg", args)
            ctx.put("argv", JSONArray(args.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }))
            ctx.put("cmdPrefix", ".")
            step = "工具 ${t.name}（$args）"
        }
        val model = runCatching {
            PluginHost.panelModelOf(t.pluginId, args, ctx.toString(), null)
        }.getOrNull()
        if (model.isNullOrBlank()) {
            return Result("工具 ${t.name} 没有返回任何内容（插件可能已停用、出错，或本轮没有产出界面）。", step = step)
        }
        val root = runCatching { JSONObject(model) }.getOrNull()
            ?: return Result("工具 ${t.name} 返回的不是面板数据。", step = step)
        return flatten(t, args, root, step)
    }

    /**
     * 把 UI 树摊平成文本 + 图片格。
     *
     * 【为什么也要收集图片格】模型不需要看 base64，但**用户**要看图。图片格原样带回去
     * 交给面板层画（它们就在 `imageData` / `imageUrl` 两个字段里，宿主渲染器认）。
     */
    private fun flatten(t: PluginTool, args: String, root: JSONObject, step: String): Result {
        val images = ArrayList<JSONObject>()
        val cells = LinkedHashMap<String, String>()
        val sb = StringBuilder()
        fun emit(node: JSONObject?, depth: Int) {
            if (node == null) return
            when (node.optString("type", "")) {
                "tabs" -> {
                    val arr = node.optJSONArray("tabs") ?: return
                    for (i in 0 until arr.length()) {
                        val tab = arr.optJSONObject(i) ?: continue
                        sb.append("\n【").append(tab.optString("label", "结果")).append("】\n")
                        emit(tab.optJSONObject("body"), depth + 1)
                    }
                }
                "grid" -> {
                    val arr = node.optJSONArray("cells") ?: return
                    for (i in 0 until arr.length()) {
                        val c = arr.optJSONObject(i) ?: continue
                        val img = imageOf(c)
                        if (img != null) {
                            images.add(img)
                            continue
                        }
                        val txt = c.optString("text", "").trim()
                        if (txt.isEmpty()) continue
                        sb.append(txt).append('\n')
                        val commit = c.optString("commit", "")
                        if (commit.startsWith(AiAction.PREFIX)) {
                            cells[txt] = commit
                        }
                    }
                }
                "label" -> {
                    val txt = node.optString("text", "").trim()
                    if (txt.isNotEmpty()) sb.append(txt).append("\n\n")
                }
                else -> {
                    // 旧式/意外节点：有 text 就显示
                    val txt = node.optString("text", "").trim()
                    if (txt.isNotEmpty()) sb.append(txt).append('\n')
                }
            }
        }
        emit(root, 0)
        synchronized(lastCells) {
            lastCells[t.name] = cells
            lastModels[t.name] = root
        }
        var text = sb.toString().trim()
        if (text.length > MAX_TEXT_CHARS) text = text.take(MAX_TEXT_CHARS) + "\n…（后面还有内容，已截断）"
        if (images.isNotEmpty()) {
            text += "\n（本结果附 ${images.size} 张图片，已显示在面板的「图片」页。）"
        }
        val rewired = rewire(root, t.name)
        text += "\n（本结果附 1 个插件面板，已显示在「插件」页。）"
        if (cells.isNotEmpty()) {
            text += "\n（若要继续下一层，把上面某个选项的文字原样作为 args 再调一次 ${t.name}；" +
                "最多连跳 $MAX_HOPS 次。）"
        }
        // 透传树：原 UI 树深拷贝一份（不污染 lastModels 的原始缓存），
        // 并把其中「回喂原插件」的 ACTION 格子改成 AI 的「续跳重跑」格子，
        // 让宿主窗口（pluginId=ai-assistant）点击时能正确驱动原插件下一屏。
        return Result(text = text, images = images, step = step, models = listOf(rewired))
    }

    private fun imageOf(c: JSONObject): JSONObject? {
        val data = c.optString("imageData", "")
        val url = c.optString("imageUrl", "")
        if (data.isEmpty() && url.isEmpty()) return null
        val o = JSONObject()
        if (data.isNotEmpty()) {
            o.put("imageData", data)
            o.put("imageExt", c.optString("imageExt", "png"))
        } else o.put("imageUrl", url)
        val h = c.optInt("imageHeight", 0)
        if (h > 0) o.put("imageHeight", h)
        return o
    }

    /**
     * 把其它插件返回的面板树「重连」成 AI 可驱动的树。
     *
     * 【为什么需要重连】宿主窗口（[PluginPanelWindow]）的 commit 分流是按
     * `pluginId = ai-assistant` 判定的。其它插件树里的 ACTION 格子（\uE002…）
     * 原本是要回喂**那个插件**重渲染的；原样透传进 AI 窗口，点按会被当成
     * AI 自己的 action，走到「未知动作」——下钻交互全断。
     *
     * 这里把树的每一条边都深拷贝，凡是 commit 以 ACTION 前缀开头的格子，
     * 改为「重跑本工具并带上该格原文」的 AI action（act=pluginNext）。
     * 复制/上屏/图片/链接/设置等宿主通用通道原样保留，它们不依赖 pluginId。
     *
     * 【为什么还要处理 SETTINGS/STORE】其它插件的树里可能有「写自身设置」的
     * 格子（\uE003SETTING… / STORE…）。原样透传进 AI 窗口，宿主会把它们写进
     * **AI 自己的设置/存储**——这是把别的插件的数据写错地方。必须转成
     * 「重跑本工具」或清空，绝不冒充 AI 通道。
     *
     * @return 重连后的新根（与原树完全独立，不共享子对象）
     */
    private fun rewire(root: JSONObject, toolName: String): JSONObject {
        val copy = JSONObject(root.toString())
        fun reCommit(node: JSONObject?) {
            if (node == null) return
            val commit = node.optString("commit", "")
            if (commit.startsWith(AiAction.PREFIX)) {
                // 原 ACTION 里的 JSON 参数对 AI 没用，但格子原文是「续跳」的钥匙。
                // 用 act=pluginNext + 原文作为 args，AI 重新调 ToolRegistry 命中缓存。
                val txt = node.optString("text", "").trim()
                if (txt.isNotEmpty()) {
                    node.put("commit", AiAction.PREFIX + JSONObject()
                        .put("act", "pluginNext")
                        .put("tool", toolName)
                        .put("args", txt).toString())
                } else {
                    // 无文字的 ACTION 格子（纯图片/纯图标触发）在 AI 窗口里无法续跳：
                    // 原样留给宿主只会走进 AI 自己的「未知动作」。清掉 commit 让它惰性，
                    // 绝不冒充 AI 动作（那是把别的插件的点击喂给了 AI）。
                    node.put("commit", "")
                }
            } else if (commit.startsWith(PluginPanelWindow.SETTINGS_PREFIX) ||
                commit.startsWith(PluginPanelWindow.STORE_PREFIX) ||
                commit.startsWith(PluginPanelWindow.LUADICT_PREFIX) ||
                commit.startsWith(PluginPanelWindow.ASSET_PREFIX) ||
                commit.startsWith(PluginPanelWindow.SOUND_PREFIX) ||
                commit.startsWith(PluginPanelWindow.XCARD_PREFIX) ||
                commit.startsWith(PluginPanelWindow.CODE_PREFIX)
            ) {
                // 这些通道在宿主窗口里都按「当前 pluginId」操作目录/设置。
                // 在 AI 窗口（pluginId=ai-assistant）里透传，会把别的插件的
                // 设置/素材/音效写进 AI 自己的目录——数据串了。一律清空。
                node.put("commit", "")
            }
        }
        fun walk(node: JSONObject?) {
            if (node == null) return
            when (node.optString("type", "")) {
                "tabs" -> {
                    val arr = node.optJSONArray("tabs") ?: return
                    for (i in 0 until arr.length()) {
                        val tab = arr.optJSONObject(i) ?: continue
                        walk(tab.optJSONObject("body"))
                    }
                }
                "grid" -> {
                    val arr = node.optJSONArray("cells") ?: return
                    for (i in 0 until arr.length()) {
                        val c = arr.optJSONObject(i) ?: continue
                        reCommit(c)
                        walk(c)
                    }
                }
                "label" -> reCommit(node)
                else -> reCommit(node)
            }
        }
        walk(copy)
        return copy
    }

    private const val MAX_TEXT_CHARS = 4000
    /** 同一个工具允许连续下钻的最大次数（防止模型在分类页打转） */
    const val MAX_HOPS = 3
}

/** ACTION 通道前缀（与 [ScriptPlugin]/PluginPanelWindow 的 ACTION_PREFIX 逐字符一致） */
internal object AiAction {
    const val PREFIX = "\uE002ACTION\uE002"
}
