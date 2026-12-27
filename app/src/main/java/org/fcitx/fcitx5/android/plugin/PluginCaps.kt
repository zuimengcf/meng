/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.fcitx.fcitx5.android.plugin.native.NativePanelHook
import org.fcitx.fcitx5.android.plugin.native.NativeProbeHook
import org.fcitx.fcitx5.android.plugin.native.NativeProgressHook

/**
 * 宿主内部的能力分派表：把「这个 Plugin 实例能做哪些事」集中成一次判定。
 *
 * ## 为什么需要它
 *
 * 改造前 [PluginHost] 里每个能力都是两条并列分支：
 *
 * ```
 * if (plugin is NativePanelHook) { ...原生实现... }
 * if (plugin is ScriptPlugin) { ...脚本实现... }
 * ```
 *
 * 这套写法有两个后果，都是「难发现」的那种：
 *
 *   - **口径不一致**：新增一种 hook 时要在 N 个方法里各加两条分支。漏掉一处
 *     不会编译报错，症状是「面板能调、连通性测试不能」——[PluginHost.probeOf]
 *     的注释里就记录着这个历史坑。多实现一个原生插件时同理。
 *   - **记账复制**：`recordPanelCall` 的 try/catch/finally 在五处逐字重复，
 *     改一次统计口径（比如加 P99）要改五处，漏一处就是某类插件的 calls 恒为 0。
 *
 * 集中到这里之后，调用点只问「有没有这个能力」，不问「是哪种插件」。
 * 新增一种实现 = 在这里的 `when` 里加一条，调用点零改动。
 *
 * ## 为什么不放进契约层（Plugin.kt）
 *
 * 契约层是给**插件作者**看的抽象（脚本作者看到的是一段 JS 函数、原生作者
 * 看到的是 Kotlin 接口）。而「原生插件用 Kotlin 函数返回面板模型」是宿主
 * 内部实现细节 —— [NativePanelHook] / [NativeProbeHook] 刻意不在契约层，
 * 就是为了让契约层保持「只有 manifest + hook 小接口」的干净形状。这里是
 * **宿主内部**，反而正是该把两种实现放在一起的地方。
 *
 * ## 这些接口为什么是 fun interface
 *
 * 它们全都只有一个方法，用 lambda 实现就不必为每种插件写一个包装类。
 * 名字带 `Runner` / `Searcher` 而不是直接复用 hook 名，是为了避免与
 * 契约层的同名接口混淆 —— 这里说的「能力」包含脚本版的实现。
 */
object PluginCaps {

    /** 面板渲染能力（脚本版 `renderPanel` / 原生版 `panelModel`） */
    fun interface PanelRenderer {
        /**
         * @param onNetStart 脚本第一次声明要联网时回调；原生实现忽略它
         *   （原生插件自己发请求，没有「等宿主转发」这个阶段）
         */
        fun render(
            query: String?,
            ctxJson: String?,
            onNetStart: ((hint: String?) -> Unit)?,
        ): String?
    }

    /** 连通性测试能力 */
    fun interface ProbeRunner {
        fun run(): String?
    }

    /** 词典搜索能力（数据不注入脚本，由宿主侧按需查询） */
    fun interface DictSearcher {
        fun search(query: String, maxResults: Int): String?
    }

    /**
     * 取面板渲染器；不支持面板返回 null。
     *
     * 【顺序有讲究】原生判定必须在前：将来若某个原生插件同时实现
     * [ScriptPlugin] 那套接口（不可能，但类型上允许），应该走原生实现 ——
     * 它是作者明确写了 Kotlin 的那条路。
     */
    fun panelRenderer(plugin: Plugin): PanelRenderer? = when (plugin) {
        // 带进度回调的原生插件必须先判：它也能当 NativePanelHook 用，
        // 但那样就把 onNetStart 通道丢了（面板二十秒空白）。
        is NativeProgressHook -> PanelRenderer { q, c, onStart -> plugin.panelModel(q, c, onStart) }
        is NativePanelHook -> PanelRenderer { q, c, _ -> plugin.panelModel(q, c) }
        is ScriptPlugin -> PanelRenderer { q, c, onNetStart -> plugin.panelModel(q, c, onNetStart) }
        else -> null
    }

    /** 取连通性测试；不支持返回 null */
    fun probeRunner(plugin: Plugin): ProbeRunner? = when (plugin) {
        is NativeProbeHook -> ProbeRunner { plugin.probe() }
        is ScriptPlugin -> ProbeRunner { plugin.probe() }
        else -> null
    }

    /** 取词典搜索能力；无词典返回 null（原生插件当前都不带词典） */
    fun dictSearcher(plugin: Plugin): DictSearcher? = when (plugin) {
        is ScriptPlugin -> DictSearcher { q, n -> plugin.searchDict(q, n) }
        else -> null
    }

    /** 丢弃词典缓存（dict.db）；没有词典的插件什么也不做 */
    fun closeDictDb(plugin: Plugin) {
        if (plugin is ScriptPlugin) runCatching { plugin.closeDictDb() }
    }

    /** 取 TTS 合成源能力；未声明或未实现返回 null */
    fun ttsSource(plugin: Plugin): TtsSourceHook? =
        if (plugin is TtsSourceHook) plugin else null

    /**
     * 释放插件持有的运行时资源（重扫/卸载前调用）。
     *
     * 【目前只有脚本插件需要】原生插件的「资源」是宿主进程里的 Kotlin 对象，
     * 跟着 GC 走；脚本插件持有 QuickJS 引擎（128MB 上限）与词典 SQLite 句柄，
     * 必须显式回收。将来若有原生插件也需要收尾，在这里加一条即可。
     */
    fun release(plugin: Plugin) {
        if (plugin is ScriptPlugin) plugin.closeEngine()
    }

    /** 脚本插件才有「大数据预热」这回事（引擎首次求值慢） */
    fun isHeavy(plugin: Plugin): Boolean = plugin is ScriptPlugin && plugin.isHeavy()
}
