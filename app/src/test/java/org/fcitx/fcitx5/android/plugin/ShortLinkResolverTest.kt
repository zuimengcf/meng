/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 短链展开的**匹配层**测试。
 *
 * 只测不发网络的纯逻辑：URL 正则、尾部标点剥离、域名白名单、去重顺序。
 * 这几条正是「错一次用户就会觉得功能坏了」的地方，而且完全可离线断言。
 * 真正发请求的 probeOneHop / resolve 属于网络行为，这里不碰——
 * 单元的职责是把匹配钉死，网络那层靠超时与「失败退回原文」兜底。
 */
class ShortLinkResolverTest {

    private val resolver = ShortLinkResolver

    // ===== 白名单命中 =====

    @Test
    fun knownHostIsMatched() {
        val hits = resolver.findShortLinks("看这个 https://t.cn/A6xyz")
        assertEquals(1, hits.size)
        assertEquals("https://t.cn/A6xyz", hits[0].url)
        assertEquals("t.cn", hits[0].host)
    }

    @Test
    fun b23TvMatched() {
        val hits = resolver.findShortLinks("https://b23.tv/abc123")
        assertEquals("b23.tv", hits.single().host)
    }

    @Test
    fun wwwPrefixStripped() {
        // www.bit.ly 应归一到 bit.ly 才命中白名单
        val hits = resolver.findShortLinks("https://www.bit.ly/xyz")
        assertEquals("bit.ly", hits.single().host)
    }

    @Test
    fun hostIsCaseInsensitive() {
        val hits = resolver.findShortLinks("https://T.CN/A6xyz")
        assertEquals("t.cn", hits.single().host)
    }

    @Test
    fun portIsIgnored() {
        val hits = resolver.findShortLinks("https://t.cn:443/A6xyz")
        assertEquals("t.cn", hits.single().host)
    }

    // ===== 白名单拒绝（安全底线③）=====

    @Test
    fun unknownHostIsRejected() {
        // 普通站点不做解析：宁可少识别，不可乱请求
        assertTrue(resolver.findShortLinks("https://example.com/a").isEmpty())
    }

    @Test
    fun shortPathOnNormalHostIsRejected() {
        // 「路径短」不等于短链，这是最容易被误判的一类
        assertTrue(resolver.findShortLinks("https://github.com/a").isEmpty())
    }

    @Test
    fun emptyTextYieldsNothing() {
        assertTrue(resolver.findShortLinks("").isEmpty())
    }

    // ===== 尾部标点剥离 =====

    @Test
    fun trailingChinesePeriodStripped() {
        val hits = resolver.findShortLinks("看这个 https://t.cn/A6xyz。")
        assertEquals("https://t.cn/A6xyz", hits.single().url)
    }

    @Test
    fun trailingAsciiPeriodStripped() {
        val hits = resolver.findShortLinks("see https://t.cn/A6xyz.")
        assertEquals("https://t.cn/A6xyz", hits.single().url)
    }

    @Test
    fun trailingBracketStripped() {
        val hits = resolver.findShortLinks("（https://t.cn/A6xyz）")
        assertEquals("https://t.cn/A6xyz", hits.single().url)
    }

    @Test
    fun multipleTrailingPunctsAllStripped() {
        val hits = resolver.findShortLinks("https://t.cn/A6xyz！？")
        assertEquals("https://t.cn/A6xyz", hits.single().url)
    }

    // ===== 太短的不算 =====

    @Test
    fun bareDomainHasNoShortCode() {
        // https://t.cn 没有短码可展开；按长度阈值判断会漏掉（恰好 12 字符），
        // 所以按结构判断——主机名之后必须有东西
        assertTrue(resolver.findShortLinks("https://t.cn").isEmpty())
    }

    @Test
    fun bareDomainWithSlashHasNoShortCode() {
        assertTrue(resolver.findShortLinks("https://t.cn/").isEmpty())
    }

    // ===== 去重与顺序 =====

    @Test
    fun duplicatesCollapsed() {
        val hits = resolver.findShortLinks(
            "https://t.cn/A6xyz 和 https://t.cn/A6xyz"
        )
        assertEquals(1, hits.size)
    }

    @Test
    fun orderPreserved() {
        val hits = resolver.findShortLinks(
            "先 https://b23.tv/aaa 再 https://t.cn/bbb"
        )
        assertEquals(listOf("b23.tv", "t.cn"), hits.map { it.host })
    }

    @Test
    fun mixedKnownAndUnknownKeepsOnlyKnown() {
        val hits = resolver.findShortLinks(
            "https://example.com/x 和 https://t.cn/A6xyz"
        )
        assertEquals(1, hits.size)
        assertEquals("t.cn", hits.single().host)
    }

    // ===== 非 http 协议不碰 =====

    @Test
    fun ftpNotMatched() {
        assertTrue(resolver.findShortLinks("ftp://t.cn/A6xyz").isEmpty())
    }

    @Test
    fun plainTextWithoutSchemeNotMatched() {
        assertTrue(resolver.findShortLinks("t.cn/A6xyz").isEmpty())
    }

    // ===== 展开失败时的兜底（不发网络：非白名单必然原样返回）=====

    @Test
    fun expandInReturnsTextUnchangedWhenNoHit() {
        val text = "这是一段没有短链的文字"
        assertEquals(text, resolver.expandIn(text, "link-tools"))
    }

    @Test
    fun expandInReturnsTextUnchangedWhenHostNotWhitelisted() {
        val text = "https://example.com/long/path"
        assertEquals(text, resolver.expandIn(text, "link-tools"))
    }

    @Test
    fun expandInSkipsOverlyLongInput() {
        // 超过 MAX_INPUT(4096) 直接放弃：不在长文里跑正则 + 网络
        val text = "https://t.cn/A6xyz " + "字".repeat(5000)
        assertEquals(text, resolver.expandIn(text, "link-tools"))
    }

    // ===== 文本中夹杂多种标点 =====

    @Test
    fun urlAdjacentToChineseText() {
        // 中文必须是边界：匹配不能把后面的正文一起吃进来，
        // 否则解析成功时 out.replace 会把正文一起换掉
        val hits = resolver.findShortLinks("转发：https://t.cn/A6xyz哈哈哈")
        assertEquals("https://t.cn/A6xyz", hits.single().url)
    }

    @Test
    fun fullWidthParenAdjacentIsBoundary() {
        val hits = resolver.findShortLinks("（https://t.cn/A6xyz）转发")
        assertEquals("https://t.cn/A6xyz", hits.single().url)
    }

    @Test
    fun urlInQuotesMatched() {
        val hits = resolver.findShortLinks("\"https://t.cn/A6xyz\"")
        assertEquals("https://t.cn/A6xyz", hits.single().url)
    }

    // ===== 申请权限前的「要不要开口」判据 =====

    /**
     * 普通链接不该触发申请。
     *
     * 【为什么这条最重要】权限弹窗的成本是用户的注意力。如果粘一条 gitee 链接
     * 也弹窗，用户很快就会条件反射地点掉——那时真遇到短链也不会读了。
     * `hasShortLinks` 是唯一在发请求/弹窗之前做的判断，它错了就是骚扰。
     */
    @Test
    fun plainLinkDoesNotAskForPermission() {
        assertTrue(!resolver.hasShortLinks("看 https://gitee.com/foo/bar/issues/12"))
        assertTrue(!resolver.hasShortLinks("纯文字，没有链接"))
        assertTrue(!resolver.hasShortLinks("https://www.bilibili.com/video/BV1xx411c7mD"))
    }

    @Test
    fun shortLinkAsksForPermission() {
        assertTrue(resolver.hasShortLinks("看这个 https://t.cn/A6xyz"))
        assertTrue(resolver.hasShortLinks("https://b23.tv/abc"))
    }

    /**
     * 申请弹窗里只报主机名，不报整条 URL。
     *
     * 报整条会诱导用户去判断「这条链是否安全」，而他要判断的是
     * 「要不要给这个插件网络」。顺带：多个短链要去重，不能把同一域名列两遍。
     */
    @Test
    fun promptReportsHostsNotWholeUrls() {
        val hosts = resolver.shortLinkHosts("https://t.cn/A6xyz 和 https://t.cn/B7abc 以及 https://b23.tv/zz")
        assertEquals(listOf("t.cn", "b23.tv"), hosts)
    }

    /** 超长输入与空串走的是同一条早退路径，不该进正则也不该问权限 */
    @Test
    fun oversizedInputNeverAsks() {
        val huge = "https://t.cn/A6xyz " + "x".repeat(5000)
        assertTrue(!resolver.hasShortLinks(huge))
        assertTrue(resolver.shortLinkHosts(huge).isEmpty())
    }
}
