/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.candidates.expanded

import androidx.paging.PagingSource
import androidx.paging.PagingState
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import timber.log.Timber

class CandidatesPagingSource(
    val fcitx: FcitxConnection,
    val total: Int,
    val offset: Int,
    /**
     * 单字模式（展开页那个「单字」开关打开时为 true）。
     *
     * 【为什么要过滤而不是去问引擎要「单字候选」】
     * fcitx 没有这种查询接口；候选就是按顺位给出的。用户要的是「只看单字」，
     * 那就只能在这一层挑。挑的时候**必须记住原始下标**（见 [IndexedCandidate]），
     * 否则 `holder.idx` 会指向「过滤后的第几个」——用户点第 5 个单字，
     * 上屏的却是第 5 个候选（可能是个词）。索引错了上屏就全错，这是这一层最要命的地方。
     */
    val singleOnly: Boolean = false,
) : PagingSource<Int, IndexedCandidate>() {

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, IndexedCandidate> {
        val pageSize = params.loadSize

        if (!singleOnly) {
            // use candidate index for key, null means load from beginning (with offset)
            val startIndex = params.key ?: offset
            Timber.d("getCandidates(offset=$startIndex, limit=$pageSize)")
            val candidates = fcitx.runOnReady {
                getCandidates(startIndex, pageSize)
            }
            val prevKey = if (startIndex >= pageSize) startIndex - pageSize else null
            val nextKey = nextCandidatePageKey(startIndex, pageSize, candidates.size, total)
            return LoadResult.Page(
                candidates.mapIndexed { i, c -> IndexedCandidate(startIndex + i, c) },
                prevKey, nextKey
            )
        }

        // ── 单字模式 ──
        // 按「原始候选窗口」滑动扫描：一页要凑满 pageSize 条真·单字，可能要往后翻很多页。
        // 用 [SCAN_BLOCK] 一块块拉，凑够了就停；扫到 total（或引擎给不出更多）为止，
        // 结果记下这次「扫到哪里」（[nextScan]）——翻页键据此接着走，不会从头重扫。
        val startIndex = params.key ?: offset
        val out = ArrayList<IndexedCandidate>(pageSize)
        var cursor = startIndex
        var next: Int? = null
        while (out.size < pageSize) {
            if (Thread.currentThread().isInterrupted) break
            val batch = fcitx.runOnReady { getCandidates(cursor, SCAN_BLOCK) }
            if (batch.isEmpty()) break
            for (i in batch.indices) {
                val c = batch[i]
                if (isSingleChar(c.text)) out.add(IndexedCandidate(cursor + i, c))
                if (out.size >= pageSize) {
                    // 这一条刚好把页填满：下一页从此条之后开始
                    next = cursor + i + 1
                    break
                }
            }
            cursor += batch.size
            if (next != null) break
            if (total >= 0 && cursor >= total) break
            if (batch.size < SCAN_BLOCK) break
        }
        if (next == null) {
            next = if (total >= 0) cursor.takeIf { it < total } else null
            // 凑满页但刚好扫到 block 末尾：继续给出下一页（哪怕可能是空页，交给 Paging 收尾）
            if (out.size >= pageSize && next != null && next <= startIndex) next = null
        }
        val prevKey = if (startIndex > offset) offset else null
        return LoadResult.Page(out.toList(), prevKey, next)
    }

    // always reload from beginning
    override fun getRefreshKey(state: PagingState<Int, IndexedCandidate>) = null

    companion object {
        /** 单字模式一块拉多少条来筛（块太小＝来回问引擎，太大＝白拉一堆） */
        private const val SCAN_BLOCK = 96

        /** 是不是「一个单字」：汉字/假名等单字符。带 comment 的也算（候选本体就是它） */
        fun isSingleChar(text: String): Boolean = text.length == 1
    }
}

/**
 * 候选 + 它在引擎里的**原始下标**。
 *
 * 【为什么不能直接用列表位置】展开页点击上屏走 `fcitx.select(holder.idx)`，
 * 而 idx 是「引擎候选的第几个」。单字模式是过滤过的视图，视图第 5 个
 * 绝对不是引擎第 5 个——必须把原始下标随候选一起带出来，
 * `PagingCandidateViewAdapter` 的 `onBindViewHolder` 就用这个下标而不是 `position+offset`。
 */
data class IndexedCandidate(val index: Int, val word: CandidateWord)
