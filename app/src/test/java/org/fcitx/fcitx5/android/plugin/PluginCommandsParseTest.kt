/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * commands.json 的解析。
 *
 * 【为什么这份要紧】命令表独立成文件后，宿主的全部路由都建立在它的解析结果上：
 * 一个名字被漏掉，用户就永远敲不出那条命令；一个名字被重复收下，两条命令就会
 * 互相抢，最后谁都不响应。而这些错误在 JSON 里看着都「挺正常」，只能靠测试兜。
 */
class PluginCommandsParseTest {

    private fun parse(json: String) = PluginCommands.parseText(json)

    // ===== 基本形状 =====

    @Test
    fun parsesObjectForm() {
        val r = parse(
            """{"commands":[
                 {"name":"汇率","aliases":["rate","fx"],"action":"fx/rate",
                  "label":"汇率换算","hint":"法币之间"}]}"""
        )
        assertEquals(1, r.commands.size)
        val c = r.commands[0]
        assertEquals("汇率", c.name)
        assertEquals(listOf("rate", "fx"), c.aliases)
        assertEquals("fx/rate", c.action)
        assertEquals("汇率换算", c.label)
        assertEquals("法币之间", c.hint)
        assertNull(r.error)
    }

    @Test
    fun parsesBareArrayForm() {
        // 顶层直接是数组也认：少一层嵌套就少一处写错的机会
        val r = parse("""[{"name":"calc","action":"calc"}]""")
        assertEquals(1, r.commands.size)
        assertEquals("calc", r.commands[0].name)
    }

    @Test
    fun missingFileIsEmptyNotError() {
        // 没有 commands.json 是常态（大部分插件没有命令），不是错误
        val r = PluginCommands.parse(java.io.File("/nonexistent/commands.json"))
        assertTrue(r.commands.isEmpty())
        assertNull(r.error)
    }

    @Test
    fun brokenJsonDegradesWithoutThrowing() {
        // 命令表写坏了，插件本身仍要能用（面板、设置、粘贴变换都不受影响）
        val r = parse("""{"commands":[{"name":"a"}""")
        assertTrue(r.commands.isEmpty())
        assertTrue(r.error != null)
    }

    // ===== 别名 =====

    @Test
    fun allNamesPutsPrimaryFirstAndDedupes() {
        val r = parse("""{"commands":[{"name":"Calc","aliases":["calc","CALC","c"]}]}""")
        val c = r.commands[0]
        // 主名在前；大小写不同的重复项要折叠掉（匹配本就大小写不敏感）
        assertEquals(listOf("Calc", "c"), c.allNames)
    }

    @Test
    fun aliasEqualToNameIsDropped() {
        val r = parse("""{"commands":[{"name":"fx","aliases":["fx"]}]}""")
        assertEquals(emptyList<String>(), r.commands[0].aliases)
    }

    // ===== 非法与重复 =====

    @Test
    fun nameMustBeTypable() {
        // 数字开头会被 CommandRouter 当成 `.5` 这种小数误吞，用户永远敲不中
        val r = parse("""{"commands":[{"name":"5x"},{"name":"a b"},{"name":"ok"}]}""")
        assertEquals(listOf("ok"), r.commands.map { it.name })
        assertTrue(r.error!!.contains("非法"))
    }

    @Test
    fun leadingPrefixIsStripped() {
        // 有人照着用法写成 ".calc"：命令名本身不含前缀，替他去掉
        val r = parse("""{"commands":[{"name":".calc"},{"name":"/dw"},{"name":"。天气"}]}""")
        assertEquals(listOf("calc", "dw", "天气"), r.commands.map { it.name })
    }

    @Test
    fun duplicatePrimaryNameDropsTheWholeCommand() {
        // 两条命令的主名相同 → 后面那条整条丢弃。
        // 留着会让路由进入「冲突 → 谁都不响应」，比少一条命令糟得多。
        val r = parse(
            """{"commands":[
                 {"name":"天气","action":"a"},
                 {"name":"天气","action":"b"}]}"""
        )
        assertEquals(1, r.commands.size)
        assertEquals("a", r.commands[0].action)
        assertTrue(r.error!!.contains("重复"))
    }

    @Test
    fun conflictingAliasIsDroppedButCommandSurvives() {
        // 只有别名撞号时，**别丢整条命令**：weather 自己是个合法的独立命令，
        // 用户敲 .weather 仍该能用。丢的只是那个被占用的别名写法。
        // 【为什么这一条要单独断言】把这种情况也判成「整条丢弃」会让插件作者
        // 因为一个别名笔误而失去整条命令，报错还只出现在详情页角落——
        // 他只会觉得「我的命令莫名其妙没了」。
        val r = parse(
            """{"commands":[
                 {"name":"天气","action":"a"},
                 {"name":"weather","aliases":["天气","wt"],"action":"b"}]}"""
        )
        assertEquals(2, r.commands.size)
        // 冲突的「天气」被去掉，但不冲突的「wt」保留
        assertEquals(listOf("weather"), r.commands[1].allNames.take(1))
        assertEquals(listOf("wt"), r.commands[1].aliases)
        assertTrue(r.error!!.contains("占用"))
    }

    @Test
    fun aliasMayNotStealAnotherCommandsName() {
        val r = parse(
            """{"commands":[
                 {"name":"calc","action":"a"},
                 {"name":"c","aliases":["calc"],"action":"b"}]}"""
        )
        assertEquals(0, r.commands[1].aliases.size)
        assertTrue(r.error != null)
    }

    @Test
    fun emptyNameIsDropped() {
        val r = parse("""{"commands":[{"name":"","action":"x"},{"name":"ok"}]}""")
        assertEquals(listOf("ok"), r.commands.map { it.name })
    }

    @Test
    fun nonObjectEntriesAreSkipped() {
        val r = parse("""{"commands":["junk",5,null,{"name":"ok"}]}""")
        assertEquals(listOf("ok"), r.commands.map { it.name })
    }

    // ===== 展示 =====

    @Test
    fun displayLabelFallsBackToName() {
        val r = parse("""{"commands":[{"name":"b64e"},{"name":"q","label":"计算器"}]}""")
        assertEquals("b64e", r.commands[0].displayLabel)
        assertEquals("计算器", r.commands[1].displayLabel)
    }

    @Test
    fun actionMayBeEmpty() {
        // 留空 = 「插件自己按名字判断」，兼容还没拆出动作表的老插件
        val r = parse("""{"commands":[{"name":"calc"}]}""")
        assertEquals("", r.commands[0].action)
    }
}