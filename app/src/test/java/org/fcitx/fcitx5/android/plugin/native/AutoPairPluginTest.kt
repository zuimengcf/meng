/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 成对输入测试。
 *
 * 这个插件是**唯一一个会被逐键调用**的原生插件，所以它出的错最贵：
 * 规则表多一条，用户打字时每个字符后面都会多一个符号。
 *
 * 测两类：
 *  ① [AutoPairPlugin.pairRules] —— 按键层规则表（分类开关、引号形态、去重标记）；
 *  ② [AutoPairPlugin.panelModel] —— 面板层页签与格子。
 *
 * 设置通过构造参数注入（生产走 SharedPreferences），因此不需要 Android 环境。
 */
class AutoPairPluginTest {

    private val manifest = NativePlugins.manifestOf("auto-pair")!!

    /** 用一张 Map 假装 SharedPreferences：键缺省时回落到传入的默认值 */
    private fun plugin(settings: Map<String, String> = emptyMap()) = AutoPairPlugin(
        manifest = manifest,
        readSetting = { key, def -> settings[key] ?: def },
    )

    private fun rules(settings: Map<String, String> = emptyMap()): List<JSONObject> {
        val json = runBlocking { plugin(settings).pairRules() } ?: return emptyList()
        val arr = JSONArray(json)
        return buildList { for (i in 0 until arr.length()) add(arr.getJSONObject(i)) }
    }

    // ===== 总开关 =====

    /**
     * 总开关关掉后规则表必须是空数组 —— 宿主据此一个字符都不改。
     *
     * 返回 null 或抛异常都不行：宿主会把「拿不到规则」当成读取失败，
     * 而这里的语义是「用户明确要求不要介入」，必须能被区分。
     */
    @Test
    fun totalSwitchOffYieldsEmptyRules() {
        assertEquals(0, rules(mapOf("enablePair" to "false")).size)
        // 关掉「自动补右」也是空表（只剩「包住选中」，那个由宿主选区逻辑处理）
        assertEquals(0, rules(mapOf("autoClose" to "false")).size)
    }

    // ===== 默认分类 =====

    /**
     * 默认只开中文括号与引号（原 JS 的 defaultValue 就是这么写的）。
     *
     * 英文括号、Markdown、代码块默认关：写中文的人打 `(` 不希望被补成 `()`。
     */
    @Test
    fun defaultGroupsAreChineseBracketsAndQuotes() {
        val opens = rules().map { it.getString("open") }
        assertTrue(opens.contains("（"))
        assertTrue(opens.contains("〔"))
        assertTrue(opens.contains("\u201C"))   // 中文弯引号
        assertTrue("英文括号默认关", opens.none { it == "(" })
        assertTrue("Markdown 默认关", opens.none { it == "*" })
        assertTrue("代码块默认关", opens.none { it == "```" })
    }

    /** 打开英文括号分类后规则里出现 `( ) [ ] { }` */
    @Test
    fun enablingEnglishBracketsAddsThem() {
        val opens = rules(mapOf("catEn" to "true")).map { it.getString("open") }
        assertTrue(opens.contains("("))
        assertTrue(opens.contains("["))
        assertTrue(opens.contains("{"))
    }

    // ===== 规则字段 =====

    /** 每条规则都带左右符号与 wrap/skip 两个能力开关 */
    @Test
    fun rulesCarryWrapAndSkipFlags() {
        val first = rules().first()
        assertEquals("（", first.getString("open"))
        assertEquals("）", first.getString("close"))
        assertEquals(true, first.getBoolean("wrap"))
        assertEquals(true, first.getBoolean("skip"))
    }

    /** 关闭「包住选中」「跳过右符号」后，规则里的标志位跟着变 */
    @Test
    fun wrapAndSkipFollowSettings() {
        val r = rules(mapOf("wrapSelection" to "false", "skipOver" to "false")).first()
        assertEquals(false, r.getBoolean("wrap"))
        assertEquals(false, r.getBoolean("skip"))
    }

    /**
     * Markdown 三种符号带 `noRepeatAfter` —— 连着敲第二个不重复补右。
     *
     * 【为什么这条单独测】它是「`**` 不会变成 `****`」的唯一保障。
     * 少了这个字段，写 Markdown 的人每敲一次粗体都要删掉两个多余字符。
     */
    @Test
    fun markdownSymbolsDeclareNoRepeat() {
        val md = rules(mapOf("catMd" to "true"))
            .filter { it.getString("open") in listOf("*", "_", "~") }
        assertEquals(3, md.size)
        for (r in md) {
            val noRepeat = r.getJSONArray("noRepeatAfter")
            assertEquals(1, noRepeat.length())
            assertEquals(r.getString("open"), noRepeat.getString(0))
        }
        // 中文括号没有这个字段（左括号后面再敲左括号是正常的嵌套）
        val cn = rules().first { it.getString("open") == "（" }
        assertTrue(!cn.has("noRepeatAfter"))
    }

    // ===== 引号形态 =====

    /**
     * 切到英文直引号后，规则里不再出现中文弯引号，而出现直双引号。
     *
     * 这是原 JS `applyQuoteStyle` 的行为：弯引号左右不同形，直引号左右同形，
     * 必须**换符号**而不是只换显示名——否则用户选了英文引号却打出弯引号。
     */
    @Test
    fun englishQuoteStyleReplacesCurlyQuotes() {
        val opens = rules(mapOf("quoteStyle" to "en")).map { it.getString("open") }
        assertTrue(opens.none { it == "\u201C" })
        assertTrue(opens.contains("\""))
        // 单引号整个不参与：否则 don't 会变成 don''t
        assertTrue(opens.none { it == "\u2018" })
    }

    /** 中文形态下保留弯引号与单引号 */
    @Test
    fun chineseQuoteStyleKeepsCurlyQuotes() {
        val opens = rules(mapOf("quoteStyle" to "cn")).map { it.getString("open") }
        assertTrue(opens.contains("\u201C"))
        assertTrue(opens.contains("\u2018"))
    }

    // ===== 面板层 =====

    /** 面板按「生效中的分类」出页签，每页末尾一格是「包住全文」 */
    @Test
    fun panelHasOneTabPerActiveGroup() {
        val model = JSONObject(plugin().panelModel(null, null))
        assertEquals("tabs", model.getString("type"))
        val tabs = model.getJSONArray("tabs")
        // 默认只开中文括号与引号 → 两页
        assertEquals(2, tabs.length())
        assertEquals("中文括号", tabs.getJSONObject(0).getString("label"))
        assertEquals("引号", tabs.getJSONObject(1).getString("label"))
        for (i in 0 until tabs.length()) {
            val cells = tabs.getJSONObject(i).getJSONObject("body").getJSONArray("cells")
            val last = cells.getJSONObject(cells.length() - 1)
            assertEquals("包住全文", last.getString("text"))
            assertTrue(last.getString("commit").contains("{editor}"))
        }
    }

    /** 格子 commit 里用 `{caret}` 让宿主把光标摆到中间 */
    @Test
    fun panelCellsPlaceCaretBetweenSymbols() {
        val model = JSONObject(plugin().panelModel(null, null))
        val cells = model.getJSONArray("tabs").getJSONObject(0)
            .getJSONObject("body").getJSONArray("cells")
        val first = cells.getJSONObject(0)
        assertEquals("（）", first.getString("text"))
        assertEquals("（{caret}）", first.getString("commit"))
    }

    /**
     * 面板列数：合法值（2..8）生效，非法值回落到 5。
     *
     * 原 JS 用 `parseInt` 然后没做范围校验，于是 `panelCols` 被写成 0 时
     * 会渲染出一个看不见格子的面板。这里收紧了范围。
     */
    @Test
    fun panelColumnsAreClamped() {
        fun colsOf(v: String) = JSONObject(
            plugin(mapOf("panelCols" to v)).panelModel(null, null)
        ).getJSONArray("tabs").getJSONObject(0).getJSONObject("body").getInt("cols")

        assertEquals(4, colsOf("4"))
        assertEquals(5, colsOf("5"))
        assertEquals(5, colsOf("0"))    // 越界 → 5
        assertEquals(5, colsOf("99"))   // 越界 → 5
        assertEquals(5, colsOf("abc"))  // 非数字 → 5
    }

    /** 总开关关掉时面板给一句说明，而不是空白 */
    @Test
    fun panelShowsHintWhenDisabled() {
        val model = JSONObject(plugin(mapOf("enablePair" to "false")).panelModel(null, null))
        assertEquals("label", model.getString("type"))
        assertTrue(model.getString("text").contains("关闭"))
    }

    /** 所有分类都关掉时也给说明（否则 tabs 为空，界面上什么也没有） */
    @Test
    fun panelShowsHintWhenNoGroupEnabled() {
        val settings = mapOf("catCn" to "false", "catQuote" to "false")
        val model = JSONObject(plugin(settings).panelModel(null, null))
        assertEquals("label", model.getString("type"))
    }
}