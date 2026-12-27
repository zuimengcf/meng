/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import org.fcitx.fcitx5.android.data.theme.ThemeAdvanced
import org.fcitx.fcitx5.android.data.theme.ThemeEffectDef
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * 按键特效层。
 *
 * 数据全部来自主题包自带的 `advanced.effects.<家族名>`（[ThemeEffectDef]），
 * app 端不再内置任何家族配色 / 路径 / 形态映射表：
 *  - 按下（560–690ms 窗口，不随松手截断）：按 `pressShape` 走 13 种形态
 *    ripple / bubble / starburst / petal / ember / ink / frost / heart / note /
 *    bolt / swirl / slash / coin（与设计站按压特效逐项对齐）。
 *  - 长按（160ms 起）：光池扩散后常亮呼吸 + 扩散环 + `paths` 逐条描出
 *    （780ms，延迟 0/80/150/220/290/340/390ms）+ 粒子；
 *    `paths` 为空而有 `sheen` 的家族（gold / jade）改出光带。
 *  - 无定义（普通主题 / 未设计家族）：只出光池（色 = 强调色），不自造形态。
 *  - 系统「减少动态效果」时停用。
 */
class KeyEffectsView(ctx: Context, private val radius: Float) : View(ctx) {

    var pressEffect: String = "none"
    var longPressEffect: String = "none"
    /** 主题包自带的家族特效定义表（家族名 → 定义） */
    var defs: Map<String, ThemeEffectDef> = emptyMap()
    /** 强调色（无定义家族的光池兜底色） */
    var accentColor: Int = Color.WHITE
    /** 多形态主题的当前选择（null = 用 pressShape 里第一个）。 */
    var pressShapePick: String? = null
    /** 按下特效缩放倍率（主题可调；默认 0.82，与站点 .kb-press-fx 同口径） */
    var pressScale: Float = ThemeAdvanced.DEFAULT_FX_SCALE
    /** 长按特效缩放倍率（默认 0.86） */
    var longScale: Float = ThemeAdvanced.DEFAULT_FX_LONG_SCALE
    /** 特效速度倍率（1.0 原速；>1 更快）。实现了：时间轴 t 除以它 */
    var fxSpeed: Float = ThemeAdvanced.DEFAULT_FX_SPEED
    /** 每次按下摇的随机种子：同一次按下各帧构图一致，连按两次不同。 */
    private var pressSeed: Int = 0

    /** 特效层相对键帽每边的外扩像素：光池扩散到 1.75× 超出键帽，靠这个外扩区域展示。 */
    val fxPad: Float = 14f * resources.displayMetrics.density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()
    private val measure = PathMeasure()
    private val seg = Path()
    private var curCanvas: Canvas? = null

    private var pressStart = 0L
    private var pressActive = false
    private var longStart = 0L
    private var longActive = false
    private var ticker: ValueAnimator? = null

    init {
        isClickable = false
        isFocusable = false
        isSoundEffectsEnabled = false
        // View 默认带 WILL_NOT_DRAW 标记（PFLAG_SKIP_DRAW），不关掉它 onDraw 根本不会被调用
        setWillNotDraw(false)
    }

    // ── 对外接口（KeyView 触摸驱动） ───────────────────────────

    fun startPress() {
        if (reduceMotion()) return
        pressStart = SystemClock.uptimeMillis()
        pressSeed = (System.nanoTime() and 0x7FFFFFFF).toInt()
        pressActive = pressEffect != "none"
        longActive = false
        ensureTicker()
        invalidate()
    }

    fun startLongPress() {
        if (reduceMotion()) return
        if (longPressEffect == "none") return
        longStart = SystemClock.uptimeMillis()
        longActive = true
        ensureTicker()
        invalidate()
    }

    /** 松手：长按特效立即收尾；按下特效播完，不随松手截断。 */
    fun releasePress() {
        longActive = false
        invalidate()
    }

    fun endAll() {
        pressActive = false
        longActive = false
        invalidate()
    }

    private fun reduceMotion(): Boolean = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)

    private fun ensureTicker() {
        if (ticker?.isStarted == true) return
        ticker = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { invalidate() }
            start()
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        pressActive = false
        longActive = false
        stopTicker()
    }

    // ── 绘制入口 ─────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        val w = width - fxPad * 2f
        val h = height - fxPad * 2f
        if (w <= 0f || h <= 0f) return
        val now = SystemClock.uptimeMillis()
        var need = false

        val save = canvas.save()
        canvas.translate(fxPad, fxPad)

        val speed = if (fxSpeed > 0.05f) fxSpeed else 1f
        if (pressActive && pressEffect != "none") {
            val t = ((now - pressStart).toFloat()) / speed
            val ttl = pressTtlOf(pressEffect)
            if (t >= ttl) pressActive = false
            else {
                curCanvas = canvas
                drawPress(canvas, t, w, h)
                need = true
            }
        }
        if (longActive && longPressEffect != "none") {
            drawLongPress(canvas, ((now - longStart).toFloat()) / speed, w, h)
            need = true
        }
        canvas.restoreToCount(save)
        if (!need && !pressActive && !longActive) stopTicker()
    }

    private fun clipRound(canvas: Canvas, w: Float, h: Float): Int {
        // 不再按圆角矩形裁切：特效要完整展示（扩散环/粒子/浪花溢出键面两侧时
        // 不能被硬切掉），View 自己的 bounds（键位外扩 fxPad）就是唯一边界。
        return canvas.save()
    }

    /** 以键心 (w/2,h/2) 为基准整层缩放（site 的 scale 属性同一口径）。 */
    private fun scaleAboutCenter(canvas: Canvas, w: Float, h: Float, k: Float) {
        if (k == 1f) return
        canvas.translate(w / 2f, h / 2f)
        canvas.scale(k, k)
        canvas.translate(-w / 2f, -h / 2f)
    }

    // ── 按下 ──────────────────────────────────────────────────

    private fun drawPress(canvas: Canvas, t: Float, w: Float, h: Float) {
        val def = defs[pressEffect]
        val save = clipRound(canvas, w, h)
        // 整层缩一号（与站点 .kb-press-fx { scale: .82 } 同值）：
        // 特效以键心为基准整体缩到 82%，尺寸都按缩放后的画布算。
        scaleAboutCenter(canvas, w, h, pressScale)
        if (def == null) {
            // 主题没有这个家族的定义：只出光池（强调色），不自造形态。
            val p = easeOut((t / 480f).coerceIn(0f, 1f))
            drawPool(canvas, w, h, accentColor, 0.55f + 0.55f * p, 0.25f + 0.55f * p)
        } else {
            drawPressShape(canvas, def, t, w, h)
        }
        canvas.restoreToCount(save)
    }

    /** 家族可选的按压形态（pressShape 用空格/逗号写多个 = 可切换的备选套）。 */
    private fun pressShapes(def: ThemeEffectDef): List<String> =
        def.pressShape.split(' ', ',', '\t').map { it.trim() }.filter { it.isNotEmpty() }

    /** 当前生效形态：pressShapePick 命中就用它，否则用第一个。 */
    private fun shapeOf(def: ThemeEffectDef): String {
        val list = pressShapes(def)
        val pick = pressShapePick
        return if (pick != null && list.contains(pick)) pick else (list.firstOrNull() ?: "starburst")
    }

    /** 时长只读主题包 advanced.effects.<家族>.pressTtl，缺项走 DEFAULT_PRESS_TTL；app 不内置形态表。 */
    private fun pressTtlOf(family: String): Float {
        val def = defs[family] ?: return ThemeEffectDef.DEFAULT_PRESS_TTL.toFloat()
        return ThemeEffectDef.ttlOf(def.pressTtl, shapeOf(def))
    }

    private fun drawPressShape(canvas: Canvas, def: ThemeEffectDef, t: Float, w: Float, h: Float) {
        val shape = shapeOf(def)
        val mid = hex(def.mid)
        val hi = brighten(mid, 0.55f)
        val cx = w / 2f
        val cy = h / 2f
        val u = h / 48f

        if (NEW_PRESS_SHAPES.contains(shape)) {
            drawNewShape(canvas, shape, shapeColors(def), t, cx, cy, u, w, h)
            return
        }

        when (shape) {
            // 三重椭圆水环扩散 + 水滴弧落
            "ripple" -> {
                for (i in 0 until 3) {
                    val p = seg(t, i * 70f, 550f) ?: continue
                    val a = kv(p, 0f, 0.95f, 0.65f, 0.5f, 1f, 0f)
                    val sx = lerp(0.22f, 2.6f, easeOut(p))
                    val sy = lerp(0.16f, 1.8f, easeOut(p))
                    at(canvas, cx, cy, 0f, 0f, 0f, sx, sy) {
                        strokeCircle(0f, 0f, 18f * u, if (i % 2 == 1) hi else mid, a, 2f * u)
                    }
                }
                for (i in 0 until 6) {
                    val d = PFX_DIRS[i]
                    val dx = cos(Math.toRadians((d[0] - 18).toDouble())).toFloat() * d[1] * 0.85f * u
                    val p = seg(t, 40f + i * 25f, 580f) ?: continue
                    val ty = kv(p, 0f, 0f, 0.28f, -15f, 1f, 12f)
                    val kx = kv(p, 0f, 0f, 0.28f, 0.62f, 1f, 1f)
                    val a = kv(p, 0f, 0f, 0.28f, 1f, 1f, 0f)
                    val s = kv(p, 0f, 0.5f, 0.28f, 1f, 1f, 0.3f)
                    at(canvas, cx + dx * kx, cy + ty * u, 0f, 0f, 0f, s, s) {
                        circle(0f, 0f, 3f * u, if (i % 2 == 1) mid else hi, a)
                    }
                }
            }
            // 气泡上浮 + 左右摇摆
            "bubble" -> {
                val xs = floatArrayOf(-26f, -17f, -8f, 0f, 9f, 18f, 27f)
                val sizes = floatArrayOf(9f, 13f, 7f, 15f, 8f, 12f, 7f)
                for (i in xs.indices) {
                    val p = seg(t, i * 20f, 560f) ?: continue
                    val sway = if (i % 2 == 1) -6f else 6f
                    val ty = kv(p, 0f, 12f, 0.22f, -8f, 0.55f, -27f, 1f, -50f)
                    val kx = when {
                        p <= 0.22f -> xs[i]
                        p <= 0.55f -> xs[i] + sway
                        else -> xs[i] + sway * 0.6f
                    }
                    val s = kv(p, 0f, 0.45f, 0.22f, 0.85f, 0.55f, 1f, 1f, 1.2f)
                    val a = kv(p, 0f, 0f, 0.22f, 0.95f, 0.55f, 0.9f, 1f, 0f)
                    at(canvas, cx + kx * u, cy + ty * u, 0f, 0f, 0f, s, s) {
                        strokeCircle(0f, 0f, sizes[i] * u / 2f, if (i % 2 == 1) hi else mid, a, 1.5f * u)
                    }
                }
            }
            // 八向射线伸长 + 中心星弹跳旋转 + 星芒四散
            "starburst" -> {
                for (i in 0 until 8) {
                    val p = seg(t, 0f, 500f) ?: continue
                    val a = kv(p, 0f, 0f, 0.30f, 1f, 1f, 0f)
                    val tx = lerp(4f, 16f, p) * u
                    val sx = lerp(0.15f, 1.15f, p)
                    val s = canvas.save()
                    canvas.translate(cx, cy)
                    canvas.rotate(i * 45f)
                    canvas.translate(tx, 0f)
                    canvas.scale(sx, 1f)
                    bar(0f, 0f, 30f * u, 3f * u, if (i % 2 == 0) hi else mid, a)
                    canvas.restoreToCount(s)
                }
                val p0 = seg(t, 0f, 560f)
                if (p0 != null) {
                    val s = kv(p0, 0f, 0.2f, 0.38f, 1.35f, 1f, 0.85f)
                    val rot = kv(p0, 0f, 0f, 0.38f, 55f, 1f, 110f)
                    val a = kv(p0, 0f, 0f, 0.38f, 1f, 1f, 0f)
                    at(canvas, cx, cy, 0f, 0f, rot, s, s) { star(0f, 0f, 12f * u, hi, a) }
                }
                val angles = floatArrayOf(-60f, 30f, 120f, -150f)
                for (i in angles.indices) {
                    val p = seg(t, 60f + i * 30f, 460f) ?: continue
                    val dx = cos(Math.toRadians(angles[i].toDouble())).toFloat() * 36f * u
                    val dy = sin(Math.toRadians(angles[i].toDouble())).toFloat() * 36f * u
                    val s = kv(p, 0f, 0.4f, 1f, 1.1f)
                    val a = kv(p, 0f, 0f, 0.35f, 1f, 1f, 0f)
                    at(canvas, cx + dx * easeOut(p), cy + dy * easeOut(p), 0f, 0f, 140f * p, s, s) {
                        star(0f, 0f, 5.5f * u, if (i % 2 == 1) mid else hi, a)
                    }
                }
            }
            // 花瓣向外飘、下落、翻转
            "petal" -> {
                val falls = arrayOf(
                    floatArrayOf(-34f, 26f, 200f), floatArrayOf(-22f, 36f, -160f),
                    floatArrayOf(-10f, 30f, 260f), floatArrayOf(2f, 40f, -220f),
                    floatArrayOf(14f, 30f, 180f), floatArrayOf(26f, 38f, -260f),
                    floatArrayOf(36f, 24f, 150f), floatArrayOf(0f, 22f, 320f)
                )
                for (i in falls.indices) {
                    val p = seg(t, i * 20f, 540f) ?: continue
                    val f = falls[i]
                    val k = kv(p, 0f, 0f, 0.6f, 0.68f, 1f, 1f)
                    val tx = f[0] * k * u
                    val ty = (kv(p, 0f, -5f, 1f, 0f) + f[1] * k) * u
                    val rot = kv(p, 0f, 0f, 0.6f, f[2] * 0.6f, 1f, f[2])
                    val s = kv(p, 0f, 0.5f, 0.6f, 1f, 1f, 0.82f)
                    val a = kv(p, 0f, 0f, 0.26f, 1f, 0.6f, 1f, 1f, 0f)
                    at(canvas, cx + tx, cy + ty, 0f, 0f, rot, s, s) {
                        petal(5.5f * u, 4f * u, if (i % 2 == 1) mid else hi, a)
                    }
                }
            }
            // 中心闪光 + 纵长火星上窜收细
            "ember" -> {
                val pf = seg(t, 0f, 420f)
                if (pf != null) {
                    val s = kv(pf, 0f, 0.3f, 1f, 1.7f)
                    val a = kv(pf, 0f, 0.95f, 1f, 0f)
                    at(canvas, cx, cy, 0f, 0f, 0f, s, s) {
                        drawPoolCenter(canvas, 17f * u, hi, mid, a)
                    }
                }
                for (i in PFX_DIRS.indices) {
                    val d = PFX_DIRS[i]
                    val dx = cos(Math.toRadians(d[0].toDouble())).toFloat() * d[1] * u
                    val dy = (-34f - (i % 3) * 9f) * u
                    val rot = dx / u * 0.7f
                    val p = seg(t, i * 10f, 500f) ?: continue
                    val ty = kv(p, 0f, 7f, 0.45f, 0f, 1f, 0f) * u
                    val kx = kv(p, 0f, 0f, 0.45f, 0.65f, 1f, 1f)
                    val ky = kv(p, 0f, 0f, 0.45f, 0.72f, 1f, 1f)
                    val sx = kv(p, 0f, 0.7f, 0.45f, 1.25f, 1f, 0.3f)
                    val sy = kv(p, 0f, 0.55f, 0.45f, 1.2f, 1f, 0.4f)
                    val a = kv(p, 0f, 1f, 0.45f, 1f, 1f, 0f)
                    at(canvas, cx + dx * kx, cy + dy * ky + ty, 0f, 0f, rot, sx, sy) {
                        bar(0f, 0f, 3f * u, 9f * u, if (i % 2 == 1) mid else hi, a)
                    }
                }
            }
            // 墨晕：没有一笔线条 —— 墨幕 + 五团墨块先后晕开 + 墨点溅开
            // （与站点 .pfx-ink-veil / .pfx-ink-blob 同参数：0/50/100/150/190ms，680ms，.14→1.9）
            "ink" -> {
                val pv = seg(t, 0f, 740f)
                if (pv != null) {
                    val s = kv(pv, 0f, 0.3f, 1f, 1.45f)
                    val a = kv(pv, 0f, 0f, 0.26f, 0.95f, 1f, 0f)
                    at(canvas, cx, cy, 0f, 0f, 0f, s, s) {
                        drawPoolCenter(canvas, 46f * u, mid, mid, a * 0.34f)
                    }
                }
                val blobs = arrayOf(
                    floatArrayOf(40f, 0f, 0f, 0f, 0f),
                    floatArrayOf(28f, -12f, 7f, 50f, -12f),
                    floatArrayOf(22f, 12f, -6f, 100f, 9f),
                    floatArrayOf(16f, -7f, -13f, 150f, -20f),
                    floatArrayOf(12f, 11f, 12f, 190f, 16f)
                )
                for (i in blobs.indices) {
                    val b = blobs[i]
                    val p = seg(t, b[3], 680f) ?: continue
                    val s = kv(p, 0f, 0.14f, 1f, 1.9f)
                    val a = kv(p, 0f, 0f, 0.22f, 0.9f, 0.56f, 0.44f, 1f, 0f)
                    at(canvas, cx + b[1] * u, cy + b[2] * u, 0f, 0f, b[4] * p, s, s) {
                        drawPoolCenter(canvas, b[0] * u * 0.5f, mid, mid, a)
                    }
                }
                for (i in 0 until 5) {
                    val d = PFX_DIRS[i + 1]
                    val dx = cos(Math.toRadians(d[0].toDouble())).toFloat() * d[1] * 1.15f * u
                    val dy = sin(Math.toRadians(d[0].toDouble())).toFloat() * d[1] * 1.15f * u
                    val p = seg(t, 90f + i * 22f, 500f) ?: continue
                    val a = kv(p, 0f, 0.95f, 0.60f, 0.85f, 1f, 0f)
                    val k = kv(p, 0f, 0f, 0.60f, 0.78f, 1f, 1f)
                    val s = kv(p, 0f, 1.15f, 0.60f, 0.7f, 1f, 0.28f)
                    at(canvas, cx + dx * k, cy + dy * k, 0f, 0f, 0f, s, s) {
                        circle(0f, 0f, 2.5f * u, if (i % 2 == 0) hi else mid, a)
                    }
                }
            }
            // 六向菱形晶柱生长 + 中心雪花 + 冰粒缓扩
            "frost" -> {
                for (i in 0 until 6) {
                    val p = seg(t, i * 18f, 560f) ?: continue
                    val sy = kv(p, 0f, 0.12f, 0.42f, 1f, 1f, 1.1f)
                    val ty = if (p > 0.42f) -5f * u * ((p - 0.42f) / 0.58f) else 0f
                    val a = kv(p, 0f, 0f, 0.42f, 0.95f, 1f, 0f)
                    val s = canvas.save()
                    canvas.translate(cx, cy + ty)
                    canvas.rotate(i * 60f)
                    canvas.scale(1f, sy)
                    crystal(0f, -16f * u, 7f * u, 32f * u, if (i % 2 == 0) hi else mid, a)
                    canvas.restoreToCount(s)
                }
                val p0 = seg(t, 0f, 580f)
                if (p0 != null) {
                    val s = kv(p0, 0f, 0.3f, 0.4f, 1.2f, 1f, 0.95f)
                    val rot = kv(p0, 0f, 0f, 0.4f, 35f, 1f, 70f)
                    val a = kv(p0, 0f, 0f, 0.4f, 1f, 1f, 0f)
                    at(canvas, cx, cy, 0f, 0f, rot, s, s) { snow(0f, 0f, 10f * u, hi, a) }
                }
                for (j in 0 until 6) {
                    val a0 = j * 60f + 30f
                    val dx = cos(Math.toRadians(a0.toDouble())).toFloat() * 34f * u
                    val dy = sin(Math.toRadians(a0.toDouble())).toFloat() * 34f * u
                    val p = seg(t, 80f + j * 15f, 520f) ?: continue
                    val a = kv(p, 0f, 0f, 0.35f, 1f, 1f, 0f)
                    val s = kv(p, 0f, 0.5f, 1f, 1f)
                    at(canvas, cx + dx * easeOut(p), cy + dy * easeOut(p), 0f, 0f, 45f + 90f * p, s, s) {
                        circle(0f, 0f, 2.5f * u, hi, a)
                    }
                }
            }
            // 中心大心弹跳（过冲回弹）+ 小心上浮
            "heart" -> {
                val p0 = seg(t, 0f, 620f)
                if (p0 != null) {
                    val ty = kv(p0, 0f, 4f, 0.36f, -3f, 0.56f, -7f, 1f, -20f)
                    val s = kv(p0, 0f, 0f, 0.36f, 1.38f, 0.56f, 0.9f, 1f, 1.12f)
                    val a = kv(p0, 0f, 0f, 0.36f, 1f, 0.56f, 1f, 1f, 0f)
                    at(canvas, cx, cy + ty * u, 0f, 0f, 0f, s, s) { heartShape(0f, 0f, 26f * u, mid, a) }
                }
                val xs = floatArrayOf(-24f, -14f, -5f, 6f, 15f, 25f)
                for (i in xs.indices) {
                    val p = seg(t, 50f + i * 20f, 520f) ?: continue
                    val sway = if (i % 2 == 1) -5f else 5f
                    val ty = kv(p, 0f, 8f, 0.30f, -12f, 1f, -38f)
                    val tx = if (p <= 0.30f) lerp(xs[i], xs[i] + sway, p / 0.30f)
                    else lerp(xs[i] + sway, xs[i] - sway, (p - 0.30f) / 0.70f)
                    val s = kv(p, 0f, 0.4f, 0.30f, 1.15f, 1f, 0.9f)
                    val a = kv(p, 0f, 0f, 0.30f, 1f, 1f, 0f)
                    val size = (10f + (i % 3) * 3f) * u
                    at(canvas, cx + tx * u, cy + ty * u, 0f, 0f, 0f, s, s) {
                        heartShape(0f, 0f, size, if (i % 2 == 1) hi else mid, a)
                    }
                }
            }
            // 音符蹦跳（上-落-再上）+ 左右倾斜
            "note" -> {
                val xs = floatArrayOf(-24f, -12f, 0f, 13f, 25f)
                for (i in xs.indices) {
                    val p = seg(t, i * 30f, 560f) ?: continue
                    val sway = if (i % 2 == 1) -6f else 6f
                    val ty = kv(p, 0f, 9f, 0.30f, -19f, 0.54f, -6f, 0.79f, -31f, 1f, -44f)
                    val tx = when {
                        p <= 0.30f -> lerp(xs[i], xs[i] + sway, p / 0.30f)
                        p <= 0.54f -> lerp(xs[i] + sway, xs[i], (p - 0.30f) / 0.24f)
                        p <= 0.79f -> lerp(xs[i], xs[i] + sway, (p - 0.54f) / 0.25f)
                        else -> lerp(xs[i] + sway, xs[i], (p - 0.79f) / 0.21f)
                    }
                    val rot = kv(p, 0f, -12f, 0.30f, 13f, 0.54f, -9f, 0.79f, 11f, 1f, 0f)
                    val s = kv(p, 0f, 0.55f, 0.30f, 1.12f, 0.54f, 0.95f, 0.79f, 1.05f, 1f, 0.88f)
                    val a = kv(p, 0f, 0f, 0.30f, 1f, 0.79f, 1f, 1f, 0f)
                    val size = (15f + (i % 3) * 3f) * u
                    at(canvas, cx + tx * u, cy + ty * u, 0f, 0f, rot, s, s) {
                        noteShape(size, if (i % 2 == 1) hi else mid, a)
                    }
                }
            }
            // 电光：中心电击闪光 + 一道主弧（更粗更长）+ 六向电弧 + 电火花
            // 电弧是尖细的填充楔形多边形（根部粗→拐一次→尖端细），与站点 .pfx-bolt-arc 同参数
            "bolt" -> {
                val pFlash = seg(t, 0f, 300f)
                if (pFlash != null) {
                    val s = kv(pFlash, 0f, 0.18f, 0.36f, 0.86f, 1f, 1.9f)
                    val a = kv(pFlash, 0f, 1f, 0.36f, 0.85f, 1f, 0f)
                    at(canvas, cx, cy, 0f, 0f, 0f, s, s) {
                        drawPoolCenter(canvas, 23f * u, hi, mid, a)
                    }
                }
                // 角度 / 长度 / 粗度 / 拐折 / 延迟 / 是否主弧
                val arcs = arrayOf(
                    floatArrayOf(-84f, 60f, 5.6f, 6f, 0f, 1f),
                    floatArrayOf(-90f, 46f, 3.4f, 5f, 24f, 0f),
                    floatArrayOf(-30f, 42f, 3.0f, -4f, 50f, 0f),
                    floatArrayOf(30f, 44f, 2.8f, 4f, 76f, 0f),
                    floatArrayOf(90f, 40f, 3.2f, -5f, 102f, 0f),
                    floatArrayOf(150f, 41f, 2.6f, 4f, 128f, 0f),
                    floatArrayOf(-150f, 43f, 3.0f, -4f, 154f, 0f)
                )
                for (i in arcs.indices) {
                    val q = arcs[i]
                    val dur = if (q[5] > 0.5f) 500f else 420f
                    val p = seg(t, q[4], dur) ?: continue
                    val sc = kv(p, 0f, 0.12f, 0.42f, 1.03f, 1f, 1.06f)
                    val a = kv(p, 0f, 0f, 0.16f, 1f, 0.42f, 0.85f, 0.58f, 0.22f, 0.70f, 0.8f, 1f, 0f)
                    at(canvas, cx, cy, 0f, 0f, 0f, sc, sc) {
                        boltArc(q[0], q[1], q[2], q[3], if (i == 0) hi else mid, a)
                    }
                }
                for (i in 0 until 6) {
                    val d = PFX_DIRS[i]
                    val dx = cos(Math.toRadians(d[0].toDouble())).toFloat() * d[1] * 1.04f * u
                    val dy = sin(Math.toRadians(d[0].toDouble())).toFloat() * d[1] * 1.04f * u
                    val jx = (if (i % 2 == 1) -5f else 5f) * u
                    val p = seg(t, 30f + i * 18f, 460f) ?: continue
                    val a = kv(p, 0f, 1f, 0.45f, 1f, 1f, 0f)
                    val s = kv(p, 0f, 1.25f, 0.45f, 0.85f, 1f, 0.32f)
                    val k = kv(p, 0f, 0f, 0.45f, 0.55f, 1f, 1f)
                    at(canvas, cx + dx * k + jx * (1f - p), cy + dy * k, 0f, 0f, 0f, s, s) {
                        circle(0f, 0f, 2f * u, if (i % 2 == 1) mid else hi, a)
                    }
                }
            }
            // 光尘绕中心旋转并向内汇聚 + 中心光核后亮
            "swirl" -> {
                for (i in 0 until 8) {
                    val r0 = 27f + (i % 3) * 4f
                    val p = seg(t, i * 12f, 640f) ?: continue
                    val ang = i * 45f + kv(p, 0f, 0f, 0.70f, 240f, 1f, 330f)
                    val rr = kv(p, 0f, r0, 0.70f, 11f, 1f, 2f) * u
                    val s = kv(p, 0f, 1f, 0.70f, 0.85f, 1f, 0.25f)
                    val a = kv(p, 0f, 0f, 0.18f, 1f, 0.70f, 1f, 1f, 0f)
                    at(canvas, cx + cos(Math.toRadians(ang.toDouble())).toFloat() * rr,
                        cy + sin(Math.toRadians(ang.toDouble())).toFloat() * rr, 0f, 0f, 0f, s, s) {
                        circle(0f, 0f, 3f * u, if (i % 2 == 1) hi else mid, a)
                    }
                }
                val p0 = seg(t, 0f, 660f)
                if (p0 != null) {
                    val s = kv(p0, 0f, 0.25f, 0.52f, 0.25f, 0.76f, 1.25f, 1f, 1.7f)
                    val a = kv(p0, 0f, 0f, 0.52f, 0f, 0.76f, 0.95f, 1f, 0f)
                    at(canvas, cx, cy, 0f, 0f, 0f, s, s) {
                        drawPoolCenter(canvas, 11f * u, hi, mid, a)
                    }
                }
            }
            // 斜斩光痕横扫 + 平行副痕 + 碎光飞散
            "slash" -> {
                val pA = seg(t, 0f, 460f)
                if (pA != null) {
                    val a = kv(pA, 0f, 0f, 0.30f, 1f, 1f, 0f)
                    val tx = kv(pA, 0f, -27f, 1f, 27f) * u
                    val ty = kv(pA, 0f, 19f, 1f, -19f) * u
                    val sx = kv(pA, 0f, 0.22f, 1f, 1.18f)
                    at(canvas, cx, cy, tx, ty, -38f, sx, 1f) { bar(0f, 0f, 68f * u, 5f * u, hi, a) }
                }
                val pB = seg(t, 70f, 420f)
                if (pB != null) {
                    val a = kv(pB, 0f, 0f, 0.30f, 1f, 1f, 0f)
                    val tx = kv(pB, 0f, -34f, 1f, 20f) * u
                    val ty = kv(pB, 0f, 28f, 1f, -10f) * u
                    val sx = kv(pB, 0f, 0.22f, 1f, 1.18f)
                    at(canvas, cx, cy, tx, ty, -38f, sx, 1f) { bar(0f, 0f, 50f * u, 2f * u, mid, a) }
                }
                for (i in 0 until 6) {
                    val d = PFX_DIRS[i]
                    val a0 = d[0] - 38f
                    val dx = cos(Math.toRadians(a0.toDouble())).toFloat() * d[1] * 0.8f * u
                    val dy = sin(Math.toRadians(a0.toDouble())).toFloat() * d[1] * 0.8f * u
                    val p = seg(t, 60f + i * 16f, 440f) ?: continue
                    val a = kv(p, 0f, 1f, 1f, 0f)
                    val s = kv(p, 0f, 1f, 1f, 0.35f)
                    at(canvas, cx + dx * easeOut(p), cy + dy * easeOut(p), 0f, 0f, i * 57f + 190f * p, s, s) {
                        bar(0f, 0f, 7f * u, 3f * u, if (i % 2 == 1) mid else hi, a)
                    }
                }
            }
            // 光币自外围汇聚再弹开 + 中心环 + 星闪
            "coin" -> {
                val starts = arrayOf(
                    floatArrayOf(-34f, -22f), floatArrayOf(-14f, -32f), floatArrayOf(12f, -32f),
                    floatArrayOf(34f, -20f), floatArrayOf(32f, 16f), floatArrayOf(8f, 30f),
                    floatArrayOf(-24f, 26f)
                )
                for (i in starts.indices) {
                    val p = seg(t, i * 14f, 620f) ?: continue
                    val dx = starts[i][0] * u
                    val dy = starts[i][1] * u
                    val k = when {
                        p < 0.46f -> 1f - p / 0.46f
                        p < 0.66f -> lerp(0f, -0.3f, (p - 0.46f) / 0.20f)
                        else -> lerp(-0.3f, -0.48f, (p - 0.66f) / 0.34f)
                    }
                    val lift = when {
                        p < 0.46f -> 0f
                        p < 0.66f -> 11f * u * ((p - 0.46f) / 0.20f)
                        else -> 20f * u * ((p - 0.66f) / 0.34f)
                    }
                    val s = kv(p, 0f, 0.7f, 0.46f, 0.55f, 0.66f, 1.08f, 1f, 0.8f)
                    val a = kv(p, 0f, 0f, 0.16f, 1f, 0.46f, 1f, 0.66f, 1f, 1f, 0f)
                    at(canvas, cx + dx * k, cy + dy * k - lift, 0f, 0f, 0f, s, s) {
                        circle(0f, 0f, 5.5f * u, mid, a * 0.75f)
                        strokeCircle(0f, 0f, 5.5f * u, mid, a, 1.5f * u)
                    }
                }
                val pR = seg(t, 260f, 400f)
                if (pR != null) {
                    val s = kv(pR, 0f, 0.3f, 1f, 2.1f)
                    val a = kv(pR, 0f, 0.95f, 1f, 0f)
                    at(canvas, cx, cy, 0f, 0f, 0f, s, s) { strokeCircle(0f, 0f, 17f * u, hi, a, 2f * u) }
                }
                val pC = seg(t, 240f, 420f)
                if (pC != null) {
                    val s = kv(pC, 0f, 0f, 0.45f, 1.4f, 1f, 0.9f)
                    val rot = kv(pC, 0f, 0f, 0.45f, 50f, 1f, 100f)
                    val ty = kv(pC, 0f, 0f, 1f, -8f) * u
                    val a = kv(pC, 0f, 0f, 0.45f, 1f, 1f, 0f)
                    at(canvas, cx, cy + ty, 0f, 0f, rot, s, s) { star(0f, 0f, 9f * u, hi, a) }
                }
            }
            else -> {
                // 未知形态：只出光池
                val p = easeOut((t / 480f).coerceIn(0f, 1f))
                drawPool(canvas, w, h, mid, 0.55f + 0.55f * p, 0.25f + 0.55f * p)
            }
        }
    }

    /** 无 canvas 参数的 at（用 curCanvas），配合新形态代码。 */
    private fun at(px: Float, py: Float, tx: Float, ty: Float, rot: Float, sx: Float, sy: Float, block: () -> Unit) {
        val c = curCanvas ?: return
        at(c, px, py, tx, ty, rot, sx, sy, block)
    }

    // ── 十种新形态（2026-12-26 承接网页端；构图每次按下随机，时长走主题包 pressTtl） ──
    /** 小型 LCG：同一次按下各帧取到同一串值，连着按两次构图不同。 */
    private class Lcg(seed: Int) {
        private var s: Long = (seed.toLong() * 1103515245L + 12345L) and 0x7FFFFFFFL
        fun next(): Float {
            s = (s * 1103515245L + 12345L) and 0x7FFFFFFFL
            return s.toFloat() / 0x7FFFFFFFL
        }
        fun f(lo: Float, hi: Float): Float = lo + (hi - lo) * next()
        fun i(lo: Int, hi: Int): Int = lo + (next() * (hi - lo + 1)).toInt().coerceIn(0, hi - lo)
    }
    /** 新形态取色：优先主题包 palette（main/sub/deep），否则回退 mid/stroke/pcolors。 */
    private data class ShapeCol(
        val primary: Int, val secondary: Int, val accent: Int, val deep: Int, val picks: IntArray
    ) {
        fun pick(i: Int): Int = if (picks.isEmpty()) primary else picks[i % picks.size]
    }
    private fun shapeColors(def: ThemeEffectDef): ShapeCol {
        val pal = def.palette
        val mainHex = pal["main"]
        val primary = if (!mainHex.isNullOrBlank()) hex(mainHex) else hex(def.mid)
        val secondary = brighten(primary, 0.55f)
        val accent = pal["sub"]?.takeIf { it.isNotBlank() }?.let { hex(it) } ?: secondary
        val deep = pal["deep"]?.takeIf { it.isNotBlank() }?.let { hex(it) } ?: hex(def.stroke)
        val list: List<Int> = if (pal.isNotEmpty())
            listOf(primary, accent, brighten(primary, 0.35f), brighten(accent, 0.3f), Color.WHITE)
        else def.pcolors.map { hex(it) }.ifEmpty { listOf(primary, secondary) }
        return ShapeCol(primary, secondary, accent, deep, list.toIntArray())
    }
    private fun darken(color: Int, k: Float): Int = Color.rgb(
        (Color.red(color) * (1f - k)).roundToInt().coerceIn(0, 255),
        (Color.green(color) * (1f - k)).roundToInt().coerceIn(0, 255),
        (Color.blue(color) * (1f - k)).roundToInt().coerceIn(0, 255)
    )
    private fun mixColor(a: Int, b: Int, f: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * f).roundToInt().coerceIn(0, 255),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * f).roundToInt().coerceIn(0, 255),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).roundToInt().coerceIn(0, 255)
    )
    /** 以 0,0 为心的圆角描边/填充（配合 at() 的变换）。 */
    private fun roundStroke(hw: Float, hh: Float, r: Float, color: Int, alpha: Float, width: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        rect.set(-hw, -hh, hw, hh)
        c.drawRoundRect(rect, r, r, paint)
        paint.style = Paint.Style.FILL
    }
    private fun roundFill(hw: Float, hh: Float, r: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        rect.set(-hw, -hh, hw, hh)
        c.drawRoundRect(rect, r, r, paint)
    }
    /** 圆形径向渐变填充（0,0 为中心）。 */
    private fun radialFill(r: Float, stops: FloatArray, colors: IntArray) {
        val c = curCanvas ?: return
        paint.shader = RadialGradient(0f, 0f, r, colors, stops, Shader.TileMode.CLAMP)
        paint.style = Paint.Style.FILL
        c.drawCircle(0f, 0f, r, paint)
        paint.shader = null
    }
    /** 渐隐到透明的一层色（alpha 形参 0..1）。 */
    private fun ac(color: Int, alpha: Float): Int =
        withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())

    private fun drawNewShape(
        canvas: Canvas, shape: String, col: ShapeCol,
        t: Float, cx: Float, cy: Float, u: Float, w: Float, h: Float
    ) {
        val rnd = Lcg(pressSeed)
        when (shape) {
            "collapse" -> drawCollapse(col, t, cx, cy, u, rnd)
            "rewind" -> drawRewind(col, t, cx, cy, u, rnd)
            "shatter" -> drawShatter(col, t, cx, cy, u, rnd, w, h)
            "dragonbreath" -> drawDragonBreath(col, t, cx, cy, u, rnd)
            "fullbloom" -> drawFullBloom(col, t, cx, cy, u, rnd)
            "stormcloud" -> drawStormCloud(col, t, cx, cy, u, rnd)
            "wavecrash" -> drawWaveCrash(col, t, cx, cy, u, rnd, w, h)
            "gostone" -> drawGoStone(col, t, cx, cy, u, rnd)
            "spotlight" -> drawSpotlight(col, t, cx, cy, u, rnd)
            "sunset" -> drawSunset(col, t, cx, cy, u, rnd)
            else -> drawPool(canvas, h, h, col.primary, 1f, 0.6f)
        }
    }

    /** 键面塌陷：键面虚影扭曲吸入黑洞，吸积盘旋绕，光丝坠入，余波环。 */
    private fun drawCollapse(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg) {
        val wW = rnd.f(32f, 42f) * u / 1.4f
        val wH = rnd.f(42f, 52f) * u / 1.4f
        val pW = seg(t, 0f, 660f)
        if (pW != null) {
            val sx = kv(pW, 0f, 1.06f, 0.18f, 1.28f, 0.55f, 0.52f, 0.78f, 0.10f, 0.88f, 1.14f, 1f, 1f)
            val sy = kv(pW, 0f, 0.96f, 0.18f, 0.80f, 0.55f, 0.62f, 0.78f, 0.30f, 0.88f, 1.02f, 1f, 1f)
            val a = kv(pW, 0f, 0f, 0.18f, 0.85f, 0.55f, 0.90f, 0.78f, 0.55f, 0.88f, 0.35f, 1f, 0f)
            val rot = kv(pW, 0f, 0f, 0.18f, -4f, 0.55f, 9f, 0.78f, 24f, 0.88f, 0f, 1f, 0f)
            at(cx, cy, 0f, 0f, rot, sx, sy) {
                roundFill(wW, wH, 9f * u, col.primary, a * 0.22f)
                roundStroke(wW, wH, 9f * u, col.accent, a, 1.5f * u)
            }
        }
        val nStreak = rnd.i(5, 9)
        for (si in 0 until nStreak) {
            val ang = si * (360f / nStreak) + rnd.f(-14f, 14f)
            val p = seg(t, rnd.f(0f, 90f), 520f) ?: continue
            val a = kv(p, 0f, 0f, 0.22f, 0.95f, 1f, 0f)
            val dist = lerp(40f, 5f, easeOut(p)) * u
            val len = rnd.f(14f, 24f) * u
            val rad = Math.toRadians(ang.toDouble()).toFloat()
            val hx = cx + cos(rad) * dist
            val hy = cy + sin(rad) * dist
            at(hx, hy, 0f, 0f, ang, 1f, 1f) { bar(len / 2f, 0f, len, rnd.f(2f, 3.4f) * u, col.pick(si), a) }
        }
        val acs = rnd.f(50f, 66f) * u / 1.4f
        val pA = seg(t, 0f, 660f)
        if (pA != null) {
            val a = kv(pA, 0f, 0f, 0.25f, 1f, 0.70f, 0.95f, 1f, 0f)
            val sc = kv(pA, 0f, 0.35f, 0.70f, 1.12f, 1f, 0.55f)
            val rot = lerp(-24f, 235f, pA)
            at(cx, cy, 0f, 0f, rot, sc, sc * 0.45f) {
                paint.style = Paint.Style.STROKE
                paint.pathEffect = DashPathEffect(floatArrayOf(4f * u, 3f * u), 0f)
                roundStroke(acs, acs, acs, col.secondary, a, 3f * u)
                paint.pathEffect = null
            }
        }
        val hsz = rnd.f(24f, 36f) * u / 1.4f
        val pH = seg(t, 0f, 660f)
        if (pH != null) {
            val sc = kv(pH, 0f, 0.1f, 0.30f, 1f, 0.72f, 0.92f, 0.86f, 1.35f, 1f, 0.2f)
            val a = kv(pH, 0f, 0f, 0.30f, 1f, 0.72f, 1f, 0.86f, 0.5f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, sc, sc) {
                radialFill(hsz, floatArrayOf(0f, 0.42f, 0.68f, 1f),
                    intArrayOf(col.deep, col.deep, col.primary, ac(col.accent, 0f)))
            }
        }
        val pR = seg(t, rnd.f(340f, 420f), 300f)
        if (pR != null) {
            val s = kv(pR, 0f, 0.25f, 1f, 1.5f)
            val a = kv(pR, 0f, 0.9f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, s, s * 0.8f) { strokeCircle(0f, 0f, rnd.f(38f, 52f) * u / 1.4f, col.accent, a, 2f * u) }
        }
    }

    /** 时间倒流：实体表盘 + 逆跳指针（带残影）+ 粒子被吸回 + 内爆环/光核。 */
    private fun drawRewind(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg) {
        val face = rnd.f(56f, 68f) * u / 1.4f
        val pV = seg(t, 0f, 680f)
        if (pV != null) {
            val s = kv(pV, 0f, 0.8f, 0.24f, 1f, 0.76f, 1f, 1f, 1.06f)
            val a = kv(pV, 0f, 0f, 0.24f, 1f, 0.76f, 1f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, s, s) {
                radialFill(face * 1.15f, floatArrayOf(0f, 0.34f, 0.72f, 1f),
                    intArrayOf(ac(col.deep, 0f), ac(col.deep, a * 0.35f), ac(col.deep, a * 0.55f), ac(col.deep, a * 0.55f)))
            }
        }
        val pF = seg(t, 0f, 680f)
        if (pF != null) {
            val s = kv(pF, 0f, 0.45f, 0.22f, 1.06f, 0.34f, 1f, 0.78f, 1.015f, 1f, 0.72f)
            val a = kv(pF, 0f, 0f, 0.22f, 1f, 0.78f, 1f, 1f, 0f)
            val rot = kv(pF, 0f, 9f, 0.22f, -2f, 0.34f, 0f, 0.78f, 0f, 1f, -7f)
            at(cx, cy, 0f, 0f, rot, s, s) {
                radialFill(face, floatArrayOf(0f, 0.26f, 0.58f, 1f),
                    intArrayOf(ac(Color.WHITE, a * 0.9f), ac(brighten(col.accent, 0.45f), a * 0.7f),
                        ac(col.accent, a * 0.55f), ac(darken(col.accent, 0.28f), a * 0.7f)))
                strokeCircle(0f, 0f, face, col.deep, a, 2.5f * u)
                // 刻度 12 根 + 罗马数字位用四点祭
                for (ti in 0 until 12) {
                    val ta = Math.toRadians((ti * 30).toDouble())
                    val tlong = ti % 3 == 0
                    val r1 = if (tlong) 0.76f else 0.82f
                    val sx1 = cos(ta).toFloat() * face * r1
                    val sy1 = sin(ta).toFloat() * face * r1
                    val sx2 = cos(ta).toFloat() * face * 0.9f
                    val sy2 = sin(ta).toFloat() * face * 0.9f
                    drawLineAbs(sx1, sy1, sx2, sy2, col.deep, a * (if (tlong) 0.95f else 0.65f), (if (tlong) 2.4f else 1.3f) * u)
                }
                strokeCircle(0f, 0f, face * 0.7f, Color.WHITE, a * 0.45f, 1f * u)
            }
        }
        // 指针：逆跳两档带回弹，拖一档残影
        val baseA = rnd.f(0f, 359f)
        val handL = rnd.f(24f, 29f) * u / 1.4f
        val handW = rnd.f(4.4f, 5.6f) * u / 1.4f
        val pH = seg(t, 0f, 680f)
        if (pH != null) {
            val a = kv(pH, 0f, 0f, 0.10f, 1f, 0.84f, 1f, 1f, 0f)
            val swing = kv(pH, 0f, 0f, 0.18f, -58f, 0.24f, -50f, 0.40f, -148f, 0.46f, -140f,
                0.62f, -238f, 0.68f, -230f, 0.84f, -338f, 0.92f, -367f, 1f, -360f)
            val angBase = baseA + swing
            // 残影两档
            for (g in 0 until 2) {
                val ga = angBase + (g + 1) * 26f
                val gaAlpha = a * (if (g == 0) 0.34f else 0.16f)
                at(cx, cy, 0f, 0f, ga, 1f, 1f) {
                    bar(0f, -handL * 0.4f, handW, handL, col.primary, gaAlpha)
                }
            }
            at(cx, cy, 0f, 0f, angBase, 1f, 1f) { bar(0f, -handL * 0.4f, handW, handL, col.primary, a) }
            at(cx, cy, 0f, 0f, baseA + 165f, 1f, 1f) {
                bar(0f, -rnd.f(17f, 22f) * u / 1.4f * 0.4f, rnd.f(7f, 8.4f) * u / 1.4f, rnd.f(17f, 22f) * u / 1.4f, col.deep, a)
            }
            at(cx, cy, 0f, 0f, 0f, 1f, 1f) {
                circle(0f, 0f, 4.5f * u / 1.4f, col.deep, a)
                circle(0f, 0f, 2.2f * u / 1.4f, col.accent, a)
            }
        }
        // 时间粒子：散开→悬停→被吸回拉长
        val nMote = rnd.i(6, 12)
        for (mi in 0 until nMote) {
            val ma = mi * (360f / nMote) + rnd.f(-12f, 12f)
            val mr = rnd.f(30f, 46f) * u / 1.4f
            val ms = rnd.f(3f, 7f) * u / 1.4f
            val p = seg(t, rnd.f(0f, 110f), 592f) ?: continue
            val dist = kv(p, 0f, 6f, 0.34f, mr, 0.50f, mr * 0.96f, 0.74f, mr * 0.34f, 0.88f, 0f, 1f, 0f)
            val dy = kv(p, 0f, 0f, 0.34f, 9f * u, 0.50f, 13f * u, 0.74f, 4f * u, 0.88f, 0f, 1f, 0f)
            val sc = kv(p, 0f, 0.4f, 0.34f, 1.05f, 0.50f, 1f, 0.74f, 1.9f, 0.88f, 0.5f, 1f, 0.12f)
            val a = kv(p, 0f, 0f, 0.16f, 1f, 0.74f, 1f, 0.88f, 0.95f, 1f, 0f)
            val rad = Math.toRadians(ma.toDouble()).toFloat()
            val px = cx + cos(rad) * dist
            val py = cy + sin(rad) * dist + dy
            at(px, py, 0f, 0f, ma, sc, sc * 0.55f) { circle(0f, 0f, ms, col.pick(mi), a) }
        }
        val pI = seg(t, rnd.f(400f, 460f), 240f)
        if (pI != null) {
            val s = kv(pI, 0f, 1.55f, 0.82f, 0.34f, 1f, 0.14f)
            val a = kv(pI, 0f, 0f, 0.22f, 0.95f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, s, s) { strokeCircle(0f, 0f, rnd.f(48f, 66f) * u / 1.4f, col.accent, a, 2.5f * u) }
        }
        val pC = seg(t, rnd.f(480f, 530f), 180f)
        if (pC != null) {
            val s = kv(pC, 0f, 0.3f, 0.36f, 1.5f, 1f, 2.3f)
            val a = kv(pC, 0f, 0f, 0.36f, 1f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, s, s) {
                radialFill(rnd.f(12f, 19f) * u / 1.4f, floatArrayOf(0f, 0.42f, 0.78f),
                    intArrayOf(Color.WHITE, ac(col.secondary, a), ac(col.primary, 0f)))
            }
        }
    }

    private fun drawLineAbs(x1: Float, y1: Float, x2: Float, y2: Float, color: Int, alpha: Float, width: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        c.drawLine(x1, y1, x2, y2, paint)
        paint.strokeCap = Paint.Cap.BUTT
        paint.style = Paint.Style.FILL
    }

    /** 疑问满天：大问号回弹弹起 + 几十颗问号喷涌 + 满天小问号闪烁。 */
    private fun drawShatter(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg, w: Float, h: Float) {
        val W = w / u * 0.9f
        val H = h / u * 0.9f
        val c = curCanvas ?: return
        val env = clampF(t / 40f)
        if (env <= 0f) return
        // 柔光底晕
        val gAlpha = 0.30f * clampF(t / 160f) * clampF((700f - t) / 160f)
        if (gAlpha > 0.01f) {
            paint.shader = RadialGradient(cx, cy - 8f * u, 66f * u,
                intArrayOf(ac(col.primary, gAlpha), ac(col.primary, 0f)),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
            paint.style = Paint.Style.FILL
            c.drawRect(cx - W / 2f * u, cy - H / 2f * u, cx + W / 2f * u, cy + H / 2f * u, paint)
            paint.shader = null
        }
        val palette = intArrayOf(col.primary, col.accent, col.secondary,
            brighten(col.primary, 0.3f), brighten(col.accent, 0.3f), Color.WHITE)
        fun pickCol(): Int = palette[(rnd.next() * palette.size).toInt().coerceIn(0, palette.size - 1)]
        // 喷涌层
        val nQ = 34 + (rnd.next() * 20f).toInt()
        for (i in 0 until nQ) {
            val depth = rnd.next()
            val ang = -Math.PI.toFloat() / 2f + (rnd.next() - 0.5f) * 2.55f
            val speed = 42f + rnd.next() * 88f + depth * 34f
            val x0 = cx + (rnd.next() - 0.5f) * 38f * u
            val y0 = cy + 8f * u + (rnd.next() - 0.5f) * 14f * u
            val vx = cos(ang) * speed
            val vy = sin(ang) * speed - 26f
            val size = (10.5f + depth * 22f + rnd.next() * 7f) * u / 1.4f
            val delay = rnd.next() * rnd.next() * 230f
            val phase = rnd.next() * 6.2832f
            val rotBase = (rnd.next() - 0.5f) * 0.7f
            val color = pickCol()
            val flip = rnd.next() < 0.38f
            val glyph = if (rnd.next() < 0.2f) "？" else "?"
            val fadeLead = rnd.next() * 130f
            drawQuestion(glyph, i, t, x0, y0, vx, vy, size, delay, phase, rotBase, color, depth, flip, fadeLead, false, col, u)
        }
        // 满天层
        val nSky = 13 + (rnd.next() * 15f).toInt()
        for (i in 0 until nSky) {
            val x0 = cx + (rnd.next() - 0.5f) * (W - 16f) * u
            val y0 = cy + (rnd.next() - 0.86f) * 52f * u
            val vy = -4f - rnd.next() * 7f
            val size = (8f + rnd.next() * 11f) * u / 1.4f
            val delay = 90f + rnd.next() * 260f
            val phase = rnd.next() * 6.2832f
            val rotBase = (rnd.next() - 0.5f) * 0.8f
            val color = pickCol()
            val flip = rnd.next() < 0.3f
            val fadeLead = rnd.next() * 90f
            drawQuestion("?", i + 100, t, x0, y0, 0f, vy, size, delay, phase, rotBase, color, rnd.next() * 0.4f, flip, fadeLead, true, col, u)
        }
        // 大问号
        val heroPop = easeOutBack(t / 250f)
        val heroRise = smoothstepF((t - 440f) / 260f) * 18f
        val heroAlpha = clampF((700f - t) / 130f)
        val heroSize = 56f * heroPop * (1f + 0.035f * sin(t * 0.014f)) * u / 1.4f
        val heroY = cy - 6f * u - heroRise * u + sin(t * 0.009f) * 1.6f * u
        val heroRot = (sin(t * 0.0075f) * 0.09f * exp(-t / 420f) + sin(t * 0.005f) * 0.03f) * 57.2958f
        // 扩散光环
        val ringF = clampF((t - 30f) / 330f)
        if (ringF > 0f && ringF < 1f) {
            at(cx, cy - 4f * u, 1f, 1f, 0f, 1f, 1f) {
                roundStrokeKei(12f + ringF * 46f, 9f + ringF * 36f, col.accent, 0.75f * (1f - ringF), (2.4f - ringF * 1.4f) * u, u)
            }
        }
        // 思考泡泡点
        val dotFade = clampF((700f - t) / 180f)
        val dots = arrayOf(floatArrayOf(-13f, 30f, 3.4f), floatArrayOf(-20f, 39f, 2.5f), floatArrayOf(-25f, 46f, 1.7f))
        for (i in dots.indices) {
            val pop = easeOutBack((t - 120f - i * 70f) / 160f)
            if (pop <= 0f || dotFade <= 0f) continue
            val dx = dots[i][0] * u
            val dy = dots[i][1] * u - heroRise * 0.4f * u
            circle(cx + dx, cy + dy, dots[i][2] * pop * u / 1.4f, brighten(col.accent, 0.25f), env * dotFade * 0.9f)
        }
        drawQGlyph("?", cx, heroY, heroSize, heroRot, 1f, col.primary, heroAlpha * env, col)
    }
    private fun roundStrokeKei(rx: Float, ry: Float, color: Int, alpha: Float, width: Float, u: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        rect.set(-rx * u, -ry * u, rx * u, ry * u)
        c.drawOval(rect, paint)
        paint.style = Paint.Style.FILL
    }
    private fun clampF(v: Float): Float = v.coerceIn(0f, 1f)
    private fun smoothstepF(v: Float): Float {
        val c = clampF(v)
        return c * c * (3f - 2f * c)
    }
    private fun easeOutBack(v: Float): Float {
        val c = clampF(v)
        val s = 1.9f
        return 1f + (s + 1f) * (c - 1f) * (c - 1f) * (c - 1f) + s * (c - 1f) * (c - 1f)
    }
    private fun easeOutCubicF(v: Float): Float = 1f - (1f - clampF(v)) * (1f - clampF(v)) * (1f - clampF(v))

    private fun drawQuestion(
        glyph: String, idx: Int, t: Float, x0: Float, y0: Float, vx: Float, vy: Float,
        size: Float, delay: Float, phase: Float, rotBase: Float, color: Int, depth: Float,
        flip: Boolean, fadeLead: Float, skyLayer: Boolean, col: ShapeCol, u: Float
    ) {
        val lt = (t - delay) / 1000f
        if (lt < 0f) return
        val pop = easeOutBack((t - delay) / 170f)
        if (pop <= 0f) return
        val drift = if (skyLayer) lt else (1f - exp(-2.1f * lt)) / 2.1f
        val x = x0 + vx * drift * u + sin(t * 0.0058f + phase) * (2f + depth * 3.4f) * u
        val y = y0 + vy * (if (skyLayer) lt else lt * (0.72f + 0.28f * exp(-lt))) * u -
            (if (skyLayer) 0f else 15f * lt * lt * u)
        val fadeIn = clampF((t - delay) / 70f)
        val fadeOut = clampF((700f - fadeLead - t) / 170f)
        var alpha = fadeIn * fadeOut * (if (skyLayer) 0.78f else 0.58f + depth * 0.42f)
        if (skyLayer) alpha *= 0.72f + 0.28f * sin(t * 0.011f + phase * 2f)
        val rot = rotBase + sin(t * 0.0046f + phase) * 0.24f
        val flipX = if (flip) {
            val cs = cos(t * 0.0042f + phase)
            (if (cs < 0f) -1f else 1f) * maxOf(0.16f, abs(cs))
        } else 1f
        drawQGlyph(glyph, x, y, size * pop, rot * 57.2958f, flipX, color, alpha, col)
    }

    /** 贴纸感问号：投影 + 深色描边 + 渐变填充。 */
    private fun drawQGlyph(glyph: String, x: Float, y: Float, size: Float, rotDeg: Float, flipX: Float, color: Int, alpha: Float, col: ShapeCol) {
        if (alpha <= 0.003f || size <= 1f) return
        val c = curCanvas ?: return
        val sv = c.save()
        c.translate(x, y)
        c.rotate(rotDeg)
        c.scale(flipX, 1f)
        val oldAlign = paint.textAlign
        val oldType = paint.typeface
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = size
        // 投影
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(col.deep, (alpha * 0.3f * 255f).toInt().coerceIn(0, 255))
        c.drawText(glyph, size * 0.045f, size * 0.28f, paint)
        // 描边
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = maxOf(1f, size * 0.11f)
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = withAlpha(darken(color, 0.42f), (alpha * 255f).toInt().coerceIn(0, 255))
        c.drawText(glyph, 0f, size * 0.28f, paint)
        // 渐变填充
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(0f, -size * 0.3f, 0f, size * 0.65f,
            intArrayOf(brighten(color, 0.42f), color, darken(color, 0.16f)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        paint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        c.drawText(glyph, 0f, size * 0.28f, paint)
        paint.shader = null
        paint.alpha = 255
        paint.textAlign = oldAlign
        paint.typeface = oldType
        c.restoreToCount(sv)
    }

    /** 龙息喷涌：龙头探出，喷三层光焰横贯键面，火星疾射。 */
    private fun drawDragonBreath(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg) {
        // 龙头（SVG 路径 84x64 坐标系）
        val SDK = 0.42f
        val pD = seg(t, 0f, 680f)
        if (pD != null) {
            val a = kv(pD, 0f, 0f, 0.28f, 0.96f, 0.46f, 0.96f, 0.78f, 0.8f, 1f, 0f)
            val tx = kv(pD, 0f, -30f, 0.28f, -8f, 0.46f, -13f, 0.78f, -16f, 1f, -32f) * u
            val ty = kv(pD, 0f, -16f, 0.28f, -6f, 0.46f, -7f, 0.78f, -10f, 1f, -18f) * u
            val sc = kv(pD, 0f, 0.65f, 0.28f, 1f, 0.46f, 1.03f, 0.78f, 0.96f, 1f, 0.7f)
            val rot = kv(pD, 0f, -7f, 0.28f, 0f, 0.46f, -2f, 1f, -6f)
            at(cx, cy, tx, ty, rot, sc * SDK / 1.4f * 1.05f, sc * SDK / 1.4f * 1.05f) {
                val dragon = "M8 2 L24 16 L12 12 L20 24 L6 24 L18 32 L8 44 L22 42 L16 56 L30 48 " +
                    "C38 56 48 56 54 50 L70 54 L60 45 L80 42 L66 36 L78 30 L62 30 C64 20 58 13 48 12 " +
                    "L46 2 L38 12 C28 7 16 4 8 2 Z"
                val pth = buildSvgPath(dragon, 1f, 1f)
                paint.style = Paint.Style.FILL
                paint.color = withAlpha(brighten(col.primary, 0.12f), (a * 0.95f * 255f).toInt().coerceIn(0, 255))
                curCanvas?.drawPath(pth, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.4f
                paint.color = withAlpha(col.deep, (a * 255f).toInt().coerceIn(0, 255))
                curCanvas?.drawPath(pth, paint)
                paint.style = Paint.Style.FILL
                circle(48f, 28f, 3.2f, Color.WHITE, a)
                circle(49f, 28f, 1.5f, col.deep, a)
            }
        }
        // 三层光焰锥
        val t1 = seg(t, rnd.f(120f, 180f), 460f)
        if (t1 != null) flameCone(col.primary, col.accent, 1f, rnd.f(50f, 66f), rnd.f(30f, 42f), rnd.f(-2f, 5f), t1, cx, cy, u)
        val t2 = seg(t, rnd.f(180f, 230f), 460f)
        if (t2 != null) flameCone(brighten(col.accent, 0.3f), col.primary, 0.75f, rnd.f(38f, 54f), rnd.f(18f, 28f), rnd.f(-11f, -3f), t2, cx, cy, u)
        val t3 = seg(t, rnd.f(210f, 260f), 460f)
        if (t3 != null) flameCone(col.accent, col.primary, 0.65f, rnd.f(34f, 50f), rnd.f(14f, 24f), rnd.f(7f, 15f), t3, cx, cy, u)
        // 火星
        val nEm = rnd.i(3, 7)
        for (ei in 0 until nEm) {
            val dx = rnd.f(40f, 76f)
            val dy = rnd.f(-22f, 22f)
            val p = seg(t, rnd.f(170f, 290f), 380f) ?: continue
            val a = kv(p, 0f, 0f, 0.2f, 1f, 1f, 0f)
            val k = easeOutCubicF(p)
            val sc = kv(p, 0f, 1f, 1f, 0.25f)
            at(cx + 4f * u + dx * k * u, cy + dy * k * u, 0f, 0f, 0f, sc, sc) {
                circle(0f, 0f, rnd.f(3f, 7f) * u / 1.4f, col.pick(ei), a)
            }
        }
    }
    /** 火焰锥：从左侧出发横向张开口。 */
    private fun flameCone(c1: Int, c2: Int, strength: Float, wPx: Float, hPx: Float, ty: Float, p: Float, cx: Float, cy: Float, u: Float) {
        val a = kv(p, 0f, 0f, 0.22f, 0.95f, 0.48f, 0.95f, 0.66f, 0.85f, 1f, 0f) * strength
        if (a <= 0.01f) return
        val sx = kv(p, 0f, 0.08f, 0.48f, 1f, 0.66f, 0.92f, 1f, 1.08f)
        val sy = kv(p, 0f, 0.5f, 0.48f, 1.12f, 0.66f, 0.86f, 1f, 0.45f)
        val tx = kv(p, 0f, 43f, 0.48f, 43f, 0.66f, 43f, 1f, 47f) * u / 1.4f
        val c = curCanvas ?: return
        val sv = c.save()
        c.translate(cx + tx, cy + ty * u)
        c.scale(sx, sy)
        val hw = wPx * u / 1.6f
        val hh = hPx * u / 1.6f
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(0f, 0f, hw, 0f,
            intArrayOf(withAlpha(Color.WHITE, (a * 255f).toInt()), withAlpha(c1, (a * 255f).toInt()),
                withAlpha(c2, 0)), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        val path = Path()
        path.moveTo(0f, -hh * 0.18f)
        path.lineTo(hw * 0.30f, -hh * 0.92f)
        path.lineTo(hw * 0.72f, -hh * 0.48f)
        path.lineTo(hw, 0f)
        path.lineTo(hw * 0.72f, hh * 0.48f)
        path.lineTo(hw * 0.30f, hh * 0.92f)
        path.lineTo(0f, hh * 0.18f)
        path.close()
        c.drawPath(path, paint)
        paint.shader = null
        c.restoreToCount(sv)
    }

    /** 花开全屏：4 个固定花形 + 4 套花色（结构不变，只换色）。 */
    private fun drawFullBloom(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg) {
        val shapes = arrayOf(
            floatArrayOf(5f, 30f, 19f, 40f, 0f, 3f, 17f, 12f, 25f, 36f, 70f),
            floatArrayOf(6f, 30f, 18f, 38f, 0f, 3f, 18f, 12f, 24f, 30f, 70f),
            floatArrayOf(8f, 29f, 15f, 35f, 22.5f, 5f, 17f, 11f, 22f, 22.5f, 75f),
            floatArrayOf(10f, 28f, 12f, 31f, 18f, 6f, 16f, 9f, 20f, 18f, 80f)
        )
        val sh = shapes[rnd.i(0, shapes.size - 1)]
        val palIdx = rnd.i(0, 3)
        var outA = brighten(col.primary, 0.45f); var outB = col.primary
        var inA = Color.WHITE; var inB = brighten(col.primary, 0.3f)
        when (palIdx) {
            1 -> { outA = brighten(col.accent, 0.45f); outB = col.accent; inB = brighten(col.accent, 0.3f) }
            2 -> { outA = brighten(col.accent, 0.3f); outB = col.primary; inB = brighten(col.accent, 0.4f) }
            3 -> { outA = brighten(col.primary, 0.6f); outB = col.accent; inB = col.primary }
        }
        val d0 = rnd.f(0f, 30f)
        // 外层
        val outN = sh[0].toInt()
        for (oi in 0 until outN) {
            val a = oi * (360f / outN) + sh[4]
            val p = seg(t, d0 + oi * 8f, 620f) ?: continue
            val alpha = kv(p, 0f, 0f, 0.20f, 0.96f, 0.76f, 0.92f, 1f, 0f)
            val sc = kv(p, 0f, 0.12f, 0.52f, 1f, 0.76f, 1.03f, 1f, 0.4f)
            val dist = kv(p, 0f, 2f, 0.52f, sh[1], 0.76f, sh[1] * 0.94f, 1f, 7f) * u / 1.4f
            at(cx, cy, 0f, 0f, a, sc, sc) {
                at(0f, -dist, 0f, 0f, 0f, 1f, 1f) {
                    petalCol(sh[2] * u / 2.2f, sh[3] * u / 2.2f, outA, outB, alpha)
                }
            }
        }
        // 内层（角插外层瓣缝）
        val inN = sh[5].toInt()
        for (ii in 0 until inN) {
            val a = ii * (360f / inN) + sh[9]
            val p = seg(t, d0 + sh[10] + ii * 8f, 540f) ?: continue
            val alpha = kv(p, 0f, 0f, 0.14f, 0.98f, 0.68f, 0.96f, 0.86f, 0.96f, 1f, 0f)
            val sc = kv(p, 0f, 0.08f, 0.46f, 1.05f, 0.68f, 1f, 1f, 0.3f)
            val dist = kv(p, 0f, 2f, 0.46f, sh[6] * 1.04f, 0.68f, sh[6] * 0.96f, 1f, 4f) * u / 1.4f
            at(cx, cy, 0f, 0f, a, sc, sc) {
                at(0f, -dist, 0f, 0f, 0f, 1f, 1f) {
                    petalCol(sh[7] * u / 2.2f, sh[8] * u / 2.2f, inA, inB, alpha)
                }
            }
        }
        // 花粉 6 颗
        for (pi in 0 until 6) {
            val pa = pi / 6f * 6.2832f
            val p = seg(t, d0 + sh[10] + 40f + pi * 20f, 400f) ?: continue
            val a = kv(p, 0f, 0f, 0.3f, 1f, 1f, 0f)
            val k = easeOut(p)
            at(cx + cos(pa) * 34f * k * u, cy + (sin(pa) * 34f - 14f) * k * u, 0f, 0f, 0f, 1f, 1f) {
                circle(0f, 0f, 2.2f * u, if (pi % 2 == 1) col.accent else col.primary, a)
            }
        }
        // 花心
        val pC = seg(t, 0f, 640f)
        if (pC != null) {
            val s = kv(pC, 0f, 0.1f, 0.42f, 1.25f, 0.74f, 1f, 1f, 0.45f)
            val a = kv(pC, 0f, 0f, 0.42f, 1f, 0.74f, 1f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, s, s) {
                radialFill(8f * u, floatArrayOf(0f, 0.55f, 1f),
                    intArrayOf(Color.WHITE, ac(col.accent, a), ac(col.primary, a)))
            }
        }
    }
    /** 花瓣：上下渐变的双色瓣（中心在原点，向上为长轴）。 */
    private fun petalCol(hw: Float, hh: Float, top: Int, bottom: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        val p = Path()
        p.moveTo(0f, -hh)
        p.cubicTo(hw * 0.9f, -hh * 0.8f, hw, hh * 0.5f, 0f, hh)
        p.cubicTo(-hw, hh * 0.5f, -hw * 0.9f, -hh * 0.8f, 0f, -hh)
        p.close()
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(0f, -hh, 0f, hh,
            intArrayOf(withAlpha(top, (alpha * 255f).toInt().coerceIn(0, 255)),
                withAlpha(bottom, (alpha * 255f).toInt().coerceIn(0, 255))),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        c.drawPath(p, paint)
        paint.shader = null
    }

    /** 雷云压顶：云聚拢下压、云内闷闪、分支闪电双击、火花雨丝。 */
    private fun drawStormCloud(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg) {
        val cloudTop = mixColor(col.primary, 0xFFF2F5FC.toInt(), 0.66f)
        val cloudMid = mixColor(col.primary, 0xFF93A2C0.toInt(), 0.4f)
        val cloudBot = mixColor(col.deep, 0xFF55637F.toInt(), 0.32f)
        val cloudBack = mixColor(col.deep, 0xFF46536E.toInt(), 0.38f)
        val cloudPath = "M26 52 C15 52 7 45 8 36 C9 28 15 23 22 23 C24 14 32 7 43 7 " +
            "C48 2 58 0 66 4 C75 1 86 6 90 15 C99 15 107 21 108 30 " +
            "C109 40 103 47 95 49 C90 53 82 54 75 52 C68 55 58 55 51 52 " +
            "C44 55 34 55 26 52 Z"
        // 暗场
        val pD = seg(t, 0f, 680f)
        if (pD != null) {
            val s = kv(pD, 0f, 0.85f, 0.26f, 1f, 0.74f, 1f, 1f, 1.05f)
            val a = kv(pD, 0f, 0f, 0.26f, 1f, 0.74f, 1f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, s, s * 0.95f) {
                radialFill(62f * u, floatArrayOf(0f, 0.52f, 0.78f),
                    intArrayOf(ac(col.deep, a * 0.35f), ac(col.deep, a * 0.18f), ac(col.deep, 0f)))
            }
        }
        // 后层云
        val pB = seg(t, 0f, 680f)
        if (pB != null) {
            val a = kv(pB, 0f, 0f, 0.32f, 0.55f, 0.74f, 0.5f, 1f, 0f)
            val tx = kv(pB, 0f, -10f, 0.32f, -5f, 0.46f, -5f, 0.74f, -4f, 1f, -12f) * u
            val ty = kv(pB, 0f, -22f, 0.32f, -4f, 0.46f, 1f, 0.74f, -2f, 1f, -26f) * u
            val sx = kv(pB, 0f, 0.8f, 0.32f, 1f, 0.46f, 1.04f, 0.74f, 1.01f, 1f, 1.14f)
            val sy = kv(pB, 0f, 0.74f, 0.32f, 0.95f, 0.46f, 0.9f, 0.74f, 0.97f, 1f, 0.88f)
            drawCloudSvg(cloudPath, cloudBack, cloudBack, cloudBack, a, cx, cy, tx, ty, sx, sy, u, 128f / 116f * 1.1f)
        }
        // 前层云
        val pF = seg(t, 0f, 680f)
        if (pF != null) {
            val a = kv(pF, 0f, 0f, 0.30f, 1f, 0.72f, 1f, 1f, 0f)
            val ty = kv(pF, 0f, -16f, 0.30f, 0f, 0.44f, 5f, 0.54f, -2f, 0.72f, 1f, 1f, -20f) * u
            val sx = kv(pF, 0f, 0.72f, 0.30f, 1.03f, 0.44f, 1.07f, 0.54f, 0.99f, 0.72f, 1.02f, 1f, 1.12f)
            val sy = kv(pF, 0f, 0.66f, 0.30f, 0.97f, 0.44f, 0.9f, 0.54f, 1.03f, 0.72f, 0.98f, 1f, 0.86f)
            drawCloudSvg(cloudPath, cloudTop, cloudMid, cloudBot, a, cx, cy, 0f, ty, sx, sy, u, 1f)
            // 云内闷闪（215ms 窗）
            val gl = seg(t, 118f, 215f)
            if (gl != null) {
                val ga = kv(gl, 0f, 0f, 0.18f, 0.28f, 0.30f, 0.05f, 0.48f, 0.68f, 0.60f, 0.14f, 0.76f, 1f, 0.88f, 0.38f, 1f, 0f)
                if (ga > 0.02f) {
                    at(cx, cy - 6f * u, 0f, 0f, 0f, 1f, 1f) {
                        radialFill(34f * u, floatArrayOf(0f, 1f),
                            intArrayOf(ac(col.accent, ga), ac(col.accent, 0f)))
                    }
                }
            }
        }
        // 云底投影
        val pS = seg(t, 0f, 620f)
        if (pS != null) {
            val a = kv(pS, 0f, 0f, 0.34f, 1f, 0.72f, 1f, 1f, 0f)
            val sc = kv(pS, 0f, 0.6f, 0.34f, 1f, 1f, 1.15f)
            at(cx, cy + 26f * u, 0f, 0f, 0f, sc, sc * 0.42f) {
                radialFill(41f * u, floatArrayOf(0f, 0.72f),
                    intArrayOf(ac(col.deep, a * 0.45f), ac(col.deep, 0f)))
            }
        }
        // 分支闪电（345ms 窗）
        val pL = seg(t, rnd.f(270f, 330f), 345f)
        if (pL != null) {
            val a = kv(pL, 0f, 0f, 0.10f, 1f, 0.22f, 0.14f, 0.34f, 1f, 0.48f, 0.28f, 0.60f, 0.92f, 0.78f, 0.45f, 1f, 0f)
            val sy = kv(pL, 0f, 0.35f, 0.10f, 1.04f, 0.34f, 1f, 1f, 1.01f)
            val ty = kv(pL, 0f, -4f, 0.10f, 0f, 1f, 2f) * u
            val bx = cx + rnd.f(-20f, -8f) * u
            val by = cy - 38f * u + ty
            val scale = rnd.f(28f, 40f) / 34f
            at(bx, by, 0f, 0f, 0f, scale, scale * sy) {
                val main = "M21 0 L12 23 L17.5 23 L10 45 L15 45 L7 64"
                val branches = arrayOf(
                    "M13.5 27 L4 39 L7.5 40 L1.5 52",
                    "M11.5 43 L23 53 L19.5 54.5 L26 62",
                    "M16 14 L27 22 L23.5 23.5 L30 31"
                )
                val kk = u / 1.4f
                strokeBolt(main, col.primary, a * 0.5f, 8f * kk)
                for (b in branches) strokeBolt(b, col.primary, a * 0.4f, 5f * kk)
                strokeBolt(main, col.secondary, a, 3.8f * kk)
                for (b in branches) strokeBolt(b, col.secondary, a * 0.9f, 2.2f * kk)
                strokeBolt(main, Color.WHITE, a, 1.7f * kk)
                for (b in branches) strokeBolt(b, Color.WHITE, a * 0.95f, 0.9f * kk)
            }
        }
        // 落点闪光 + 冲击圈
        val pFla = seg(t, 322f, 300f)
        if (pFla != null) {
            val a = kv(pFla, 0f, 0f, 0.16f, 1f, 1f, 0f)
            val s = kv(pFla, 0f, 0.35f, 0.16f, 1.25f, 1f, 1.7f)
            at(cx, cy + 30f * u, 0f, 0f, 0f, s, s * 0.55f) {
                radialFill(31f * u, floatArrayOf(0f, 0.4f, 0.74f),
                    intArrayOf(withAlpha(Color.WHITE, (a * 255f).toInt().coerceIn(0, 255)), ac(col.accent, a * 0.7f), ac(col.primary, 0f)))
            }
        }
        val pRi = seg(t, 330f, 358f)
        if (pRi != null) {
            val a = kv(pRi, 0f, 0.95f, 1f, 0f)
            val s = kv(pRi, 0f, 0.3f, 1f, 1.65f)
            at(cx, cy + 30f * u, 0f, 0f, 0f, s, s * 0.7f) {
                strokeCircle(0f, 0f, 32f * u, col.accent, a, 2.5f * u)
            }
        }
        // 火花
        val nSpk = rnd.i(5, 11)
        for (ki in 0 until nSpk) {
            val dx = rnd.f(-36f, 36f)
            val dy = rnd.f(-28f, -2f)
            val p = seg(t, rnd.f(310f, 400f), 235f) ?: continue
            val a = kv(p, 0f, 0f, 0.14f, 1f, 0.46f, 1f, 1f, 0f)
            val kx = kv(p, 0f, 0f, 0.46f, 0.72f, 1f, 1f)
            val ky = kv(p, 0f, 0f, 0.46f, 1f, 1f, 1f)
            val sc = kv(p, 0f, 1f, 0.46f, 0.95f, 1f, 0.3f)
            at(cx + dx * kx * u, cy + 38f * u + (dy * ky + 21f * (1f - kx) * 2f) * u, 0f, 0f, 0f, sc, sc) {
                circle(0f, 0f, rnd.f(2.6f, 5.8f) * u / 1.4f, col.pick(ki), a)
            }
        }
        // 雨丝（前层 + 后层）
        val nRain = rnd.i(6, 11)
        for (ri in 0 until nRain) {
            val x0 = rnd.f(-36f, 34f)
            val fall = rnd.f(26f, 52f)
            val p = seg(t, rnd.f(320f, 420f), 235f) ?: continue
            val a = kv(p, 0f, 0f, 0.22f, 0.95f, 1f, 0f)
            val ty = kv(p, 0f, -20f, 1f, fall)
            at(cx + x0 * u - 7f * u * p, cy + ty * u, 0f, 0f, 13f, 1f, 1f) {
                bar(0f, 0f, 1.8f * u, rnd.f(8f, 17f) * u, col.pick(ri), a)
            }
        }
        val nRb = rnd.i(2, 6)
        for (bi in 0 until nRb) {
            val x0 = rnd.f(-32f, 30f)
            val fall = rnd.f(22f, 38f)
            val p = seg(t, rnd.f(340f, 430f), 235f) ?: continue
            val a = kv(p, 0f, 0f, 0.22f, 0.45f, 1f, 0f)
            val ty = kv(p, 0f, -20f, 1f, fall)
            at(cx + x0 * u - 7f * u * p, cy + ty * u, 0f, 0f, 13f, 1f, 1f) {
                bar(0f, 0f, 1.5f * u, rnd.f(6f, 11f) * u, col.accent, a)
            }
        }
    }
    /** 云形：116x58 路径按 u 缩放，三层渐变。 */
    private fun drawCloudSvg(
        pathD: String, cTop: Int, cMid: Int, cBot: Int, alpha: Float,
        cx: Float, cy: Float, tx: Float, ty: Float, sx: Float, sy: Float, u: Float, wide: Float
    ) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        val sv = c.save()
        val k = u / 1.4f * 0.62f * wide
        c.translate(cx + tx, cy - 4f * u + ty)
        c.scale(sx * k, sy * k)
        // 路径坐标系原地缩放：把 116x58 的框映射成以键心为原点
        c.translate(-58f, -29f)
        val p = buildSvgPath(pathD, 1f, 1f)
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(0f, 0f, 0f, 58f, intArrayOf(cTop, cMid, cBot), floatArrayOf(0f, 0.52f, 1f), Shader.TileMode.CLAMP)
        paint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        c.drawPath(p, paint)
        paint.shader = null
        paint.alpha = 255
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f
        paint.color = withAlpha(Color.WHITE, (alpha * 0.55f * 255f).toInt().coerceIn(0, 255))
        c.drawPath(p, paint)
        paint.style = Paint.Style.FILL
        c.restoreToCount(sv)
    }
    /** 折线闪电（画线，不用 polyline stroke 假象）。 */
    private fun strokeBolt(d: String, color: Int, alpha: Float, width: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        c.drawPath(buildSvgPath(d, 1f, 1f), paint)
        paint.strokeCap = Paint.Cap.BUTT
        paint.strokeJoin = Paint.Join.MITER
        paint.style = Paint.Style.FILL
    }

    /** 浪花飞溅：小一号、只聚焦浪花（水膜舌片 + 细密气沫 + 透明水滴）。 */
    private fun drawWaveCrash(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg, w: Float, h: Float) {
        val c = curCanvas ?: return
        val env = clampF(t / 35f) * clampF((700f - t) / 110f)
        if (env <= 0f) return
        val settle = smoothstepF((t - 430f) / 270f)
        val front = easeOutCubicF((t - 30f) / 440f)
        val midColor = mixColor(col.primary, 0xFF2E86C1.toInt(), 0.38f)
        val pale = mixColor(col.secondary, 0xFFBFE6F7.toInt(), 0.45f)
        val foamShade = mixColor(col.primary, 0xFF8FB8D4.toInt(), 0.55f)
        val deep = mixColor(col.deep, 0xFF124E7C.toInt(), 0.35f)
        val rx = (16f + front * 54f) * u * 0.72f
        val ry = rx * 0.255f
        // 水洼
        val pool = Path()
        for (i in 0..44) {
            val a = i / 44f * 6.2832f
            val wob = 1f + 0.045f * sin(a * 3f + t * 0.004f) + 0.03f * sin(a * 5f - t * 0.0031f + 1.7f)
            val x = cx + cos(a) * rx * wob
            val y = cy + 4.5f * u + sin(a) * ry * wob
            if (i == 0) pool.moveTo(x, y) else pool.lineTo(x, y)
        }
        pool.close()
        for (pass in 0 until 3) {
            val sc = when (pass) { 0 -> 1f; 1 -> 0.93f; else -> 0.84f }
            val al = when (pass) { 0 -> 0.32f; 1 -> 0.55f; else -> 0.8f }
            val sv = c.save()
            c.translate(cx, cy + 4.5f * u)
            c.scale(sc, sc)
            c.translate(-cx, -(cy + 4.5f * u))
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(0f, cy - ry, 0f, cy + ry + 6f * u,
                intArrayOf(withAlpha(pale, (0.52f * env * al * 255f).toInt().coerceIn(0, 255)),
                    withAlpha(midColor, (0.6f * env * al * 255f).toInt().coerceIn(0, 255)),
                    withAlpha(deep, (0.7f * env * al * 255f).toInt().coerceIn(0, 255))),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            c.drawPath(pool, paint)
            paint.shader = null
            c.restoreToCount(sv)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.15f * u
        paint.color = withAlpha(Color.WHITE, (0.3f * env * front * 255f).toInt().coerceIn(0, 255))
        c.drawPath(pool, paint)
        paint.style = Paint.Style.FILL
        // 水膜舌片
        val jetN = rnd.i(9, 14)
        for (i in 0 until jetN) {
            val f = i / (jetN - 1f)
            val center = sin(f * 3.1416f)
            val jx = cx + (f - 0.5f) * 62f * u + rnd.f(-5f, 5f) * u
            val hh = (14f + center * 26f + rnd.f(0f, 10f)) * u * 0.7f
            val wj = (4.6f + center * 4.2f + rnd.f(0f, 1.8f)) * u * 0.7f
            val delay = abs(f - 0.5f) * 80f + rnd.f(0f, 35f)
            val p = seg(t, delay, 300f) ?: continue
            val rise = kv(p, 0f, 0f, 0.42f, 1f, 0.72f, 0.95f, 1f, 0f)
            val alpha = kv(p, 0f, 0f, 0.30f, 0.85f, 0.72f, 0.8f, 1f, 0f) * env
            val hNow = hh * rise
            if (hNow <= 0.5f) continue
            val sv = c.save()
            c.translate(jx, cy + 3f * u)
            c.rotate((f - 0.5f) * 26f)
            val jp = Path()
            jp.moveTo(-wj, 0f)
            jp.quadTo(-wj * 0.5f, -hNow, 0f, -hNow)
            jp.quadTo(wj * 0.5f, -hNow, wj, 0f)
            jp.close()
            paint.style = Paint.Style.FILL
            paint.color = withAlpha(pale, (alpha * 0.62f * 255f).toInt().coerceIn(0, 255))
            c.drawPath(jp, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * u
            paint.color = withAlpha(Color.WHITE, (alpha * 0.85f * 255f).toInt().coerceIn(0, 255))
            c.drawPath(jp, paint)
            paint.style = Paint.Style.FILL
            c.restoreToCount(sv)
        }
        // 沫层（细密气泡）
        val patchN = 40 + (rnd.next() * 26f).toInt()
        for (pi in 0 until patchN) {
            val a = rnd.next() * 6.2832f
            val d = kotlin.math.sqrt(rnd.next())
            val px = cx + cos(a) * d * 60f * u * 0.72f
            val py = cy + 4f * u + sin(a) * d * 14.5f * u * 0.72f
            val patchR = (3.5f + rnd.next() * 6.5f) * u * 0.72f
            val n = 7 + (rnd.next() * 11f).toInt()
            for (bi in 0 until n) {
                val gx = (rnd.next() + rnd.next() + rnd.next()) / 3f - 0.5f
                val gy = (rnd.next() + rnd.next() + rnd.next()) / 3f - 0.5f
                val bx = px + gx * patchR * 3.4f
                val by = py + gy * patchR * 1.44f
                val br = (0.5f + rnd.next() * rnd.next() * 2.5f) * u * 0.72f
                val dist = d + gx * 0.28f
                val ba = 0.48f + rnd.next() * 0.52f
                val appear = smoothstepF((front * 1.12f - dist) / 0.2f)
                if (appear <= 0f) continue
                foamBit(bx, by, br * appear, env * ba * appear * (1f - settle * 0.22f), foamShade)
            }
        }
        // 水滴（透明球）
        val nDrop = 56 + (rnd.next() * 40f).toInt()
        for (i in 0 until nDrop) {
            val ang = -3.1416f / 2f + ((rnd.next() + rnd.next() + rnd.next()) / 3f - 0.5f) * 4.2f
            val sp = (130f + rnd.next() * 230f)
            val dx = cx + ((rnd.next() + rnd.next() + rnd.next()) / 3f - 0.5f) * 34f * u
            val dy = cy - 3f * u + ((rnd.next() + rnd.next() + rnd.next()) / 3f - 0.5f) * 7f * u
            val vx = cos(ang) * sp
            val vy = sin(ang) * sp - 60f
            val dr = (0.5f + rnd.next() * rnd.next() * 2.7f) * u * 0.72f
            val born = rnd.next() * 90f
            val lt = (t - born) / 1000f
            if (lt < 0f) continue
            val drag = 1f - exp(-1.15f * lt)
            val x = dx + vx * drag / 1.15f * u * 0.72f
            val y = dy + vy * lt * u + 0.5f * 920f * lt * lt * u
            val vyNow = vy + 920f * lt
            if (y > cy + 8f * u && vyNow > 0f) continue
            val fade = env * clampF((cy + 9f * u - y) / (15f * u) + 0.4f)
            if (fade <= 0.01f) continue
            val angV = Math.atan2(vyNow.toDouble(), vx.toDouble()).toFloat()
            val stretch = 1f + minOf(0.55f, kotlin.math.hypot(vx, vyNow) / 900f)
            at(x, y, 0f, 0f, angV * 57.2958f, stretch, 1f / kotlin.math.sqrt(stretch)) {
                circle(0f, 0f, dr, pale, fade * 0.48f)
                strokeCircle(0f, 0f, dr, Color.WHITE, fade * 0.75f, maxOf(0.4f, dr * 0.22f))
                circle(-dr * 0.36f, -dr * 0.4f, maxOf(0.32f, dr * 0.24f), Color.WHITE, fade * 0.95f)
            }
        }
        // 水中气泡
        val nBub = 15 + (rnd.next() * 15f).toInt()
        for (bi in 0 until nBub) {
            val bx = cx + ((rnd.next() + rnd.next() + rnd.next()) / 3f - 0.5f) * 132f * u * 0.72f
            val by = cy + 2f * u + ((rnd.next() + rnd.next() + rnd.next()) / 3f - 0.5f) * 20f * u
            val br = (1.1f + rnd.next() * 2.9f) * u * 0.72f
            val born = 70f + rnd.next() * 300f
            val rise = 20f + rnd.next() * 38f
            if (t < born) continue
            val lt = (t - born) / 400f
            if (lt > 1f) continue
            val a = (1f - lt) * env * 0.7f
            val y = by - rise * lt * u * 0.72f
            strokeCircle(bx, y, br, Color.WHITE, a, 0.9f * u)
        }
    }
    /** 细沫气泡：右下沫影 + 白沫面 + 高光。 */
    private fun foamBit(x: Float, y: Float, r: Float, alpha: Float, shade: Int) {
        if (r <= 0.18f || alpha <= 0.004f) return
        circle(x + r * 0.28f, y + r * 0.34f, r, shade, alpha * 0.78f)
        circle(x, y, r, Color.WHITE, alpha)
        if (r > 2.1f * 0.7f) circle(x - r * 0.34f, y - r * 0.38f, r * 0.3f, Color.WHITE, alpha * 0.9f)
    }

    /** 棋盘落子：棋盘格扩散，黑白两子先后坠落砸键弹跳，影子胀缩，星屑溅起。 */
    private fun drawGoStone(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg) {
        val pB = seg(t, 0f, 680f)
        if (pB != null) {
            val sc = kv(pB, 0f, 0.45f, 0.26f, 1f, 0.78f, 1.1f, 1f, 1.22f)
            val a = kv(pB, 0f, 0f, 0.26f, 0.92f, 0.78f, 0.75f, 1f, 0f)
            val rot = kv(pB, 0f, -3f, 0.26f, 0f, 1f, 0f)
            at(cx, cy, 0f, 0f, rot, sc, sc) {
                val k = u / 1.4f * 0.62f
                val sv = curCanvas!!.save()
                curCanvas!!.translate(-42f * k, -42f * k)
                for (v in intArrayOf(12, 32, 52, 72)) {
                    drawLineAbs(v * k, 8f * k, v * k, 76f * k, col.primary, a * 0.9f, 2f * k)
                    drawLineAbs(8f * k, v * k, 76f * k, v * k, col.primary, a * 0.9f, 2f * k)
                }
                for (cpt in arrayOf(intArrayOf(32, 32), intArrayOf(52, 52), intArrayOf(52, 32), intArrayOf(32, 52))) {
                    circle(cpt[0] * k, cpt[1] * k, 2.6f * k, col.accent, a)
                }
                curCanvas!!.restoreToCount(sv)
            }
        }
        val s1x = rnd.f(-24f, -6f); val s1y = rnd.f(-16f, 0f)
        val s2x = rnd.f(6f, 24f); val s2y = rnd.f(4f, 18f)
        val ssz = rnd.f(19f, 28f) * u / 1.4f
        val s2d = rnd.f(130f, 230f)
        // 影子
        drawStoneShadow(cx, cy, s1x, s1y, ssz, 0f, t, col, u)
        drawStoneShadow(cx, cy, s2x, s2y, ssz, s2d, t, col, u)
        // 石子
        drawStone(cx, cy, s1x, s1y, ssz, 0f, t, false, col, u)
        drawStone(cx, cy, s2x, s2y, ssz, s2d, t, true, col, u)
        // 涟漪圈
        val pR = seg(t, rnd.f(220f, 300f), 420f)
        if (pR != null) {
            val sc = kv(pR, 0f, 0.32f, 1f, 1.45f)
            val a = kv(pR, 0f, 0.9f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, sc, sc) {
                roundStroke(rnd.f(38f, 54f) * u / 2.8f, rnd.f(38f, 54f) * u / 2.8f, 7f * u, col.accent, a, 2f * u)
            }
        }
        // 落子星屑
        val nChip = rnd.i(2, 5)
        for (ci in 0 until nChip) {
            val dx = rnd.f(-34f, 34f)
            val dy = rnd.f(-30f, -8f)
            val p = seg(t, s2d + rnd.f(0f, 60f), 400f) ?: continue
            val a = kv(p, 0f, 0f, 0.3f, 1f, 1f, 0f)
            val k = easeOut(p)
            at(cx + dx * k * u, cy + dy * k * u, 0f, 0f, 0f, 1f, 1f) {
                circle(0f, 0f, rnd.f(3f, 6f) * u / 2f, if (ci % 2 == 1) col.accent else col.primary, a)
            }
        }
    }
    private fun drawStoneShadow(cx0: Float, cy0: Float, x: Float, y: Float, size: Float, delay: Float, t: Float, col: ShapeCol, u: Float) {
        val p = seg(t, delay, 500f) ?: return
        val sc = kv(p, 0f, 0.35f, 0.52f, 1.15f, 1f, 1f)
        val a = kv(p, 0f, 0f, 0.52f, 0.5f, 1f, 0f)
        at(cx0 + x * u, cy0 + y * u + 11f * u, 0f, 0f, 0f, sc, sc * 0.38f) {
            circle(0f, 0f, size, 0xFF080A14.toInt(), a)
        }
    }
    private fun drawStone(cx0: Float, cy0: Float, x: Float, y: Float, size: Float, delay: Float, t: Float, white: Boolean, col: ShapeCol, u: Float) {
        val p = seg(t, delay, 500f) ?: return
        val ty = kv(p, 0f, -54f, 0.52f, y, 0.70f, y - 7f, 0.86f, y, 1f, y)
        val sy = kv(p, 0f, 0.82f, 0.52f, 0.82f, 0.70f, 1.04f, 0.86f, 0.92f, 1f, 1f)
        val a = kv(p, 0f, 0f, 0.16f, 1f, 1f, 0f)
        at(cx0 + x * u, cy0 + ty * u, 0f, 0f, 0f, 1f, 1f) {
            val fill = if (white) brighten(col.accent, 0.55f) else col.deep
            at(0f, 0f, 0f, 0f, 0f, 1f, sy) {
                circle(0f, 0f, size, fill, a)
            }
            strokeCircle(0f, 0f, size, if (white) col.primary else col.accent, a * 0.85f, 1.5f * u)
            if (!white) circle(-size * 0.3f, -size * 0.3f, size * 0.28f, brighten(col.deep, 0.42f), a * 0.55f)
            else circle(size * 0.3f, size * 0.3f, size * 0.3f, brighten(col.accent, 0.18f), a * 0.55f)
        }
    }

    /** 舞台追光：暗场压下，追光锥横扫，光池随扫，星尘浮起。 */
    private fun drawSpotlight(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg) {
        val pS = seg(t, 0f, 680f)
        if (pS != null) {
            val sc = kv(pS, 0f, 0.7f, 0.26f, 1f, 0.78f, 1f, 1f, 1.06f)
            val a = kv(pS, 0f, 0f, 0.26f, 1f, 0.78f, 1f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, sc, sc * 0.94f) {
                radialFill(58f * u, floatArrayOf(0f, 0.27f, 0.60f, 1f),
                    intArrayOf(ac(col.deep, 0f), ac(col.deep, 0f), ac(col.deep, a * 0.55f), ac(col.deep, a * 0.8f)))
            }
        }
        // 追光锥
        val pC = seg(t, rnd.f(0f, 50f), 660f)
        if (pC != null) {
            val a = kv(pC, 0f, 0f, 0.20f, 0.95f, 0.80f, 0.85f, 1f, 0f)
            val rot = kv(pC, 0f, -24f, 0.52f, 15f, 0.80f, 2f, 1f, 0f)
            val hw = rnd.f(46f, 62f) * u / 2.2f
            val hh = rnd.f(62f, 78f) * u / 2.2f
            val c = curCanvas ?: return
            val sv = c.save()
            c.translate(cx, cy - 27f * u)
            c.rotate(rot)
            val path = Path()
            path.moveTo(-hw * 0.16f, 0f)
            path.lineTo(hw * 0.16f, 0f)
            path.lineTo(hw, hh)
            path.lineTo(-hw, hh)
            path.close()
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(0f, 0f, 0f, hh,
                intArrayOf(withAlpha(Color.WHITE, (a * 0.92f * 255f).toInt().coerceIn(0, 255)),
                    withAlpha(col.secondary, (a * 0.7f * 255f).toInt().coerceIn(0, 255)),
                    withAlpha(col.primary, (a * 0.35f * 255f).toInt().coerceIn(0, 255))),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            c.drawPath(path, paint)
            paint.shader = null
            c.restoreToCount(sv)
        }
        // 光池
        val pP = seg(t, 0f, 660f)
        if (pP != null) {
            val a = kv(pP, 0f, 0f, 0.22f, 0.95f, 0.80f, 0.85f, 1f, 0f)
            val tx = kv(pP, 0f, -24f, 0.52f, 17f, 0.80f, 2f, 1f, 0f)
            val sc = kv(pP, 0f, 0.6f, 0.52f, 1f, 1f, 0.8f)
            at(cx + tx * u, cy + 20f * u, 0f, 0f, 0f, sc, sc * 0.5f) {
                radialFill(rnd.f(44f, 60f) * u / 1.8f, floatArrayOf(0f, 0.46f, 0.74f),
                    intArrayOf(withAlpha(Color.WHITE, (a * 0.9f * 255f).toInt().coerceIn(0, 255)),
                        ac(col.accent, a * 0.7f), ac(col.primary, 0f)))
            }
        }
        // 星尘
        val nDust = rnd.i(4, 9)
        for (di in 0 until nDust) {
            val dx = rnd.f(-26f, 26f)
            val p = seg(t, rnd.f(50f, 190f), 460f) ?: continue
            val a = kv(p, 0f, 0f, 0.34f, 1f, 1f, 0f)
            val k = easeOut(p)
            at(cx + dx * k * 1.4f * u, cy + 16f * u - 40f * k * u, 0f, 0f, 120f * p, 1f, 1f) {
                star(0f, 0f, rnd.f(5f, 11f) * u / 2.4f, col.pick(di), a)
            }
        }
    }

    /** 夕阳余晖：双天幕交叉淡化，落日沉入山脊，归鸟掠过，星子亮起。 */
    private fun drawSunset(col: ShapeCol, t: Float, cx: Float, cy: Float, u: Float, rnd: Lcg) {
        val c = curCanvas ?: return
        val skyW = 122f * u / 1.4f * 0.62f
        val skyH = 90f * u / 1.4f * 0.62f
        // 天幕金黄
        val pG = seg(t, 0f, 680f)
        if (pG != null) {
            val sc = kv(pG, 0f, 0.92f, 0.22f, 1f, 1f, 1.03f)
            val a = kv(pG, 0f, 0f, 0.22f, 0.96f, 0.58f, 0.9f, 0.82f, 0.5f, 1f, 0f)
            val sv = c.save()
            c.translate(cx, cy); c.scale(sc, sc)
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(0f, -skyH, 0f, skyH,
                intArrayOf(ac(brighten(col.accent, 0.62f), a),
                    ac(brighten(col.accent, 0.25f), a), ac(col.accent, a), ac(col.primary, a)),
                floatArrayOf(0f, 0.34f, 0.62f, 1f), Shader.TileMode.CLAMP)
            rect.set(-skyW, -skyH, skyW, skyH)
            c.drawRoundRect(rect, 22f * u, 22f * u, paint)
            paint.shader = null
            c.restoreToCount(sv)
        }
        // 天幕暮紫
        val pD = seg(t, 0f, 680f)
        if (pD != null) {
            val sc = kv(pD, 0f, 0.95f, 1f, 1.03f)
            val a = kv(pD, 0f, 0f, 0.30f, 0f, 0.68f, 0.92f, 0.86f, 0.9f, 1f, 0f)
            val sv = c.save()
            c.translate(cx, cy); c.scale(sc, sc)
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(0f, -skyH, 0f, skyH,
                intArrayOf(ac(mixColor(col.deep, col.primary, 0.45f), a), ac(col.primary, a),
                    ac(mixColor(col.primary, col.accent, 0.55f), a), ac(col.accent, a)),
                floatArrayOf(0f, 0.38f, 0.68f, 1f), Shader.TileMode.CLAMP)
            rect.set(-skyW, -skyH, skyW, skyH)
            c.drawRoundRect(rect, 22f * u, 22f * u, paint)
            paint.shader = null
            c.restoreToCount(sv)
        }
        // 暮星
        val nStar = rnd.i(3, 8)
        for (sti in 0 until nStar) {
            val stx = rnd.f(-48f, 46f)
            val sty = rnd.f(-40f, -14f)
            val p = seg(t, rnd.f(380f, 470f), 190f) ?: continue
            val sc = kv(p, 0f, 0.2f, 0.45f, 1.25f, 1f, 0.85f)
            val a = kv(p, 0f, 0f, 0.45f, 1f, 1f, 0f)
            at(cx + stx * u * 0.62f, cy + sty * u * 0.62f, 0f, 0f, 80f * p, sc, sc) {
                star(0f, 0f, rnd.f(2.4f, 5.2f) * u / 2.4f, brighten(col.accent, 0.65f), a)
            }
        }
        // 落日晕 + 日轮（沉入山脊）
        val pS = seg(t, 0f, 680f)
        if (pS != null) {
            val ty = kv(pS, 0f, -17f, 0.24f, -13f, 0.62f, 2f, 0.84f, 13f, 1f, 19f) * u
            val sc = kv(pS, 0f, 0.78f, 0.24f, 1f, 0.62f, 1.12f, 1f, 1.28f)
            val sy = kv(pS, 0f, 1f, 0.24f, 1f, 0.62f, 0.94f, 0.84f, 0.8f, 1f, 0.66f)
            val a = kv(pS, 0f, 0f, 0.24f, 1f, 0.62f, 0.95f, 0.84f, 0.55f, 1f, 0f)
            at(cx, cy + ty, 0f, 0f, 0f, sc, sy) {
                radialFill(39f * u, floatArrayOf(0f, 0.42f, 0.72f),
                    intArrayOf(ac(col.accent, a * 0.95f), ac(col.primary, a * 0.55f), ac(col.primary, 0f)))
                radialFill(19.5f * u, floatArrayOf(0f, 0.30f, 0.62f, 1f),
                    intArrayOf(ac(brighten(col.accent, 0.72f), a), ac(brighten(col.accent, 0.35f), a),
                        ac(col.accent, a), ac(col.primary, a)))
            }
        }
        // 云带三条（横向漂移）
        for (ci in 0 until 3) {
            val from = if (ci % 2 == 0) rnd.f(-26f, -16f) else rnd.f(18f, 30f)
            val to = if (ci % 2 == 0) rnd.f(12f, 22f) else rnd.f(-24f, -14f)
            val bw = rnd.f(56f, 82f) * u / 1.4f * 0.62f
            val bh = rnd.f(8f, 13f) * u / 1.4f * 0.62f
            val top = brighten(col.accent, rnd.f(0.35f, 0.5f))
            val bot = mixColor(col.deep, col.primary, rnd.f(0.35f, 0.5f))
            val p = seg(t, rnd.f(0f, 110f), 600f) ?: continue
            val a = kv(p, 0f, 0f, 0.22f, 0.96f, 0.78f, 0.96f, 1f, 0f)
            val tx = lerp(from, to, p) * u
            val ty = (ci - 1) * 14f * u
            at(cx + tx, cy + ty, 0f, 0f, 0f, 1f, 1f) {
                paint.style = Paint.Style.FILL
                paint.shader = LinearGradient(0f, -bh, 0f, bh, intArrayOf(ac(top, a), ac(bot, a)),
                    floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
                rect.set(-bw, -bh, bw, bh)
                c.drawRoundRect(rect, bh, bh, paint)
                paint.shader = null
            }
        }
        // 山脊
        val pH = seg(t, 0f, 680f)
        if (pH != null) {
            val ty = kv(pH, 0f, 9f, 0.26f, 0f, 0.84f, 0f, 1f, 3f) * u
            val a = kv(pH, 0f, 0f, 0.26f, 1f, 0.84f, 1f, 1f, 0f)
            at(cx, cy + 13f * u + ty, 0f, 0f, 0f, 1f, 1f) {
                paint.style = Paint.Style.FILL
                paint.shader = LinearGradient(0f, -11f * u, 0f, 11f * u,
                    intArrayOf(ac(col.accent, a), ac(mixColor(col.primary, col.deep, 0.45f), a),
                        ac(mixColor(col.deep, col.primary, 0.3f), a), ac(col.deep, a)),
                    floatArrayOf(0f, 0.16f, 0.52f, 1f), Shader.TileMode.CLAMP)
                val hw = 56f * u; val hh = 11f * u
                val path = Path()
                path.moveTo(-hw, hh)
                path.quadTo(-hw * 0.5f, -hh * 1.5f, 0f, -hh * 0.4f)
                path.quadTo(hw * 0.5f, hh * 0.6f, hw, hh)
                path.close()
                c.drawPath(path, paint)
                paint.shader = null
            }
        }
        // 归鸟
        val nBird = rnd.i(2, 4)
        val pF = seg(t, 0f, 660f)
        if (pF != null) {
            val gapA = kv(pF, 0f, 0f, 0.16f, 1f, 0.52f, 1f, 1f, 0f)
            val tx = kv(pF, 0f, -38f, 0.52f, 2f, 1f, 40f) * u
            val ty = kv(pF, 0f, -15f, 0.52f, -23f, 1f, -29f) * u
            for (bi in 0 until nBird) {
                val bw = rnd.f(9f, 21f) * u / 2.0f
                val jx = rnd.f(0f, 44f) * u
                val jy = rnd.f(0f, 14f) * u
                val flap = 1f + 0.25f * sin(t * 0.033f + bi)
                at(cx + tx * 0.62f + jx - 20f * u, cy + ty * 0.62f + jy - 12f * u, 0f, 0f, 0f, 1f, flap) {
                    val p = Path()
                    p.moveTo(-bw, bw * 0.2f)
                    p.quadTo(-bw * 0.5f, -bw * 0.55f, 0f, -bw * 0.1f)
                    p.quadTo(bw * 0.5f, -bw * 0.55f, bw, bw * 0.2f)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1.6f * u
                    paint.strokeCap = Paint.Cap.ROUND
                    paint.color = withAlpha(col.deep, (gapA * 255f).toInt().coerceIn(0, 255))
                    curCanvas?.drawPath(p, paint)
                    paint.strokeCap = Paint.Cap.BUTT
                    paint.style = Paint.Style.FILL
                }
            }
        }
        // 暗角收束
        val pV = seg(t, 0f, 680f)
        if (pV != null) {
            val a = kv(pV, 0f, 0f, 0.40f, 0.35f, 0.78f, 1f, 1f, 0f)
            at(cx, cy, 0f, 0f, 0f, 1f, 1f) {
                radialFill(66f * u, floatArrayOf(0f, 0.42f, 1f),
                    intArrayOf(ac(col.deep, 0f), ac(col.deep, 0f), ac(col.deep, a * 0.55f)))
            }
        }
    }

    // ── 长按 ──────────────────────────────────────────────────

    private fun drawLongPress(canvas: Canvas, t: Float, w: Float, h: Float) {
        val fx = longPressEffect
        val def = defs[fx]
        val save = clipRound(canvas, w, h)
        // 长按层也缩一号（与站点 .kb-fx.kb-fx-long { scale: .86 } 同值）
        scaleAboutCenter(canvas, w, h, longScale)
        val mid = def?.let { hex(it.mid) } ?: accentColor
        val line = def?.let { hex(it.stroke) } ?: accentColor

        // ① 光池：按住不放要一直发光。
        //    0–720ms：按 key-pool（0.3→1.75，opacity 0→0.95→0.75）
        //    720ms 起：常亮 + 1.5s 呼吸（基线下调不掉到看不见）。
        var alpha: Float
        var scale: Float
        if (t < 720f) {
            val p = (t / 720f).coerceIn(0f, 1f)
            alpha = if (p < 0.55f) lerp(0f, 0.95f, p / 0.55f) else lerp(0.95f, 0.75f, (p - 0.55f) / 0.45f)
            scale = 0.30f + 1.45f * easeOut(p)
        } else {
            // 呼吸对齐站点 kb-fx-breathe：opacity .74↔1、scale 1.5↔1.68，
            // 幅度放大（旧版 .86↔1 摆幅太小、1.75×0.96↔1.75 几乎看不出胀缩）。
            val ph = ((t - 720f) % 1500f) / 1500f
            val wave = 0.5f - 0.5f * cos(2 * Math.PI * ph).toFloat()
            // 缓和版：摆幅不到原来一半（原来 .74↔1 看着像闪），
            // 现在 .86↔.98，胀缩 1.58↔1.66，呼吸感在但不刺眼。
            alpha = 0.86f + 0.12f * wave
            scale = 1.58f + 0.08f * wave
        }
        if (fx != "ripple") drawPool(canvas, w, h, mid, scale, alpha)

        // ② 纹样描出（家族 paths，780ms，逐条延迟）
        val paths = def?.paths ?: emptyList()
        if (paths.isNotEmpty()) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(2.4f)
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            paint.color = line
            for (i in paths.indices) {
                val delay = PATH_DELAYS.getOrElse(i) { 0 }.toFloat()
                val p = ((t - delay) / 780f).coerceIn(0f, 1f)
                if (p <= 0f) continue
                val pa = buildSvgPath(paths[i], w / 100f, h / 100f)
                measure.setPath(pa, false)
                val len = measure.length
                if (len <= 0f) continue
                seg.reset()
                measure.getSegment(0f, len * easeOut(p), seg, true)
                canvas.drawPath(seg, paint)
            }
            paint.style = Paint.Style.FILL
        } else if (def != null && def.sheen.isNotEmpty()) {
            // 没有纹样而有光带（gold / jade）：900ms 循环光带
            val p = ((t % 900f) / 900f).coerceIn(0f, 1f)
            drawSheen(canvas, def, easeOut(p), w, h)
        }

        // ③ 扩散环（260ms 起，620ms）：对齐站点 .kb-fx-ring ——
        //    只扩到键面内（0.25→1.12），描边半透明并用 softRing 做柔边，
        //    不再是 0.25→2.7 变成 108px 硬边大圆圈。
        val pr = (t - 260f) / 620f
        if (pr in 0f..1f) {
            val p = easeOut(pr)
            val sc = 0.25f + 0.87f * p
            val a = 0.80f * (1f - p)
            curCanvas = canvas
            at(canvas, w / 2f, h / 2f, 0f, 0f, 0f, sc, sc) {
                softRing(0f, 0f, 20f * (w / 48f), mid, a, dp(2f))
            }
        }

        // ④ 粒子：长按用全量
        if (def != null) {
            val pal = Palette(mid, line, pcolorList(def), particleOf(def.particle))
            when (pal.particle) {
                PARTICLE_EMBERS -> drawEmbers(canvas, t, w, h, 7, pal)
                PARTICLE_PETALS -> drawPetals(canvas, t, w, h, 6, pal)
                PARTICLE_STARS -> drawStars(canvas, t, w, h, 7, pal)
                PARTICLE_HEART -> drawHearts(canvas, t, w, h, 6, pal)
                PARTICLE_BUBBLE -> drawBubbles(canvas, t, w, h, 6, pal)
            }
        }

        canvas.restoreToCount(save)
    }

    /** 光带斜扫：skew -18°，宽 55% 键宽，从 -140% 扫到 +260%。 */
    private fun drawSheen(canvas: Canvas, def: ThemeEffectDef, p: Float, w: Float, h: Float) {
        val stops = def.sheen.mapNotNull { s ->
            val i = s.indexOf(':')
            if (i <= 0) null
            else {
                val pos = s.substring(0, i).toFloatOrNull() ?: return@mapNotNull null
                val col = parseArgbOrNull(s.substring(i + 1)) ?: return@mapNotNull null
                pos to col
            }
        }
        val bw = 0.55f * w
        val x = -1.40f * bw + 4.00f * bw * p
        val colors: IntArray
        val pos: FloatArray
        if (stops.isEmpty()) {
            val mid = hex(def.mid)
            colors = intArrayOf(0x00FFFFFF, withAlpha(mid, 0x73), 0xD9FFFFFF.toInt(), withAlpha(mid, 0x59), 0x00FFFFFF)
            pos = floatArrayOf(0f, 0.38f, 0.55f, 0.72f, 1f)
        } else {
            colors = IntArray(stops.size + 2)
            pos = FloatArray(stops.size + 2)
            colors[0] = 0x00FFFFFF
            pos[0] = 0f
            for (i in stops.indices) {
                colors[i + 1] = stops[i].second
                pos[i + 1] = stops[i].first
            }
            colors[stops.size + 1] = 0x00FFFFFF
            pos[stops.size + 1] = 1f
        }
        paint.shader = LinearGradient(x, 0f, x + bw, 0f, colors, pos, Shader.TileMode.CLAMP)
        paint.style = Paint.Style.FILL
        val cs = canvas.save()
        canvas.translate(0f, h / 2f)
        canvas.skew(-0.325f, 0f) // tan(18°)
        canvas.translate(0f, -h / 2f)
        canvas.drawRect(x, -h, x + bw, h * 2f, paint)
        canvas.restoreToCount(cs)
        paint.shader = null
    }

    // ── 基础图形 ──────────────────────────────────────────────

    /** 光池：5 团偏心柔光叠加成的不规则光晕（与站点 .kb-fx-pool 同一套参数）。
     *  原来是居中一个椭圆径向渐变 —— 等照度线是规则椭圆，看着像被圈的形状。
     *  改成多团各自渐隐到透明：中心组亮，其余四团偏心、大小不一，
     *  叠出来的亮团没有规则轮廓，且亮度够（中心 0.95α）。 */
    private fun drawPool(canvas: Canvas, w: Float, h: Float, color: Int, scale: Float, alpha: Float) {
        if (alpha <= 0.01f) return
        val cx = w / 2f
        val cy = h / 2f
        val hi = brighten(color, 0.55f)
        // 横向基准 ux = min(w, 0.25w + 0.75h)：按“宽出去的程度”连续缩小横向占比，
        // 不做宽高比分段切换。普通键（w <= h）取到 w，与原行为完全一致；
        // 宽键每多出一份宽度只有 25% 计入基准，光晕沿长边铺开、越宽摊得越薄
        // （空格 w≈8h 时 ux≈2.75h，光晕宽 ≈3.7 倍键高，不到键宽一半）。
        // 与站点 .kb-fx-pool 的 --ux 同一公式。
        val ux = if (w <= h) w else (w * 0.25f + h * 0.75f)
        val rx0 = ux * 0.46f * scale
        val ry0 = h * 0.42f * scale
        if (rx0 <= 0f || ry0 <= 0f) return
        // dx, dy（相对键心比例）, rx, ry（相对中心团半径）, 起始 alpha 系数, 衰减终点
        glowLobe(canvas, cx, cy, rx0, ry0, hi, color, alpha * 0.95f, 0.68f)
        glowLobe(canvas, cx + ux * 0.13f * scale, cy - h * 0.08f * scale,
            rx0 * 0.78f, ry0 * 1.05f, hi, color, alpha * 0.62f, 0.70f)
        glowLobe(canvas, cx - ux * 0.13f * scale, cy + h * 0.13f * scale,
            rx0 * 0.91f, ry0 * 0.76f, hi, color, alpha * 0.55f, 0.68f)
        glowLobe(canvas, cx + ux * 0.19f * scale, cy + h * 0.17f * scale,
            rx0 * 0.61f, ry0 * 0.71f, hi, color, alpha * 0.42f, 0.72f)
        glowLobe(canvas, cx - ux * 0.20f * scale, cy - h * 0.16f * scale,
            rx0 * 0.65f, ry0 * 0.62f, hi, color, alpha * 0.55f, 0.70f)
    }
    /** 单团柔光：径向渐变 4 档衰减（0 / .30 / .50 / tail）到透明。 */
    private fun glowLobe(c: Canvas, cx: Float, cy: Float, rx: Float, ry: Float,
                         hi: Int, mid: Int, alpha: Float, tail: Float) {
        if (alpha <= 0.01f || rx <= 0f || ry <= 0f) return
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        paint.shader = RadialGradient(
            cx, cy, max(rx, ry),
            intArrayOf(
                withAlpha(hi, a),
                withAlpha(mid, (a * 0.62f).roundToInt()),
                withAlpha(mid, (a * 0.22f).roundToInt()),
                withAlpha(mid, 0)
            ),
            floatArrayOf(0f, 0.30f, 0.50f, tail),
            Shader.TileMode.CLAMP
        )
        paint.style = Paint.Style.FILL
        rect.set(cx - rx, cy - ry, cx + rx, cy + ry)
        c.drawOval(rect, paint)
        paint.shader = null
    }

    /** 以当前变换原点 (0,0) 为心的光池。 */
    private fun drawPoolCenter(canvas: Canvas, radius: Float, color: Int, mid: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        paint.shader = RadialGradient(
            0f, 0f, radius,
            intArrayOf(withAlpha(color, a), withAlpha(mid, (a * 0.6f).roundToInt()), withAlpha(mid, 0)),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        paint.style = Paint.Style.FILL
        canvas.drawCircle(0f, 0f, radius, paint)
        paint.shader = null
    }

    private fun circle(cx: Float, cy: Float, r: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        c.drawCircle(cx, cy, r, paint)
    }

    private fun strokeCircle(cx: Float, cy: Float, r: Float, color: Int, alpha: Float, width: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        c.drawCircle(cx, cy, r, paint)
        paint.style = Paint.Style.FILL
    }

    /** 柔边圆环：主描边 + 两圈更宽更淡的同心圆，硬件加速下也能做出
     *  模糊光环的观感（BlurMaskFilter 在硬件画布不生效，所以用叠圈代替）。 */
    private fun softRing(cx: Float, cy: Float, r: Float, color: Int, alpha: Float, width: Float) {
        if (alpha <= 0.01f) return
        strokeCircle(cx, cy, r, color, alpha * 0.75f, width)
        strokeCircle(cx, cy, r, color, alpha * 0.30f, width * 2.6f)
        strokeCircle(cx, cy, r, color, alpha * 0.13f, width * 5.2f)
    }
    /** 圆角条（以 0,0 为心）。 */
    private fun bar(cx: Float, cy: Float, w: Float, h: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        val r = min(w, h) / 2f
        rect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        c.drawRoundRect(rect, r, r, paint)
    }

    private fun star(cx: Float, cy: Float, r: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        c.drawPath(starPath(cx, cy, r), paint)
    }

    private fun heartShape(cx: Float, cy: Float, s: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        c.drawPath(heartPath(cx, cy, s), paint)
    }

    /** 花瓣（斜片）。 */
    private fun petal(w: Float, h: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        val p = Path()
        p.moveTo(-w, 0f)
        p.cubicTo(-w, -h * 0.9f, -w * 0.3f, -h, 0f, -h)
        p.cubicTo(w * 0.3f, -h, w, -h * 0.9f, w, 0f)
        p.cubicTo(w, h * 0.9f, w * 0.3f, h, 0f, h)
        p.cubicTo(-w * 0.3f, h, -w, h * 0.9f, -w, 0f)
        p.close()
        c.drawPath(p, paint)
    }

    /** 菱形晶柱（居中）。 */
    private fun crystal(cx: Float, cy: Float, w: Float, h: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        val p = Path()
        p.moveTo(cx, cy - h / 2f)
        p.lineTo(cx + w / 2f, cy + h * 0.26f)
        p.lineTo(cx, cy + h / 2f)
        p.lineTo(cx - w / 2f, cy + h * 0.26f)
        p.close()
        c.drawPath(p, paint)
    }

    /** 六出雪花。 */
    private fun snow(cx: Float, cy: Float, r: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1.8f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        for (i in 0 until 6) {
            val a = Math.toRadians((i * 60).toDouble())
            val ex = cx + cos(a).toFloat() * r
            val ey = cy + sin(a).toFloat() * r
            c.drawLine(cx, cy, ex, ey, paint)
            val bx = cx + cos(a).toFloat() * r * 0.62f
            val by = cy + sin(a).toFloat() * r * 0.62f
            for (s in intArrayOf(-1, 1)) {
                val ba = Math.toRadians((i * 60 + s * 40).toDouble())
                c.drawLine(bx, by, bx + cos(ba).toFloat() * r * 0.3f, by + sin(ba).toFloat() * r * 0.3f, paint)
            }
        }
        paint.style = Paint.Style.FILL
    }

    /** 音符（符头 + 符干 + 符尾）。 */
    private fun noteShape(size: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        paint.style = Paint.Style.FILL
        val hw = size * 0.4f
        rect.set(-hw, size * 0.28f, hw, size * 0.56f)
        c.drawOval(rect, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = size * 0.14f
        paint.strokeCap = Paint.Cap.ROUND
        c.drawLine(hw * 0.8f, size * 0.42f, hw * 0.8f, -size * 0.5f, paint)
        c.drawLine(hw * 0.8f, -size * 0.5f, hw * 2.0f, -size * 0.28f, paint)
        paint.style = Paint.Style.FILL
    }

    /** 电弧：从 (0,0) 朝 ang 方向射出的尖细楔形填充多边形，中途拐折一次。
     *  与站点 .pfx-bolt-arc 的 arc() 同一构造（根部粗→中点粗一半→尖端收为一点）。 */
    private fun boltArc(ang: Float, len: Float, w: Float, kink: Float, color: Int, alpha: Float) {
        if (alpha <= 0.01f) return
        val c = curCanvas ?: return
        val a = Math.toRadians(ang.toDouble())
        val ux = cos(a).toFloat()
        val uy = sin(a).toFloat()
        val px = -uy
        val py = ux
        val c1x = ux * len * 0.44f + px * kink
        val c1y = uy * len * 0.44f + py * kink
        val tx = ux * len - px * kink * 0.55f
        val ty = uy * len - py * kink * 0.55f
        val w1 = w * 0.5f
        val p = Path()
        p.moveTo(-px * w, -py * w)
        p.lineTo(c1x - px * w1, c1y - py * w1)
        p.lineTo(tx, ty)
        p.lineTo(c1x + px * w1, c1y + py * w1)
        p.lineTo(px * w, py * w)
        p.close()
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        c.drawPath(p, paint)
    }
    /** 折线描绘（dash 渐显）。 */
    private fun drawPolyline(
        canvas: Canvas, pts: FloatArray, w: Float, h: Float,
        color: Int, alpha: Float, width: Float, dashOffset: Float, dashLen: Float
    ) {
        if (alpha <= 0.01f) return
        val p = Path()
        p.moveTo(pts[0] * w / 100f, pts[1] * h / 100f)
        var i = 2
        while (i + 1 < pts.size) {
            p.lineTo(pts[i] * w / 100f, pts[i + 1] * h / 100f)
            i += 2
        }
        drawDashPath(canvas, p, color, alpha, width, dashOffset, dashLen)
    }

    private fun drawDash(
        canvas: Canvas, d: String, w: Float, h: Float,
        color: Int, alpha: Float, width: Float, dashOffset: Float, dashLen: Float
    ) {
        if (alpha <= 0.01f) return
        drawDashPath(canvas, buildSvgPath(d, w / 100f, h / 100f), color, alpha, width, dashOffset, dashLen)
    }

    private fun drawDashPath(
        canvas: Canvas, p: Path, color: Int, alpha: Float,
        width: Float, dashOffset: Float, dashLen: Float
    ) {
        measure.setPath(p, false)
        val len = measure.length
        if (len <= 0f) return
        val start = (dashOffset / dashLen * len).coerceIn(0f, len)
        seg.reset()
        measure.getSegment(start, len, seg, true)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = withAlpha(color, (alpha.coerceIn(0f, 1f) * 255f).roundToInt())
        canvas.drawPath(seg, paint)
        paint.style = Paint.Style.FILL
    }

    private fun at(
        canvas: Canvas, px: Float, py: Float,
        tx: Float, ty: Float, rot: Float, sx: Float, sy: Float,
        block: () -> Unit
    ) {
        canvas.save()
        canvas.translate(px + tx, py + ty)
        if (rot != 0f) canvas.rotate(rot)
        if (sx != 1f || sy != 1f) canvas.scale(sx, sy)
        block()
        canvas.restore()
    }

    private fun seg(t: Float, delay: Float, dur: Float): Float? {
        val p = (t - delay) / dur
        return if (p < 0f || p > 1f) null else p
    }

    private fun lerp(a: Float, b: Float, p: Float): Float = a + (b - a) * p.coerceIn(0f, 1f)

    /** 分段线性关键帧：pts = [p0,v0,p1,v1,...] */
    private fun kv(p: Float, vararg pts: Float): Float {
        if (p <= pts[0]) return pts[1]
        var i = 2
        while (i + 1 < pts.size) {
            if (p <= pts[i]) {
                val t0 = pts[i - 2]
                val v0 = pts[i - 1]
                val t1 = pts[i]
                val v1 = pts[i + 1]
                return if (t1 == t0) v1 else v0 + (v1 - v0) * (p - t0) / (t1 - t0)
            }
            i += 2
        }
        return pts[pts.size - 1]
    }

    // ── 粒子（长按的确定性布局） ─────────────────────────────

    private data class Palette(val mid: Int, val line: Int, val particles: IntArray, val particle: Int)

    private fun pcolorList(def: ThemeEffectDef): IntArray {
        val list = def.pcolors.mapNotNull { parseArgbOrNull(it) }
        return if (list.isEmpty()) intArrayOf(hex(def.mid)) else list.toIntArray()
    }

    private fun particleOf(name: String): Int = when (name) {
        "ember" -> PARTICLE_EMBERS
        "petal" -> PARTICLE_PETALS
        "star" -> PARTICLE_STARS
        "heart" -> PARTICLE_HEART
        "bubble" -> PARTICLE_BUBBLE
        else -> PARTICLE_NONE
    }

    private fun drawEmbers(canvas: Canvas, t: Float, w: Float, h: Float, count: Int, pal: Palette) {
        val period = 900f
        paint.style = Paint.Style.FILL
        for (i in 0 until min(count, EMBER_LAYOUT.size)) {
            val l = EMBER_LAYOUT[i]
            val e = ((t - l.delay) % period + period) % period / period
            val alpha = (if (e < 0.15f) e / 0.15f else 1f - (e - 0.15f) / 0.85f).coerceIn(0f, 1f)
            val x = w * l.left / 100f + l.drift / 100f * w * e
            val y = h * 0.88f - h * 0.42f * e
            val r = l.size / 100f * h * 0.9f + dp(1f)
            paint.color = withAlpha(pal.particles[i % pal.particles.size], (alpha * 255f).roundToInt())
            canvas.drawCircle(x, y, r, paint)
        }
    }

    private fun drawPetals(canvas: Canvas, t: Float, w: Float, h: Float, count: Int, pal: Palette) {
        val period = 1500f
        paint.style = Paint.Style.FILL
        for (i in 0 until min(count, PETAL_LAYOUT.size)) {
            val l = PETAL_LAYOUT[i]
            val e = ((t - l.delay) % period + period) % period / period
            val alpha = (if (e < 0.2f) e / 0.2f else 1f - (e - 0.2f) / 0.8f).coerceIn(0f, 1f)
            val x = w * l.left / 100f + l.drift / 100f * w * e
            val y = h * l.top / 100f - h * 0.05f + h * 0.55f * e
            val r = l.size / 100f * h * 0.75f + dp(1.5f)
            paint.color = withAlpha(pal.particles[i % pal.particles.size], (alpha * 255f).roundToInt())
            val cs = canvas.save()
            canvas.rotate(150f * e, x, y)
            canvas.drawRoundRect(x - r, y - r * 0.6f, x + r, y + r * 0.6f, r * 0.9f, r * 0.9f, paint)
            canvas.restoreToCount(cs)
        }
    }

    private fun drawStars(canvas: Canvas, t: Float, w: Float, h: Float, count: Int, pal: Palette) {
        val period = 1100f
        paint.style = Paint.Style.FILL
        for (i in 0 until min(count, STAR_LAYOUT.size)) {
            val l = STAR_LAYOUT[i]
            val e = ((t - l.delay) % period + period) % period / period
            val k = 0.5f - 0.5f * cos(2 * Math.PI * e).toFloat()
            val sc = 0.35f + 0.80f * k
            val alpha = 0.2f + 0.8f * k
            val cx = w * l.left / 100f
            val cy = h * l.top / 100f
            val r = l.size / 100f * h * 0.8f * sc + dp(1.5f)
            paint.color = withAlpha(pal.particles[i % pal.particles.size], (alpha * 255f).roundToInt())
            val cs = canvas.save()
            canvas.rotate(45f * e, cx, cy)
            canvas.drawPath(starPath(cx, cy, r), paint)
            canvas.restoreToCount(cs)
        }
    }

    private fun drawHearts(canvas: Canvas, t: Float, w: Float, h: Float, count: Int, pal: Palette) {
        val period = 1150f
        paint.style = Paint.Style.FILL
        for (i in 0 until min(count, PETAL_LAYOUT.size)) {
            val l = PETAL_LAYOUT[i]
            val e = ((t - l.delay) % period + period) % period / period
            val alpha = (if (e < 0.18f) e / 0.18f else 1f - (e - 0.18f) / 0.82f).coerceIn(0f, 1f)
            val cx = w * l.left / 100f + l.drift / 100f * w * e
            val cy = h * 0.86f - h * 0.40f * e
            val size = (l.size + 2f) / 100f * h * 0.85f + dp(1.5f)
            paint.color = withAlpha(pal.particles[i % pal.particles.size], (alpha * 255f).roundToInt())
            val cs = canvas.save()
            canvas.rotate(-6f + 14f * e, cx, cy)
            canvas.drawPath(heartPath(cx, cy, size), paint)
            canvas.restoreToCount(cs)
        }
    }

    private fun drawBubbles(canvas: Canvas, t: Float, w: Float, h: Float, count: Int, pal: Palette) {
        val period = 1200f
        for (i in 0 until min(count, PETAL_LAYOUT.size)) {
            val l = PETAL_LAYOUT[i]
            val e = ((t - l.delay) % period + period) % period / period
            val alpha = (if (e < 0.18f) e / 0.18f else 1f - (e - 0.18f) / 0.82f).coerceIn(0f, 1f)
            val cx = w * l.left / 100f + l.drift / 100f * w * e
            val cy = h * 0.88f - h * 0.42f * e
            val r = (l.size + 3f) / 100f * h * 0.55f + dp(1.5f)
            val a = (alpha * 255f).roundToInt()
            paint.style = Paint.Style.FILL
            paint.shader = RadialGradient(
                cx - r * 0.36f, cy - r * 0.40f, r * 1.4f,
                intArrayOf(
                    withAlpha(0xFFFFFFFF.toInt(), a),
                    withAlpha(0xFFA0E1FF.toInt(), (a * 0.35f).roundToInt()),
                    withAlpha(0xFF5ABEFF.toInt(), (a * 0.12f).roundToInt())
                ),
                floatArrayOf(0f, 0.45f, 0.78f), Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, r, paint)
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1.1f)
            paint.color = withAlpha(0xFFCDF2FF.toInt(), (a * 0.8f).roundToInt())
            canvas.drawCircle(cx, cy, r, paint)
            paint.style = Paint.Style.FILL
        }
    }

    private fun starPath(cx: Float, cy: Float, r: Float): Path {
        val p = Path()
        p.moveTo(cx, cy - r)
        p.lineTo(cx + r * 0.24f, cy - r * 0.24f)
        p.lineTo(cx + r, cy)
        p.lineTo(cx + r * 0.24f, cy + r * 0.24f)
        p.lineTo(cx, cy + r)
        p.lineTo(cx - r * 0.24f, cy + r * 0.24f)
        p.lineTo(cx - r, cy)
        p.lineTo(cx - r * 0.24f, cy - r * 0.24f)
        p.close()
        return p
    }

    private fun heartPath(cx: Float, cy: Float, s: Float): Path {
        val p = Path()
        // clip-path: polygon(50% 100%, 0 38%, 12% 8%, 38% 0, 50% 16%, 62% 0, 88% 8%, 100% 38%)
        val pts = floatArrayOf(
            0.50f, 1.00f, 0.00f, 0.38f, 0.12f, 0.08f, 0.38f, 0.00f,
            0.50f, 0.16f, 0.62f, 0.00f, 0.88f, 0.08f, 1.00f, 0.38f
        )
        p.moveTo(cx + (pts[0] - 0.5f) * s, cy + (pts[1] - 0.5f) * s)
        var i = 2
        while (i < pts.size) {
            p.lineTo(cx + (pts[i] - 0.5f) * s, cy + (pts[i + 1] - 0.5f) * s)
            i += 2
        }
        p.close()
        return p
    }

    // ── 工具 ─────────────────────────────────────────────────

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    private fun easeOut(p: Float): Float = 1f - (1f - p) * (1f - p) * (1f - p)

    /** "#RRGGBB" → 不透明 ARGB int */
    private fun hex(v: String): Int = parseArgbOrNull(v) ?: 0xFF8A5FE8.toInt()

    private fun brighten(color: Int, k: Float): Int {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        val rr = (r + (255 - r) * k).roundToInt().coerceIn(0, 255)
        val gg = (g + (255 - g) * k).roundToInt().coerceIn(0, 255)
        val bb = (b + (255 - b) * k).roundToInt().coerceIn(0, 255)
        return Color.rgb(rr, gg, bb)
    }

    /** "#RRGGBB" 或 "#AARRGGBB" → ARGB int（不可解析返回 null） */
    private fun parseArgbOrNull(v: String): Int? {
        val s = v.trim().removePrefix("#")
        return try {
            when (s.length) {
                6 -> (0xFF000000.toInt()) or s.toInt(16)
                8 -> s.toLong(16).toInt()
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 100×100 坐标系 SVG 路径（M / L / C / Q / Z）→ Path，按 (sx, sy) 缩放。 */
    private fun buildSvgPath(d: String, sx: Float, sy: Float): Path {
        val p = Path()
        val tokens = d.replace(Regex("([MLCQZ])"), " $1 ").replace(",", " ").trim().split(Regex("\\s+"))
        var i = 0
        var cmd = ' '
        fun num(): Float = tokens[i++].toFloat()
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.isEmpty()) { i++; continue }
            if (tok[0].isLetter()) {
                cmd = tok[0]
                i++
                if (cmd == 'Z') {
                    p.close()
                    continue
                }
            }
            when (cmd) {
                'M' -> {
                    p.moveTo(num() * sx, num() * sy)
                    cmd = 'L'
                }
                'L' -> p.lineTo(num() * sx, num() * sy)
                'C' -> {
                    val x1 = num() * sx; val y1 = num() * sy
                    val x2 = num() * sx; val y2 = num() * sy
                    val x3 = num() * sx; val y3 = num() * sy
                    p.cubicTo(x1, y1, x2, y2, x3, y3)
                }
                'Q' -> {
                    val x1 = num() * sx; val y1 = num() * sy
                    val x2 = num() * sx; val y2 = num() * sy
                    p.quadTo(x1, y1, x2, y2)
                }
                else -> i++
            }
        }
        return p
    }

    companion object {
        private const val PARTICLE_NONE = 0
        private const val PARTICLE_EMBERS = 1
        private const val PARTICLE_PETALS = 2
        private const val PARTICLE_STARS = 3
        private const val PARTICLE_HEART = 4
        private const val PARTICLE_BUBBLE = 5

        /**
         * 兜底特效名：普通主题（无 advanced 块）或未定义家族。
         * 只画光池（色 = accentColor）。
         */
        const val FX_FALLBACK = "__fallback__"
        /** 新十形态名（走 palette 取色的那一批）。 */
        private val NEW_PRESS_SHAPES = setOf(
            "collapse", "rewind", "shatter", "dragonbreath", "fullbloom",
            "stormcloud", "wavecrash", "gostone", "spotlight", "sunset"
        )

        /** 设计站 PFX_DIRS：九向（角度°/距离，48px 键高基准） */
        private val PFX_DIRS = arrayOf(
            floatArrayOf(-90f, 30f), floatArrayOf(-45f, 34f), floatArrayOf(0f, 30f),
            floatArrayOf(45f, 32f), floatArrayOf(90f, 28f), floatArrayOf(135f, 32f),
            floatArrayOf(180f, 30f), floatArrayOf(-135f, 34f), floatArrayOf(20f, 38f)
        )

        private val PATH_DELAYS = listOf(0, 80, 150, 220, 290, 340, 390)

        private data class Ember(val left: Float, val delay: Float, val size: Float, val drift: Float)
        private data class Petal(val left: Float, val top: Float, val delay: Float, val size: Float, val drift: Float)
        private data class Star(val left: Float, val top: Float, val delay: Float, val size: Float)

        private val EMBER_LAYOUT = listOf(
            Ember(22f, 0f, 4f, -6f), Ember(38f, 180f, 3f, 4f), Ember(52f, 60f, 5f, -3f),
            Ember(66f, 260f, 3f, 7f), Ember(78f, 120f, 4f, -8f), Ember(30f, 420f, 3f, 5f),
            Ember(60f, 520f, 4f, -5f),
        )
        private val PETAL_LAYOUT = listOf(
            Petal(14f, 6f, 0f, 9f, 10f), Petal(32f, 0f, 350f, 7f, -8f),
            Petal(52f, 8f, 150f, 10f, 12f), Petal(70f, 2f, 500f, 8f, -10f),
            Petal(84f, 10f, 250f, 7f, 6f), Petal(44f, 0f, 700f, 8f, -12f),
        )
        private val STAR_LAYOUT = listOf(
            Star(20f, 28f, 0f, 10f), Star(42f, 18f, 220f, 8f), Star(63f, 30f, 90f, 12f),
            Star(82f, 20f, 340f, 8f), Star(30f, 64f, 450f, 8f), Star(70f, 68f, 160f, 10f),
            Star(52f, 48f, 600f, 7f),
        )
    }
}