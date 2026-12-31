/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import org.fcitx.fcitx5.android.utils.appContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 色彩管理：按背景亮度统一决定「文字色 / 表面色」，保证文字看得清。
 *
 * 三件事：
 * 1. 背景亮度：背景素材（混搭）或背景图 × 亮度，缩 16×16 采样，缓存。
 * 2. 文字跟随背景：浅底深字、深底白字（用户显式 textColor 优先）。
 * 3. 表面提亮/压暗（文字区）：候选栏、预编辑、弹窗、键盘底、强调键，都按
 *    「表面实际显示色 = 表面色叠在背景上」算对比度；不够就调表面不透明度/明度，
 *    再给对方补最合适的字色，目标 WCAG 4.5:1（次要文字 3:1）。
 */
object ThemeAutoColor {

    private val lumCache = ConcurrentHashMap<String, Float>()
    private val colorCache = ConcurrentHashMap<String, Int>()

    // ── 基础色彩数学 ──────────────────────────────────────────

    private fun channel(c: Int): Float {
        val v = c / 255f
        return if (v <= 0.03928f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }

    /** 相对亮度（WCAG，0..1） */
    fun relativeLuminance(color: Int): Float =
        0.2126f * channel(Color.red(color)) +
            0.7152f * channel(Color.green(color)) +
            0.0722f * channel(Color.blue(color))

    /** 感知亮度（0..1，用于选深浅） */
    fun perceivedLuminance(color: Int): Float =
        (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f

    fun contrastRatio(a: Int, b: Int): Float {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return if (la > lb) (la + 0.05f) / (lb + 0.05f) else (lb + 0.05f) / (la + 0.05f)
    }

    /** fg 以自身 alpha 叠到不透明 bg 上 */
    fun composite(fg: Int, bg: Int): Int {
        val a = Color.alpha(fg)
        if (a == 255) return fg or 0xFF000000.toInt()
        if (a == 0) return bg or 0xFF000000.toInt()
        val af = a / 255f
        val r = (Color.red(fg) * af + Color.red(bg) * (1 - af)).roundToInt()
        val g = (Color.green(fg) * af + Color.green(bg) * (1 - af)).roundToInt()
        val b = (Color.blue(fg) * af + Color.blue(bg) * (1 - af)).roundToInt()
        return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    }

    fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    private fun scale(color: Int, factor: Float): Int = Color.rgb(
        (Color.red(color) * factor).roundToInt().coerceIn(0, 255),
        (Color.green(color) * factor).roundToInt().coerceIn(0, 255),
        (Color.blue(color) * factor).roundToInt().coerceIn(0, 255),
    )

    /** 浅色背景用深字，深色背景用白字。阈值 0.55。 */
    fun pickTextColor(bgLuminance: Float): Int =
        if (bgLuminance > 0.55f) 0xFF1A1A1C.toInt() else 0xFFFFFFFF.toInt()

    /** 在白/深字里挑对比度更高的那个。 */
    fun bestTextColor(bg: Int): Int {
        val w = contrastRatio(0xFFFFFFFF.toInt(), bg)
        val d = contrastRatio(0xFF1A1A1C.toInt(), bg)
        return if (w >= d) 0xFFFFFFFF.toInt() else 0xFF1A1A1C.toInt()
    }

    /**
     * 让 [surface]（可能带 alpha）和 [text] 在 [backing]（背景平均色）上达到 [minRatio]。
     * 返回 (调整后的 surface, 需要的 text)。先换字色，不够再调表面：
     * 表面偏暗 → 压暗更暗；偏亮 → 提亮更亮；alpha 太低 → 提高不透明度。
     */
    fun ensureContrast(surface: Int, text: Int, backing: Int, minRatio: Float = 4.5f): Pair<Int, Int> {
        val opaqueBacking = backing or 0xFF000000.toInt()
        var s = surface
        var t = text
        var eff = composite(s, opaqueBacking)
        if (contrastRatio(t, eff) < minRatio) {
            // 当前字色不行 → 换成黑/白里较好的
            val better = bestTextColor(eff)
            if (contrastRatio(better, eff) > contrastRatio(t, eff)) t = better
        }
        if (contrastRatio(t, eff) >= minRatio) return s to t

        // 表面带 alpha：提高不透明度（最多到 255）
        val baseAlpha = Color.alpha(s).coerceAtLeast(1)
        if (baseAlpha < 255) {
            val rgb = s and 0x00FFFFFF
            var lo = baseAlpha
            var hi = 255
            var found = 255
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                val cand = rgb or (mid shl 24)
                val ce = composite(cand, opaqueBacking)
                val cr = max(contrastRatio(0xFFFFFFFF.toInt(), ce), contrastRatio(0xFF1A1A1C.toInt(), ce))
                if (cr >= minRatio) {
                    found = mid
                    hi = mid - 1
                } else lo = mid + 1
            }
            s = rgb or (found shl 24)
            eff = composite(s, opaqueBacking)
            t = bestTextColor(eff)
            if (contrastRatio(t, eff) >= minRatio) return s to t
        }

        // 还不达标：调整表面明度（往深字方向压暗 / 往白字方向提亮）
        val lightText = relativeLuminance(0xFFFFFFFF.toInt()) > relativeLuminance(t)
        val target = if (lightText) {
            // 需要暗表面：找出相对亮度上限
            val lim = (relativeLuminance(t) + 0.05f) / minRatio - 0.05f
            val cur = relativeLuminance(eff)
            if (cur <= lim) eff
            else darkenTo(eff, lim.coerceAtLeast(0f))
        } else {
            val need = (relativeLuminance(t) + 0.05f) * minRatio - 0.05f
            val cur = relativeLuminance(eff)
            if (cur >= need) eff
            else lightenTo(eff, need.coerceAtMost(1f))
        }
        // 表面最终用不透明版本（保留原色相，只改明暗）
        s = target or 0xFF000000.toInt()
        return s to t
    }

    private fun darkenTo(color: Int, maxLum: Float): Int {
        var f = 1f
        var c = color
        repeat(12) {
            if (relativeLuminance(c) <= maxLum) return c
            f *= 0.85f
            c = scale(color, f)
        }
        return if (relativeLuminance(c) <= maxLum) c else 0xFF000000.toInt()
    }

    private fun lightenTo(color: Int, minLum: Float): Int {
        var t = 0f
        var c = color
        repeat(12) {
            if (relativeLuminance(c) >= minLum) return c
            t += 0.1f
            c = Color.rgb(
                (Color.red(color) + (255 - Color.red(color)) * t).roundToInt().coerceIn(0, 255),
                (Color.green(color) + (255 - Color.green(color)) * t).roundToInt().coerceIn(0, 255),
                (Color.blue(color) + (255 - Color.blue(color)) * t).roundToInt().coerceIn(0, 255),
            )
        }
        return if (relativeLuminance(c) >= minLum) c else 0xFFFFFFFF.toInt()
    }

    // ── 背景采样 ──────────────────────────────────────────────

    private fun averageColorOfBitmap(bmp: Bitmap): Int {
        val small = Bitmap.createScaledBitmap(bmp, 16, 16, false)
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0
        for (y in 0 until small.height) {
            for (x in 0 until small.width) {
                val c = small.getPixel(x, y)
                r += Color.red(c)
                g += Color.green(c)
                b += Color.blue(c)
                n++
            }
        }
        if (small != bmp) small.recycle()
        if (n == 0) return 0xFF808080.toInt()
        return Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }

    private fun darken(avg: Int, percent: Int): Int =
        scale(avg, (percent.coerceIn(0, 100) / 100f))

    private fun fileAverage(path: String, brightness: Int): Int? {
        val f = File(path)
        if (!f.isFile) return null
        val key = "c:${f.path}:${f.length()}:${f.lastModified()}:$brightness"
        colorCache[key]?.let { return it }
        val bmp = runCatching { BitmapFactory.decodeFile(path) }.getOrNull() ?: return null
        val avg = averageColorOfBitmap(bmp)
        bmp.recycle()
        val out = darken(avg, brightness)
        colorCache[key] = out
        return out
    }

    private fun assetAverage(name: String, brightness: Int): Int? {
        // 混搭器可把 backgroundAsset 设成别的主题的背景图绝对路径，不是 assets 里的文件名
        if (name.startsWith("/")) return fileAverage(name, brightness)
        val key = "c:asset:$name:$brightness"
        colorCache[key]?.let { return it }
        val bmp = runCatching {
            appContext.assets.open("theme_backgrounds/$name").use { BitmapFactory.decodeStream(it) }
        }.getOrNull() ?: return null
        val avg = averageColorOfBitmap(bmp)
        bmp.recycle()
        val out = darken(avg, brightness)
        colorCache[key] = out
        return out
    }

    /** 主题背景的平均色（不透明 ARGB）。优先混搭背景素材 → 背景图 → 纯色底色。 */
    fun backgroundAverageColor(theme: Theme.Custom): Int {
        val adv = theme.advanced
        val brightness = adv?.backgroundBrightness ?: theme.backgroundImage?.brightness ?: 70
        adv?.backgroundAsset?.let { asset ->
            assetAverage(asset, brightness)?.let { return it }
        }
        theme.backgroundImage?.let { bg ->
            fileAverage(bg.croppedFilePath, brightness)?.let { return it }
        }
        val c = theme.keyboardColor.takeIf { Color.alpha(it) > 16 } ?: theme.backgroundColor
        return c or 0xFF000000.toInt()
    }

    /** 主题当前的背景亮度（0..1，感知亮度）。 */
    fun backgroundLuminance(theme: Theme.Custom): Float {
        val avg = backgroundAverageColor(theme)
        val key = "lum:${avg}:${theme.name}"
        lumCache[key]?.let { return it }
        val l = perceivedLuminance(avg)
        lumCache[key] = l
        return l
    }

    // ── 自动字色 ──────────────────────────────────────────────

    fun autoTextColor(theme: Theme.Custom): Int? {
        val adv = theme.advanced ?: return null
        if (!adv.followBackgroundColor) return null
        return pickTextColor(backgroundLuminance(theme))
    }

    fun autoAccentTextColor(theme: Theme.Custom): Int? {
        val adv = theme.advanced ?: return null
        if (!adv.followBackgroundColor) return null
        return bestTextColor(theme.accentKeyBackgroundColor or 0xFF000000.toInt())
    }

    // ── 渲染前统一解析 ──────────────────────────────────────────

    private var lastKey: String = ""
    private var lastValue: Theme = Theme.Custom(
        name = "", isDark = false, backgroundImage = null,
        backgroundColor = 0, barColor = 0, keyboardColor = 0,
        keyBackgroundColor = 0, keyTextColor = 0,
        candidateTextColor = 0, candidateLabelColor = 0, candidateCommentColor = 0,
        altKeyBackgroundColor = 0, altKeyTextColor = 0,
        accentKeyBackgroundColor = 0, accentKeyTextColor = 0,
        keyPressHighlightColor = 0, keyShadowColor = 0,
        popupBackgroundColor = 0, popupTextColor = 0,
        spaceBarColor = 0, dividerColor = 0, clipboardEntryColor = 0,
        genericActiveBackgroundColor = 0, genericActiveForegroundColor = 0,
    )

    /**
     * 色彩管理入口：
     * 1. 「文字跟随背景」开启且未显式指定 textColor 时，按背景亮度补 keyText/候选/弹窗字色。
     * 2. 对「文字区表面」逐个做对比度检查（候选栏 / 预编辑 / 键盘底 / 弹窗 / 强调键 / 状态区），
     *    不够 4.5:1 就调表面不透明度或明暗，并换成能看清的字色。
     */
    fun resolveForDisplay(theme: Theme): Theme {
        if (theme !is Theme.Custom) return theme
        val key = theme.hashCode().toString() + "/" + theme.backgroundAverageKey()
        if (key == lastKey) return lastValue

        val result = optimize(theme)
        lastKey = key
        lastValue = result
        return result
    }

    private fun Theme.Custom.backgroundAverageKey(): String {
        val adv = advanced
        return "${adv?.backgroundBrightness}:${adv?.backgroundAsset}:${backgroundImage?.croppedFilePath}:${backgroundImage?.brightness}"
    }

    /**
     * 只修「文字色」，绝不动主题写好的任何表面色（barColor / backgroundColor /
     * keyBackgroundColor / altKeyBackgroundColor / popupBackgroundColor /
     * accentKeyBackgroundColor / keyboardColor）。
     *
     * 主题显式指定了 textColor（主题级或任一 hierarchy 节点）时整个函数原样返回——
     * 用户/主题写的颜色就是最终结果，色彩管理不插手。
     */
    private fun optimize(theme: Theme.Custom): Theme.Custom {
        val adv = theme.advanced
        // 没有 advanced 块的主题（老主题 / 纯色主题）：完全没有「跟随背景」的语义，不动
        if (adv == null) return theme
        if (!adv.followBackgroundColor) return theme
        val explicit = adv.textColor != null ||
            adv.hierarchy.values.any { it.textColor != null }
        if (explicit) return theme

        val avg = backgroundAverageColor(theme)

        // ① 文字跟随背景：按背景平均色选深/白字（这是原来就有的行为）
        val auto = pickTextColor(perceivedLuminance(avg))
        var t = theme.copy(
            keyTextColor = auto,
            altKeyTextColor = auto,
            candidateTextColor = auto,
            candidateLabelColor = auto,
            candidateCommentColor = withAlpha(auto, 0xB0),
            popupTextColor = auto,
            accentKeyTextColor = bestTextColor(theme.accentKeyBackgroundColor or 0xFF000000.toInt()),
        )

        // ② 每个文字区再核对一次：表面色（主题指定的）不动，只把看不清的字换掉
        val barEff = composite(t.barColor, avg)
        val candFg = fixText(barEff, t.candidateTextColor, 4.5f)
        val labelFg = fixText(barEff, t.candidateLabelColor, 4.0f)
        val commentFg = fixText(barEff, t.candidateCommentColor, 3.2f)
        t = t.copy(
            candidateTextColor = candFg,
            candidateLabelColor = labelFg,
            candidateCommentColor = commentFg,
        )

        // 预编辑 / 候选窗口：backgroundColor 是表面
        val winEff = composite(t.backgroundColor, avg)
        t = t.copy(keyTextColor = fixText(winEff, t.keyTextColor, 4.5f))

        // 键面：keyBackgroundColor 叠在 keyboardColor（叠在背景）上
        val keyboardEff = composite(t.keyboardColor, avg)
        val keyEff = composite(t.keyBackgroundColor, keyboardEff)
        val altEff = composite(t.altKeyBackgroundColor, keyboardEff)
        t = t.copy(
            keyTextColor = fixText(keyEff, t.keyTextColor, 4.5f),
            altKeyTextColor = fixText(altEff, t.altKeyTextColor, 4.0f),
        )

        // 弹窗
        val popupEff = composite(t.popupBackgroundColor, avg)
        t = t.copy(popupTextColor = fixText(popupEff, t.popupTextColor, 4.5f))

        // 强调键
        val accentEff = t.accentKeyBackgroundColor or 0xFF000000.toInt()
        t = t.copy(accentKeyTextColor = fixText(accentEff, t.accentKeyTextColor, 4.5f))

        // 状态区激活态字色（底色是 accentKeyBackgroundColor 同源的 genericActive*）
        val activeEff = t.genericActiveBackgroundColor or 0xFF000000.toInt()
        t = t.copy(genericActiveForegroundColor = fixText(activeEff, t.genericActiveForegroundColor, 4.5f))

        return t
    }

    /** 字看不清才换黑白；看得清就原样返回（不动表面色）。 */
    private fun fixText(surface: Int, text: Int, minRatio: Float): Int =
        if (contrastRatio(text, surface) >= minRatio) text else bestTextColor(surface)
}
