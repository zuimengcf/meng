/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.plugin.PluginInfo
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.fcitx.fcitx5.android.plugin.PluginRuntimeStats
import org.fcitx.fcitx5.android.plugin.PluginSourceKind
import org.fcitx.fcitx5.android.plugin.PluginState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 收纳插件面板模型测试。
 *
 * 收纳是个「容器」：它自己不干活，只负责把别的插件的入口摆出来。
 * 因此这里测的全是**摆得对不对**——哪些该出现、点下去发什么信号。
 * 数据源（StatusAreaOrder / PluginHost）通过构造参数注入，不起 Android 环境。
 */
class TuckBoxPluginTest {

    private val manifest = NativePlugins.manifestOf("tuck-box")!!

    private fun info(
        id: String,
        name: String,
        state: PluginState = PluginState.Enabled,
    ) = PluginInfo(
        manifest = PluginManifest(id = id, name = name, version = 1, versionText = "1.0"),
        state = state,
        stats = PluginRuntimeStats(),
        source = PluginSourceKind.Native,
    )

    private fun plugin(
        tucked: Set<String>,
        installed: List<PluginInfo>,
    ) = TuckBoxPlugin(
        manifest = manifest,
        tuckedKeys = { tucked },
        plugins = { installed },
    )

    // ===== 空盒 =====

    /**
     * 没有收纳任何插件时给一句说明，而不是一个空网格。
     *
     * 空 grid 在界面上是一块空白，用户会以为插件坏了。
     */
    @Test
    fun emptyBoxShowsHint() {
        val model = JSONObject(plugin(emptySet(), listOf(info("a", "甲"))).panelModel(null, null))
        assertEquals("label", model.getString("type"))
        assertTrue(model.getString("text").contains("空"))
    }

    // ===== orderKey 前缀过滤 =====

    /**
     * 只认 `a:plugin:` 前缀的条目。
     *
     * `KEY_TUCKED` 是「状态栏区域被收起」的通用集合，里面除了插件条目
     * 还有语言切换、剪贴板等别的控件的 orderKey。全盘照收会把输入法自己的
     * 按钮当成插件列出来。
     */
    @Test
    fun ignoresNonPluginKeys() {
        val tucked = setOf("a:plugin:alpha", "a:lang-switch", "b:clipboard")
        val model = JSONObject(
            plugin(tucked, listOf(info("alpha", "甲"), info("lang-switch", "语言"))).panelModel(null, null)
        )
        val texts = cellsOf(model).map { it.getString("text") }
        assertTrue("应列出 alpha", texts.any { it.startsWith("甲") })
        assertTrue("不应列出语言切换", texts.none { it.contains("语言") })
    }

    /** 已卸载但残留在集合里的 id 不出现（点进去是死链） */
    @Test
    fun skipsUninstalledIds() {
        val model = JSONObject(
            plugin(setOf("a:plugin:gone"), listOf(info("alpha", "甲"))).panelModel(null, null)
        )
        // 一个都没列出来 → 退回空盒提示
        assertEquals("label", model.getString("type"))
    }

    // ===== 状态后缀 =====

    /**
     * 停用/熔断的插件照样列出，但带状态后缀。
     *
     * 收纳是「放到盒子里」而不是「删除」——如果停用的插件从盒子里消失，
     * 用户会以为它被删了。带后缀则能看懂「它还在，只是没开」。
     */
    @Test
    fun showsStatusSuffixForDisabledAndTripped() {
        val installed = listOf(
            info("on", "甲"),
            info("off", "乙", PluginState.Disabled),
            info("trip", "丙", PluginState.Tripped),
            info("incompat", "丁", PluginState.Incompatible),
        )
        val tucked = setOf("a:plugin:on", "a:plugin:off", "a:plugin:trip", "a:plugin:incompat")
        val texts = cellsOf(JSONObject(plugin(tucked, installed).panelModel(null, null)))
            .map { it.getString("text") }
        // 首格是说明（「已收纳 N 个」），插件格从第二个开始
        assertEquals("已收纳 4 个 · " + TuckBoxPlugin.HINT_TAP_ICON, texts.first())
        assertEquals("甲", texts[1])
        assertTrue(texts.any { it == "乙（停用）" })
        assertTrue(texts.any { it == "丙（熔断）" })
        assertTrue(texts.any { it == "丁（不兼容）" })
    }

    // ===== 顺序稳定 =====

    /**
     * 盒子里的次序跟插件列表一致，而不是跟存储集合的哈希序一致。
     *
     * 【为什么单独测这一条】`KEY_TUCKED` 是 `StringSet`，迭代顺序不保证稳定。
     * 若直接按集合顺序铺格子，同一批插件每次打开盒子可能排成不同样子——
     * 用户会以为格子在自己乱跳。这里注入一个「顺序与列表相反」的集合，
     * 断言输出仍按列表序。
     */
    @Test
    fun orderFollowsPluginListNotTuckedSet() {
        val installed = listOf(info("alpha", "甲"), info("beta", "乙"), info("gamma", "丙"))
        // LinkedHashSet 保留插入序 gamma→beta→alpha（与列表相反）
        val tucked = linkedSetOf("a:plugin:gamma", "a:plugin:beta", "a:plugin:alpha")
        val texts = cellsOf(JSONObject(plugin(tucked, installed).panelModel(null, null)))
            .map { it.getString("text") }
        // 首格是说明，最后是「全部取回」
        assertEquals(
            listOf("已收纳 3 个 · " + TuckBoxPlugin.HINT_TAP_ICON,
                "甲", "乙", "丙", "全部取回"),
            texts,
        )
    }

    // ===== 点按通道 =====

    /**
     * 每个插件格子的 commit 是「打开那个插件」的通道，末尾一格是「全部取回」。
     *
     * 这两条前缀是插件与宿主之间唯一的约定：值写错了不会报错，
     * 只会表现为「点了没反应」——所以必须逐字断言。
     */
    @Test
    fun cellsCarryOpenAndRestoreChannels() {
        val model = JSONObject(
            plugin(setOf("a:plugin:alpha"), listOf(info("alpha", "甲"))).panelModel(null, null)
        )
        val cells = cellsOf(model)
        // 首格是说明（commit 为空）
        assertEquals("", cells.first().getString("commit"))
        assertEquals(TuckBoxPlugin.OPEN_PREFIX + "alpha", cells[1].getString("commit"))
        assertEquals(TuckBoxPlugin.RESTORE_ALL, cells.last().getString("commit"))
        assertEquals("全部取回", cells.last().getString("text"))
        assertEquals("grid", model.getString("type"))
        assertEquals(3, model.getInt("cols"))
    }

    private fun cellsOf(model: JSONObject) = buildList {
        val arr = model.getJSONArray("cells")
        for (i in 0 until arr.length()) add(arr.getJSONObject(i))
    }
}