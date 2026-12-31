/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.candidates.expanded

import androidx.paging.PagingSource
import androidx.paging.PagingState
import org.fcitx.fcitx5.android.core.CandidateWord
import org.fcitx.fcitx5.android.input.nativeime.NativeCandidate

/**
 * 展开候选页的原生（笔画 / 九键）数据源。
 *
 * 原生输入辅助的候选不在 fcitx 引擎里，[CandidatesPagingSource] 问引擎要不到东西，
 * 所以展开页要另走这里：直接把 [HorizontalCandidateComponent][org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateComponent]
 * 覆盖态里的候选切成页。
 *
 * 索引仍用 [IndexedCandidate.index] 带上原始下标，点选时按它回查同一个条目。
 */
class NativeCandidatesPagingSource(
    private val candidates: List<NativeCandidate>,
    val singleOnly: Boolean = false,
) : PagingSource<Int, IndexedCandidate>() {

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, IndexedCandidate> {
        val pageSize = params.loadSize
        val startIndex = params.key ?: 0
        if (startIndex >= candidates.size) {
            return LoadResult.Page(emptyList(), null, null)
        }
        val out = ArrayList<IndexedCandidate>(pageSize)
        var i = startIndex
        while (i < candidates.size && out.size < pageSize) {
            val c = candidates[i]
            if (!singleOnly || CandidatesPagingSource.isSingleChar(c.text)) {
                out.add(IndexedCandidate(i, CandidateWord("", c.text, c.comment)))
            }
            i++
        }
        val nextKey = if (i < candidates.size) i else null
        val prevKey = if (startIndex > 0) (startIndex - pageSize).coerceAtLeast(0) else null
        return LoadResult.Page(out, prevKey, nextKey)
    }

    override fun getRefreshKey(state: PagingState<Int, IndexedCandidate>) = null
}
