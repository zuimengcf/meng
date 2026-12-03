/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.pair

/**
 * 面板点按的可控光标标记（私用区字符，与 \uE000REPLACE / \uE000EXPORT\uE000 同一族）。
 *
 * 插件在 commit 字符串里写 `{caret}`，求值后变成这个字符；宿主提交时把它剔除，
 * 并按它出现的位置摆放光标。没有它，插件插入 `（）` 后光标只能落在右括号后面，
 * 「成对输入」就退化成「插入两个符号」——用户每次还要自己按一下左移。
 *
 * 用私用区字符而不是普通标记串：不会与任何真实上屏文本冲突，
 * 插件脚本里也能直接写字面量而不会被面板渲染层吃掉。
 */
const val CARET_MARK: Char = '\uE001'

/**
 * 成对输入的执行器：**纯机制，零业务**。
 *
 * 【职责边界 —— 改动前必读】
 * 这个文件里找不到任何具体符号。没有 `（）`、没有 `**`、没有「哪些该补右」的表。
 * 那些全是插件的业务知识：
 *  - 什么算成对，是插件的规则；
 *  - 左右同形的 `**` 要不要去重、`~` 在 Markdown 与数学里是不是一回事，只有插件知道；
 *  - 用户开了哪几类、面板里摆哪些格子，是插件的数据。
 *
 * 宿主一旦把这些写进代码，插件想加一个符号就得等宿主发版，规则还会两处打架。
 * 所以规则由插件以 JSON 表提供（见 [org.fcitx.fcitx5.android.plugin.KeyCommitHook]），
 * 宿主只做「照表执行」这一件事：查表、算光标、决定跳过。
 */
object AutoPairEngine {

    /**
     * 一条成对规则。字段与插件返回的 JSON 一一对应，缺省值都在这里给，
     * 插件只写它真正想改的部分。
     */
    data class Rule(
        /** 左符号（触发补右的字符/串） */
        val open: String,
        /** 右符号 */
        val close: String,
        /** 补右后光标停在距开头几个 UTF-16 单元；缺省 = open.length */
        val caret: Int = open.length,
        /** 有选区时是否用 open…close 包住选中 */
        val wrap: Boolean = true,
        /** 光标右侧已是 close 时是否跳过（避免 `（|））`） */
        val skip: Boolean = true,
        /**
         * 「左边已经是这个前缀」时不再补右。
         *
         * 解决的是左右同形符号的老问题：敲第二个 `*` 时如果照补右，
         * 想把 `*斜体*` 写成 `**粗体**` 的人会得到 `****`。
         * 判断放在规则里而不是宿主里：`~` 在 Markdown 是删除线、在数学是近似号，
         * 要不要去重只有插件分得清。
         */
        val noRepeatAfter: List<String> = emptyList(),
    ) {
        init {
            require(open.isNotEmpty()) { "pair rule open must not be empty" }
        }
    }

    /** 决策结果：调用方据此决定怎么落盘 */
    sealed class Decision {
        /** 不介入：宿主按原样上屏 */
        data object Pass : Decision()

        /** 用 [text] 替换上屏，并把光标放在距文本起点 [caret] 处 */
        data class Insert(val text: String, val caret: Int) : Decision()

        /** 不插入，光标右移 [count] 个单元 */
        data class SkipOver(val count: Int) : Decision()

        /** 用 [open]…[close] 包住当前选区 */
        data class Wrap(val open: String, val close: String) : Decision()
    }

    /**
     * 按键时查表决策。
     *
     * @param rules       插件给的规则表（宿主缓存，按键时只查内存）
     * @param key         这次要上屏的字符（键盘恒为单字符）
     * @param hasSelection 是否有非空选区
     * @param textBefore  光标左侧紧邻文本（供 noRepeatAfter 判断，取尾部若干字符即可）
     * @param textAfter   光标右侧紧邻文本（供 skip 判断）
     */
    fun decide(
        rules: List<Rule>,
        key: String,
        hasSelection: Boolean,
        textBefore: String,
        textAfter: String,
    ): Decision {
        if (rules.isEmpty() || key.isEmpty()) return Decision.Pass

        // 1) 左符号：包住选中 优先于 补右（选中「你好」敲「（」→「（你好）」，不是「（）你好」）
        val openRule = rules.firstOrNull { it.open == key }
        if (openRule != null) {
            if (hasSelection && openRule.wrap) return Decision.Wrap(openRule.open, openRule.close)
            // 左边已是同款前缀 → 这次是收尾动作（如第二个 `*`），不再补右
            if (openRule.noRepeatAfter.any { textBefore.endsWith(it) }) return Decision.Pass
            return Decision.Insert(openRule.open + openRule.close, openRule.caret)
        }

        // 2) 右符号：光标右边就是同一个右符号 → 右移一格吃掉它
        val closeRule = rules.firstOrNull { it.close == key && it.skip }
        if (closeRule != null && textAfter.startsWith(key)) return Decision.SkipOver(key.length)

        return Decision.Pass
    }
}