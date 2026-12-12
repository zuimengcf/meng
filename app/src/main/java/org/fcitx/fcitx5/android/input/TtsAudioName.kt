/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input

/**
 * 合成音频的文件名：从原文里取一段，而不是一串时间戳。
 *
 * 【为什么】这类文件唯一的去向是「发出去给别人听」或「自己事后从列表里找回」。
 * 叫 `mtts_1734567890123.wav` 的话，接收方在聊天里只看到一串数字——不知道是谁、
 * 说了什么，想重放也无从辨认。用念出来的那句话当前缀，一眼就懂。
 *
 * 【为什么是 16 字】通知栏、聊天文件卡片、系统分享面板给文件名留的宽度只有一行。
 * 中文 16 字刚好能把大半句显示完整，再长就被系统截成省略号，反而看不出区别；
 * 而前 16 字相同的两句话，听感本来就差不多，区分度够用。
 */
object TtsAudioName {

    /** 文件名里保留的原文字数（按字/码点算，不按字节） */
    private const val MAX_CHARS = 16

    /**
     * 文件系统不接受、或会让显示错乱的字符。
     *
     * 除了经典的 `\/:*?"<>|`，还有 NUL。换行与制表符不在这里处理——它们走
     * 上面的空白分支压成空格，否则「张三说」与「李四说」之间会粘成一个词。
     * 中文标点（，。！？）**保留**：它们在文件名里完全合法，而且断句本身就是内容。
     */
    private const val DROP = "\\/:*?\"<>|\u0000"

    /**
     * 生成主名（不含扩展名）。
     *
     * @param text 合成用的原文
     * @param fallback [text] 清洗后为空时的兜底名。传时间戳即可，保证永不返回空名
     *   ——空主名会拼出 `.wav` 这种隐藏文件，在文件管理器里直接看不见。
     */
    fun core(text: String, fallback: String): String {
        val sb = StringBuilder(text.length)
        var pendingSpace = false
        for (ch in text) {
            if (ch.isWhitespace() || ch.isISOControl()) {
                // 连续空白压成一个空格；开头的空白直接丢掉（不能以空格起头）
                if (sb.isNotEmpty()) pendingSpace = true
                continue
            }
            if (DROP.indexOf(ch) >= 0) continue
            if (pendingSpace) {
                sb.append(' ')
                pendingSpace = false
            }
            sb.append(ch)
        }
        // 截断后再 trim：截断点可能正好落在空格上，留着会让文件名以空格结尾
        // （部分播放器与 Windows 侧会把它显示出来或静默丢弃）。
        // 结尾的 ASCII 点也要去掉：Windows 存盘时会吞掉末尾的点，导致两侧看到的
        // 文件名不一致。
        val head = cut(sb, MAX_CHARS).trimEnd(' ', '.')
        return head.ifEmpty { fallback }
    }

    /**
     * 按「字」截断。
     *
     * 不能直接 `substring(0, n)`：emoji 与部分生僻字是代理对（两个 UTF-16 单元），
     * 从中间切开会产生半个字符——文件名里显示成 `�`，个别机型还会拒绝创建文件。
     */
    private fun cut(sb: CharSequence, n: Int): String {
        if (sb.length <= n) return sb.toString()
        var i = 0
        var count = 0
        while (i < sb.length && count < n) {
            val cp = Character.codePointAt(sb, i)
            i += Character.charCount(cp)
            count++
        }
        return sb.subSequence(0, i).toString()
    }
}
