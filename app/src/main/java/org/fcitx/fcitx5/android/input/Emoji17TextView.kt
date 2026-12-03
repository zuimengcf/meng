/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ReplacementSpan
import android.util.AttributeSet
import android.util.Log
import android.widget.TextView
import java.io.BufferedReader
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** TextView that adds a rendering-only fallback for the Emoji 17.0 additions. */
@SuppressLint("AppCompatCustomView")
open class Emoji17TextView @JvmOverloads constructor(
    context: Context,
    attributeSet: AttributeSet? = null
) : TextView(context, attributeSet) {

    override fun setText(charSequence: CharSequence?, bufferType: BufferType) {
        val displayText = Emoji17Fallback.withFallback(context, charSequence)
        val displayBufferType = if (Emoji17Fallback.hasFallbackSpans(displayText)) {
            BufferType.SPANNABLE
        } else {
            bufferType
        }
        super.setText(displayText, displayBufferType)
    }
}

/**
 * Adds a font span only to the 163 fully-qualified sequences introduced in Emoji 17.0.
 * The underlying CharSequence is never replaced or normalized, so copy/commit paths
 * continue to receive the original Unicode text.
 */
internal object Emoji17Fallback {
    private const val TAG = "Emoji17Fallback"
    private const val FONT_ASSET = "emoji17/emoji17-fallback.ttf"
    private const val SEQUENCES_ASSET = "emoji17/emoji17-sequences-17.txt"

    @Volatile
    private var trieInitialized = false
    @Volatile
    private var sequenceTrie: SequenceTrie? = null
    @Volatile
    private var typefaceInitialized = false
    @Volatile
    private var fallbackTypeface: Typeface? = null

    private val initializationLock = Any()

    fun withFallback(context: Context, charSequence: CharSequence?): CharSequence? {
        if (charSequence.isNullOrEmpty()) return charSequence

        val matches = getSequenceTrie(context)?.findMatches(charSequence).orEmpty()
        val existingSpans = fallbackSpans(charSequence)
        if (matches.isEmpty() && existingSpans.isEmpty()) return charSequence

        val typeface = loadTypeface(context) ?: return charSequence
        val existingRanges = existingSpans.map { it.start to it.end }
        val matchingRanges = matches.map { it.first to (it.last + 1) }
        if (existingRanges == matchingRanges && existingSpans.isNotEmpty()) return charSequence

        val output = SpannableString(charSequence)
        existingSpans.forEach { output.removeSpan(it.span) }
        matchingRanges.forEach { (start, end) ->
            output.setSpan(
                Emoji17ReplacementSpan(typeface),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return output
    }

    fun hasFallbackSpans(charSequence: CharSequence?): Boolean =
        charSequence != null && fallbackSpans(charSequence).isNotEmpty()

    /**
     * 回退字体能绘制的全部 Emoji 17 序列（163 条，含带肤色的变体形式）。
     *
     * 供 [org.fcitx.fcitx5.android.input.popup.EmojiModifier.isValidEmoji] 判断
     * 「本机是否真能显示」。注意不仅是基础形式：`👯🏻‍♀️` 这类带肤色序列同样
     * 由回退字体渲染，也应当视为有效，否则长按肤色弹窗会把它过滤掉。
     */
    fun supportedSequences(context: Context): Set<String> =
        getSequences(context).mapTo(HashSet()) { it.second }

    fun fallbackSpanCount(charSequence: CharSequence?): Int =
        if (charSequence == null) 0 else fallbackSpans(charSequence).size

    fun measureText(paint: Paint, charSequence: CharSequence): Float {
        val spans = fallbackSpans(charSequence)
        if (spans.isEmpty()) return paint.measureText(charSequence.toString())

        var width = 0f
        var index = 0
        spans.forEach { range ->
            if (range.start > index) {
                width += paint.measureText(charSequence.subSequence(index, range.start).toString())
            }
            width += range.span.getSize(paint, charSequence, range.start, range.end, null)
            index = range.end
        }
        if (index < charSequence.length) {
            width += paint.measureText(charSequence.subSequence(index, charSequence.length).toString())
        }
        return width
    }

    /** Draws non-Emoji-17 segments exactly as the existing custom view did. */
    fun drawText(
        canvas: Canvas,
        charSequence: CharSequence,
        x: Float,
        baseline: Float,
        paint: Paint
    ) {
        val spans = fallbackSpans(charSequence)
        if (spans.isEmpty()) {
            canvas.drawText(charSequence.toString(), x, baseline, paint)
            return
        }

        var cursorX = x
        var index = 0
        val metrics = paint.fontMetricsInt
        spans.forEach { range ->
            if (range.start > index) {
                val segment = charSequence.subSequence(index, range.start).toString()
                canvas.drawText(segment, cursorX, baseline, paint)
                cursorX += paint.measureText(segment)
            }
            range.span.draw(
                canvas,
                charSequence,
                range.start,
                range.end,
                cursorX,
                metrics.top,
                baseline.roundToInt(),
                metrics.bottom,
                paint
            )
            cursorX += range.span.getSize(paint, charSequence, range.start, range.end, null)
            index = range.end
        }
        if (index < charSequence.length) {
            val segment = charSequence.subSequence(index, charSequence.length).toString()
            canvas.drawText(segment, cursorX, baseline, paint)
        }
    }

    fun includeFontMetrics(
        paint: Paint,
        charSequence: CharSequence,
        metrics: Paint.FontMetrics
    ) {
        fallbackSpans(charSequence).forEach { it.span.includeFontMetrics(paint, metrics) }
    }

    private fun fallbackSpans(charSequence: CharSequence): List<SpanRange> {
        val spanned = charSequence as? Spanned ?: return emptyList()
        return spanned.getSpans(0, charSequence.length, Emoji17ReplacementSpan::class.java)
            .mapNotNull { span ->
                val start = spanned.getSpanStart(span)
                val end = spanned.getSpanEnd(span)
                if (start >= 0 && end > start) SpanRange(span, start, end) else null
            }
            .sortedBy { it.start }
    }

    private fun getSequenceTrie(context: Context): SequenceTrie? {
        if (trieInitialized) return sequenceTrie
        synchronized(initializationLock) {
            if (!trieInitialized) {
                sequenceTrie = runCatching {
                    context.applicationContext.assets.open(SEQUENCES_ASSET).bufferedReader().use { reader ->
                        SequenceTrie(readSequences(reader))
                    }
                }.onFailure { Log.e(TAG, "Unable to load Emoji 17 sequence data", it) }
                    .getOrNull()
                trieInitialized = true
            }
        }
        return sequenceTrie
    }

    private fun readSequences(reader: BufferedReader): List<IntArray> = reader.lineSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map { line -> line.split(Regex("\\s+")).map { it.toInt(16) }.toIntArray() }
        .toList()

    @Volatile
    private var sequencesInitialized = false
    @Volatile
    private var sequences: List<Pair<IntArray, String>>? = null

    /** 序列的码点数组与其字符串形式（后者用于 [supportedSequences] 的集合查找）。 */
    private fun getSequences(context: Context): List<Pair<IntArray, String>> {
        if (sequencesInitialized) return sequences.orEmpty()
        synchronized(initializationLock) {
            if (!sequencesInitialized) {
                sequences = runCatching {
                    context.applicationContext.assets.open(SEQUENCES_ASSET)
                        .bufferedReader().use { reader ->
                            val lines = readSequences(reader)
                            lines.map { it to String(it, 0, it.size) }
                        }
                }.onFailure { Log.e(TAG, "Unable to load Emoji 17 sequence list", it) }
                    .getOrDefault(emptyList())
                sequencesInitialized = true
            }
        }
        return sequences.orEmpty()
    }

    private fun loadTypeface(context: Context): Typeface? {
        if (typefaceInitialized) return fallbackTypeface
        synchronized(initializationLock) {
            if (!typefaceInitialized) {
                fallbackTypeface = runCatching {
                    Typeface.createFromAsset(context.applicationContext.assets, FONT_ASSET)
                }.onFailure { Log.e(TAG, "Unable to load Emoji 17 fallback font", it) }
                    .getOrNull()
                typefaceInitialized = true
            }
        }
        return fallbackTypeface
    }

    private data class SpanRange(
        val span: Emoji17ReplacementSpan,
        val start: Int,
        val end: Int
    )

    internal class SequenceTrie(sequences: List<IntArray>) {
        private class Node {
            val children = HashMap<Int, Node>()
            var terminal = false
        }

        private val root = Node()

        init {
            sequences.forEach { sequence ->
                if (sequence.isEmpty()) return@forEach
                var node = root
                sequence.forEach { codePoint ->
                    node = node.children.getOrPut(codePoint, ::Node)
                }
                node.terminal = true
            }
        }

        fun findMatches(text: CharSequence): List<IntRange> {
            val matches = mutableListOf<IntRange>()
            var index = 0
            while (index < text.length) {
                var node = root
                var scan = index
                var matchEnd = -1
                while (scan < text.length) {
                    val codePoint = Character.codePointAt(text, scan)
                    node = node.children[codePoint] ?: break
                    scan += Character.charCount(codePoint)
                    if (node.terminal) matchEnd = scan
                }
                if (matchEnd > index) {
                    matches += index until matchEnd
                    index = matchEnd
                } else {
                    index += Character.charCount(Character.codePointAt(text, index))
                }
            }
            return matches
        }

    }
}

private class Emoji17ReplacementSpan(private val fallbackTypeface: Typeface) : ReplacementSpan() {

    private fun fallbackPaint(paint: Paint) = TextPaint(paint).apply {
        typeface = fallbackTypeface
    }

    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?
    ): Int {
        val emojiPaint = fallbackPaint(paint)
        val emojiMetrics = emojiPaint.fontMetricsInt
        if (fm != null) {
            fm.top = min(fm.top, emojiMetrics.top)
            fm.ascent = min(fm.ascent, emojiMetrics.ascent)
            fm.descent = max(fm.descent, emojiMetrics.descent)
            fm.bottom = max(fm.bottom, emojiMetrics.bottom)
            fm.leading = max(fm.leading, emojiMetrics.leading)
        }
        return ceil(emojiPaint.measureText(text, start, end)).toInt().coerceAtLeast(1)
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint
    ) {
        canvas.drawText(text, start, end, x, y.toFloat(), fallbackPaint(paint))
    }

    fun includeFontMetrics(paint: Paint, metrics: Paint.FontMetrics) {
        val emojiMetrics = fallbackPaint(paint).fontMetrics
        metrics.top = min(metrics.top, emojiMetrics.top)
        metrics.ascent = min(metrics.ascent, emojiMetrics.ascent)
        metrics.descent = max(metrics.descent, emojiMetrics.descent)
        metrics.bottom = max(metrics.bottom, emojiMetrics.bottom)
        metrics.leading = max(metrics.leading, emojiMetrics.leading)
    }
}
