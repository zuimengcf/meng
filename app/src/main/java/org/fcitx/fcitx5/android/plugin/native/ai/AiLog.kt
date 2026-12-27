/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import org.fcitx.fcitx5.android.utils.appContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AI 助手运行日志（复查问题用）。
 *
 * ## 为什么要有
 *
 * 智能体是一条「想 → 调工具 → 看结果 → 再想」的循环，出事时用户只会说
 * 「它没回答 / 它答得不对」。光看界面上的最终结果，分不清是：
 * 端点/密钥的问题、模型自己没调搜索、搜索全失败、工具参数错了、
 * 还是轮次跑到上限被截断。日志把这条链按时间顺次记下来，一眼能对上。
 *
 * ## 三条约束（改这里之前先读完）
 *
 *  ① **脱敏**。API key、Authorization 头、带密钥的 query、用户原文、
 *     工具参数原文一律不落盘——只留长度和极短前缀（[brief]）。
 *     落盘的是「发生了什么」，不是「内容是什么」。
 *  ② **不无限记录**。单文件 ≤ [MAX_BYTES]，超了就滚一份 .1 后重开，
 *     最多保留 [MAX_KEEP] 份；单条 ≤ [MAX_LINE] 字，超了截断。
 *  ③ **绝不拖累主流程**。所有 IO/格式化都 runCatching 吞掉——日志失败
 *     最坏就是没有日志，不能让一次问答因为写日志而挂掉。
 *
 * 日志位置：`<filesDir>/plugins/ai-assistant/logs/ai.log`（[dir]/[file]）。
 */
internal object AiLog {

    /** 单文件上限：512 KB ≈ 八千行，够一次完整排查，又不会吃掉存储 */
    private const val MAX_BYTES = 512L * 1024L
    /** 保留份数（ai.log + ai.log.1 ≤ 2 份 ≈ 1 MB 封顶） */
    private const val MAX_KEEP = 2
    /** 单条上限，防止一次把整个回包/提示词写进去 */
    private const val MAX_LINE = 1200

    private val lock = Any()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    // ===== 脱敏 =====

    private val RE_BEARER = Regex("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+")
    private val RE_SK = Regex("(?i)\\bsk-[A-Za-z0-9_-]{6,}")
    private val RE_KV = Regex(
        "(?i)\\b(api[_-]?key|apikey|token|access[_-]?token|refresh[_-]?token|secret|password|authorization|key)" +
            "(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^&\\s,;\"']+)"
    )
    private val RE_QUERY = Regex("\\?[^\\s\"']*")

    /** 把自由文本里的密钥样式抹掉（[maskUrl] 会先走一遍这个再截 query） */
    fun redact(s: String): String {
        if (s.isEmpty()) return ""
        var t = RE_BEARER.replace(s, "Bearer ***")
        t = RE_SK.replace(t, "sk-***")
        t = RE_KV.replace(t) { m -> m.groupValues[1] + m.groupValues[2] + "***" }
        return t
    }

    /**
     * URL 只留 scheme://host/path，query 抹成 `?<n 项>`（内部若有 key 一律 `***`）。
     * 网址本身（检索哪家、读哪个站）是排查必需，query 里常带密钥所以不留原样。
     */
    fun maskUrl(url: String): String {
        if (url.isEmpty()) return ""
        val base = url.replace(RE_QUERY, "")
        val q = RE_QUERY.find(url)?.value
        return if (q == null) base else {
            val n = q.drop(1).split('&').count { it.isNotEmpty() }
            "$base?<$n 项>"
        }
    }

    /** 短文本摘要：只留前 [keep] 字 + 总字数（原文不落盘） */
    fun brief(s: String, keep: Int = 12): String {
        if (s.isEmpty()) return "\"\""
        val oneLine = s.replace('\n', ' ').replace('\r', ' ')
        val head = redact(oneLine.take(keep))
        return if (oneLine.length <= keep) "\"$head\""
        else "\"$head…\"(${oneLine.length}字)"
    }

    // ===== 写 =====

    /** 日志目录 */
    fun dir(): File =
        File(File(File(appContext.filesDir, "plugins"), AiConst.PLUGIN_ID), "logs")

    /** 当前日志文件（界面/说明里给出这个路径） */
    fun file(): File = File(dir(), "ai.log")

    /** 写一条。tag 是分类（NET / MODEL / AGENT / TOOL / PANEL），msg 自己拼。 */
    fun log(tag: String, msg: String) {
        runCatching {
            val body = if (msg.length > MAX_LINE) msg.take(MAX_LINE) + "…(截断)" else msg
            synchronized(lock) {
                // fmt 不是线程安全的，格式化放在锁内
                val line = "[${fmt.format(Date())}] ${tag.padEnd(5)} $body\n"
                val d = dir()
                if (!d.exists()) d.mkdirs()
                val f = file()
                if (f.length() + line.length > MAX_BYTES) rotate(f)
                f.appendText(line, Charsets.UTF_8)
            }
        }
    }

    /** 超限滚动：删掉最老的一份，逐份顺延，新文件重开 */
    private fun rotate(f: File) {
        for (i in MAX_KEEP - 1 downTo 1) {
            val older = File(f.parentFile, "${f.name}.$i")
            val newer = File(f.parentFile, if (i == 1) f.name else "${f.name}.${i - 1}")
            if (newer.exists()) {
                if (older.exists()) older.delete()
                newer.renameTo(older)
            }
        }
    }

    /** 清空（以后要给「清空日志」按钮用） */
    fun clear() {
        runCatching {
            synchronized(lock) {
                val d = dir()
                if (d.isDirectory) d.listFiles()?.forEach { it.delete() }
            }
        }
    }

    /** 现有日志文本（排查时读一段）；超过上限就只读正在写的那份 */
    fun tail(maxBytes: Int = 64 * 1024): String =
        runCatching {
            val f = file()
            if (!f.exists()) ""
            else {
                val txt = f.readText(Charsets.UTF_8)
                if (txt.length > maxBytes) txt.takeLast(maxBytes) else txt
            }
        }.getOrDefault("")

    /** 面板里的「运行日志」屏（设置页 → ⑪ 执行统计 → 运行日志）。 */
    fun screen(): org.json.JSONObject {
        val cells = ArrayList<org.json.JSONObject>()
        val txt = tail(20 * 1024)
        cells.add(AiUi.cell("📜 运行日志（最近 20 KB）"))
        cells.add(AiUi.cell("　文件：${file().absolutePath}"))
        if (txt.isEmpty()) {
            cells.add(AiUi.cell("　（还没有日志。跑一次对话就会写进来。）"))
        } else {
            // 面板格子单条不宜过长，按行拆成多条格子（每 8 行一格）
            val lines = txt.trimEnd().lines()
            lines.chunked(8).takeLast(40).forEach { chunk ->
                cells.add(AiUi.cell(chunk.joinToString("\n")))
            }
        }
        cells.add(AiUi.cell("🗑 清空运行日志", AiPanel.actCommit("logClear")))
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("metrics")))
        return AiUi.grid1(cells)
    }
}
