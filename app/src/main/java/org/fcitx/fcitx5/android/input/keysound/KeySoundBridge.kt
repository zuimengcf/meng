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
        // 采样还没就绪（刚换音色 / 键盘刚弹起那一瞬）：这里补一次加载再重试。
        //
        // 【为什么按键路径也要能触发加载】旧版依赖「键盘弹起时预热一次」，
        // 一旦预热那次因为插件刚装好/刚启用而拿到空映射，缓存就被定成空表，
        // 之后无论敲多少键都不会再尝试——用户看到的就是「彻底没声音」。
        // 这里在「有映射但没就绪」时补一次加载：加载本身是 SoundPool 内部异步，
        // 主线程只做几次 load 调用，不读磁盘内容，不会卡输入。
        if (!KeySoundPlayer.enabled()) {
            KeySoundConfig.ensureSamplesLoaded()
            if (!KeySoundPlayer.enabled()) return false
        }
        KeySoundPlayer.play(sound, KeySoundConfig.sustain())
        return true
    }

    /**
     * 为「没有字符的键」发声：退格、回车、Tab、方向键…
     *
     * 【为什么单独一条路】它们不是文本，无从查表——但也正因如此，
     * [KeySoundConfig.soundOf] 永远查不到，只能直接问随机池。
     * 用户要的是「除了 26 个字母键，其余点击都出声」，退格回车显然在这范围内：
     * 敲错了按退格，指尖该有声音反馈。
     *
     * @return true = 有发声
     */
    fun playRandom(context: Context?): Boolean {
        val sound = KeySoundConfig.randomSound() ?: return false
        if (!KeySoundPlayer.enabled()) {
            KeySoundConfig.ensureSamplesLoaded()
            if (!KeySoundPlayer.enabled()) return false
        }
        KeySoundPlayer.play(sound, KeySoundConfig.sustain())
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