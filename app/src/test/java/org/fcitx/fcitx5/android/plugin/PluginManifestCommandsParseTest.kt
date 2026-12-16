/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * manifest 里 `commands` 字段的解析：宿主不认识任何具体命令名，
 * 只按插件自己声明的清单路由，所以**解析的正确性就是路由的正确性**。
 */
class PluginManifestCommandsParseTest {

    private fun manifestWith(commands: String?): PluginManifest? {
        val json = buildString {
            append("""{"id":"telebox","name":"TeleBox","version":1,"action":"panel","hooks":[]""")
            if (commands != null) append(""","commands":$commands""")
            append("}")
        }
        return MengPackage.parseManifest(json)
    }

    @Test
    fun commandsListIsParsedInOrder() {
        val m = manifestWith("""["calc","c","算"]""")
        assertNotNull(m)
        assertEquals(listOf("calc", "c", "算"), m!!.commands)
    }

    @Test
    fun missingCommandsMeansEmptyList() {
        // 不声明 commands 的老插件必须照常加载——这是向后兼容的底线
        val m = manifestWith(null)
        assertNotNull(m)
        assertTrue(m!!.commands.isEmpty())
    }

    @Test
    fun emptyArrayIsEmptyList() {
        assertEquals(emptyList<String>(), manifestWith("[]")!!.commands)
    }

    @Test
    fun whitespaceIsTrimmed() {
        // 手写 JSON 时很容易写成 " calc "，不该因此路由不到
        assertEquals(listOf("calc"), manifestWith("""["  calc  "]""")!!.commands)
    }

    @Test
    fun leadingPrefixIsStrippedBecauseCommandsAreBareNames() {
        // 有人会照着用法写成 ".calc" / "/calc"：命令名本身不含前缀，替他去一次
        assertEquals(listOf("calc", "calc2"), manifestWith("""[".calc","/calc2"]""")!!.commands)
    }

    @Test
    fun blankAndNonStringEntriesAreDropped() {
        // 空串、纯空白、数字、null：都不是命令名，直接丢，不保留占位
        val m = manifestWith("""["calc","","   ",5,null]""")
        assertEquals(listOf("calc"), m!!.commands)
    }

    @Test
    fun entryWithWhitespaceInsideIsDropped() {
        // `"calc 1+1"` 是把「用法」当成了「命令名」写，这种整条丢掉，
        // 否则用户敲 `.calc` 永远命中不到它（命令名里不可能有空格）
        val m = manifestWith("""["calc 1+1","calc"]""")
        assertEquals(listOf("calc"), m!!.commands)
    }

    @Test
    fun duplicateAliasesAreDedupedCaseInsensitively() {
        // `Calc` 与 `calc` 是同一条命令（匹配本就大小写不敏感），
        // 留着两份会让「最长别名优先」算错长度
        val m = manifestWith("""["calc","Calc","CALC"]""")
        assertEquals(listOf("calc"), m!!.commands)
    }

    @Test
    fun nonArrayCommandsIsIgnored() {
        // 写成字符串或对象是笔误，不该让整个 manifest 解析失败
        assertTrue(manifestWith(""""calc"""").let { it == null || it.commands.isEmpty() })
        assertTrue(manifestWith("""{"a":1}""").let { it == null || it.commands.isEmpty() })
    }

    @Test
    fun otherFieldsStillParseWhenCommandsIsJunk() {
        // 关键：坏 commands 不能拖垮 id/action —— 否则插件会整个装不上
        val m = manifestWith(""""junk"""")
        assertNotNull(m)
        assertEquals("telebox", m!!.id)
        assertEquals("panel", m.action)
    }
}