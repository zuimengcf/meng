/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 图集按帧读取器：**后台线程一次性降采样解码整张图集**，取帧只是算个矩形。
 *
 * 【为什么不再用 BitmapRegionDecoder 按帧解】
 * 桌宠/动画图集是 512px 一格、几十格拼成的大图（实测 6144×12800 = 314MB 整张）。
 * 上一版用 `decodeRegion` 每帧只解一格——但 WebP 的 region 解码在 Android 上
 * 并不走「只解这一格」的快速路径：每次都要把整张 314MB 解一遍。每帧一次整图
 * 解码 → 加载极慢，内存还随时爆。
 *
 * 现在改成：**后台线程只解一次**（按 `inSampleSize` 降到能塞进内存的尺寸），
 * 之后每一帧只是从这张降采样图上取一块矩形——纯算术，零解码。
 *
 * 【为什么是降采样而不是原尺寸】原尺寸 314MB 根本进不了 Canvas（会
 * `trying to draw too large bitmap` 闪退，这是上一版的崩溃原因）。而桌宠屏幕上
 * 也就画 200–400px 宽，降到 ≤2048 边长完全够看。
 *
 * 【线程】构造即启动后台解码，[frame] **不阻塞**：没解完返回 null（调用方直接
 * 跳过这一帧）；解完通过 [onReady] 通知视图 invalidate 重画。
 */
class EnhanceAtlasSource(private val path: String) {

    /** 一帧的解码结果：在哪张图上、取哪块矩形。 */
    class Piece(val bitmap: Bitmap, val src: Rect)

    @Volatile
    private var scaled: Bitmap? = null
    @Volatile
    private var sample = 1
    @Volatile
    private var cancelled = false

    /** 解码完成回调（在主线程调用，用来 invalidate 视图）。 */
    @Volatile
    var onReady: (() -> Unit)? = null

    private val latch = CountDownLatch(1)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 有没有可用的降采样图 */
    val ready: Boolean get() = scaled != null

    init {
        Thread({
            try {
                decode()
            } catch (t: Throwable) {
                // 解不出来就是没有桌宠（不能把键盘拖垮）
            } finally {
                latch.countDown()
                val cb = onReady
                if (cb != null && !cancelled) mainHandler.post { cb() }
            }
        }, "EnhanceAtlas-decode").apply { isDaemon = true }.start()
    }

    private fun decode() {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(path, bounds) }
        val w0 = bounds.outWidth
        val h0 = bounds.outHeight
        if (w0 <= 0 || h0 <= 0) return
        var s = 1
        while (w0 / s > MAX_EDGE || h0 / s > MAX_EDGE ||
            (w0 / s).toLong() * (h0 / s) > MAX_PIXELS
        ) s *= 2
        sample = s
        var bmp = decodeSampled(s)
        // 内存不够（OOM）就退一档采样率再试一次，宁可糊也不能没桌宠
        if (bmp == null) {
            val s2 = s * 2
            sample = s2
            bmp = decodeSampled(s2)
        }
        if (bmp == null) return
        if (cancelled) {
            bmp.recycle()
            return
        }
        scaled = bmp
    }

    private fun decodeSampled(s: Int): Bitmap? = runCatching {
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
            inSampleSize = s
            inPreferredConfig = Bitmap.Config.ARGB_8888
        })
    }.getOrNull()

    /**
     * 取一帧；还没解完 / 解失败返回 null（调用方直接 return，别崩）。
     *
     * 这里**只算矩形**，不碰解码——所以每帧调用都是 O(1)。
     */
    fun frame(f: EnhanceFrames.Frame): Piece? {
        if (f.w <= 0 || f.h <= 0) return null
        val s = scaled ?: return null
        val bp = sample
        val src = Rect(f.x / bp, f.y / bp, (f.x + f.w) / bp, (f.y + f.h) / bp)
        if (src.width() <= 0 || src.height() <= 0) return null
        // 夹到图内：降采样取整后右/下边界可能超出 1px
        src.left = src.left.coerceIn(0, s.width - 1)
        src.top = src.top.coerceIn(0, s.height - 1)
        src.right = src.right.coerceIn(src.left + 1, s.width)
        src.bottom = src.bottom.coerceIn(src.top + 1, s.height)
        return Piece(s, src)
    }

    /**
     * 阻塞等待解码完成（最多 [timeoutMs]）后取一帧。
     *
     * 给「缩略图」之类必须同步拿到一张图的调用点用；主渲染路径不要用这个。
     */
    fun frameBlocking(f: EnhanceFrames.Frame, timeoutMs: Long = 2000L): Piece? {
        if (scaled == null) {
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        }
        return frame(f)
    }

    /** 释放（换主题/卸载时调）。 */
    fun recycle() {
        cancelled = true
        onReady = null
        scaled?.let { runCatching { if (!it.isRecycled) it.recycle() } }
        scaled = null
        latch.countDown()
    }

    private companion object {
        /** 降采样上限：单边与总像素（避免撞 Canvas 100MB 限制）
         *  6144×12800 的图集：s=4 → 1536×3200 ≈ 19.6MB，留一点清晰度 */
        const val MAX_EDGE = 4096
        const val MAX_PIXELS = 8_000_000L
    }
}