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
 * [CommandRouter.parse] 的边界：命中要准，**误吞更要不发生**。
 *
 * 这一层是纯函数，不碰 PluginHost，所以能直接跑 JVM 单测。
 * （[CommandRouter.resolve] 要读插件快照，属于集成路径，不在这里测。）
 */
class CommandRouterParseTest {

    // ---------- 三个前缀等价 ----------

    @Test
    fun dotSlashAndChinesePeriodAllParseToSameCommand() {
        for (p in listOf('.', '/', '。')) {
            val r = CommandRouter.parse("${p}calc 1+1")
            assertNotNull("前缀 $p 应命中", r)
            assertEquals("calc", r!!.cmd)
            assertEquals("1+1", r.rest)
            assertEquals(p, r.prefix)
        }
    }

    // ---------- 误吞防护：这三类绝不能命中 ----------

    @Test
    fun decimalIsNotACommand() {
        // `.5` `.25`：小数、价格、版本号。第二字符是数字 → 不命中
        assertNull(CommandRouter.parse(".5"))
        assertNull(CommandRouter.parse(".25"))
        assertNull(CommandRouter.parse("。5"))
    }

    @Test
    fun ellipsisIsNotACommand() {
        // 省略号：`.` `。` 连写。第二字符仍是标点 → 不命中
        assertNull(CommandRouter.parse("..."))
        assertNull(CommandRouter.parse("。。。"))
        assertNull(CommandRouter.parse("……"))
    }

    @Test
    fun loneSlashIsNotACommand() {
        // `/` 单独一个：q[1] 不存在（length < 2）
        assertNull(CommandRouter.parse("/"))
        // `/` 后接数字：不是命令名首字符
        assertNull(CommandRouter.parse("/2"))
    }

    @Test
    fun pathLikeInputParsesButIsGatedByResolve() {
        // 【这一条记录的是分层，不是缺陷】
        // `/sdcard` 的 `s` 是字母，所以 parse 在语法层**会**把它当成命令名 `sdcard`。
        // 但语法层没有能力、也不该去判断「这是路径还是命令」——那是注册表的事：
        // 没有任何插件声明 `sdcard` 时 CommandRouter.resolve 返回 Route.Unknown，
        // 「更多」按钮于是照常弹面板，用户敲的路径一个字都不会被动。
        //
        // 反过来若在 parse 里加启发式（比如「含 `/` 的都不算命令」），
        // `.git-pr` 这类带连字符、`/a/b` 这类带斜杠的合法输入就要回来打补丁，
        // 而真正该拦的 `.5` `...` 已经由「首字符必须是字母」拦住了。
        val r = CommandRouter.parse("/sdcard/Download")
        assertEquals("sdcard", r!!.cmd)
        assertEquals("/Download", r.rest)
    }

    // ---------- 门禁在 resolve，不在 parse ----------

    @Test
    fun unknownCommandStillParsesBecauseRoutingDecides() {
        // `.没有这个命令 x`：语法上是命令，但没有插件注册它 → Route.Unknown →
        // 「更多」照常弹面板。parse 不做白名单，因为它读不到插件表。
        assertEquals("没有这个命令", CommandRouter.parse(".没有这个命令 x")!!.cmd)
    }

    @Test
    fun ordinarySentenceStartingWithPunctuationIsNotACommand() {
        // 真句子里中文句号后接汉字：`. 那` 这种带空格的仍不命中（q[1] 是空格）
        assertNull(CommandRouter.parse("。 明天见"))
        // 但「。天气」这种无空格连写**会**命中——这是设计取舍，见下面那条测试
    }

    // ---------- 命令名里允许数字与连字符 ----------

    @Test
    fun digitsInsideCommandNameAreKept() {
        // `crazy4` `mp3` 这类名字真实存在：首字符是字母，后面带数字
        assertEquals("crazy4", CommandRouter.parse(".crazy4")!!.cmd)
        assertEquals("mp3", CommandRouter.parse(".mp3")!!.cmd)
    }

    @Test
    fun hyphenInsideCommandNameIsKept() {
        // `git-pr` 这类名字：连字符属于命令名的一部分
        val r = CommandRouter.parse(".git-pr")
        assertEquals("git-pr", r!!.cmd)
        assertEquals("", r.rest)
    }

    @Test
    fun underscoreStartsInternalCommand() {
        // `_debug`：`_` 允许作为首字符（内部命令约定）
        assertEquals("_debug", CommandRouter.parse("._debug")!!.cmd)
    }

    // ---------- 大小写 ----------

    @Test
    fun commandNameIsLowercased() {
        // `.Calc` 与 `.calc` 是同一条：宿主统一转小写再查表
        assertEquals("calc", CommandRouter.parse(".Calc 1+1")!!.cmd)
        assertEquals("calc", CommandRouter.parse(".CALC")!!.cmd)
    }

    // ---------- 参数切分 ----------

    @Test
    fun restIsTrimmedAndArgvSplitOnWhitespace() {
        val r = CommandRouter.parse(".weather   北京   朝阳 ")!!
        assertEquals("北京   朝阳", r.rest) // rest 保留内部原样空白
        assertEquals(listOf("北京", "朝阳"), r.argv) // argv 按空白切
    }

    @Test
    fun noArgsMeansEmptyRestAndArgv() {
        val r = CommandRouter.parse(".weather")!!
        assertEquals("", r.rest)
        assertTrue(r.argv.isEmpty())
    }

    @Test
    fun argsKeepSpacesForCommandsThatNeedThem() {
        // `quote 明天 你好` 这类要保留原句的命令靠 rest；按位置取参的靠 argv
        val r = CommandRouter.parse(".quote 明天 你好 呀")!!
        assertEquals("明天 你好 呀", r.rest)
        assertEquals(listOf("明天", "你好", "呀"), r.argv)
    }

    // ---------- 中文命令 ----------

    @Test
    fun chineseCommandNameWorks() {
        // `.天气 北京`：`天` 的 isLetter() 为 true（CJK 算字母）
        val r = CommandRouter.parse(".天气 北京")!!
        assertEquals("天气", r.cmd)
        assertEquals("北京", r.rest)
    }

    // ---------- 边界 ----------

    @Test
    fun emptyOrTooShortReturnsNull() {
        assertNull(CommandRouter.parse(null))
        assertNull(CommandRouter.parse(""))
        assertNull(CommandRouter.parse("."))
        assertNull(CommandRouter.parse(" "))
        assertNull(CommandRouter.parse("abc")) // 没前缀
        assertNull(CommandRouter.parse(" calc")) // trim 后没前缀
    }

    @Test
    fun leadingAndTrailingWhitespaceIsTrimmed() {
        // 前后空白不该影响判断：输入框里偶尔带前导空格
        val r = CommandRouter.parse("  .calc 1+1  ")!!
        assertEquals("calc", r.cmd)
        assertEquals("1+1", r.rest)
    }

    @Test
    fun commandImmediatelyFollowedByArgWithoutSpace() {
        // `.calc(1+1)`：命令名到 `(` 为止，`(1+1)` 进 rest
        val r = CommandRouter.parse(".calc(1+1)")!!
        assertEquals("calc", r.cmd)
        assertEquals("(1+1)", r.rest)
    }

    @Test
    fun noPrefixMatchIsNotACommand() {
        // 句子里出现 `.` 但不在开头：不该被当成命令
        assertNull(CommandRouter.parse("价格是.5元"))
        assertNull(CommandRouter.parse("看这个。"))
    }
}
