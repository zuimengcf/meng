/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2024 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.utils
import java.util.Collections
import java.util.WeakHashMap
@Suppress("FunctionName")
fun <T> WeakHashSet(): MutableSet<T> =
    Collections.newSetFromMap(WeakHashMap<T, Boolean>())

/**
 * 把只保存弱引用的集合「拍快照」成强引用列表再遍历。
 *
 * WeakHashMap 的迭代器是 fail-fast 的：遍历过程中若有弱键被 GC 回收，
 * 下一次 next() 会抛 ConcurrentModificationException。所有对 WeakHashSet 的
 * forEach / 遍历都应先走这个快照。
 */
fun <T> Set<T>.snapshot(): List<T> = try {
    ArrayList(this)
} catch (e: java.util.ConcurrentModificationException) {
    emptyList()
}
