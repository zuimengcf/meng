/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keysound

import android.content.Context
import android.os.SystemClock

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
     * 随机音效的最小间隔（毫秒）。
     *
     * 键盘长按 repeat 是 50ms 一次，太快，必须压到人能听成「一个个不同的音」
     * 的密度。110ms ≈ 每秒 9 个音：比连打快，但又听得出音高在变。
     */
    private const val RANDOM_MIN_INTERVAL_MS = 110L

    /**
     * 「连击判定」窗口（毫秒）。
     *
     * 两次随机音之间小于这个值，就认为用户是在**按住不放**（repeat 连发），
     * 而不是在正常敲键。这个窗口内不累积延音——见 [playRandom]。
     */
    private const val RANDOM_CASCADE_WINDOW_MS = 300L

    /** 上一次随机音的时刻（uptimeMillis）；0 = 还没响过 */
    private var lastRandomAt = 0L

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
     * 【为什么要节流】退格按住不放时，键盘的 repeat 是**每 50ms** 一次
     * （见 CustomGestureView.RepeatInterval）。也就是每秒 20 次：
     *  - 延音开着 → 20 个音叠在一起，是一团糊音，不是「随机」；
     *  - 延音关着 → 20 次掐断，每次只剩起音，听起来像同一个死音在跳。
     * 两种都不是用户要的。所以这一条路加最小间隔，让长按变成「接连几个
     * 不同的音」而不是噪音墙。
     *
     * 【为什么只节流这里】字母键没有 repeat 行为（按住不会连发），
     * 而正常打字的间隔远大于这个阈值。把节流加在通用路径上只会误伤真实敲击。
     *
     * 【为什么这里不等音频播完】这条路径本质上就是「连发」，用户按住退格
     * 是要连续反馈，不是要听 20 个完整的 1.4 秒音。若在这里也套「等播放完」
     * 的冷却，按住退格会变成每 1.4 秒才响一下——比原来更糟。
     * 所以传 waitFull=false：冷却不参与，纯靠上面的 110ms 节流控制密度。
     *
     * @return true = 有发声
     */
    fun playRandom(context: Context?): Boolean {
        val now = SystemClock.uptimeMillis()
        val sinceLast = now - lastRandomAt
        if (sinceLast < RANDOM_MIN_INTERVAL_MS) return false
        val sound = KeySoundConfig.randomSound() ?: return false
        if (!KeySoundPlayer.enabled()) {
            KeySoundConfig.ensureSamplesLoaded()
            if (!KeySoundPlayer.enabled()) return false
        }
        lastRandomAt = now
        // 【连发时强制替换，不叠加】
        //
        // 延音开着时每个音有 1.4 秒的衰减尾巴。按住退格每秒 9 个音，
        // 若照常叠加，几秒后就是一片糊音墙——那不是「随机音效」，是噪音。
        // 同一个动作连发不该叠成和弦，所以连发窗口内改成「新音替换旧音」：
        // 听感是清脆的「嗒、嗒、嗒」，每个音高都不同。
        //
        // 单次点按时仍尊重延音开关：用户点两下退格、中间有间隔，
        // 那就是两次独立敲击，和敲字母一样该有回响。
        val cascade = sinceLast < RANDOM_CASCADE_WINDOW_MS
        KeySoundPlayer.play(
            sound,
            sustain = KeySoundConfig.sustain() && !cascade,
            waitFull = false,
        )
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
        lastRandomAt = 0L
        KeySoundPlayer.release()
    }
}