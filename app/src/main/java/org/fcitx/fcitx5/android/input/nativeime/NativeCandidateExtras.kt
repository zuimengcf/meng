/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.nativeime

import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/**
 * 候选栏「尾部追加」的原生增强候选。
 *
 * 对齐 fcitx5 pinyin addon 的原始行为，但挂在宿主候选栏上、不依赖任何 .so：
 *  - **符号**：候选词命中 symbols.tsv → 追加 emoji 候选（原版是紧跟每个候选追加）
 *  - **拆字**：首候选单字命中 chaizi.tsv → 追加「部件拼音串」候选
 *  - **拼音反查**：首候选单字 → 用拼音注释补充（原版只用于注释显示）
 *
 * 只处理首候选（第一个），避免候选栏被 emoji 淹没；
 * 追加后总数同步 +n，点选走 [NativeCandidate] 相同的上屏逻辑。
 */
object NativeCandidateExtras {

    private val kbPrefs get() = AppPrefs.getInstance().keyboard

    /** 生成追加候选；无命中返回空数组。三个开关各自独立生效。 */
    fun extrasFor(candidates: Array<CandidateWord>): Array<CandidateWord> {
        val first = candidates.firstOrNull()?.text?.trim().orEmpty()
        if (first.isEmpty() || first.length > 8) return emptyArray()
        val out = ArrayList<CandidateWord>(4)

        // ① 符号 / emoji
        if (kbPrefs.nativeSymbol.getValue()) {
            for (s in NativeImeData.symbols().lookupCached(first).take(4)) {
                out.add(CandidateWord("", s, first))
            }
        }

        // ② 拆字（仅单字）
        if (first.length == 1 && kbPrefs.nativeChaizi.getValue()) {
            for (parts in NativeImeData.chaizi().lookup(first).take(2)) {
                out.add(CandidateWord("", parts, first))
            }
        }

        // ③ 拼音反查（仅单字）：把无调拼音作为候选追加在尾部
        if (first.length == 1) {
            val py = pinyinCommentFor(candidates)
            if (py.isNotEmpty()) out.add(CandidateWord("", py, first))
        }
        return out.toTypedArray()
    }

    /** 首候选单字的拼音（作注释用）；开关关闭或没有返回空串。 */
    fun pinyinCommentFor(candidates: Array<CandidateWord>): String {
        if (!kbPrefs.nativePinyinLookup.getValue()) return ""
        val first = candidates.firstOrNull()?.text?.trim().orEmpty()
        if (first.length != 1) return ""
        return NativeImeData.pinyin().lookupJoined(first)
    }
}