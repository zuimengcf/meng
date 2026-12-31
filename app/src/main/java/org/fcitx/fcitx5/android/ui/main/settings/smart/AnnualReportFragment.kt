/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.smart

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.setPadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.data.stats.InputStatsManager
import splitties.dimensions.dp
import timber.log.Timber
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * 年度输入报告。
 *
 * ## 入口时间窗（[AnnualReport]）
 *
 * 一年只看一次：**12 月 28 日**开门，**次年 1 月 5 日 24:00** 关门（即 1 月 6 日 0 点起不可见）。
 * 开门期间展示的是「刚结束的那个自然年」：
 *  - 12/28–12/31 → 当年
 *  - 1/1–1/5 → 上一年
 * 其余日子没有入口。**纯时间判断，不落本地状态**（换手机/清数据也不影响）。
 *
 * ## 数据口径
 *
 * 全是 [InputStatsManager] 的真实数据，不做任何估算：
 *  - 年度总字数 / 上屏次数 / 活跃天数 / 连续天数 / 最高峰日 → [InputDailyStats] 按年过滤
 *  - 月度分布、星期分布 → 同上的 date 派生
 *  - 年度词榜 → [WordYearStats]（按年计数，不是终身累计）
 *  - 使用时段 → [InputHourStats]（只有 2026-12 起的新数据才有）
 *  - 会话数 / 最长会话 → [InputSession]（同样从新数据起才有）
 *  - 早期数据没有年/小时/会话维度 → 相关段落显示「暂无」，不编数
 *
 * ## 版式
 *
 * 不再用 `█` 字符拼柱子（窄屏会折行）——每条柱是一个横向 LinearLayout：
 * 「标签(定宽) + 轨道(weight=1, 内部按比例分两段 weight) + 数值(定宽)」，
 * 宽度随屏幕变，但永不折行。文案也写成有人味的口吻。
 */
class AnnualReportFragment : Fragment() {

    private var reportYear: Int = 0
    private var loadJob: Job? = null
    private var bodyCol: LinearLayout? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val year = AnnualReport.visibleYear(LocalDate.now())
        reportYear = year ?: LocalDate.now().year
        val scroll = ScrollView(ctx)
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(ctx.dp(16)) }
        scroll.addView(col)

        if (year == null) {
            col.addView(TextView(ctx).apply {
                text = "年度报告现在不开放。\n\n每年 12 月 28 日开放，次年 1 月 5 日 24:00 关闭。"
                textSize = 16f
                setPadding(0, ctx.dp(24), 0, 0)
            })
            return scroll
        }

        col.addView(TextView(ctx).apply {
            text = "$reportYear 年度输入报告"
            setTextAppearance(androidx.appcompat.R.style.TextAppearance_AppCompat_Title)
        })
        col.addView(TextView(ctx).apply {
            text = "每年 12 月 28 日开放，次年 1 月 5 日 24:00 关闭"
            textSize = 13f
            setTextColor(attrColor(android.R.attr.textColorSecondary, 0xFF888899.toInt()))
            setPadding(0, ctx.dp(4), 0, ctx.dp(12))
        })
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        bodyCol = body
        col.addView(body)
        val refresh = Button(ctx).apply {
            text = "刷新"
            setOnClickListener { load() }
        }
        col.addView(
            refresh,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ctx.dp(16) }
        )
        return scroll
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onDestroyView() {
        loadJob?.cancel(); loadJob = null
        bodyCol = null
        super.onDestroyView()
    }

    private fun load() {
        val col = bodyCol ?: return
        loadJob?.cancel()
        val appCtx = requireContext().applicationContext
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            col.removeAllViews()
            addLine(col, "正在统计…", 15f)
            try {
                val data = withContext(Dispatchers.IO) { buildData(reportYear) }
                // 看过这一年的报告了 → 置顶条目的红点熄灭。
                AnnualReport.markRead(appCtx, reportYear)
                if (bodyCol === col) render(col, data)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Failed to build annual report")
                if (bodyCol === col) {
                    col.removeAllViews()
                    addLine(col, "加载失败，请重试。", 15f)
                }
            }
        }
    }

    // ---------------------------------------------------------------- 数据

    private data class BarRow(val label: String, val value: Long, val text: String)

    private data class ReportData(
        val year: Int,
        val range: String,
        val empty: Boolean = false,
        val total: Long = 0L,
        val chinese: Long = 0L,
        val english: Long = 0L,
        val digits: Long = 0L,
        val punct: Long = 0L,
        val commits: Long = 0L,
        val activeDays: Int = 0,
        val streak: Int = 0,
        val peakDate: String? = null,
        val peakChars: Long = 0L,
        val monthBars: List<BarRow> = emptyList(),
        val bestMonth: String? = null,
        val silentMonths: List<Int> = emptyList(),
        val dowBars: List<BarRow> = emptyList(),
        val bestDow: String? = null,
        val weekdayChars: Long = 0L,
        val weekendChars: Long = 0L,
        val words: List<Pair<String, Long>> = emptyList(),
        val hourBars: List<BarRow> = emptyList(),
        val bestHour: Int? = null,
        val bestHourChars: Long = 0L,
        val sessionCount: Int = 0,
        val longestMinutes: Long = 0L,
        val longestChars: Long = 0L,
        val confirmed: Long = 0L,
        val unverified: Long = 0L,
        val rejected: Long = 0L
    )

    private suspend fun buildData(year: Int): ReportData {
        val daily = InputStatsManager.yearStats(year)
        val firstDate = InputStatsManager.firstDailyDate()
        val words = InputStatsManager.topWordsOfYear(year, 20)
        val hours = InputStatsManager.hoursOfYear(year)
        val sessions = InputStatsManager.sessionsOfYear(year)
        val outcomes = InputStatsManager.commitOutcomeCounts()
        val range = AnnualReport.rangeLabel(year, firstDate)

        if (daily.isEmpty()) return ReportData(year = year, range = range, empty = true)

        val total = daily.sumOf { it.totalChars }
        val chinese = daily.sumOf { it.chineseChars }
        val english = daily.sumOf { it.englishWords }
        val digits = daily.sumOf { it.digits }
        val punct = daily.sumOf { it.punctuation }
        val commits = daily.sumOf { it.commitCount }
        val activeDays = daily.size
        val peak = daily.maxByOrNull { it.totalChars }

        // 月度
        val byMonth = daily.groupBy { it.date.take(7) }
        val monthValues = (1..12).map { m ->
            val key = "%04d-%02d".format(year, m)
            byMonth[key]?.sumOf { it.totalChars } ?: 0L
        }
        val monthBars = monthValues.mapIndexed { i, v ->
            BarRow("${i + 1} 月", v, if (v > 0) pretty(v) else "—")
        }
        val maxMonth = monthValues.maxOrNull() ?: 0L
        val bestMonthIdx = monthValues.indexOfFirst { it > 0L && it == maxMonth }
        val bestMonth = if (bestMonthIdx >= 0) "${bestMonthIdx + 1} 月（${n(maxMonth)} 字）" else null
        val silentMonths = monthValues.mapIndexedNotNull { i, v -> if (v == 0L) i + 1 else null }

        // 星期
        val dowOrder = listOf(
            DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY,
            DayOfWeek.FRIDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY
        )
        val byDow = daily.groupBy { runCatching { LocalDate.parse(it.date).dayOfWeek }.getOrNull() }
        val dowValues = dowOrder.map { d -> byDow[d]?.sumOf { it.totalChars } ?: 0L }
        val dowBars = dowOrder.mapIndexed { i, d ->
            BarRow(wdLabel(d), dowValues[i], if (dowValues[i] > 0) pretty(dowValues[i]) else "—")
        }
        val maxDow = dowValues.maxOrNull() ?: 0L
        val bestDowIdx = dowValues.indexOfFirst { it > 0L && it == maxDow }
        val bestDow = if (bestDowIdx >= 0) wdLabel(dowOrder[bestDowIdx]) else null
        val weekendChars = dowValues[5] + dowValues[6]
        val weekdayChars = dowValues.take(5).sum()

        // 时段
        val hourBars = (0..23).map { h ->
            val v = hours.firstOrNull { it.hour == h }?.chars ?: 0L
            BarRow("%02d".format(h), v, if (v > 0) pretty(v) else "—")
        }
        val bestHourRow = hours.maxByOrNull { it.chars }
        val bestHour = bestHourRow?.takeIf { it.chars > 0L }?.hour
        val bestHourChars = bestHourRow?.chars ?: 0L

        // 会话
        val longest = sessions.maxByOrNull { it.endTime - it.startTime }
        val longestMinutes = if (longest != null) ((longest.endTime - longest.startTime) / 60000).coerceAtLeast(0L) else 0L

        return ReportData(
            year = year,
            range = range,
            total = total,
            chinese = chinese,
            english = english,
            digits = digits,
            punct = punct,
            commits = commits,
            activeDays = activeDays,
            streak = longestStreak(daily.map { it.date }),
            peakDate = peak?.date,
            peakChars = peak?.totalChars ?: 0L,
            monthBars = monthBars,
            bestMonth = bestMonth,
            silentMonths = silentMonths,
            dowBars = dowBars,
            bestDow = bestDow,
            weekdayChars = weekdayChars,
            weekendChars = weekendChars,
            words = words.map { it.word to it.count },
            hourBars = hourBars,
            bestHour = bestHour,
            bestHourChars = bestHourChars,
            sessionCount = sessions.size,
            longestMinutes = longestMinutes,
            longestChars = longest?.charCount ?: 0L,
            confirmed = outcomes.confirmed,
            unverified = outcomes.unverified,
            rejected = outcomes.rejected
        )
    }

    // ---------------------------------------------------------------- 渲染

    private fun render(col: LinearLayout, d: ReportData) {
        val muted = attrColor(android.R.attr.textColorSecondary, 0xFF888899.toInt())
        addLine(col, "统计区间：${d.range}", 12f, muted)

        if (d.empty) {
            addSection(col, "这一年还是空白的")
            addLine(col, "还没有任何输入记录。等你在键盘上写下第一个字，这里就会慢慢长出这一年的故事。")
            return
        }

        // 总览
        addSection(col, "这一年，你在键盘上写了 ${pretty(d.total)} 个字")
        addLine(col, "翻开这一年的键盘记录，看看字都写在了哪里。", 13f, muted)
        addLine(col, "中文 ${n(d.chinese)} 个 · 英文 ${n(d.english)} 词 · 数字 ${n(d.digits)} 个 · 标点 ${n(d.punct)} 个")
        addLine(col, "上屏 ${n(d.commits)} 次，有记录的日子 ${d.activeDays} 天。")
        addLine(col, "最长连着 ${d.streak} 天没停下来过。")
        if (d.activeDays > 0) addLine(col, "打字的那些天里，平均每天 ${n(d.total / d.activeDays)} 字。")

        // 最高峰
        if (d.peakDate != null) {
            addSection(col, "最勤的那一天")
            addLine(col, "${d.peakDate}，这一天敲了 ${n(d.peakChars)} 字。")
            addLine(col, "全年最忙的一天，就是它了。")
        }

        // 月度
        addSection(col, "十二个月的样子")
        if (d.bestMonth != null) addLine(col, "最热闹的是 ${d.bestMonth}。")
        if (d.silentMonths.isNotEmpty()) {
            addLine(col, "有 ${d.silentMonths.size} 个月一个字没留下：${d.silentMonths.joinToString("、") { "$it 月" }}。")
        }
        addBars(col, d.monthBars)

        // 星期
        addSection(col, "一周里的你")
        if (d.bestDow != null) addLine(col, "${d.bestDow}是你最常打字的一天。")
        addLine(col, "工作日 ${n(d.weekdayChars)} 字 · 周末 ${n(d.weekendChars)} 字。")
        addLine(
            col,
            if (d.weekendChars > d.weekdayChars) "看来周末才是你的主场。"
            else "周末反倒松下来了，好好休息也不错。"
        )
        addBars(col, d.dowBars)

        // 年度词榜
        addSection(col, "这一年你最常写的词")
        if (d.words.isEmpty()) {
            addLine(col, "暂无（年度词计数从新版本开始记录）")
        } else {
            val top = d.words.first()
            addLine(col, "「${top.first}」出现了 ${n(top.second)} 次，是今年的第一名。")
            addLine(col, "这些词凑在一起，大概就是你这一年最常想的事。", 13f, muted)
            d.words.take(20).forEachIndexed { i, w ->
                addLine(col, "${i + 1}. ${w.first}　×　${n(w.second)}")
            }
        }

        // 使用时段
        addSection(col, "什么时候最爱打字")
        if (d.hourBars.all { it.value == 0L }) {
            addLine(col, "暂无（小时维度从新版本开始记录）")
        } else {
            if (d.bestHour != null) {
                val h = d.bestHour
                addLine(col, "最热闹的是 $h:00–${h + 1}:00，这一小时攒下了 ${n(d.bestHourChars)} 字。")
                if (h in 0..4) addLine(col, "这个点还在打字，注意休息。")
                if (h in 5..8) addLine(col, "天亮就开工，早安。")
            }
            addBars(col, d.hourBars)
        }

        // 会话
        addSection(col, "一段一段的输入")
        if (d.sessionCount == 0) {
            addLine(col, "暂无（会话切分从新版本开始记录）")
        } else {
            addLine(col, "一共 ${n(d.sessionCount.toLong())} 段输入。")
            addLine(col, "最长的一段写了 ${n(d.longestChars)} 字，持续约 ${d.longestMinutes} 分钟。")
            addLine(col, "那些一坐下来就写很久的时刻，都在这 ${d.sessionCount} 段里。", 13f, muted)
        }

        // 上屏确认
        addSection(col, "上屏确认（长期累计）")
        addLine(col, "确认 ${n(d.confirmed)} · 未验证 ${n(d.unverified)} · 拒绝 ${n(d.rejected)}")
        addLine(col, "这一项从装上键盘那天开始攒，不只算今年。", 13f, muted)

        addLine(col, "数字是冷的，但每一个字都是你亲手敲出来的。", 13f, muted)
        addLine(col, "明年的这个时候，再回来看一眼。", 13f, muted)
    }

    private fun addSection(col: LinearLayout, title: String) {
        val ctx = context ?: return
        col.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(1)
            ).apply { topMargin = ctx.dp(18) }
            setBackgroundColor(0x22808080)
        })
        col.addView(TextView(ctx).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(attrColor(android.R.attr.textColorPrimary, 0xFF222233.toInt()))
            setPadding(0, ctx.dp(12), 0, ctx.dp(4))
        })
    }

    private fun addLine(col: LinearLayout, text: String, size: Float = 14f, color: Int? = null) {
        val ctx = context ?: return
        col.addView(TextView(ctx).apply {
            this.text = text
            textSize = size
            setTextColor(color ?: attrColor(android.R.attr.textColorPrimary, 0xFF333344.toInt()))
            setLineSpacing(0f, 1.25f)
            setPadding(0, ctx.dp(2), 0, ctx.dp(2))
        })
    }

    /**
     * 横向柱状图。每行结构固定：「标签(46dp) | 轨道(weight=1) | 数值(60dp)」，
     * 轨道内部按比例拆成两段 weight，所以永远不会因为内容太长而折行。
     */
    private fun addBars(col: LinearLayout, rows: List<BarRow>) {
        val ctx = context ?: return
        val max = rows.maxOfOrNull { it.value } ?: 0L
        val labelW = ctx.dp(46)
        val valueW = ctx.dp(62)
        val barH = ctx.dp(10)
        val accent = attrColor(android.R.attr.colorAccent, 0xFF6B4FD8.toInt())
        val muted = attrColor(android.R.attr.textColorSecondary, 0xFF888899.toInt())

        rows.forEach { row ->
            val line = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, ctx.dp(3), 0, ctx.dp(3))
            }

            line.addView(TextView(ctx).apply {
                text = row.label
                textSize = 12f
                setTextColor(muted)
                gravity = Gravity.END
                isSingleLine = true
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(labelW, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(8)
                }
            })

            val track = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, barH, 1f)
                background = GradientDrawable().apply {
                    cornerRadius = barH / 2f
                    setColor(0x1F808080)
                }
            }
            val ratio = if (max > 0L && row.value > 0L) {
                (row.value.toFloat() / max.toFloat()).coerceIn(0.04f, 1f)
            } else 0f

            track.addView(View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, ratio.coerceAtLeast(0.0001f))
                background = if (row.value > 0L) GradientDrawable().apply {
                    cornerRadius = barH / 2f
                    setColor(accent)
                } else null
            })
            track.addView(View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, (1f - ratio).coerceAtLeast(0.0001f)
                )
            })

            line.addView(track)
            line.addView(TextView(ctx).apply {
                text = row.text
                textSize = 12f
                setTextColor(muted)
                gravity = Gravity.END
                isSingleLine = true
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(valueW, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(8)
                }
            })

            col.addView(line)
        }
    }

    private fun attrColor(attrRes: Int, fallback: Int): Int {
        val ctx = context ?: return fallback
        val tv = android.util.TypedValue()
        if (!ctx.theme.resolveAttribute(attrRes, tv, true)) return fallback
        if (tv.type >= android.util.TypedValue.TYPE_FIRST_COLOR_INT &&
            tv.type <= android.util.TypedValue.TYPE_LAST_COLOR_INT
        ) return tv.data
        if (tv.resourceId != 0) {
            return runCatching { ContextCompat.getColor(ctx, tv.resourceId) }.getOrDefault(fallback)
        }
        return fallback
    }

    private fun n(v: Long): String = String.format(java.util.Locale.US, "%,d", v)

    /** 「有人味」的数字：上万就说「x.x 万」，不然就是千分位。 */
    private fun pretty(v: Long): String = when {
        v >= 100_000_000L -> trimZero(String.format(java.util.Locale.US, "%.2f", v / 100_000_000.0)) + " 亿"
        v >= 10_000L -> trimZero(String.format(java.util.Locale.US, "%.1f", v / 10_000.0)) + " 万"
        else -> n(v)
    }

    private fun trimZero(s: String): String =
        if (s.contains('.')) s.trimEnd('0').trimEnd('.') else s

    private fun wdLabel(d: DayOfWeek): String = when (d) {
        DayOfWeek.MONDAY -> "周一"; DayOfWeek.TUESDAY -> "周二"; DayOfWeek.WEDNESDAY -> "周三"
        DayOfWeek.THURSDAY -> "周四"; DayOfWeek.FRIDAY -> "周五"; DayOfWeek.SATURDAY -> "周六"
        DayOfWeek.SUNDAY -> "周日"
    }

    /** 最长连续天数：把已排序的日期串接起来数连续段。 */
    private fun longestStreak(dates: List<String>): Int {
        if (dates.isEmpty()) return 0
        var best = 1
        var cur = 1
        var prev = runCatching { LocalDate.parse(dates[0]) }.getOrNull() ?: return 0
        for (i in 1 until dates.size) {
            val d = runCatching { LocalDate.parse(dates[i]) }.getOrNull() ?: continue
            cur = if (ChronoUnit.DAYS.between(prev, d) == 1L) cur + 1 else 1
            if (cur > best) best = cur
            prev = d
        }
        return best
    }
}

/**
 * 年度报告的入口时间窗判断（纯函数，好测）。
 *
 * - 12/28 起 → 当年
 * - 1/1–1/5 → 上一年（窗口跨年延续）
 * - 其它日期 → null（无入口）
 */
object AnnualReport {
    /** 记住「这一年报告看过了没」的偏好文件名（只存一个布尔，换成新的年份自动重新算未读）。 */
    private const val PREFS = "annual_report_state"

    private fun prefs(ctx: android.content.Context) =
        ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)

    private fun key(year: Int) = "read_$year"

    /** 当前时间窗内这一年，是否还没看过。窗口外一律 false（没有入口，也就没有红点）。 */
    fun isUnread(ctx: android.content.Context): Boolean {
        val year = visibleYear(LocalDate.now()) ?: return false
        return !prefs(ctx).getBoolean(key(year), false)
    }

    /** 用户点进去看过了 → 把这一年标成已读，红点消失。 */
    fun markRead(ctx: android.content.Context, year: Int) {
        prefs(ctx).edit().putBoolean(key(year), true).apply()
    }

    fun visibleYear(today: LocalDate): Int? {
        val m = today.monthValue
        val d = today.dayOfMonth
        if (m == 12 && d >= 28) return today.year
        if (m == 1 && d <= 5) return today.year - 1
        return null
    }

    /**
     * 区间标签（按用户定的口径：第一期写「未知 – 2026.12.28」）。
     *
     * - 数据库里没有更早年份的数据 → 起点写「未知」（不假装知道从哪一天开始记的）
     * - 之前年份有数据 → 起点写那一年的 1 月 1 日（完整自然年）
     */
    fun rangeLabel(year: Int, firstDate: String?): String {
        val start = if (firstDate != null && firstDate.length >= 4 &&
            (firstDate.substring(0, 4).toIntOrNull() ?: year) < year
        ) "$year.01.01" else "未知"
        return "$start – $year.12.28"
    }
}
