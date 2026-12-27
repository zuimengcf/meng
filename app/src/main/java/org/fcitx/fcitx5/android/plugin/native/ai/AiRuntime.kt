/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import java.util.concurrent.ConcurrentHashMap

/**
 * 运行时状态（Runtime 模块）：同功能单飞闸。
 *
 * ## 要解决什么
 *
 * 宿主 [PluginPanelWindow] 的渲染链是「点按新格子 → cancel 上一条协程 → 重跑
 * panelModel」。但 AI 的 panelModel 是同步阻塞实现（网络请求在函数内部完成），
 * 协程 cancel 只在挂起点生效——**正在阻塞中的那次智能体循环根本停不下来**，
 * 它会继续把十几秒、可能十几轮的请求全部发完并计费。
 *
 * 于是出现一个真实场景：用户在等待动画期间又点了一下「对话」→ 宿主起了第二条
 * 渲染链 → 两条智能体循环并行跑、双倍计费、先返回的覆盖后返回的。
 *
 * ## 为什么闸在插件侧而不是宿主侧
 *
 * 宿主不知道「哪个动作贵」，只知道「哪个格子被点了」。闸按 feature 粒度设在
 * 插件里：同功能在跑就拒绝第二次（提示用户等），不同功能不受影响（用户
 * 改完润色风格立刻润色，这是合理连点）。
 *
 * ## 泄漏保护
 *
 * `tryEnter` 后必须 `exit`。为防异常路径漏 exit 导致功能永久卡死：
 * 闸记录进入时刻，超过 [STALE_MS] 视为泄漏自动失效——最坏情况是过期后
 * 允许并发（回到没有闸的旧行为），绝不会比旧行为更糟。
 */
internal object AiRuntime {

    /** 超过这个时长仍未 exit 的占用视为泄漏（智能体极端情况也不会跑这么久）。 */
    private const val STALE_MS = 10 * 60 * 1000L

    private val busy = ConcurrentHashMap<String, Long>()

    /** 尝试占用 [feature]；已被占用返回 false（正在执行中）。 */
    fun tryEnter(feature: String): Boolean {
        val now = System.currentTimeMillis()
        // 原子检查：null=没人用；过期=泄漏残留，可安全接管
        val since = busy[feature]
        if (since != null && now - since < STALE_MS) return false
        busy[feature] = now
        return true
    }

    /** 释放 [feature] 的占用（finally 语义：无论成败都要调）。 */
    fun exit(feature: String) {
        busy.remove(feature)
    }
}
