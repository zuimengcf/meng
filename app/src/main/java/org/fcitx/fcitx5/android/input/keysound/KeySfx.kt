/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keysound

import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.enhance.EnhanceSfxBridge
import timber.log.Timber

/**
 * 按键音效的**唯一出口**：一次按键只允许一个声源响。
 *
 * ## 两档，不是三档
 *
 * **声效档**（开关 = 主题设置页的「主题音效」，默认关）：
 *   - 主题包带 `enhance.sfx` → 用主题的
 *   - 主题没带 → 用 App **内置 000 标准通用**
 * 这两个是**同一级**，区别只是「随包」还是「随 APK」：对用户来说是同一件事
 * ——「这个主题的按键音效」。所以主题没配 sfx 不是「落到下级」，而是「用默认的那套」。
 *
 * **音乐键盘档**（插件，按字符查音高、可弹曲子）：声效档响不了时才归它。
 *
 * ## 为什么要有这一层
 *
 * 以前三条路是「谁先返回 true 谁响」的链子，看着像优先级，实际有漏网：
 * 系统按键音 [org.fcitx.fcitx5.android.data.InputFeedbacks.soundEffect] 是
 * 在按键按下瞬间由 `CustomGestureView` 独立播的（AudioManager FX），
 * 完全不看上面那条链——只要系统提示音开着，就会和主题声效**同时响**。
 * 所以把「这一下归谁」收拢到本对象一处判定，其它通路全部问它。
 */
object KeySfx {

    /** 声效开关（主题设置页「主题音效」，默认关） */
    private fun sfxOn(): Boolean =
        runCatching { ThemeManager.prefs.enhanceSfx.getValue() }.getOrDefault(false)

    /**
     * 声效音量倍率（主题设置页「音效音量」，10–200% → 0.1–2.0）。
     *
     * 每次发声现读一次（不缓存）：滑块一拖就生效，不用重装 SoundPool。
     */
    fun volume(): Float =
        runCatching { ThemeManager.prefs.enhanceSfxVolume.getValue() / 100f }
            .getOrDefault(1f)
            .coerceIn(0.05f, 2f)

    /**
     * 有没有声源在手上（决定要不要压制系统按键音）。
     *
     * 声效档开着就算（主题 sfx 或内置 000；内置的四个 wav 在 preload 后就在手上），
     * 声效档没开时音乐键盘插件也可能是声源。
     */
    fun active(): Boolean {
        if (sfxOn() && (EnhanceSfxBridge.hasSfx() || BuiltinSfx.prepared())) return true
        return KeySoundPlayer.enabled()
    }

    /**
     * 有字符的键：主题声效 / 内置 000（同级，同一开关）→ 音乐键盘插件。
     *
     * @return true = 已经响了（调用方不要再播别的）
     */
    fun playChar(ch: String, context: android.content.Context?): Boolean {
        if (sfxOn()) {
            if (EnhanceSfxBridge.play("click")) return true
            if (BuiltinSfx.play("click")) return true
        }
        return KeySoundBridge.playFor(ch, context)
    }

    /**
     * 无字符的功能键：退格 = delete，其余 = hold。
     * 同一档位顺序，只是走「动作名」而不是字符。
     */
    fun playFunction(sfxAction: String, context: android.content.Context?): Boolean {
        if (sfxOn()) {
            if (EnhanceSfxBridge.play(sfxAction)) return true
            if (BuiltinSfx.play(sfxAction)) return true
        }
        return KeySoundBridge.playRandom(context)
    }

    /** 应用退出时释放 */
    fun release() {
        runCatching { BuiltinSfx.release() }.onFailure { Timber.w(it, "key-sfx: release failed") }
    }
}