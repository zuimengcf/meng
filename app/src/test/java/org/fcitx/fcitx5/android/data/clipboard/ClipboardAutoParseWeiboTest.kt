/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.clipboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 微博严格纯链接匹配（2.11 新增）。
 *
 * 【为什么单测这一块】strictMatch 是剪贴板自动解析的第一道门：认错站就会把
 * 纯数字 mid 交给 X 的解析器（它的正则要求 15–25 位数字，19 位的 mid 正好能
 * 蒙进去），结果解析出一堆「推文取不到」；认漏了整套 72h 自动解析都不会通电。
 * 这类「正则形状」的错在界面上只表现为「复制微博链接没反应」，没法排查，
 * 所以把判据钉死在这里。
 */
class ClipboardAutoParseWeiboTest {
    private fun m(s: String): Pair<String, String>? = ClipboardAutoParse.strictMatch(s)

    @Test fun weiboStatusBidByM() {
        assertEquals("weibo" to "QyKfXc9pG", m("https://m.weibo.cn/status/QyKfXc9pG"))
        // 不带 scheme 也认（用户复制时常丢掉 https://）
        assertEquals("weibo" to "QyKfXc9pG", m("m.weibo.cn/status/QyKfXc9pG"))
    }

    @Test fun weiboDetailMid() {
        assertEquals("weibo" to "5000000000000000", m("https://m.weibo.cn/detail/5000000000000000"))
        // 微博 PC 的 /detail/ 也是同一个 mid
        assertEquals("weibo" to "5000000000000000", m("https://weibo.com/detail/5000000000000000"))
    }

    @Test fun weiboUidThenBid() {
        assertEquals("weibo" to "N7xYz12Ab", m("https://weibo.com/1234567890/N7xYz12Ab"))
        assertEquals("weibo" to "N7xYz12Ab", m("https://www.weibo.com/1234567890/N7xYz12Ab"))
    }

    @Test fun weiboQueryId() {
        assertEquals("weibo" to "QyKfXc9pG", m("https://m.weibo.cn/statuses/show?id=QyKfXc9pG"))
    }

    @Test fun weiboMidIsNotMistakenForX() {
        // 【边角】域名和 X 不重叠，微博不会被「认成 X」。唯一的例外是
        // /status/<16–19 位纯数字 mid> —— 这个形状正好落在 X 的
        // /status/(\d{15,25}) 正则区间里。旧代码 isX 那种「命中白名单且不是
        // pixiv 就算 X」的判法会把它收走（认成 x，解析失败）。
        val r = m("https://m.weibo.cn/status/5000000000000000")
        assertEquals("weibo", r?.first)
        assertEquals("5000000000000000", r?.second)
    }

    @Test fun weiboNakedHostRejected() {
        // 只有域名没有作品路径：现在没法确定解析什么，判负（宁可不解析）。
        assertNull(m("https://m.weibo.cn/"))
        assertNull(m("https://weibo.com/"))
    }

    @Test fun weiboWithTrailingTextRejected() {
        // 严格纯链接：带正文就一律不解析（复合复制不是本功能的活）
        assertNull(m("https://m.weibo.cn/status/QyKfXc9pG 转发这条"))
    }

    @Test fun existingSitesUnaffected() {
        assertEquals("x" to "1234567890123456789", m("https://x.com/i/status/1234567890123456789"))
        assertEquals("pixiv" to "123456", m("https://www.pixiv.net/artworks/123456"))
        assertNull(m("https://evil.com/status/QyKfXc9pG"))
    }
}