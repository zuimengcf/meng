/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.animation.DecelerateInterpolator

/**
 * 按下/长按的「发光」效果（高级主题用）。
 *
 * 不是把整颗键涂亮，而是画一圈沿键边缘向内衰减的辉光：
 * - 紧贴边缘的核心亮线（接近白色）
 * - 向内 10 圈逐渐变淡的描边，叠出柔和光晕
 * - 一点点内部填充提亮
 * 按下时 100ms 淡入，松开 180ms 淡出；长按期间保持发光。
 */
class GlowDrawable(
    private val radius: Float,
    private val spread: Float,
    private val glowColor: Int = Color.WHITE,
    private val intensity: Float = 1f,
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rectF = RectF()
    private var strength = 0f
    private var animator: ValueAnimator? = null

    override fun isStateful(): Boolean = true

    override fun onStateChange(state: IntArray): Boolean {
        val pressed = state.any { it == android.R.attr.state_pressed }
        animateTo(if (pressed) 1f else 0f, if (pressed) 90L else 180L)
        return true
    }

    private fun animateTo(target: Float, duration: Long) {
        animator?.cancel()
        val from = strength
        if (from == target) return
        animator = ValueAnimator.ofFloat(from, target).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                strength = it.animatedValue as Float
                invalidateSelf()
            }
            start()
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    override fun draw(canvas: Canvas) {
        val s = strength
        if (s <= 0.01f) return
        val b = bounds
        if (b.isEmpty) return
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        val r = radius.coerceAtMost(minOf(w, h) / 2f)
        val steps = 10
        val stepW = spread / steps

        // ① 由外向内 10 圈描边，越靠边越亮 —— 叠成光晕
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stepW * 1.3f
        for (i in 0 until steps) {
            val inset = i * stepW + stepW * 0.5f
            rectF.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
            if (rectF.width() <= 0f || rectF.height() <= 0f) break
            val t = 1f - i.toFloat() / steps          // 1 = 最贴边
            val a = (255f * s * intensity * 0.30f * t * t).toInt()
            if (a <= 0) continue
            paint.color = withAlpha(glowColor, a)
            val rr = (r - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(rectF, rr, rr, paint)
        }

        // ② 贴边核心亮线（接近白）
        paint.strokeWidth = stepW * 1.1f
        paint.color = withAlpha(Color.WHITE, (255f * s * intensity * 0.85f).toInt().coerceAtMost(255))
        rectF.set(b.left + stepW * 0.35f, b.top + stepW * 0.35f, b.right - stepW * 0.35f, b.bottom - stepW * 0.35f)
        canvas.drawRoundRect(rectF, (r - stepW * 0.35f).coerceAtLeast(0f), (r - stepW * 0.35f).coerceAtLeast(0f), paint)

        // ③ 内部一点整体提亮（很淡）
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(glowColor, (255f * s * intensity * 0.10f).toInt())
        rectF.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        canvas.drawRoundRect(rectF, r, r, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}