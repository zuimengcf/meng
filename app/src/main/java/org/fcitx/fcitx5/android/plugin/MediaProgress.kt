/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import java.util.concurrent.ConcurrentHashMap

/**
 * 面板媒体下载的「真实进度」广播处。
 *
 * ===== 为什么需要这样一个东西 =====
 * 下载发生在窗口层（[PluginPanelWindow] 的后台线程里），转圈画在渲染层
 * （[PluginPanelRenderer.RingDrawable]）。这两层之间**没有**直接引用：
 * 渲染层点一下只做一件事——把一串 commit 文本交出去；窗口层拿到文本才开始
 * 下载。中间没有函数返回值可以带进度，也没有回调参数的位置。
 *
 * 所以用一份进程内的广播表：窗口层边读边 `publish(key, read, total)`，
 * 渲染层的转圈对同一个 key `register` 一个监听。key 用**媒体地址**——
 * 渲染层在画格子时就知道 imageUrl，窗口层下载时拿到的也是同一个 url，
 * 两边不需要额外握手，也不需要提前分配票据。
 *
 * ===== 为什么存 latest =====
 * 下载启动比 UI 订阅往往更早：窗口层可能已经读了几 MB，转圈才挂上去。
 * 没有 latest 的话，那一段进度就丢了，圈会从 0 重新开始（或一直空着）。
 * 注册时先回放一次最新值，界面就总能落在正确的百分比上。
 *
 * ===== total <= 0 的含义 =====
 * 服务端没给 Content-Length 时 `total` 是 -1。这种情况**不能**当成 0% 或 100%，
 * 而应退化为「不确定进度」——继续转圈，但不显示百分比。这是 HTTP 下唯一诚实的处理。
 */
object MediaProgress {

    /** 进度监听。total <= 0 表示长度未知（不确定进度）。 */
    fun interface Listener {
        fun onProgress(read: Long, total: Long)
    }

    private val listeners = ConcurrentHashMap<String, MutableSet<Listener>>()
    private val latest = ConcurrentHashMap<String, LongArray>()

    /** 订阅某个地址的下载进度；会立刻回放一次已知的最新值。 */
    fun register(key: String, l: Listener) {
        if (key.isEmpty()) return
        listeners.computeIfAbsent(key) { java.util.concurrent.CopyOnWriteArraySet() }.add(l)
        latest[key]?.let { runCatching { l.onProgress(it[0], it[1]) } }
    }

    /** 退订。必须成对调用：不留监听就不会在面板销毁后还往旧 View 上写。 */
    fun unregister(key: String, l: Listener) {
        if (key.isEmpty()) return
        listeners[key]?.let { set ->
            set.remove(l)
            if (set.isEmpty()) listeners.remove(key, set)
        }
    }

    /** 下载线程边读边报。只在字节真的读进来时调，不要按帧调。 */
    fun publish(key: String, read: Long, total: Long) {
        if (key.isEmpty()) return
        latest[key] = longArrayOf(read, total)
        listeners[key]?.forEach { l -> runCatching { l.onProgress(read, total) } }
    }

    /**
     * 一次下载开始时清掉旧值。
     *
     * 【为什么必须清】同一个地址可能被再点一次（用户想重发、或上一轮失败了）。
     * 不清的话新一轮一开始就会先回放上一轮的 100%，圈瞬间跳满再回落——
     * 看起来像「已经好了但卡住」，比不显示进度更让人困惑。
     */
    fun reset(key: String) {
        if (key.isEmpty()) return
        latest.remove(key)
    }

    /**
     * 下载结束：清掉缓存避免下次误回放；**确实读满了**才把最后一格补满。
     *
     * 【为什么不无条件推 100%】早就在中途失败（超限、断流、超时）时，
     * 推满圈会让用户看到「圈满了但图没出来」，比停在中途更让人迷惑。
     * 只有 read 已经追上 total 才是真读完，这时补一次保证弧一定落到整圈——
     * 否则最后一小块可能差几个字节，圈看着像差一点点，被当成卡住。
     */
    fun finish(key: String) {
        if (key.isEmpty()) return
        latest[key]?.let { v ->
            if (v[1] > 0 && v[0] >= v[1]) publish(key, v[1], v[1])
        }
        latest.remove(key)
    }
}
