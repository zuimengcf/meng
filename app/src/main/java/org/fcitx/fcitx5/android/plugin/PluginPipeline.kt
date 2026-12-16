/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import kotlinx.coroutines.withTimeoutOrNull

/** 管线结果：出口恒有文本（失败/超时=原文） */
data class PipelineOutcome(
    val text: String,
    /** 实际改动文本的插件 id 链（供「已净化」提示与还原） */
    val transformedBy: List<String> = emptyList(),
    val timedOut: Boolean = false,
)

/**
 * 粘贴管线：链式执行全部 PasteTransformHook 插件。
 *
 * 语义（框架层强制，写死）：
 * - 单插件超时 100ms / 整管线 150ms；
 * - 插件异常或超时 = 该步回退（用上一步输出继续），失败计数交由 Host 记熔断；
 * - 插件按 priority 降序、同 priority 按注册序；
 * - 本类零 Android 依赖，可 JVM 单测。
 */
object PluginPipeline {

    private const val PLUGIN_TIMEOUT_MS = 100L
    private const val PIPELINE_TIMEOUT_MS = 150L
    private const val TRIP_THRESHOLD = 3

    // ---- 统计持久化 ----
    // 内存 HashMap 每次进程重建都归零，用户看到的「累计调用」只反映本次开机。
    // 这里把计数同步落盘，读取时优先用盘上的累计值；内存里仍留一份避免频繁读盘。
    // prefs 用惰性初始化：PluginPipeline 单元测试跑在纯 JVM 上，没有 Android Context。
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var prefsTried = false

    private fun prefsOrNull(): android.content.SharedPreferences? {
        if (prefs != null) return prefs
        if (prefsTried) return prefs
        prefsTried = true
        prefs = runCatching {
            org.fcitx.fcitx5.android.utils.appContext
                .getSharedPreferences("meng_plugin_stats", android.content.Context.MODE_PRIVATE)
        }.getOrNull()
        return prefs
    }

    private fun readPersisted(pluginId: String): PluginRuntimeStats? {
        val sp = prefsOrNull() ?: return null
        if (!sp.contains("rt_${pluginId}_calls")) return null
        return PluginRuntimeStats(
            calls = sp.getLong("rt_${pluginId}_calls", 0L),
            failures = sp.getLong("rt_${pluginId}_failures", 0L),
            // 连续失败数不持久化：它是「本次运行期」的熔断依据，
            // 重启后应当作废，否则一次偶发故障会让插件永久处于熔断状态。
            consecutiveFailures = 0,
            totalMillis = sp.getLong("rt_${pluginId}_millis", 0L),
            lastError = sp.getString("rt_${pluginId}_lastError", null),
        )
    }

    private fun persist(pluginId: String, s: PluginRuntimeStats) {
        val sp = prefsOrNull() ?: return
        runCatching {
            sp.edit()
                .putLong("rt_${pluginId}_calls", s.calls)
                .putLong("rt_${pluginId}_failures", s.failures)
                .putLong("rt_${pluginId}_millis", s.totalMillis)
                .putString("rt_${pluginId}_lastError", s.lastError)
                .apply()
        }
    }

    suspend fun process(
        plugins: List<Plugin>,
        ctx: PasteContext,
        text: String,
        onPluginFailure: (pluginId: String, error: Throwable) -> Unit = { _, _ -> },
    ): PipelineOutcome {
        val active = plugins.filterIsInstance<PasteTransformHook>()
        if (active.isEmpty()) return PipelineOutcome(text)
        // hook 对象 → 原 Plugin 对象（取 manifest.id）
        val manifestOf = HashMap<PasteTransformHook, Plugin>()
        plugins.forEach { p -> if (p is PasteTransformHook) manifestOf[p] = p }
        val outcome = withTimeoutOrNull(PIPELINE_TIMEOUT_MS) {
            var acc = text
            val chain = mutableListOf<String>()
            for (plugin in active) {
                if (acc.isEmpty()) break
                val started = System.nanoTime()
                val id = manifestOf[plugin]?.manifest?.id ?: plugin.javaClass.simpleName ?: "plugin"
                try {
                    val r = withTimeoutOrNull(PLUGIN_TIMEOUT_MS) {
                        plugin.onPaste(ctx, acc)
                    }
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000
                    recordStats(id, elapsedMs)
                    when (r) {
                        is PasteResult.Text -> {
                            if (r.text != acc) chain.add(id)
                            acc = r.text
                        }
                        else -> Unit // NotHandled 或单插件超时：原文继续
                    }
                } catch (e: Throwable) {
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000
                    recordStats(id, elapsedMs, e)
                    onPluginFailure(id, e)
                    // 异常：上一步输出继续，不中断管线
                }
            }
            PipelineOutcome(acc, chain)
        }
        return outcome ?: PipelineOutcome(text, timedOut = true)
    }

    // ---- 运行时统计（供熔断与设置页）----

    private val statsMap = HashMap<String, PluginRuntimeStats>()
    private val statsLock = Any()

    fun statsOf(pluginId: String): PluginRuntimeStats = synchronized(statsLock) {
        statsMap[pluginId] ?: readPersisted(pluginId)?.also { statsMap[pluginId] = it }
            ?: PluginRuntimeStats()
    }

    fun resetStats(pluginId: String) = synchronized(statsLock) {
        statsMap.remove(pluginId)
        val sp = prefsOrNull()
        runCatching {
            sp?.edit()
                ?.remove("rt_${pluginId}_calls")
                ?.remove("rt_${pluginId}_failures")
                ?.remove("rt_${pluginId}_millis")
                ?.remove("rt_${pluginId}_lastError")
                ?.apply()
        }
    }

    /**
     * panel 型插件的一次调用记账。
     *
     * panel 插件（AI 助手/贴纸/词典…）的入口是面板，不经过 process() 的
     * PasteTransformHook 链，因此旧实现里它们的 calls 恒为 0。
     *
     * 与粘贴链的差别：**不累计 consecutiveFailures**。粘贴链连续失败 3 次会
     * 触发熔断（自动停用该插件）——这在后台静默粘贴里是合理的保护，
     * 但面板是用户主动打开、正在等结果的场景，因为网络抖动就熔断会让
     * 面板直接打不开，属于用错场景。这里只累加调用数/失败数/耗时。
     */
    fun recordPanelCall(pluginId: String, elapsedMs: Long, error: Throwable? = null) {
        synchronized(statsLock) {
            val cur = statsMap[pluginId] ?: readPersisted(pluginId) ?: PluginRuntimeStats()
            val next = cur.copy(
                calls = cur.calls + 1,
                failures = cur.failures + if (error != null) 1 else 0,
                consecutiveFailures = 0,
                totalMillis = cur.totalMillis + elapsedMs,
                lastError = error?.toString()?.take(120) ?: cur.lastError,
            )
            statsMap[pluginId] = next
            persist(pluginId, next)
        }
    }

    /** 连续失败达到阈值时由 Host 查询并置 Tripped */
    fun shouldTrip(pluginId: String): Boolean =
        statsOf(pluginId).consecutiveFailures >= TRIP_THRESHOLD

    /**
     * 从备份导入统计（数据管理页的「恢复」用）。
     *
     * 【为什么是「覆盖」而不是「累加」】统计描述的是「这台设备上这个插件用过多少次」。
     * 恢复备份的场景是换机或重装——用户期待看到的是旧机的数字被搬过来，
     * 而不是两份相加（那会凭空翻倍）。所以直接覆盖。
     *
     * 覆盖的只是累计值；consecutiveFailures 归零是必须的：它是本次运行期内的
     * 熔断依据，恢复一份带失败记忆的统计会让插件一上来就是 Tripped。
     */
    fun importStats(
        pluginId: String,
        calls: Long,
        failures: Long,
        totalMillis: Long,
        lastError: String?,
    ) {
        synchronized(statsLock) {
            val next = PluginRuntimeStats(
                calls = calls.coerceAtLeast(0),
                failures = failures.coerceAtLeast(0),
                consecutiveFailures = 0,
                totalMillis = totalMillis.coerceAtLeast(0),
                lastError = lastError,
            )
            statsMap[pluginId] = next
            persist(pluginId, next)
        }
    }

    private fun recordStats(pluginId: String, elapsedMs: Long, error: Throwable? = null) {
        synchronized(statsLock) {
            val s = statsMap[pluginId] ?: readPersisted(pluginId) ?: PluginRuntimeStats()
            val next = s.copy(
                calls = s.calls + 1,
                failures = s.failures + if (error != null) 1 else 0,
                consecutiveFailures = if (error != null) s.consecutiveFailures + 1 else 0,
                totalMillis = s.totalMillis + elapsedMs,
                lastError = error?.toString()?.take(120) ?: s.lastError,
            )
            statsMap[pluginId] = next
            persist(pluginId, next)
        }
    }
}