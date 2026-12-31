/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import androidx.annotation.Keep

/**
 * 桌宠渲染层：铺满键盘的一层 View，只画桌宠与它的气泡。
 *
 * ## 为什么自己画而不是用 ImageView
 *
 * 桌宠的每一帧是图集里的一个矩形（`frames: [[x,y,w,h,ms], …]`）。
 * 用 ImageView + ClipDrawable 拼帧要做一堆补丁动画，而且「换一帧」要重建 drawable；
 * 直接在 Canvas 上 `drawBitmap(atlas, srcRect, dstRect, paint)` 就是一行，
 * 还顺带把 `imageSmoothingEnabled=false`（像素风放大必须关闭平滑）说清楚。
 *
 * ## 触摸
 *
 * 它铺满键盘，但只在桌宠那一小块上消费触摸（onTouchEvent 返回 true），
 * 其余点透：触摸继续落到按键上（与 KeyboardFxOverlay 同一思路）。
 *
 * 【现在它垫在键帽之下】z 序上它排在按键层之下（用户要求「桌宠在下层」），
 * 正常分发轮不到它，所以真正把触摸送过来的是 `InputView.dispatchTouchEvent`：
 * 它先用 [hitTest] 问一句命中没有，命中就把整条手势直送本层。
 *
 * ## 生命周期
 *
 * 跟着键盘活：InputView 建时 `attach`，detach 时停动画循环。
 * 桌宠状态不在这里——它在 [EnhancePet]（单例），所以工具改了心情，
 * 这一层下一次 draw 就自动看到。
 */
class EnhancePetView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    /** 当前主题的图集（按帧解码，绝不整张解——整张 6144×12800 会直接崩 Canvas） */
    private var atlas: EnhanceAtlasSource? = null
    private var atlasPath: String? = null

    /**
     * 播放器跟着 manifest 走：**不能 lazy**。
     *
     * 【为什么】`lazy` 会在第一次访问时把当时的 manifest 记死。而桌宠的 manifest 是
     * 「主题装上之后」才有的（View 可能先建、后装主题），懒初始化拿到的会是一份空表，
     * 之后所有动画都播不出来且无从恢复。改成一个可重建的 var，reload() 时按
     * 最新 manifest 重建。
     */
    private var player: EnhanceFrames.Player? = null
    private var playerManifest: EnhanceFrames.Manifest? = null

    private fun ensurePlayer(): EnhanceFrames.Player? {
        val m = EnhancePet.config()?.manifest ?: return null
        val p = player
        if (p != null && playerManifest === m) return p
        val fresh = EnhanceFrames.Player(m)
        // 同一动作最多循环 5 遍 → 留在末帧，不无限播（用户要求）
        fresh.maxLoops = PET_MAX_LOOPS
        player = fresh
        playerManifest = m
        // 待机动作跟着当前这套衣服走（换装后默认动作是该套里 pri 最低那条）
        val def = EnhancePet.defaultAction() ?: m.defaultAction
        val anim = def?.let { m.action(it)?.anim }
        if (anim != null) fresh.play(anim)
        return fresh
    }

    private var lastFrameAt = 0L
    private var lastDecayAt = 0L
    private var running = false

    // 屏幕上的桌宠矩形（用于命中测试）——每帧算出来
    private val petRect = Rect()
    /** 空格键在本层坐标系里的矩形（每帧刷新）：桌宠站位的锚点 */
    private val spaceRect = Rect()

    /**
     * 桌宠的常态锚点（空格键没有台词时的位置）。
     *
     * 台词写在空格键上会把那一行的尺寸顶动几 dp，锚点若每帧重算，桌宠就跟着上下跳。
     * 所以只在「没有台词」时刷新这个锚点，有台词时沿用它（见 onDraw 第 3 步）。
     */
    private var stableAx = 0f
    private var stableAy = 0f
    private var hasStableAnchor = false

    private val bmpPaint = Paint().apply {
        isFilterBitmap = false   // 像素风：关闭平滑（nearest）
        isAntiAlias = false
    }
    private val bubbleBg = Paint().apply {
        isAntiAlias = true
        color = 0xE6202020.toInt()
    }
    private val bubbleText = Paint().apply {
        isAntiAlias = true
        color = Color.WHITE
        textSize = 12f * resources.displayMetrics.scaledDensity
        typeface = Typeface.DEFAULT
    }
    private val bubbleBorder = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x55FFFFFF
    }

    private val onChange = EnhancePet.OnChangeListener { postInvalidateOnAnimation() }

    init {
        isClickable = false
        isFocusable = false
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    private fun manifest(): EnhanceFrames.Manifest =
        EnhancePet.config()?.manifest ?: EnhanceFrames.Manifest("", 0, 0, "", emptyMap(), emptyMap())

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        EnhancePet.addListener(onChange)
        startLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        EnhancePet.removeListener(onChange)
        super.onDetachedFromWindow()
    }

    /** 主题换过之后（EnhanceHost 装上了新桌宠）→ 重置图集与播放器 */
    fun reload() {
        val cfg = EnhancePet.config() ?: run {
            atlas?.recycle()
            atlas = null
            atlasPath = null
            invalidate()
            return
        }
        val names = themeEnhanceFiles()
        val imgName = cfg.manifest.imagePath
        val path = names[imgName]
        if (path == null || !java.io.File(path).isFile) {
            // manifest 里的 imagePath 可能是包内名；没写就退回 enhanceFiles 里唯一的 webp
            val fallback = names.entries.firstOrNull { it.key.endsWith(".webp") }?.value
            if (fallback == null || !java.io.File(fallback).isFile) {
                atlas?.recycle()
                atlas = null
                atlasPath = null
                invalidate()
                return
            }
            loadAtlas(fallback)
            return
        }
        loadAtlas(path)
    }

    private fun loadAtlas(path: String) {
        if (path == atlasPath && atlas != null) return
        atlasPath = path
        // 先放掉旧图集（后台解码结果），再建新的
        atlas?.recycle()
        val src = EnhanceAtlasSource(path)
        // 解码在后台线程，解完通知本层重画（没解完 draw 会跳过这一帧）
        src.onReady = { postInvalidateOnAnimation() }
        atlas = src
        ensurePlayer()
        invalidate()
    }

    /** 当前主题落盘后的文件表（文件名 → 绝对路径） */
    private var files: Map<String, String> = emptyMap()

    fun setEnhanceFiles(f: Map<String, String>) {
        files = f
    }

    private fun themeEnhanceFiles(): Map<String, String> = files

    // ── 动画循环 ──

    private fun startLoop() {
        if (running) return
        running = true
        lastFrameAt = System.currentTimeMillis()
        lastDecayAt = lastFrameAt
        postOnAnimation(frameTick)
    }

    private fun stopLoop() {
        running = false
        removeCallbacks(frameTick)
    }

    /**
     * 台词画成气泡（而不是写到空格键上）。
     *
     * 【为什么要这个开关】主键盘里台词写在空格键上（[PetSpaceBar] 把空格键当显示屏）。
     * 但预览键盘（混搭页）是整块缩小的，空格键在缩放后只有几 px，字完全看不见；
     * 而且预览键盘是只读的，不该被改写键位文字。预览里让台词走气泡才看得见。
     */
    var bubbleMode: Boolean = false

    private val frameTick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = System.currentTimeMillis()
            val dt = (now - lastFrameAt).coerceIn(0L, 120L)
            lastFrameAt = now
            if (EnhancePet.isActive()) {
                ensurePlayer()?.tick(dt.toFloat())
                // 状态的时间流逝：每秒推进一次（站点版是每帧 dt，这里粗一点，够了）
                val dtSec = (now - lastDecayAt) / 1000f
                if (dtSec >= 1f) {
                    lastDecayAt = now
                    EnhancePet.decay(dtSec)
                }
                EnhancePet.expireLine()
                // 台词显示在空格键上（空格键 = 台词屏；有它在就不另画气泡）
                // 预览模式（bubbleMode）不写空格键，改由 onDraw 画气泡
                if (!bubbleMode) PetSpaceBar.show(EnhancePet.line)
                // 自主发言：到点自己在空闲态说一句（不依赖 agent 调用）
                EnhancePet.autoSayTick()
            }
            invalidate()
            postOnAnimation(this)
        }
    }

    // ── 绘制 ──

    override fun onDraw(canvas: Canvas) {
        val cfg = EnhancePet.config() ?: return
        val source = atlas ?: return
        val man = cfg.manifest

        // 1) 帧
        val pl = ensurePlayer() ?: return
        val animName = man.action(EnhancePet.action)?.anim ?: man.defaultAction?.let { man.action(it)?.anim }
        if (animName != null && pl.animName != animName) pl.play(animName)
        val frame = pl.frame() ?: return
        val cellW = frame.w
        val cellH = frame.h
        if (cellW <= 0 || cellH <= 0) return

        // 2) 缩放：图集一个像素 → 屏幕几个像素。
        //    scale 是主题给的「桌宠大小倍率」，再乘一个把 24px 帧放大到可读尺寸的基准。
        val base = (resources.displayMetrics.density * 2f).coerceAtLeast(1f)
        var scale = base * cfg.scale.coerceIn(0.5f, 4f)
        var drawW = (cellW * scale).toInt()
        var drawH = (cellH * scale).toInt()
        // 【尺寸约束·pet-lab 同款】站点版把帧缩放到画布尺寸（cv.width/height），
        // 不无限放大。这里同理：绘制尺寸必须完整落在输入法屏幕内——
        // 帧本身就大（512/1024px）要能缩进来，小帧放大也不许超出屏幕，
        // 否则 Canvas 会因位图过大闪退（"trying to draw too large bitmap"）。
        //
        // 【为什么要压到 38%/40%】只钳「不超屏」时，512px 的帧会顶到整屏宽，
        // 桌宠直接盖住候选栏。这里再给一道「占屏上限」：高 ≤ 38% 屏高、
        // 宽 ≤ 40% 屏宽——桌宠只在空格键附近露个身，候选照常看得见。
        val maxW = (width * PET_MAX_WIDTH_RATIO).toInt()
        val maxH = (height * PET_MAX_HEIGHT_RATIO).toInt()
        if (drawW > width || drawH > height || drawW > maxW || drawH > maxH) {
            val limW = minOf(width, maxW)
            val limH = minOf(height, maxH)
            val shrink = minOf(limW.toFloat() / drawW, limH.toFloat() / drawH)
            drawW = (drawW * shrink).toInt()
            drawH = (drawH * shrink).toInt()
            scale *= shrink
        }

        // 3) 位置：站在空格键上 1/4 处（站点版「空格键上 1/4 定位」）。
        //    空格键不在（数字/符号键盘）→ 退回本层底部中央，桌宠不会消失。
        //    锚点是「空格键水平 1/4 处 + 空格键上沿」，桌宠脚底落在那里。
        //
        //    【台词不许挤动桌宠】台词是写在空格键上的（字号 13→9.5dp、行数 1→2），
        //    空格键所在那一行的尺寸会因此抽动，空格键上沿跟着上下跑几 dp，
        //    桌宠就跟着跳。所以：没有台词时才刷新锚点（那就是键盘的常态位置），
        //    有台词时沿用常态锚点——台词怎么变，桌宠一格都不动。
        val sp = spaceRect
        val ax: Float
        val ay: Float
        val spaceOnScreen = PetSpaceBar.boundsIn(this, sp)
        val lineShowing = !EnhancePet.line.isNullOrEmpty()
        if (spaceOnScreen) {
            if (!lineShowing || !hasStableAnchor) {
                stableAx = sp.left + sp.width() * 0.25f
                // 默认站位：脚底落在空格键 75% 高度处（用户指定）
                stableAy = sp.top + sp.height() * 0.75f
                hasStableAnchor = true
            }
            ax = stableAx
            ay = stableAy
        } else {
            hasStableAnchor = false
            ax = width / 2f
            ay = height - 4f * density
        }
        val cx = ax + EnhancePet.offsetXDp * density
        val cy = ay - drawH / 2f + EnhancePet.offsetYDp * density
        val left = (cx - drawW / 2f).toInt()
        val top = (cy - drawH / 2f).toInt()
        petRect.set(left, top, left + drawW, top + drawH)

        // 主题可指定插值方式：nearest（像素风，默认）关平滑，其余开平滑
        bmpPaint.isFilterBitmap = cfg.interpolate != "nearest"

        val piece = source.frame(frame) ?: return
        val dst = Rect(petRect)
        canvas.drawBitmap(piece.bitmap, piece.src, dst, bmpPaint)

        // 4) 台词：有空格键显示屏就写在空格键上（无气泡）；空格键不在时才退回浮气泡
        //    预览（bubbleMode）不写空格键 —— 预览键盘键位是只读的，且缩放后字看不见
        val line = EnhancePet.line
        if (!line.isNullOrEmpty() && (bubbleMode || !spaceOnScreen)) drawBubble(canvas, line, petRect)
    }

    private fun drawBubble(canvas: Canvas, text: String, anchor: Rect) {
        val maxW = (width * 0.62f).toInt()
        // 简单折行：按可用宽度切
        val lines = wrap(text, bubbleText, maxW - 16 * density)
        val lineH = bubbleText.textSize * 1.35f
        val boxW = (lines.maxOfOrNull { bubbleText.measureText(it) } ?: 0f) + 16 * density
        val boxH = lineH * lines.size + 12 * density
        var x = anchor.centerX() - boxW / 2f
        x = x.coerceIn(4 * density, width - boxW - 4 * density)
        var y = anchor.top - boxH - 6 * density
        if (y < 0) y = anchor.bottom + 6 * density
        val r = 6 * density
        val rect = android.graphics.RectF(x, y, x + boxW, y + boxH)
        canvas.drawRoundRect(rect, r, r, bubbleBg)
        canvas.drawRoundRect(rect, r, r, bubbleBorder)
        var ty = y + 6 * density + bubbleText.textSize
        for (ln in lines) {
            canvas.drawText(ln, x + 8 * density, ty, bubbleText)
            ty += lineH
        }
    }

    private fun wrap(text: String, paint: Paint, maxW: Float): List<String> {
        if (maxW <= 0) return listOf(text)
        val out = ArrayList<String>()
        var cur = StringBuilder()
        for (ch in text) {
            cur.append(ch)
            if (paint.measureText(cur.toString()) > maxW) {
                cur.deleteCharAt(cur.length - 1)
                if (cur.isNotEmpty()) out.add(cur.toString())
                cur = StringBuilder().append(ch)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out.ifEmpty { listOf(text) }
    }

    // ── 触摸：只在桌宠身上消费 ──
    private var downY = 0f
    private var downX = 0f
    private var downAt = 0L
    /** 上一组 MOVE 坐标（拖拽时算增量） */
    private var lastX = 0f
    private var lastY = 0f
    /** 已进入拖拽（MOVE 超阈值后置位；置位后抬起不再算点按） */
    private var dragging = false
    /** 长按已触发（置位后抬起不再算点按） */
    private var longPressed = false
    /** 上次点按时刻（双击检测，网页 dblclick 300ms 窗口同款） */
    private var lastTapAt = 0L
    private val longPressRunnable = Runnable {
        if (dragging) return@Runnable
        longPressed = true
        // 网页 hover tooltip 的移动端等价物：长按冒状态卡
        EnhancePet.speak(EnhancePet.statusLine(), 3200L)
    }
    /**
     * 命中判定（坐标是本 View 坐标系里的点）。
     *
     * 【为什么公开出来】这一层现在垫在键帽之下，触摸本来轮不到它（键帽先收）；
     * 所以 InputView 在 dispatchTouchEvent 里先问一句「这一下点到桌宠了吗」，
     * 是就直送过来，不让下面的键吃掉。
     */
    fun hitTest(x: Float, y: Float): Boolean {
        if (!EnhancePet.isActive()) return false
        // 还没画过一帧（petRect 是 0,0,0,0）→ 不算命中，别把左上角那一块吃掉
        if (petRect.isEmpty) return false
        // 放大命中区一点点，手指才点得中 16×16 的像素小人
        val slop = 8 * density
        return x >= petRect.left - slop && x <= petRect.right + slop &&
            y >= petRect.top - slop && y <= petRect.bottom + slop
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!EnhancePet.isActive()) return false
        val x = event.x
        val y = event.y
        val slop = 8 * density
        val hit = hitTest(x, y)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!hit) return false
                downX = x; downY = y; lastX = x; lastY = y
                downAt = System.currentTimeMillis()
                dragging = false; longPressed = false
                handler.removeCallbacks(longPressRunnable)
                handler.postDelayed(longPressRunnable, 650L)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!hit && !dragging) return false
                val dx = x - downX
                val dy = y - downY
                if (!dragging && (kotlin.math.abs(dx) > 20 * density || kotlin.math.abs(dy) > 20 * density)) {
                    dragging = true
                    handler.removeCallbacks(longPressRunnable)
                }
                if (dragging) {
                    // 网页 drag & drop 的对应物：增量换算成 dp 挪模型（View 每帧从模型读位置）
                    val ddx = (x - lastX) / density
                    val ddy = (y - lastY) / density
                    if (kotlin.math.abs(ddx) >= 0.5f || kotlin.math.abs(ddy) >= 0.5f) {
                        EnhancePet.moveBy(ddx, ddy)
                        lastX = x; lastY = y
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                val elapsed = System.currentTimeMillis() - downAt
                if (!dragging && !longPressed && elapsed < 1200) {
                    val dy = event.y - downY
                    if (dy < -24 * density) {
                        // 上划 = 摸头（与站点版一致）
                        EnhancePet.patHead()
                    } else {
                        // 双击彩蛋；单击 = 戳
                        val now = System.currentTimeMillis()
                        if (now - lastTapAt < 300) {
                            lastTapAt = 0L
                            EnhancePet.doubleTap()
                        } else {
                            lastTapAt = now
                            EnhancePet.tap()
                        }
                    }
                }
                dragging = false; longPressed = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                dragging = false; longPressed = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 桌宠当前中心点（供 InputView 等计算锚点；也供调试） */
    @Keep
    fun petBounds(): Rect = Rect(petRect)

    companion object {
        /** 桌宠占屏上限（宽/高比）：再大就压住候选栏；用户要求“×2”后取 0.80/0.76。 */
        const val PET_MAX_WIDTH_RATIO = 0.80f
        const val PET_MAX_HEIGHT_RATIO = 0.76f
        /** 同一动作最多循环几遍 */
        const val PET_MAX_LOOPS = 5
    }
}