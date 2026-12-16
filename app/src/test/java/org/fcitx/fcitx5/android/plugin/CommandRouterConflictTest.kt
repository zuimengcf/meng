/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CommandRouter.routeOf]：命令名冲突的裁决语义 —— **重复声明 = 双方都不工作**。
 *
 * [CommandRouter.resolve] 要读 [PluginHost] 快照（需要 Android 环境）跑不了 JVM 单测，
 * 但真正做决定的那个 `when` 已经在 [CommandRouter.routeOf] 里被抽成了纯函数。
 * 所以这一份测的是**线上跑的那段代码本身**，不是照着抄的副本——
 * 副本测试永远不会变红，也就抓不到「有人把规则改回最长别名优先」。
 *
 * 关于「哪些插件声明了这个名字」（[CommandRouter.ownersOf]）那一段读快照，
 * 属于集成路径，由插件详情页与真机敲命令覆盖。
 */
class CommandRouterConflictTest {

    private fun parsed(cmd: String, rest: String = "") = CommandRouter.Parsed(
        prefix = '.', cmd = cmd, rest = rest,
        argv = if (rest.isEmpty()) emptyList() else listOf(rest),
    )

    // ---------- 三态 ----------

    @Test
    fun nobodyDeclaresMeansUnknown() {
        // 没有插件认领：调用方照常弹「更多」。用户的 `.` 可能只是个句号。
        val r = CommandRouter.routeOf(emptyList(), parsed("c"))
        assertTrue("无人声明应是 Unknown，实际 $r", r is CommandRouter.Route.Unknown)
        assertEquals("c", (r as CommandRouter.Route.Unknown).parsed.cmd)
    }

    @Test
    fun singleOwnerMeansOk() {
        val r = CommandRouter.routeOf(listOf("calculator"), parsed("calc", "1+1"))
        assertTrue(r is CommandRouter.Route.Ok)
        r as CommandRouter.Route.Ok
        assertEquals("calculator", r.pluginId)
        // 参数必须完好带过去，否则插件拿到空参又要走一遍选标的页
        assertEquals("1+1", r.parsed.rest)
    }

    // ---------- 冲突：核心语义 ----------

    @Test
    fun twoOwnersMeansConflictAndNeitherWins() {
        // 【这是整轮改造的核心】不是「第一个胜出」，也不是「最长别名优先」。
        // 早先的实现让「声明了更长别名」的那个赢，用户遇到的是
        // 「同一个 .c 换了个去处」且找不到任何原因；现在直接作废并点名。
        val r = CommandRouter.routeOf(listOf("calculator", "telebox"), parsed("c"))
        assertTrue("两个声明者应是 Conflict，实际 $r", r is CommandRouter.Route.Conflict)
        r as CommandRouter.Route.Conflict
        assertEquals("c", r.cmd)
        // 两个名字都要在：只报一个的话，用户关掉它之后仍然不通
        assertEquals(listOf("calculator", "telebox"), r.pluginIds)
    }

    @Test
    fun conflictIsNotResolvedByOrder() {
        // 顺序不该影响结果：换个注册序，仍然是同一条冲突
        val a = CommandRouter.routeOf(listOf("a", "b"), parsed("c")) as CommandRouter.Route.Conflict
        val b = CommandRouter.routeOf(listOf("b", "a"), parsed("c")) as CommandRouter.Route.Conflict
        assertEquals(a.pluginIds.toSet(), b.pluginIds.toSet())
        assertEquals(2, a.pluginIds.size)
    }

    @Test
    fun threeOwnersAreAllReported() {
        // 撞三个也全念出来。只说前两个的话，用户关掉其中一个仍不通，
        // 会得出「关掉没用」的结论——而实际是第三个还在。
        val r = CommandRouter.routeOf(listOf("a", "b", "c"), parsed("x")) as CommandRouter.Route.Conflict
        assertEquals(3, r.pluginIds.size)
        assertEquals(listOf("a", "b", "c"), r.pluginIds)
    }

    @Test
    fun conflictOnlyAffectsTheCollidingName() {
        // A 声明 c 与 calc，B 只声明 c。
        // `c` 谁都不响应，但 `calc` 只有 A 认领 → 照常去 A。
        // 【为什么要测这条】「冲突」听起来像整个插件失效，实际只影响撞名的那一条；
        // 用户在详情页看到一条红字，不该以为另外三十条也废了。
        val c = CommandRouter.routeOf(listOf("a", "b"), parsed("c"))
        val calc = CommandRouter.routeOf(listOf("a"), parsed("calc"))
        assertTrue(c is CommandRouter.Route.Conflict)
        assertTrue(calc is CommandRouter.Route.Ok)
        assertEquals("a", (calc as CommandRouter.Route.Ok).pluginId)
    }

    // ---------- parse 侧不受冲突影响 ----------

    @Test
    fun parseStillRecognizesConflictedCommand() {
        // 冲突发生在 resolve，不在 parse：`.c 1+1` 依然切成 cmd=c / rest=1+1。
        // 若 parse 阶段就把冲突命令丢掉，宿主连「这条命令存在、只是撞了」都判断不出来，
        // 只能沉默——用户看到的是「敲了没反应」，比报错更难查。
        val p = CommandRouter.parse(".c 1+1")!!
        assertEquals("c", p.cmd)
        assertEquals("1+1", p.rest)
    }

    // ---------- 中文别名 ----------

    @Test
    fun chineseAliasIsOneCommandName() {
        // `.解析 <链接>`：中文别名必须整体当作一个命令名，不能在第一个汉字处截断，
        // 也不能因为后面紧跟空格就把 `解` 当命令。
        val p = CommandRouter.parse("。解析 https://www.pixiv.net/artworks/1")!!
        assertEquals("解析", p.cmd)
        assertEquals("https://www.pixiv.net/artworks/1", p.rest)
        assertEquals('。', p.prefix) // 中文标点下敲出来的句号也要认
    }

    @Test
    fun chineseAliasSurvivesLowercasing() {
        // 中文没有大小写，lowercase() 后仍是原样。
        // 【这条防什么】防「有人以为中文别名也要过一遍大小写/拼音映射」这类过度设计。
        assertEquals("抓取", CommandRouter.parse(".抓取 https://a.com")!!.cmd)
        assertEquals("抓取", CommandRouter.parse("。抓取")!!.cmd)
    }

    @Test
    fun chineseAliasConflictIsReportedLikeAnyOther() {
        // 中文命令撞名和英文一样处理——别名是中文不代表有豁免
        val r = CommandRouter.routeOf(listOf("dreamworks", "another"), parsed("解析"))
        assertTrue(r is CommandRouter.Route.Conflict)
        assertEquals("解析", (r as CommandRouter.Route.Conflict).cmd)
    }
}