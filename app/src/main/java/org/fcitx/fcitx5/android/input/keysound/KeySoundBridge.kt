/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keysound

import android.content.Context

/**
 * 按键发声的宿主执行层：把「按键 → 查表 → 播放」串起来。
 *
 * 为什么单独抽一层（与 [org.fcitx.fcitx5.android.input.pair.AutoPairBridge] 同因）：
 *  - 监听器原本只有一个职责（把 KeyAction 分发给引擎/服务）。塞进发声逻辑后它会
 *    同时管「按键语义」和「附加效果」，以后读这段都得先把两件事拆开；
 *  - 发声有一串前置条件（插件启用、映射非空、单字符、采样已加载），
 *    写在监听器里会变成一条长 if 链，抽出来后主干只剩一行调用。
 *
 * 这里**没有**任何音符概念。哪个键响哪个音全部来自插件（[KeySoundConfig]）。
 *
 * 【线程】必须在主线程调用：SoundPool.play 要求在主线程投递（且它本身就是即时返回的，
 * 不会阻塞输入）。
 */
object KeySoundBridge {

    /**
     * 尝试为这次按键发声。
     *
     * @return true = 有发声（调用方通常仍要继续正常上屏，发声是**附加效果**，
     *         不改输入行为——这与 AutoPairBridge 的 true 含义不同，注意区分）。
     */
    fun playFor(key: String, context: Context?): Boolean {
        if (key.length != 1) return false
        val sound = KeySoundConfig.soundOf(key) ?: return false
        // 采样还没加载完（刚换音色 / 键盘刚弹起）：静默跳过，不卡输入。
        // 加载由 preload 阶段推进，这里不临时触发，避免按键路径上做 IO。
        if (!KeySoundPlayer.enabled()) return false
        KeySoundPlayer.play(sound)
        return true
    }

    /**
     * 预热：取映射表（顺带把采样加载进 SoundPool）。
     *
     * 采样加载已经挂在 [KeySoundConfig] 的取数路径上，这里只做转调——
     * 保持一个「预热入口」给键盘弹起处调用，读代码时不必知道内部细节。
     */
    suspend fun preload(context: Context) {
        KeySoundConfig.preload()
    }

    /** 释放播放资源（插件关掉 / 应用退出时调用） */
    fun release() {
        KeySoundPlayer.release()
    }
}