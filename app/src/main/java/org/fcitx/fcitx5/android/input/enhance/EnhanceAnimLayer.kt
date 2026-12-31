/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

/**
 * `anim` 件的状态中枢：一张图集 + 一份帧表，**纯展示**的一个循环动画层。
 *
 * ## 与 [EnhancePet] 的分工
 *
 * 两者都用「图集 + 帧表」（[EnhanceFrames]），但职责不同：
 *  - `interact`（桌宠）有**状态机**：动作表、优先级、可打断、心情、台词；
 *  - `anim` 只是**一个循环动画**：manifest 里默认动作（pri 最低那条）一直播，
 *    不响应输入、不跑状态机、没有台词。
 *
 * 所以这里刻意不共享 `EnhancePet` 的单例状态 —— 一个主题可以两个都带，
 * 也可以只带其中一个；开关也是分开的（`ThemePrefs.enhanceAnim` / `enhanceInteract`）。
 *
 * ## 为什么也是单例
 *
 * 同 [EnhancePet]：View 每弹一次键盘就重建一个，而「现在播哪个动画、播到第几帧」
 * 不该因为键盘收起再弹起就跳回第一帧。状态留在这里，View 只是画它。
 */
object EnhanceAnimLayer {

    /** 挂载配置（来自主题包的 `enhance.anim`） */
    data class Config(
        val manifest: EnhanceFrames.Manifest,
        val atlasPath: String,
        val kind: String = "",
        val interpolate: String = "nearest",
        val scale: Float = 1f,
        /** 是否循环播放（用户设置，默认不循环；false = 播完停在末帧） */
        val loop: Boolean = false,
    )

    private var cfg: Config? = null

    /** 当前播的动画名（默认 = manifest 的默认动作指向的动画） */
    var animName: String = ""
        private set

    fun config(): Config? = cfg

    fun isActive(): Boolean = cfg != null

    fun attach(c: Config) {
        cfg = c
        val def = c.manifest.defaultAction
        val a = def?.let { c.manifest.action(it)?.anim } ?: c.manifest.animations.keys.firstOrNull()
        if (a != null) animName = a
        listeners.forEach { runCatching { it.onAnimChange() } }
    }

    fun detach() {
        cfg = null
        animName = ""
        listeners.forEach { runCatching { it.onAnimChange() } }
    }

    /** 手动换一个动画（主题作者给了多个动画时，可供调试/以后扩展） */
    fun play(name: String): Boolean {
        val c = cfg ?: return false
        if (c.manifest.animation(name) == null) return false
        animName = name
        listeners.forEach { runCatching { it.onAnimChange() } }
        return true
    }

    fun interface OnAnimChangeListener {
        fun onAnimChange()
    }

    private val listeners = ArrayList<OnAnimChangeListener>()

    fun addListener(l: OnAnimChangeListener) {
        if (l !in listeners) listeners.add(l)
    }

    fun removeListener(l: OnAnimChangeListener) {
        listeners.remove(l)
    }
}