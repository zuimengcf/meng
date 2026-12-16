/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.plugin.KeyCommitHook
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 成对输入（原生版）。
 *
 * ## 原插件
 *
 * id `auto-pair`，《成对输入》v1.4，`hooks=["KeyCommit"]`，原 plugin.js 127 行。
 * 转写后 id / name / version / 设置项 / 图标 / 优先级全部照旧，
 * manifest 只把 `type` 从 `"script"` 改成 `"code"`。
 *
 * ## 它做两件事
 *
 *  **① 按键层（[pairRules]）**：敲左符号自动补右、光标停中间、有选区时包住、
 *  右边已是右符号时跳过。宿主在设置变更/键盘弹起时取一次表并缓存，
 *  每次敲键只做内存查表 —— 所以这一步不可能是每键回调，它**必须**归还数据。
 *
 *  **② 面板层（[panelModel]）**：键盘上敲不出的符号（``` 代码块、⟨⟩ 角括号），
 *  点格子直接插入，光标同样停在中间。
 *
 * ## 转写要点
 *
 * 原 JS 里对规则的判断散在 `collectRules` / `applyQuoteStyle` / `enabled` 几个函数，
 * 这里合并成一组 Kotlin 函数，**逻辑逐条对齐**：分类顺序、默认值、
 * 引号形态切换时「弯引号换成直引号、单引号整个不参与」这两条都没变。
 * 判定顺序也没变——先总开关，再自动补右，最后逐分类。
 */
class AutoPairPlugin(
    override val manifest: PluginManifest,
    /**
     * 设置读取器：`(key, defaultValue) -> 值`。
     *
     * 【为什么是个可注入的 lambda，而不是直接调 PluginHost】规则表生成是纯逻辑
     * （字符串集合进、JSON 数组出），值得单测覆盖；而 PluginHost.settingOf 要
     * Android Context，在 JVM 单测里拿不到。默认实现走宿主 SharedPreferences，
     * 生产路径行为不变；测试传一张 Map 即可。转正不影响已存配置——
     * 键名与原 JS 插件完全一致。
     *
     * 【为什么是 internal 而不是 private】private 属性会在外部用命名参数时被拒
     * （单测需要 `AutoPairPlugin(manifest, readSetting = ...)`），internal 足够收口。
     */
    internal val readSetting: (String, String) -> String = { key, def ->
        PluginHost.settingOf(manifest.id, key, def)
    },
) : NativePlugin, NativePanelHook, KeyCommitHook {

    // ===== 设置读取 =====

    /**
     * 布尔设置：缺省/空串一律回落到 [def]。
     *
     * 与原 JS 的 `enabled()` 一致：脚本层拿到的是 `ctx.settings` 字符串字典，
     * 未设置时键不存在 → 用默认值。这里复用宿主同一个 SharedPreferences 存储，
     * 所以用户之前调过的设置**原样生效**，转正不会把配置清空。
     */
    private fun flag(key: String, def: Boolean): Boolean =
        readSetting(key, def.toString()).let {
            if (it.isEmpty()) def else it == "true"
        }

    private fun textOf(key: String, def: String): String =
        readSetting(key, def).ifEmpty { def }

    // ===== 符号分类表 =====

    /**
     * 一个成对符号。
     *
     * ⚠️ 类名不能叫 `Pair`：Kotlin 自带 `kotlin.Pair`，同名会让
     * `List<Pair>` 的推断与字段访问全部歧义（编译器把 `pairs` 当成 kotlin.Pair，
     * 于是 `withIndex`/解构/I 此前报的那一串错都来源于此）。
     * [noRepeat] 非空时左侧命中则不再补右（如 `**` 不变 `****`）。
     */
    private class SymbolPair(
        val open: String,
        val close: String,
        val noRepeat: List<String> = emptyList(),
    )

    /** 一个分类：能各自关掉（中文括号每句都用，代码块只在写文档时用） */
    private class SymbolGroup(
        val key: String,
        val label: String,
        val pairs: List<SymbolPair>,
        /** 缺省的开关状态：只有中文括号与引号默认开 */
        val defaultOn: Boolean = false,
    )

    /**
     * 引号形态换算：中文弯引号 ↔ 英文直引号。
     *
     * 【为什么换符号而不是只换标签】弯引号左右不同形（`“`/`”`），直引号左右同形（`"`）。
     * 只改显示名而仍提交弯引号，用户选了「英文直引号」却打出弯引号 —— 那是骗人。
     * 单引号（`‘’`）直接剔除：英文直单引号参与成对会把 `don't` 变成 `don''t`。
     */
    private fun applyQuoteStyle(pairs: List<SymbolPair>, style: String): List<SymbolPair> {
        if (style != "en") return pairs
        val out = ArrayList<SymbolPair>(pairs.size)
        for (p in pairs) {
            when (p.open) {
                "\u201C" -> out.add(SymbolPair("\"", "\""))  // “ → "
                "\u2018" -> Unit                            // ‘ 整个不参与
                else -> out.add(p)
            }
        }
        return out
    }

    /** 全部分类（原 JS CATEGORIES 的直译，顺序即面板页签顺序） */
    private fun groups(): List<SymbolGroup> = listOf(
        SymbolGroup(
            "catCn", "中文括号",
            listOf(
                SymbolPair("（", "）"), SymbolPair("〔", "〕"),
                SymbolPair("【", "】"), SymbolPair("《", "》"),
                SymbolPair("〈", "〉"), SymbolPair("「", "」"), SymbolPair("『", "』"),
            ),
            defaultOn = true,
        ),
        SymbolGroup(
            "catEn", "英文括号",
            listOf(SymbolPair("(", ")"), SymbolPair("[", "]"), SymbolPair("{", "}")),
        ),
        SymbolGroup(
            "catQuote", "引号",
            listOf(
                SymbolPair("\u201C", "\u201D"), SymbolPair("\u2018", "\u2019"),
                SymbolPair("\"", "\""), SymbolPair("`", "`"),
            ),
            defaultOn = true,
        ),
        SymbolGroup(
            "catMd", "Markdown",
            listOf(
                SymbolPair("*", "*", listOf("*")),
                SymbolPair("_", "_", listOf("_")),
                SymbolPair("~", "~", listOf("~")),
            ),
        ),
        SymbolGroup("catCode", "代码块", listOf(SymbolPair("```", "```"))),
        SymbolGroup(
            "catAngle", "特殊括号",
            listOf(SymbolPair("\u27E8", "\u27E9"), SymbolPair("\u3014", "\u3015")),
        ),
    )

    /**
     * 当前生效的分类与符号。
     *
     * 返回「分类 + 它对实际生效的符号列表」两项一组。这里用宿主自己的
     * [SymbolGroup] 与 [SymbolPair] 承载，不借用 kotlin.Pair ——
     * 名称相近、语义不同，混用只会在解构时出错。
     */
    private fun activeGroups(): List<ActiveGroup> {
        val style = textOf("quoteStyle", "cn")
        val out = ArrayList<ActiveGroup>(groups().size)
        for (g in groups()) {
            if (!flag(g.key, g.defaultOn)) continue
            val pairs = if (g.key == "catQuote") applyQuoteStyle(g.pairs, style) else g.pairs
            out.add(ActiveGroup(g, pairs))
        }
        return out
    }

    /** 生效中的一项：分类元信息 + 按当前设置换形后的符号列表 */
    private class ActiveGroup(
        val group: SymbolGroup,
        val pairs: List<SymbolPair>,
    )

    // ===== ① 按键层 =====

    /**
     * 成对规则表（宿主缓存，每次敲键内存查表）。
     *
     * 返回空数组表示「不介入」——宿主一个字符都不改。
     * 「包住选中」「跳过右符号」是规则表里的字段，由宿主引擎执行，
     * 插件只声明「这两个能力开不开」，不自己实现按键处理。
     */
    override suspend fun pairRules(): String? {
        if (!flag("enablePair", true)) return "[]"
        if (!flag("autoClose", true)) return "[]"
        val wrap = flag("wrapSelection", true)
        val skip = flag("skipOver", true)
        val arr = JSONArray()
        for (ag in activeGroups()) {
            for (p in ag.pairs) {
                val o = JSONObject()
                    .put("open", p.open)
                    .put("close", p.close)
                    .put("wrap", wrap)
                    .put("skip", skip)
                if (p.noRepeat.isNotEmpty()) {
                    o.put("noRepeatAfter", JSONArray(p.noRepeat))
                }
                arr.put(o)
            }
        }
        return arr.toString()
    }

    // ===== ② 面板层 =====

    /**
     * 面板模型：每个分类一页，格子显示「左右」，点按插入并把光标停中间。
     *
     * 每页末尾补一个「包住全文」：已经打好一段字想整体包起来时，
     * 不用先手动选中 —— 走 `{editor}` 占位符取全文 + REPLACE 通道整体替换。
     * 插件拿不到也不需要输入框内容。
     */
    override fun panelModel(query: String?, ctxJson: String?): String {
        if (!flag("enablePair", true)) {
            return labelModel("成对输入已关闭。到插件设置里打开「成对输入」即可。")
        }
        val cols = textOf("panelCols", "5").toIntOrNull()?.takeIf { it in 2..8 } ?: 5
        val tabs = JSONArray()
        for (ag in activeGroups()) {
            val cells = JSONArray()
            for (p in ag.pairs) {
                // 格子显示「（）」，commit 里插 {caret} 让宿主把光标摆到中间
                cells.put(
                    JSONObject()
                        .put("text", p.open + p.close)
                        .put("commit", p.open + "{caret}" + p.close)
                )
            }
            cells.put(
                JSONObject()
                    .put("text", "包住全文")
                    .put("commit", wrapWholeCommit(ag.group))
            )
            tabs.put(
                JSONObject()
                    .put("label", ag.group.label)
                    .put(
                        "body",
                        JSONObject().put("type", "grid").put("cols", cols).put("cells", cells)
                    )
            )
        }
        if (tabs.length() == 0) {
            return labelModel("没有开启任何符号分类。到插件设置里勾选想用的类别。")
        }
        return JSONObject().put("type", "tabs").put("tabs", tabs).toString()
    }

    /**
     * 「包住全文」的提交内容：该分类第一个符号对 + 输入框全文 + 右符号。
     *
     * 原 JS 用 `CATEGORIES[i].pairs[0]`（**未换算引号形态**的原始第一项）。
     * 这里照抄这个细节：引号页的「包住全文」永远用弯引号 `“”`。
     * 理由与原来一致——它是「给整段话加引号」的格式化动作，
     * 而 quoteStyle 只影响「敲一下自动补右」时用哪种引号。
     */
    private fun wrapWholeCommit(group: SymbolGroup): String {
        val first = group.pairs.firstOrNull() ?: return "{editor}"
        return REPLACE_PREFIX + first.open + "{editor}" + first.close
    }

    /** 一句话提示模型（不可点、无 commit） */
    private fun labelModel(text: String): String = JSONObject()
        .put("type", "label")
        .put("text", text)
        .put("size", 15)
        .toString()

    companion object {
        private const val REPLACE_PREFIX = "\uE000REPLACE\uE000"

        /**
         * manifest 原文。对照 plugin-packages/src/auto-pair/plugin/manifest.json：
         * settings 一节**逐字保留**（含 hint 文案），只把 type 改成 code。
         *
         * 【为什么设置项必须原样搬过来】用户已经调过的分类开关、引号形态、
         * 面板列数都存在宿主 SharedPreferences 里，键名一变就读不到了——
         * 表现是「转正之后我的设置全没了」。
         */
        private val MANIFEST_JSON = """
            {
              "id": "auto-pair",
              "name": "成对输入",
              "version": "1.4",
              "apiVersion": 3,
              "icon": "format_quote",
              "priority": 100,
              "type": "code",
              "action": "panel",
              "ui": "frame",
              "hooks": ["KeyCommit"],
              "netEnabled": false,
              "description": "敲左符号自动补右并把光标停在中间（（）→ 括号中间），有选区时把选中内容包起来，光标右边已是右符号时直接跳过。符号分六类各自开关：中文括号、英文括号、引号、Markdown 强调、代码块、特殊括号。另带面板：点格子直接插入成对符号，也是光标停中间。行为由宿主原生代码实现，不经脚本解释器。",
              "settings": [
                {"key": "enablePair", "label": "成对输入", "type": "switch", "defaultValue": "true", "group": "总开关", "quick": true, "hint": "关掉后打字完全按原来的来，一格都不改。"},
                {"key": "autoClose", "label": "自动补右", "type": "switch", "defaultValue": "true", "group": "总开关", "hint": "敲左符号时自动补上右符号。关掉后只保留「包住选中」。"},
                {"key": "wrapSelection", "label": "包住选中", "type": "switch", "defaultValue": "true", "group": "总开关", "hint": "先选中一段文字，再敲左符号 → 直接变成「（选中内容）」，不用手动补。"},
                {"key": "skipOver", "label": "跳过右符号", "type": "switch", "defaultValue": "true", "group": "总开关", "hint": "光标右边正好是同一个右符号时，敲它就只是跳过去，不再插一个。这就是补右后不用手动右移的原因。"},
                {"key": "catCn", "label": "中文括号", "type": "switch", "defaultValue": "true", "group": "符号分类", "quick": true, "hint": "（）〔〕【】《》〈〉「」『』"},
                {"key": "catEn", "label": "英文括号", "type": "switch", "defaultValue": "false", "group": "符号分类", "quick": true, "hint": "( ) [ ] { }  —— 写代码的打开，写中文的关着。"},
                {"key": "catQuote", "label": "引号", "type": "switch", "defaultValue": "true", "group": "符号分类", "quick": true, "hint": "“” ‘’ 以及直双引号与反引号。单引号不参与——否则 don't 会变成 don''t。"},
                {"key": "catMd", "label": "Markdown 强调", "type": "switch", "defaultValue": "false", "group": "符号分类", "hint": "* _ ~ 三种。左右同形，连着敲第二个时不会重复补右（** 不会变 ****）。"},
                {"key": "catCode", "label": "代码块", "type": "switch", "defaultValue": "false", "group": "符号分类", "hint": "``` 三反引号代码块。只能在面板里点，键盘上敲不出一整串。"},
                {"key": "catAngle", "label": "特殊括号", "type": "switch", "defaultValue": "false", "group": "符号分类", "hint": "⟨⟩ 数学角括号等少见的成对符号。"},
                {"key": "quoteStyle", "label": "引号形态", "type": "select", "defaultValue": "cn", "options": ["cn|中文弯引号 “”", "en|英文直引号 \"\""], "group": "细节"},
                {"key": "panelCols", "label": "面板列数", "type": "select", "defaultValue": "5", "options": ["4|4 列", "5|5 列", "6|6 列"], "group": "细节"}
              ]
            }
        """.trimIndent()

        val DEF = NativePlugins.Definition(MANIFEST_JSON) { m -> AutoPairPlugin(m) }
    }
}