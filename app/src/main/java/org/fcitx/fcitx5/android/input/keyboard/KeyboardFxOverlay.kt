/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout

/**
 * 按键特效的「公共画布」：铺满整块键盘的一层，所有键的光池/玉环/粒子都画在这里。
 *
 * 【为什么不把特效塞进键位里】
 * Android 会按 View 自己的 bounds 裁掉它的绘制（RenderNode 默认 clipToBounds），
 * 键位那点面积根本装不下溢出键帽的光晕——往键位里塞只会永远只剩键帽内部。
 * 所以把特效放到这一层：它的 bounds 是整块键盘，光晕爱溢到哪就到哪，
 * 剩下的边界只由每个光池自己的 fxPad 决定。
 *
 * 每个按下的键对应一个 [KeyEffectsView] 子 View：位置 = 键位在键盘坐标系里的
 * 矩形向外扩 fxPad（见 [attach]），这样它自己的 bounds 也包住溢出区。
 * 这一层不接收触摸（FrameLayout 默认不 clickable），触摸照旧落到按键上。
 */
class KeyboardFxOverlay(ctx: Context) : FrameLayout(ctx) {

    init {
        clipChildren = false
        clipToPadding = false
        isClickable = false
        isFocusable = false
    }

    private val fxByKey = HashMap<View, KeyEffectsView>()
    private val tmpLoc = IntArray(2)
    private val tmpOverlayLoc = IntArray(2)

    /**
     * 给某个键取（或复用）它的特效 View，并对齐到该键当前的屏幕位置。
     *
     * @return 该键的特效 View；键还没上屏（宽高为 0）时返回 null
     */
    fun attach(
        key: View,
        pressEffect: String,
        longPressEffect: String,
        accentColor: Int,
        radius: Float,
        defs: Map<String, org.fcitx.fcitx5.android.data.theme.ThemeEffectDef> = emptyMap(),
        pressShapePick: String? = null,
        pressScale: Float = org.fcitx.fcitx5.android.data.theme.ThemeAdvanced.DEFAULT_FX_SCALE,
        longScale: Float = org.fcitx.fcitx5.android.data.theme.ThemeAdvanced.DEFAULT_FX_LONG_SCALE,
        fxSpeed: Float = org.fcitx.fcitx5.android.data.theme.ThemeAdvanced.DEFAULT_FX_SPEED,
    ): KeyEffectsView? {
        val existing = fxByKey[key]
        val fx = existing ?: KeyEffectsView(context, radius).also {
            it.pressEffect = pressEffect
            it.longPressEffect = longPressEffect
            it.accentColor = accentColor
            it.defs = defs
            it.pressShapePick = pressShapePick
            it.pressScale = pressScale
            it.longScale = longScale
            it.fxSpeed = fxSpeed
            addView(it, FrameLayout.LayoutParams(0, 0))
            fxByKey[key] = it
        }
        if (existing != null) {
            existing.pressEffect = pressEffect
            existing.longPressEffect = longPressEffect
            existing.accentColor = accentColor
            existing.defs = defs
            existing.pressShapePick = pressShapePick
            existing.pressScale = pressScale
            existing.longScale = longScale
            existing.fxSpeed = fxSpeed
        }
        if (!syncRect(key, fx)) {
            if (existing == null) {
                removeView(fx)
                fxByKey.remove(key)
            }
            return null
        }
        return fx
    }

    /** 把特效 View 摆到「键位矩形外扩 fxPad」处；键尚未布局返回 false。 */
    private fun syncRect(key: View, fx: KeyEffectsView): Boolean {
        val w = key.width
        val h = key.height
        if (w <= 0 || h <= 0) return false
        key.getLocationInWindow(tmpLoc)
        getLocationInWindow(tmpOverlayLoc)
        val left = tmpLoc[0] - tmpOverlayLoc[0]
        val top = tmpLoc[1] - tmpOverlayLoc[1]
        val pad = fx.fxPad.toInt()
        val lp = fx.layoutParams as FrameLayout.LayoutParams
        val nl = left - pad
        val nt = top - pad
        val nw = w + pad * 2
        val nh = h + pad * 2
        if (lp.leftMargin != nl || lp.topMargin != nt || lp.width != nw || lp.height != nh) {
            lp.leftMargin = nl
            lp.topMargin = nt
            lp.width = nw
            lp.height = nh
            fx.layoutParams = lp
            // 按下瞬间才建的 View：立刻摆好，别等下一轮 layout（否则第一帧画不出来）。
            fx.measure(
                MeasureSpec.makeMeasureSpec(nw, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(nh, MeasureSpec.EXACTLY)
            )
            fx.layout(nl, nt, nl + nw, nt + nh)
        }
        return true
    }

    /** 画布自己的尺寸变了（横竖屏 / 键盘高度变化）→ 重摆所有已存在的特效。 */
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!changed) return
        val it = fxByKey.entries.iterator()
        while (it.hasNext()) {
            val (key, fx) = it.next()
            if (!key.isAttachedToWindow) {
                removeView(fx)
                it.remove()
                continue
            }
            syncRect(key, fx)
        }
    }

    /** 重排某个键的特效（键盘尺寸/方向变化后，下一次按下前调用）。 */
    fun reposition(key: View) {
        val fx = fxByKey[key] ?: return
        syncRect(key, fx)
    }

    /** 键被移出键盘（切布局/重建）时清掉它的特效，防止残留到皮肤外。 */
    fun forget(key: View) {
        val fx = fxByKey.remove(key) ?: return
        removeView(fx)
    }

    /** 所有特效立即收尾（切键盘、窗口隐藏时调用）。 */
    fun cancelAll() {
        fxByKey.values.forEach { it.endAll() }
    }
}