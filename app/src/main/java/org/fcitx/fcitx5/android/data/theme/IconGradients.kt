/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 家族渐变图标上色（对齐资源包 `icons/icon-gradients.json`）。
 *
 * 主题 advanced.iconStyle 是家族名（qinghua / flame / gold / ice / sakura / jade / nebula）时，
 * 单色矢量图标不再是纯色 tint，而是「同色阶线性渐变（左下→右上）+ 柔光」，与键帽/背景/特效同源。
 * 做法：把矢量图标栅格化成小位图，再用 SRC_IN 把渐变矩形叠上去，缓存结果复用。
 */
object IconGradients {

    private class GradientStops(val positions: FloatArray, val colors: IntArray)

    private fun hex(s: String): Int = android.graphics.Color.parseColor(s)

    /** 家族列表（给混搭器等 UI 用）。 */
    val FAMILIES: List<String> = listOf(
        "qinghua", "flame", "gold", "ice", "sakura", "jade", "nebula",
        "tianyi",
        "miku",
        "ram",
        "keqing",
        "raiden",
        "doro",
        "sponge",
        "dmg",
        "blueeyes",
        "frieren",
        "sherry",
        "jet",
        "doraemon",
        "rin",
        "galaxy",
        "yanlingji",
        "claude",
        "gpt",
        "ds",
        "rem",
        "muse",
    )
    private val GRADIENTS: Map<String, GradientStops> = mapOf(
        "qinghua" to GradientStops(
            floatArrayOf(0f, 0.45f, 0.78f, 1f),
            intArrayOf(hex("#123468"), hex("#1E56A8"), hex("#2F6BB8"), hex("#5B8CC9"))
        ),
        "flame" to GradientStops(
            floatArrayOf(0f, 0.38f, 0.68f, 0.88f, 1f),
            intArrayOf(hex("#C2260F"), hex("#E83A17"), hex("#FF7A1A"), hex("#F5B83D"), hex("#FFE9B8"))
        ),
        "gold" to GradientStops(
            floatArrayOf(0f, 0.45f, 0.75f, 1f),
            intArrayOf(hex("#7A4E0E"), hex("#B07E24"), hex("#D9A83C"), hex("#F0CD7E"))
        ),
        "ice" to GradientStops(
            floatArrayOf(0f, 0.45f, 0.78f, 1f),
            intArrayOf(hex("#2E7FB8"), hex("#57B6E6"), hex("#A5E0F7"), hex("#E3F6FF"))
        ),
        "sakura" to GradientStops(
            floatArrayOf(0f, 0.45f, 0.78f, 1f),
            intArrayOf(hex("#A83E68"), hex("#D96B96"), hex("#F2A0BC"), hex("#FFC9DA"))
        ),
        "jade" to GradientStops(
            floatArrayOf(0f, 0.45f, 0.78f, 1f),
            intArrayOf(hex("#0F4527"), hex("#22734C"), hex("#3E9C6E"), hex("#79C79E"))
        ),
        "nebula" to GradientStops(
            floatArrayOf(0f, 0.45f, 0.78f, 1f),
            intArrayOf(hex("#5B3BC4"), hex("#8A63E8"), hex("#BE9FF7"), hex("#E9E2FF"))
        ),
        "tianyi" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#0E5A7A"), hex("#1B8AB8"), hex("#4FC3E8"), hex("#A8E6F5"))),
                "miku" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#0A5A4E"), hex("#12857A"), hex("#39C5BB"), hex("#8FE3DA"))),
                "ram" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#7A2440"), hex("#C44E74"), hex("#E87FA5"), hex("#F6B8CD"))),
                "keqing" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#3E2178"), hex("#7A4FD0"), hex("#A87FE8"), hex("#D9C6FF"))),
                "raiden" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#8A63E8"), hex("#A87FE8"), hex("#C4A8FF"), hex("#EDE4FF"))),
                "doro" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#A83A5E"), hex("#E87FA5"), hex("#F2A7C3"), hex("#FFD3E2"))),
                "sponge" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#0E5A7A"), hex("#1B8AB8"), hex("#4FC3E8"), hex("#A8E6F5"))),
                "dmg" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#5B8CC9"), hex("#7EA8E8"), hex("#F2A7C3"), hex("#FFD3E2"))),
                "blueeyes" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#16386B"), hex("#2A63B8"), hex("#5B8CC9"), hex("#A9CBE8"))),
                "frieren" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#2E5A28"), hex("#5E8A52"), hex("#8FBC8F"), hex("#C4E2B8"))),
                "sherry" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#2E6BD8"), hex("#5B9BD8"), hex("#9CC8F2"), hex("#E3F0FC"))),
                "jet" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#5FD4E8"), hex("#7EDFF2"), hex("#A9E8F5"), hex("#E8FAFF"))),
                "doraemon" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#0E5A8A"), hex("#1B8AB8"), hex("#4AB3E8"), hex("#A8DFF7"))),
                "rin" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#D95F5F"), hex("#E87F7F"), hex("#F2B8A8"), hex("#FFE8E0"))),
                "galaxy" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#8A63E8"), hex("#A87FE8"), hex("#C4A8FF"), hex("#EDE4FF"))),
                "yanlingji" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#D94E2E"), hex("#E87A4E"), hex("#F2997A"), hex("#FFE0CC"))),
                "claude" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#8A3E22"), hex("#C25E3A"), hex("#D97757"), hex("#E8A07E"))),
                "gpt" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#07402F"), hex("#0B8A68"), hex("#10A37F"), hex("#3ECF9E"))),
                "ds" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#1D4ED8"), hex("#4D6BFE"), hex("#38BDF8"), hex("#7DD3FC"))),
                "rem" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#245E96"), hex("#4A90D9"), hex("#7FB6E8"), hex("#A8D0F2"))),
                "muse" to GradientStops(floatArrayOf(0f, 0.45f, 0.78f, 1f), intArrayOf(hex("#6A47C8"), hex("#8A5FE8"), hex("#5FE8D9"), hex("#F2B8A7"))),
    )

    /** 该 iconStyle 是否有家族渐变色阶（否则走纯色 tint）。 */
    fun hasGradient(style: String?): Boolean = style != null && GRADIENTS.containsKey(style)

    /** 家族渐变的中段色（icon-gradients.json 的 mid），文字类标签用它染色。 */
    fun midColor(style: String?): Int? = when (style) {
        "qinghua" -> hex("#1E56A8")
        "flame" -> hex("#FF7A1A")
        "gold" -> hex("#B07E24")
        "ice" -> hex("#57B6E6")
        "sakura" -> hex("#D96B96")
        "jade" -> hex("#22734C")
        "nebula" -> hex("#8A63E8")
        "tianyi" -> hex("#1B8AB8")
        "miku" -> hex("#12857A")
        "ram" -> hex("#C44E74")
        "keqing" -> hex("#7A4FD0")
        "raiden" -> hex("#A87FE8")
        "doro" -> hex("#E87FA5")
        "sponge" -> hex("#1B8AB8")
        "dmg" -> hex("#7EA8E8")
        "blueeyes" -> hex("#2A63B8")
        "frieren" -> hex("#5E8A52")
        "sherry" -> hex("#5B9BD8")
        "jet" -> hex("#7EDFF2")
        "doraemon" -> hex("#1B8AB8")
        "rin" -> hex("#E87F7F")
        "galaxy" -> hex("#A87FE8")
        "yanlingji" -> hex("#E87A4E")
        "claude" -> hex("#C25E3A")
        "gpt" -> hex("#0B8A68")
        "ds" -> hex("#4D6BFE")
        "rem" -> hex("#4A90D9")
        "muse" -> hex("#8A5FE8")
        else -> null
    }

    private val cache = ConcurrentHashMap<String, Bitmap?>()

    /**
     * 返回已按家族渐变上色的图标 Drawable；取不到矢量图返回 null（调用方回退纯 tint）。
     * @param sizePx 目标边长（px），图标会按这个尺寸栅格化。
     */
    fun gradientDrawable(
        ctx: Context,
        @DrawableRes res: Int,
        style: String,
        sizePx: Int,
    ): Drawable? {
        val stops = GRADIENTS[style] ?: return null
        val size = sizePx.coerceAtLeast(8)
        val key = "v:$res:${style}:$size"
        val bmp = cache.getOrPut(key) {
            val src = ContextCompat.getDrawable(ctx, res) ?: return@getOrPut null
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            // 先把矢量图标画到位图上（按正方形等比居中）
            val iw = if (src.intrinsicWidth > 0) src.intrinsicWidth else size
            val ih = if (src.intrinsicHeight > 0) src.intrinsicHeight else size
            val scale = min(size.toFloat() / iw, size.toFloat() / ih)
            val dw = max(1, (iw * scale).roundToInt())
            val dh = max(1, (ih * scale).roundToInt())
            val left = ((size - dw) / 2f).roundToInt()
            val top = ((size - dh) / 2f).roundToInt()
            src.setBounds(left, top, left + dw, top + dh)
            src.draw(canvas)
            // 再用 SRC_IN 把渐变铺进去（只染已有像素）
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = LinearGradient(
                0f, size.toFloat(), size.toFloat(), 0f,
                stops.colors, stops.positions, Shader.TileMode.CLAMP
            )
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            canvas.drawRect(Rect(0, 0, size, size), paint)
            out
        } ?: return null
        return BitmapDrawable(ctx.resources, bmp)
    }
}
