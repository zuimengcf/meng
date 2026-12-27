/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

/**
 * 技能注册表（Skills 模块）：把「一个功能」从 when 硬编码变成可报名的对象。
 *
 * ## 为什么需要注册表
 *
 * 此前 [AiPanel.runFeature] 是一张写死的 when：加一个功能要同时改
 * 分派、首屏入口、关键词映射三处，漏一处就是「点按没反应」或「未知功能」。
 * 抽成接口后，新功能只要实现 [Skill] 并在 [AiPanel] 的 init 里 register 一次，
 * 分派自动生效；首屏入口仍由 [AiScreens] 控制（入口是 UI 决策，不是能力注册）。
 *
 * ## 注册表为什么放在 object 里而不是 DI
 *
 * 插件代码没有依赖注入容器，全部是 internal object 互相直调（AiPanel/AiAgent/
 * AiMemory 同款风格）。静态注册表与这套代码的形态一致，初始化由 Kotlin object
 * 的类加载机制保证（首面板打开前必然完成）。
 */
internal object AiSkills {

    /** 一个可被用户从面板触发的功能。 */
    interface Skill {
        /** 功能 id：featureCommit 的 key、runFeature 的入参。 */
        val id: String
        /** 中文名（错误提示与占用提示里给用户看）。 */
        val label: String
        /** 跑一次：返回面板 UI 树 JSON 字符串（终态屏）。 */
        fun run(
            q: String, cfg: AiSettings, kwTag: String,
            onProgress: ((String?) -> Unit)?,
        ): String
    }

    private val registry = LinkedHashMap<String, Skill>()

    fun register(s: Skill) {
        registry[s.id] = s
    }

    fun byId(id: String): Skill? = registry[id]

    fun all(): List<Skill> = registry.values.toList()
}
