/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.enhance.EnhanceAtlasSource
import org.fcitx.fcitx5.android.input.enhance.EnhanceFrames
import java.io.File

/**
 * 混搭器**领域层**：把「数据组装 / 缩略图生成 / 归属判定」从 UI 层沉下来。
 *
 * 【为什么独立】旧版 `ThemeMixActivity` 直接在 Activity 里读 `ThemeManager.mix*`、
 * 用 `BitmapFactory.decodeFile`、写 `fxThumb`/`interactThumb`/`iconGradientThumb`、
 * 以及 `enhOwnerKey`/`sameSfx` 等归属判定——职责全堆在 UI 层。抽到这里后：
 * - Activity 只编排，不碰文件、不拼 Bitmap。
 * - 缩略图生成可复用（混搭页 / 主题列表 / 未来新增入口）。
 * - 不碰任何 View（纯数据层）。
 */
object MixCatalog {

    /** 一个混搭选项：id（主题名/资源键/null=无）、缩略图、标签。 */
    data class Option(val id: String?, val thumb: Bitmap?, val label: String)

    /** 「无」这一项的 key（不可能与主题名撞，主题名不会是这种形状）。 */
    fun noneKey(kind: String) = "__none_$kind"

    // ── 归属判定（当前 enhance 模块来自哪个提供方主题） ──

    fun enhOwner(theme: Theme.Custom, kind: String): String? {
        val e = theme.enhance ?: return null
        return when (kind) {
            "sfx" -> e.sfx?.let { ThemeManager.mixSfx.firstOrNull { m -> sameSfx(m.key, e) }?.key }
            "anim" -> e.anim?.let { ThemeManager.mixAnim.firstOrNull { m -> sameAnim(m.key, e) }?.key }
            "interact" -> e.interact?.let { ThemeManager.mixInteract.firstOrNull { m -> sameInteract(m.key, e) }?.key }
            else -> null
        }
    }
    fun enhCurrentSfx(theme: Theme.Custom) = enhOwner(theme, "sfx")
    fun enhCurrentAnim(theme: Theme.Custom) = enhOwner(theme, "anim")
    fun enhCurrentInteract(theme: Theme.Custom) = enhOwner(theme, "interact")

    private fun sameSfx(providerName: String, e: ThemeEnhance): Boolean =
        (ThemeManager.getTheme(providerName) as? Theme.Custom)?.enhance?.sfx == e.sfx
    private fun sameAnim(providerName: String, e: ThemeEnhance): Boolean =
        (ThemeManager.getTheme(providerName) as? Theme.Custom)?.enhance?.anim == e.anim
    private fun sameInteract(providerName: String, e: ThemeEnhance): Boolean =
        (ThemeManager.getTheme(providerName) as? Theme.Custom)?.enhance?.interact == e.interact

    // ── 缩略图 ──

    /** 背景缩略图：直接解码文件。 */
    fun backgroundThumb(path: String?): Bitmap? =
        path?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }

    /** 键帽缩略图：当前主题包 → 全局缓存 → 内置素材，三者依次找。 */
    fun keycapThumb(theme: Theme.Custom, provider: String): Bitmap? {
        val fn = KeycapImages.fileNameFor(provider, "letter")
        return (theme.keycaps[fn] ?: ThemeManager.allKeycapPaths[fn])
            ?.let(KeycapImages::decode)
            ?: KeycapImages.decodeAsset(fn)
    }

    /** 特效家族缩略图：取包里 palette.main / mid 的颜色画一块。 */
    fun effectThumb(family: String): Bitmap? {
        val def = ThemeManager.allEffectDefs[family] ?: return null
        val c = parseHex(def.palette["main"] ?: def.mid)
        val size = 48
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = c ?: Color.parseColor("#888888")
        val r = size / 2f
        canvas.drawCircle(r, r, r * 0.8f, paint)
        paint.color = parseHex(def.palette["sub"] ?: def.stroke) ?: Color.WHITE
        canvas.drawCircle(r, r, r * 0.35f, paint)
        return bmp
    }

    /**
     * 互动缩略图：取提供方主题的**图集第一帧**（如笑脸就是第一个笑脸帧）。
     * 与桌宠渲染同源：图集 + manifest 的默认动作（pri 最低）首帧矩形裁出来。
     */
    fun interactThumb(providerName: String): Bitmap? {
        thumbCache[providerName]?.let { return it }
        val src = ThemeManager.getTheme(providerName) as? Theme.Custom ?: return null
        val it = src.enhance?.interact ?: return null
        val files = src.enhanceFiles
        val manifestText = files[it.manifest]?.let { p -> runCatching { File(p).readText() }.getOrNull() }
        val manifest = manifestText?.let { EnhanceFrames.parseManifest(it) } ?: return null
        val atlasName = it.atlas.ifEmpty { manifest.imagePath }
        val atlasPath = files[atlasName]
            ?: files.entries.firstOrNull { it.key.endsWith(".webp") }?.value ?: return null
        val def = manifest.defaultAction
        val anim = def?.let { manifest.action(it)?.anim } ?: manifest.animations.keys.firstOrNull()
        val frames = anim?.let { manifest.animation(it)?.frames } ?: return null
        val f = frames.firstOrNull() ?: return null
        if (f.w <= 0 || f.h <= 0) return null
        // 【按帧裁，不整张解】同一张图集可能 6144×12800（见 EnhanceAtlasSource 注释），
        // 整张 decodeFile 会直接撑爆 Canvas 闪退。这里只取第一帧那一格。
        // 解码在后台线程，所以必须 frameBlocking（缩略图是同步要一张图）。
        val source = EnhanceAtlasSource(atlasPath)
        val piece = source.frameBlocking(f) ?: run {
            source.recycle()
            return null
        }
        val bmp = piece.bitmap
        val r = piece.src
        val w = minOf(r.width(), bmp.width - r.left)
        val h = minOf(r.height(), bmp.height - r.top)
        if (w <= 0 || h <= 0) {
            source.recycle()
            return null
        }
        val out = runCatching { Bitmap.createBitmap(bmp, r.left, r.top, w, h) }.getOrNull()
        // createBitmap 在「整张就是这一格」时会直接返回原图，这时不能回收
        if (out !== bmp) source.recycle()
        if (out != null) thumbCache[providerName] = out
        return out
    }

    /** 互动缩略图缓存（同一提供方只解码一次；换主题/重装时清）。 */
    private val thumbCache = HashMap<String, Bitmap>()

    /** 主题列表变了（装/卸/换主题）→ 清缩略图缓存。 */
    fun clearThumbCache() = thumbCache.clear()

    /** 图标缩略图：渐变家族画渐变，否则解码内置 icon asset。 */
    fun iconThumb(ctx: Context, style: String): Bitmap? {
        val density = ctx.resources.displayMetrics.density
        val sizePx = (48 * density).toInt().coerceAtLeast(48)
        if (IconGradients.hasGradient(style)) {
            val d = IconGradients.gradientDrawable(ctx, R.drawable.ic_baseline_backspace_24, style, sizePx)
                ?: return null
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            d.setBounds(0, 0, sizePx, sizePx)
            d.draw(c)
            return bmp
        }
        return KeycapImages.decodeIconAsset("backspace", style)
    }

    /** 把 #RRGGBB / #AARRGGBB 解成 ARGB；解析不了返回 null。 */
    private fun parseHex(s: String?): Int? = runCatching {
        if (s.isNullOrBlank()) null
        else Color.parseColor(if (s.startsWith("#") && s.length == 7) s else s)
    }.getOrNull()
}
