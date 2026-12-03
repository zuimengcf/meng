/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.pair

import org.fcitx.fcitx5.android.input.FcitxInputMethodService

/**
 * 成对输入的宿主执行层：把「按键 → 问规则 → 落盘」串起来。
 *
 * 为什么单独抽一层，而不是直接写进 CommonKeyActionListener：
 *  - 监听器原本只有一个职责（把 KeyAction 分发给引擎/服务）。塞进成对逻辑后它会
 *    同时管「按键语义」和「文本改写」，以后读这段都得先把两件事拆开；
 *  - 成对输入有一串前置条件（插件启用、规则非空、非敏感框、单字符），
 *    写在监听器里会变成一条长 if 链，抽出来后主干只剩一行调用。
 *
 * 这里**没有**任何具体符号。规则全部来自插件（[AutoPairConfig]）。
 *
 * 【线程】必须在主线程调用：内部会读 InputConnection 并提交文本。
 */
object AutoPairBridge {

    /**
     * 尝试用成对输入处理这次上屏。
     *
     * @return true = 已处理（调用方**不要**再走普通上屏）；
     *         false = 没处理，调用方按原样上屏 [text]。
     *
     * 返回 false 的所有情形都是「不改行为」的安全路径：插件没装/关掉/规则为空、
     * 在密码框、上屏的不是单字符（候选词、短语、面板长文本）。
     */
    fun handleCommit(service: FcitxInputMethodService, text: String): Boolean {
        // 单字符快筛放最前：绝大多数上屏（候选词、整句、粘贴）在这里就返回，
        // 连读规则缓存的成本都不付。
        if (text.length != 1) return false

        val rules = AutoPairConfig.rules()
        if (rules.isEmpty()) return false
        // 规则表里没这个字符 → 不必读编辑器状态（省一次 IPC）
        if (rules.none { it.open == text || (it.close == text && it.skip) }) return false

        val state = service.pairEditorState()
        if (state.restricted) return false

        val d = AutoPairEngine.decide(
            rules = rules,
            key = text,
            hasSelection = state.hasSelection,
            textBefore = state.textBefore,
            textAfter = state.textAfter,
        )
        return when (d) {
            is AutoPairEngine.Decision.Pass -> false

            is AutoPairEngine.Decision.Insert -> {
                service.commitWithCaret(d.text, d.caret)
                true
            }

            is AutoPairEngine.Decision.Wrap -> {
                // 一次性提交「左+选中+右」。读不到选中内容（部分 App 不返回
                // getSelectedText）就退回补一对空的，行为仍可预期，不会吞掉用户的字。
                if (!service.wrapSelection(d.open, d.close)) {
                    service.commitWithCaret(d.open + d.close, d.open.length)
                }
                true
            }

            is AutoPairEngine.Decision.SkipOver -> {
                // 光标右边已经是同一个右符号：右移一格而不是再插一个
                service.applySelectionOffset(d.count)
                true
            }
        }
    }
}