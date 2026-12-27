/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 执行统计（Evaluation 模块）：每次智能体跑完落一条记录，可查成功率 / 轮次 / 耗时 / token。
 *
 * ## 为什么单独一个文件而不是塞进 store.json
 *
 * store.json 是「用户内容存档」（Q&A 历史页逐条展示），session/memory 是「模型上下文」，
 * metrics.json 是「运行数据」——三者读者不同：第一个给用户翻、第二个给模型读、
 * 这一个给用户看「这套配置跑得怎么样」。混在一起就得在历史页过滤掉统计行。
 *
 * ## 记什么
 *
 * 每条 = {t, feature, ok, rounds, toolCalls, ms, tokens}。只记客观数字，
 * 不记问答内容（内容已有 store.json，这里重复存只占空间）。
 *
 * ## 上限
 *
 * [MAX_RUNS] 条循环裁剪（丢最旧）。统计关心的是趋势，200 次足够看出
 * 「换模型后成功率降没降、平均几轮」；再久以前的数据对当下没有参考价值。
 */
internal object AiEval {

    private fun file(): File = File(AiContext.pluginDir(), "metrics.json")
    private const val MAX_RUNS = 200

    data class Run(
        val t: Long, val feature: String, val ok: Boolean,
        val rounds: Int, val toolCalls: Int, val ms: Long, val tokens: Int,
    )

    /** 落一条执行记录（失败静默：统计不影响对话）。 */
    fun record(feature: String, ok: Boolean, rounds: Int, toolCalls: Int, ms: Long, tokens: Int) {
        try {
            val arr = runCatching {
                if (file().isFile) JSONArray(file().readText(Charsets.UTF_8)) else JSONArray()
            }.getOrDefault(JSONArray())
            arr.put(
                JSONObject()
                    .put("t", System.currentTimeMillis())
                    .put("feature", feature)
                    .put("ok", ok)
                    .put("rounds", rounds)
                    .put("toolCalls", toolCalls)
                    .put("ms", ms)
                    .put("tokens", tokens)
            )
            while (arr.length() > MAX_RUNS) arr.remove(0)
            file().parentFile?.mkdirs()
            file().writeText(arr.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
            // 统计失败不影响对话
        }
    }

    fun runs(): List<Run> {
        val f = file()
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val out = ArrayList<Run>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    Run(
                        o.optLong("t", 0L), o.optString("feature", ""),
                        o.optBoolean("ok", false), o.optInt("rounds", 0),
                        o.optInt("toolCalls", 0), o.optLong("ms", 0L), o.optInt("tokens", 0),
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    fun clear() {
        file().delete()
    }

    /** 执行统计屏（设置页 → ⑪ 执行统计）。 */
    fun metricsScreen(): JSONObject {
        val all = runs()
        val cells = ArrayList<JSONObject>()
        if (all.isEmpty()) {
            cells.add(AiUi.cell("📊 还没有执行记录"))
            cells.add(AiUi.cell("每次对话/词典/回复/润色跑完自动记一条（成功/失败/轮次/耗时/token）。"))
            cells.add(AiUi.cell("📜 查看运行日志", AiPanel.actCommit("runLog")))
            cells.add(AiUi.cell("← 返回", AiPanel.actCommit("allSettings")))
            return AiUi.grid1(cells)
        }
        val total = all.size
        val okN = all.count { it.ok }
        val rate = okN * 100 / total
        val avgRounds = all.sumOf { it.rounds } / total
        val avgMs = all.sumOf { it.ms } / total
        val tokens = all.sumOf { it.tokens }
        cells.add(AiUi.cell("📊 共 $total 次执行 · 成功率 $rate%"))
        cells.add(
            AiUi.cell(
                "　平均 $avgRounds 轮 · 平均 " + "%.1f".format(avgMs / 1000.0) + " 秒/次" +
                    (if (tokens > 0) " · 合计 $tokens token" else "")
            )
        )
        cells.add(AiUi.cell("── 最近 10 次 ──"))
        for (r in all.takeLast(10).reversed()) {
            cells.add(
                AiUi.cell(
                    "${AiUi.shortTime(r.t)} ${r.feature}" + (if (r.ok) " ✓" else " ✗") +
                        " · ${r.rounds}轮·${r.toolCalls}工具 · " + "%.1f".format(r.ms / 1000.0) + "s" +
                        (if (r.tokens > 0) " · ${r.tokens}t" else "")
                )
            )
        }
        cells.add(AiUi.cell("📜 查看运行日志", AiPanel.actCommit("runLog")))
        cells.add(AiUi.cell("🗑 清空执行统计", AiPanel.actCommit("metricsClear")))
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("allSettings")))
        return AiUi.grid1(cells)
    }
}