/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.text.TextPaint
import android.net.Uri
import android.view.View
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * 主题预览图分享：把当前预览区（[KeyboardPreviewUi]）渲染成一张 PNG，
 * 存到 files/documents/（已由 FileProvider 的 documents 路径暴露），
 * 然后走系统分享面板（ACTION_SEND）。用途：发布主题宣传图。
 *
 * 渲染：以 preview.root 的原始排版尺寸为准（预览页里的 0.5 缩放只影响显示，
 * 不影响画布），2 倍超采样后根视图 draw 到 Bitmap 上；底部叠一条主题名横条，
 * 方便直接拿去发图。压缩和写文件放后台线程，回到主线程才弹分享面板。
 */
object ThemePreviewShare {

    /** 超采样倍数（最终位图约为预览尺寸的 2 倍，文字/图标都清晰） */
    private const val SUPER_SAMPLE = 2

    /** 最大输出边长（防超大屏 OOM） */
    private const val MAX_SIDE = 3000

    fun share(activity: Activity, previewUi: KeyboardPreviewUi, themeName: String) {
        val bitmap = render(activity, previewUi, themeName)
        if (bitmap == null) {
            Toast.makeText(activity, "预览图渲染失败", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            var file: File? = null
            try {
                val dir = File(activity.filesDir, "documents").apply { mkdirs() }
                val safe = themeName.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").ifEmpty { "theme" }
                val out = File(dir, "meng-preview-$safe.png")
                out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                file = out
            } catch (_: Exception) {
            } finally {
                bitmap.recycle()
            }
            val f = file
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (f == null || !f.exists()) {
                    Toast.makeText(activity, "预览图保存失败", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                try {
                    val uri: Uri = FileProvider.getUriForFile(
                        activity, "${activity.packageName}.fileprovider", f
                    )
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TEXT, "梦输入法 · 主题「$themeName」")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        clipData = ClipData.newUri(activity.contentResolver, "preview", uri)
                    }
                    activity.startActivity(Intent.createChooser(intent, "分享预览图"))
                } catch (e: Exception) {
                    Toast.makeText(activity, "分享失败：${e.message ?: ""}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** 把预览视图渲染成位图（必须主线程调用）。失败返回 null。 */
    private fun render(activity: Activity, previewUi: KeyboardPreviewUi, themeName: String): Bitmap? {
        val root: View = previewUi.root
        var w = previewUi.intrinsicWidth
        var h = previewUi.intrinsicHeight
        if (w <= 0) w = root.width
        if (h <= 0) h = root.height
        if (w <= 0 || h <= 0) return null

        // 保证 root 已经按原始尺寸排版（预览页里它被 0.5 缩放只是显示层变换）
        if (root.width != w || root.height != h) {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, w, h)
        }

        var scale = SUPER_SAMPLE
        val maxDim = maxOf(w, h) * scale
        if (maxDim > MAX_SIDE) scale = (MAX_SIDE / maxOf(w, h)).coerceAtLeast(1)

        val outW = w * scale
        val outH = h * scale
        // 底部宣传条：主题名 + 应用名
        val captionH = (outW * 0.075f).toInt().coerceAtLeast(72)
        val bitmap = Bitmap.createBitmap(outW, outH + captionH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.save()
        canvas.scale(scale.toFloat(), scale.toFloat())
        root.draw(canvas)
        canvas.restore()

        // 主题名横条：底色用主题键盘底色（透明则退回半透明黑）
        val kBg = previewUi.theme.keyboardColor
        val barColor = if (android.graphics.Color.alpha(kBg) > 0x20) {
            (kBg or 0xFF000000.toInt())
        } else {
            0xE6000000.toInt()
        }
        canvas.drawRect(
            0f, outH.toFloat(), outW.toFloat(), (outH + captionH).toFloat(),
            Paint().apply { color = barColor; style = Paint.Style.FILL }
        )
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = captionH * 0.42f
            isAntiAlias = true
        }
        val text = "梦输入法 · $themeName"
        val bounds = Rect()
        textPaint.getTextBounds(text, 0, text.length, bounds)
        val ty = outH + captionH / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(text, outW * 0.045f, ty, textPaint)
        return bitmap
    }
}