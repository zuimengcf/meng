/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.ViewOutlineProvider
import org.fcitx.fcitx5.android.utils.appContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * 高级主题的图片键帽：6 种风格 × 4 种宽度。
 *
 * 文件命名与「输入法主题资源包」一致：
 *   keycap-<style>.webp (letter 360×480) · keycap-<style>-wide.webp (900×480)
 *   · keycap-<style>-accent.webp (900×480) · keycap-<style>-space.webp (1440×480)
 */
object KeycapImages {

    val STYLES = listOf("flame", "gold", "ice", "sakura", "jade", "nebula", "qinghua", "muse")
    val KINDS = listOf("letter", "wide", "accent", "space")

    /** 键帽图文件名：风格 + 宽度变体 → keycap-flame.webp 等。 */
    fun fileNameFor(style: String, kind: String): String =
        if (kind == "letter") "keycap-$style.webp" else "keycap-$style-$kind.webp"

    /** 所有键帽文件名（供 ThemeFilesManager 识别 zip 内条目）。 */
    val ALL_FILES: Set<String> = STYLES.flatMap { style ->
        KINDS.map { kind -> fileNameFor(style, kind) }
    }.toSet()

    /**
     * 内置 drawable 资源名 → 资源包图标名（icons 目录下的 SVG）。
     * 没列出的图标继续用内置 drawable。
     */
    val ICON_FILES = mapOf(
        "ic_baseline_backspace_24" to "backspace",
        "ic_baseline_keyboard_return_24" to "enter",
        "ic_baseline_language_24" to "lang",
        "ic_baseline_format_quote_24" to "clipboard",
        "ic_baseline_tag_faces_24" to "smile",
        "ic_capslock_none" to "shift",
        "ic_baseline_space_bar_24" to "keyboard",
    )

    /** 内置背景素材库（assets/theme_backgrounds），可与任意键帽/图标混搭。 */
    val BACKGROUND_FILES = listOf(
        "bg-flame-mecha.webp", "bg-botanical.webp", "bg-mountains.webp", "bg-sakura-theme.webp",
        "bg-cream.webp", "bg-night.webp", "bg-sakura.webp", "bg-sage.webp", "bg-ink.webp",
        "bg-nebula.webp", "bg-mint.webp", "bg-paw.webp", "bg-qinghua.webp",
    )

    private val cache = ConcurrentHashMap<String, Bitmap?>()

    /** 解码键帽图（按路径缓存；路径+长度+时间戳变化则重读）。 */
    fun decode(path: String): Bitmap? {
        val f = File(path)
        if (!f.isFile) return null
        val key = "${f.path}:${f.length()}:${f.lastModified()}"
        cache[key]?.let { return it }
        val bmp = runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
        if (bmp != null) {
            // 只留同一路径的最新一份，避免旧文件缓存堆积
            cache.keys.removeAll { it.startsWith(f.path + ":") && it != key }
            cache[key] = bmp
        }
        return bmp
    }

    /** 从 assets 解码内置键帽图（主题 zip 没带键帽时兜底）。 */
    fun decodeAsset(fileName: String): Bitmap? {
        val key = "asset:theme_keycaps/$fileName"
        cache[key]?.let { return it }
        val bmp = runCatching {
            appContext.assets.open("theme_keycaps/$fileName").use { BitmapFactory.decodeStream(it) }
        }.getOrNull()
        if (bmp != null) cache[key] = bmp
        return bmp
    }

    /**
     * 解码背景素材：`backgroundAsset` 里有两种值——
     * ① APK 内置素材文件名（`bg-cream.webp`）；
     * ② 混搭器从别的主题借来的背景：绝对路径（`/…/theme/01-meng_rem/xxx.webp`）。
     */
    fun decodeBackgroundAsset(fileName: String): Bitmap? {
        if (fileName.startsWith("/")) {
            val f = File(fileName)
            if (!f.isFile) return null
            val key = "assetfile:${f.path}:${f.length()}:${f.lastModified()}"
            cache[key]?.let { return it }
            val bmp = runCatching { BitmapFactory.decodeFile(fileName) }.getOrNull()
            if (bmp != null) cache[key] = bmp
            return bmp
        }
        val key = "asset:theme_backgrounds/$fileName"
        cache[key]?.let { return it }
        val bmp = runCatching {
            appContext.assets.open("theme_backgrounds/$fileName").use { BitmapFactory.decodeStream(it) }
        }.getOrNull()
        if (bmp != null) cache[key] = bmp
        return bmp
    }

    /** 从 assets 解码图标（theme_icons/icon-<name>-<style>.webp）。 */
    fun decodeIconAsset(name: String, style: String): Bitmap? {
        val s = if (style == "flame") "flame" else "filled"
        val path = "theme_icons/icon-$name-$s.webp"
        val key = "asset:$path"
        cache[key]?.let { return it }
        val bmp = runCatching {
            appContext.assets.open(path).use { BitmapFactory.decodeStream(it) }
        }.getOrNull()
        if (bmp != null) cache[key] = bmp
        return bmp
    }

    /**
     * 把键帽图按圆角裁切铺满键面：clipPath 圆角矩形裁切。
     */
    fun clipRounded(drawable: Drawable, radiusPx: Float): Drawable =
        RoundClipDrawable(drawable, radiusPx)

    /**
     * 键帽图按**原图比例**完整绘制：位图等比缩放到能装进键面（留白时居中，不裁切、不拉伸）。
     * 字母键帽是竖图（360×480）、空格是横图（1440×480），直接铺满会被压扁/裁掉。
     * 圆角裁切跟随实际绘制区，不盖到键帽外。
     */
    fun keycapDrawable(bitmap: Bitmap, radiusPx: Float): Drawable =
        AspectFitKeycapDrawable(bitmap, radiusPx)

    private class AspectFitKeycapDrawable(
        private val bmp: Bitmap,
        private val radiusPx: Float,
    ) : Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
        private val rect = RectF()
        private val path = android.graphics.Path()
        private val m = android.graphics.Matrix()

        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            if (b.isEmpty || bmp.isRecycled) return
            val bw = bmp.width.toFloat()
            val bh = bmp.height.toFloat()
            if (bw <= 0f || bh <= 0f) return
            // 等比装进 bounds：min 缩放，保证图完整（不裁切）
            val scale = minOf(b.width() / bw, b.height() / bh)
            val dw = bw * scale
            val dh = bh * scale
            val left = b.left + (b.width() - dw) / 2f
            val top = b.top + (b.height() - dh) / 2f
            rect.set(left, top, left + dw, top + dh)
            val save = canvas.save()
            val r = radiusPx.coerceAtMost(minOf(dw, dh) / 2f)
            path.reset()
            path.addRoundRect(rect, r, r, android.graphics.Path.Direction.CW)
            canvas.clipPath(path)
            m.reset()
            m.setScale(dw / bw, dh / bh)
            m.postTranslate(left, top)
            canvas.drawBitmap(bmp, m, paint)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** 简单圆角裁切 Drawable：用 clipPath 把内层 drawable 裁成圆角矩形。 */
    private class RoundClipDrawable(
        private val inner: Drawable,
        private val radiusPx: Float
    ) : Drawable(), Drawable.Callback {

        private val path = android.graphics.Path()
        private val rectF = RectF()

        init {
            inner.callback = this
            setBounds(0, 0, 0, 0)
        }

        /*
         * 注意：inner.callback 是本对象，所以这里绝不能调 `invalidateSelf()`（那会再调
         * inner.invalidateSelf() → 回调 → 无限递归 StackOverflow）。直接调 super 只通知
         * 自己的上层 callback（BitmapDrawable 的宿主 View）。
         */
        override fun invalidateDrawable(who: Drawable) {
            super.invalidateSelf()
        }

        override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
            scheduleSelf(what, `when`)
        }

        override fun unscheduleDrawable(who: Drawable, what: Runnable) {
            unscheduleSelf(what)
        }

        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val save = canvas.save()
            path.reset()
            rectF.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            val r = radiusPx.coerceAtMost(minOf(b.width(), b.height()) / 2f)
            path.addRoundRect(rectF, r, r, android.graphics.Path.Direction.CW)
            canvas.clipPath(path)
            inner.draw(canvas)
            canvas.restoreToCount(save)
        }

        override fun setBounds(left: Int, top: Int, right: Int, bottom: Int) {
            super.setBounds(left, top, right, bottom)
            inner.setBounds(left, top, right, bottom)
        }

        override fun getIntrinsicWidth(): Int = inner.intrinsicWidth
        override fun getIntrinsicHeight(): Int = inner.intrinsicHeight

        override fun setAlpha(alpha: Int) {
            inner.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            inner.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = inner.opacity
    }
}