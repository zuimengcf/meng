/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import org.fcitx.fcitx5.android.utils.isDarkMode
import org.fcitx.fcitx5.android.utils.appContext
import java.util.Calendar

/**
 * 一个主题的多套搭配（键帽 / 背景 / 特效 / 强调色），支持按日夜、时段、轮换自动切换。
 *
 * 规则：
 * - 变体只是「部分覆盖」，没写的字段沿用主题本身。
 * - 触发条件 [ThemeVariant.trigger]：
 *   - "any"：任意时候都有效（兜底）
 *   - "light" / "dark"：系统亮/暗
 *   - "hour:6-12"：当前小时在 [6,12) 内（支持跨午夜 "22-6"）
 * - [ThemeAdvanced.autoSwitch]：
 *   - "off"：不用变体（除非主题自己把变体写成了默认？off 时取第一个 trigger=any 的）
 *   - "dayNight"：按系统亮暗挑（light/dark），没有则回落 any
 *   - "hour"：按小时时段挑，没有则回落 any
 *   - "rotate"：每 30 分钟轮换一套
 */
object ThemeVariants {

    /** 当前时间（小时、分钟）；测试可注入 */
    internal var nowProvider: () -> Pair<Int, Int> = {
        val c = Calendar.getInstance()
        c.get(Calendar.HOUR_OF_DAY) to c.get(Calendar.MINUTE)
    }

    private fun isDarkNow(): Boolean = runCatching {
        appContext.resources.configuration.isDarkMode()
    }.getOrDefault(false)

    /** 解析 "hour:6-12" / "hour:22-6" → 是否命中当前小时 */
    private fun hourMatches(trigger: String, hour: Int): Boolean {
        val body = trigger.removePrefix("hour:").trim()
        val parts = body.split("-")
        if (parts.size != 2) return false
        val a = parts[0].trim().toIntOrNull() ?: return false
        val b = parts[1].trim().toIntOrNull() ?: return false
        return if (a <= b) hour in a until b else (hour >= a || hour < b)
    }

    /** 按 [ThemeAdvanced.autoSwitch] 选出当前生效的变体；没有返回 null。 */
    fun pick(adv: ThemeAdvanced): ThemeVariant? {
        val list = adv.variants
        if (list.isEmpty()) return null
        val (hour, minute) = nowProvider()
        val dark = isDarkNow()
        val chosen: ThemeVariant? = when (adv.autoSwitch) {
            "dayNight" -> list.firstOrNull { it.trigger == "dark" && dark }
                ?: list.firstOrNull { it.trigger == "light" && !dark }
            "hour" -> list.firstOrNull { it.trigger.startsWith("hour:") && hourMatches(it.trigger, hour) }
            "rotate" -> {
                val slot = (hour * 60 + minute) / 30
                list[slot % list.size]
            }
            else -> null
        }
        return chosen ?: list.firstOrNull { it.trigger == "any" } ?: list.first()
    }

    /** 把变体覆盖到主题上（键帽 / 背景 / 特效 / 强调色 / 文字色）。 */
    fun apply(theme: Theme.Custom, variant: ThemeVariant?): Theme.Custom {
        if (variant == null) return theme
        val adv = theme.advanced ?: ThemeAdvanced.EMPTY
        val newAdv = adv.copy(
            keycapImage = variant.keycapImage ?: adv.keycapImage,
            keycapOpacity = variant.keycapOpacity ?: adv.keycapOpacity,
            backgroundAsset = when (variant.backgroundAsset) {
                null -> adv.backgroundAsset
                "" -> null
                else -> variant.backgroundAsset
            },
            backgroundBrightness = variant.backgroundBrightness ?: adv.backgroundBrightness,
            pressedGlow = variant.pressedGlow ?: adv.pressedGlow,
            glowColor = variant.glowColor ?: adv.glowColor,
            faceColor = variant.faceColor ?: adv.faceColor,
            textColor = variant.textColor ?: adv.textColor,
            altTextColor = variant.altTextColor ?: adv.altTextColor,
        )
        var out = theme.copy(advanced = newAdv)
        variant.accentKeyBackgroundColor?.let { c ->
            out = out.copy(accentKeyBackgroundColor = c)
        }
        return out
    }

    /** 用于「主题是否变化」判断的签名。 */
    fun signature(variant: ThemeVariant?): String = variant?.let {
        "${it.name}|${it.keycapImage}|${it.backgroundAsset}|${it.pressedGlow}|${it.accentKeyBackgroundColor}"
    } ?: ""
}