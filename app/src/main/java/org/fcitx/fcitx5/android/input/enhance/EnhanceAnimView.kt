/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View

/**
 * `anim` 件的渲染层：铺满键盘的一层 View，只画一个循环动画，**不响应触摸**。
 *
 * ## 与 [EnhancePetView] 的区别
 *
 * 桌宠那层要命中测试（点=戳、上划=摸头）、要画气泡、要跑状态机。
 * `anim` 只是「主题自带的一个会动的装饰」：一直循环播 manifest 的默认动作，
 * 触摸一律穿透到按键（onTouchEvent 直接返回 false，连 super 都不用调）。
 *
 * ## 位置
 *
 * 锚在**底部中央**（浮在键盘下方留白带上），尺寸 = 帧patch × 基准密度 × cfg.scale，
 * 与桌宠同一套缩放系数，主题作者写一次倍率两处一致。
 *
 * ## 状态
 *
 * 播放帧序号不是状态（每次重来无所谓），但「播哪个动画」在 [EnhanceAnimLayer]——
 * 与 View 生命周期解耦，`play()` 换动画时这里跟着切。
 */
class EnhanceAnimView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    private var atlas: EnhanceAtlasSource? = null
    private var atlasPath: String? = null

    private var player: EnhanceFrames.Player? = null
    private var playerManifest: EnhanceFrames.Manifest? = null

    private var lastFrameAt = 0L
    private var running = false

    private val bmpPaint = Paint().apply {
        isFilterBitmap = false   // 像素风：关平滑（nearest）
        isAntiAlias = false
    }

    private val onChange = EnhanceAnimLayer.OnAnimChangeListener { postInvalidateOnAnimation() }

    init {
        isClickable = false
        isFocusable = false
        // 触摸全部穿透：装饰层绝不能吃掉按键的点击
        isEnabled = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        EnhanceAnimLayer.addListener(onChange)
        startLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        EnhanceAnimLayer.removeListener(onChange)
        super.onDetachedFromWindow()
    }

    /** 主题换了 / 开关拨了 → 重新按 [EnhanceAnimLayer] 的配置取图集与播放器 */
    fun reload() {
        val cfg = EnhanceAnimLayer.config()
        if (cfg == null) {
            atlas?.recycle()
            atlas = null
            atlasPath = null
            player = null
            playerManifest = null
            invalidate()
            return
        }
        loadAtlas(cfg.atlasPath)
    }

    private fun loadAtlas(path: String) {
        if (path == atlasPath && atlas != null) return
        atlasPath = path
        atlas?.recycle()
        val src = EnhanceAtlasSource(path)
        src.onReady = { postInvalidateOnAnimation() }
        atlas = src
        player = null
        playerManifest = null
        invalidate()
    }

    private fun ensurePlayer(): EnhanceFrames.Player? {
        val cfg = EnhanceAnimLayer.config() ?: return null
        val m = cfg.manifest
        val p = player
        if (p != null && playerManifest === m) {
            // 循环开关是设置项，可能中途被拨动——每次拿播放器都同步一次覆盖值。
            p.loopOverride = cfg.loop
            p.loopFadeMs = LOOP_FADE_MS
            return p
        }
        val fresh = EnhanceFrames.Player(m)
        // 「循环」听用户设置，不听主题包里的 animations.<名>.loop（默认不循环）
        fresh.loopOverride = cfg.loop
        // 首尾过渡：循环回第 0 帧时在末帧上淡入首帧，不硬切
        fresh.loopFadeMs = LOOP_FADE_MS
        player = fresh
        playerManifest = m
        val want = EnhanceAnimLayer.animName
        if (want.isNotEmpty()) fresh.play(want)
        return fresh
    }

    // ── 循环 ──

    private fun startLoop() {
        if (running) return
        running = true
        lastFrameAt = System.currentTimeMillis()
        postOnAnimation(frameTick)
    }

    private fun stopLoop() {
        running = false
        removeCallbacks(frameTick)
    }

    private val frameTick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = System.currentTimeMillis()
            val dt = (now - lastFrameAt).coerceIn(0L, 120L)
            lastFrameAt = now
            if (EnhanceAnimLayer.isActive()) {
                ensurePlayer()?.tick(dt.toFloat())
                invalidate()
            }
            postOnAnimation(this)
        }
    }

    // ── 绘制 ──

    override fun onDraw(canvas: Canvas) {
        val cfg = EnhanceAnimLayer.config() ?: return
        val source = atlas ?: return
        val pl = ensurePlayer() ?: return
        val want = EnhanceAnimLayer.animName
        if (want.isNotEmpty() && pl.animName != want) pl.play(want)
        val frame = pl.frame() ?: return
        if (frame.w <= 0 || frame.h <= 0) return

        // 与桌宠同一套缩放：图集一像素 → 屏幕几像素
        val base = (density * 2f).coerceAtLeast(1f)
        var scale = base * cfg.scale.coerceIn(0.5f, 4f)
        var drawW = (frame.w * scale).toInt()
        var drawH = (frame.h * scale).toInt()
        // 【尺寸约束·pet-lab 同款】同 EnhancePetView：绘制尺寸必须完整落在
        // 屏幕内（帧大能缩进来，帧小放大也不许超屏），防 Canvas 位图过大闪退。
        if (drawW > width || drawH > height) {
            val shrink = minOf(width.toFloat() / drawW, height.toFloat() / drawH)
            drawW = (drawW * shrink).toInt()
            drawH = (drawH * shrink).toInt()
            scale *= shrink
        }

        // 锚点：底部中央
        val left = (width - drawW) / 2
        val top = (height - drawH - 4f * density).toInt()

        // 主题可指定插值方式：nearest（像素风，默认）关平滑，其余开平滑
        bmpPaint.isFilterBitmap = cfg.interpolate != "nearest"

        // ── 首尾过渡 ──
        // 循环回第 0 帧时不能硬切（末帧→首帧姿态差一截，直切抖一下）。
        // 做法：先在下面按全不透明画**末帧**，再把当前帧（第 0 帧）按 loopBlend
        // 当 alpha 叠上去 —— 0 → 1 就是"末帧渐渐淡出、首帧渐渐显现"。
        // 过渡期外 loopBlend = 1，就是普普通通的一次不透明绘制（无额外开销）。
        val fadeOut = pl.fadeOutFrame()
        if (fadeOut != null && fadeOut.w > 0 && fadeOut.h > 0) {
            // 过渡帧也用钳制后的 scale，不会画出超出屏幕的位图
            val fw = (fadeOut.w * scale).toInt()
            val fh = (fadeOut.h * scale).toInt()
            val fl = (width - fw) / 2
            val ft = (height - fh - 4f * density).toInt()
            val fPiece = source.frame(fadeOut)
            if (fPiece != null) {
                bmpPaint.alpha = 255
                canvas.drawBitmap(
                    fPiece.bitmap,
                    fPiece.src,
                    Rect(fl, ft, fl + fw, ft + fh),
                    bmpPaint,
                )
            }
        }
        bmpPaint.alpha = (pl.loopBlend.coerceIn(0f, 1f) * 255).toInt().coerceIn(0, 255)
        val piece = source.frame(frame) ?: return
        val dst = Rect(left, top, left + drawW, top + drawH)
        canvas.drawBitmap(piece.bitmap, piece.src, dst, bmpPaint)
        bmpPaint.alpha = 255
    }

    /** 装饰层不消费触摸：直接放行给按键 */
    override fun onTouchEvent(event: android.view.MotionEvent): Boolean = false

    private companion object {
        /** 循环回第 0 帧时的首尾过渡时长（毫秒）——末帧淡出/首帧淡入 */
        const val LOOP_FADE_MS = 220f
    }
}
