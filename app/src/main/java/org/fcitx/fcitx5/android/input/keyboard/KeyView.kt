/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.View
import android.widget.ImageView
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.FloatRange
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.updateLayoutParams
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.IconGradients
import org.fcitx.fcitx5.android.data.theme.KeycapImages
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.advanced
import org.fcitx.fcitx5.android.data.theme.resolveKey
import org.fcitx.fcitx5.android.data.theme.ThemePrefs.PunctuationPosition
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.keyboard.KeyDef.Appearance.Border
import org.fcitx.fcitx5.android.input.keyboard.KeyDef.Appearance.Variant
import org.fcitx.fcitx5.android.utils.styledFloat
import org.fcitx.fcitx5.android.utils.unset
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.centerInParent
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.parentId
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.existingOrNewId
import splitties.views.imageResource
import splitties.views.padding
import kotlin.math.min
import kotlin.math.roundToInt

abstract class KeyView(ctx: Context, val theme: Theme, val def: KeyDef.Appearance) :
    CustomGestureView(ctx) {

    val bordered: Boolean
    val borderStroke: Boolean
    val rippled: Boolean
    val radius: Float
    val hMargin: Int
    val vMargin: Int

    /** 高级主题：本键解析后的规格（null = 普通主题，走老逻辑） */
    protected val advSpec: org.fcitx.fcitx5.android.data.theme.ResolvedKeySpec?

    /** 本键的按下/长按特效名（"none" = 不做） */
    private val pressFx: String
    private val longFx: String

    /** 特效 View（在 KeyboardFxOverlay 里，按需创建 / 复用；null = 本键没有特效） */
    private var effectView: KeyEffectsView? = null

    private val longFxStarter = Runnable { effectView?.startLongPress() }

    init {
        val prefs = ThemeManager.prefs
        val spec = theme.advanced?.resolveKey(computeKeyKind(), computeKeyId())
        advSpec = spec
        // 主题可以关闭这些独立特效：keyBorder=false 关边框/阴影，keyRippleEffect=false 关涟漪
        // 注意：高级主题（有 advanced 块）自带键帽/键面设计，必须画键面，
        // 不能因为「按键描边」设置默认关闭就让键全部透明（键帽配置会整体失效）。
        bordered = spec?.keyBorder ?: (prefs.keyBorder.getValue() || theme.advanced != null)
        borderStroke = prefs.keyBorderStroke.getValue()
        rippled = spec?.keyRippleEffect ?: prefs.keyRippleEffect.getValue()
        radius = dp((spec?.radius ?: prefs.keyRadius.getValue()).toFloat())
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val hMarginPref =
            if (landscape) prefs.keyHorizontalMarginLandscape else prefs.keyHorizontalMargin
        val vMarginPref =
            if (landscape) prefs.keyVerticalMarginLandscape else prefs.keyVerticalMargin
        // gap 与 radius 同口径按 dp 换算（res 包里 gap 单位 dp，2–12）
        val gapHalf: Int? = spec?.gap?.let { dp(it / 2f).toInt() }
        hMargin = if (def.margin) gapHalf ?: dp(hMarginPref.getValue().toFloat()).toInt() else 0
        vMargin = if (def.margin) gapHalf ?: dp(vMarginPref.getValue().toFloat()).toInt() else 0
    }

    /** 按键类型（对齐资源包的 keyType:*）：letter / function / accent / space。 */
    private fun computeKeyKind(): String = when {
        def.viewId == R.id.button_space -> "space"
        def.variant == Variant.Accent -> "accent"
        def.variant == Variant.Alternative || def.variant == Variant.AltForeground -> "function"
        else -> "letter"
    }

    /** 按键 id（对齐资源包的 key:<id>）：命名键用视图名，字母/符号键用显示文字。 */
    private fun computeKeyId(): String = when (def.viewId) {
        R.id.button_space -> "space"
        R.id.button_return -> "return"
        R.id.button_backspace -> "backspace"
        R.id.button_caps -> "caps"
        R.id.button_lang -> "lang"
        R.id.button_quickphrase -> "quickphrase"
        R.id.button_punctuation -> "punctuation"
        R.id.button_mini_space -> "mini_space"
        else -> (def as? KeyDef.Appearance.Text)?.displayText ?: ""
    }

    private val cachedLocation = intArrayOf(0, 0)
    private val cachedBounds = Rect()
    val bounds: Rect
        get() = cachedBounds.also {
            // Ancestor movement (single-hand side switch / floating drag) need
            // not relayout this key, so a layout-only cache can be stale.
            updateBounds()
        }

    /**
     * KeyView content left margin, in percentage of parent width
     */
    @FloatRange(0.0, 1.0)
    var layoutMarginLeft = 0f

    /**
     * KeyView content right margin, in percentage of parent width
     */
    @FloatRange(0.0, 1.0)
    var layoutMarginRight = 0f

    /**
     * [KeyView] contains 2 parts: `TouchEventView` and `AppearanceView`.
     *
     * `TouchEventView` is the outer [CustomGestureView] that handles touch events.
     *
     * `AppearanceView` in the inner [ConstraintLayout], it can be smaller than its parent,
     * and holds the [bounds] for popup.
     */
    protected val appearanceView = constraintLayout {
        // sync any state from parent
        isDuplicateParentStateEnabled = true
    }

    init {
        // trigger setEnabled(true)
        isEnabled = true
        isClickable = true
        isHapticFeedbackEnabled = false
        if (def.viewId > 0) {
            id = def.viewId
        }
        // key border
        // 主题显式 keyBorder=false = 只要平键面（不要阴影/描边），但高级主题的键面仍要画出来
        val spec = advSpec
        val borderExplicitOff = spec?.keyBorder == false
        if (((bordered || borderExplicitOff) && def.border != Border.Off) || def.border == Border.On) {
            val bkgColor = when (def.variant) {
                Variant.Normal, Variant.AltForeground -> theme.keyBackgroundColor
                Variant.Alternative -> theme.altKeyBackgroundColor
                Variant.Accent -> theme.accentKeyBackgroundColor
            }
            val borderOrShadowWidth = dp(1)
            // 高级主题：faceColor 覆盖底色；图片键帽盖在底色上（键帽是唯一边框，无描边）
            val faceColor = spec?.faceColor ?: bkgColor
            val keycap = spec?.let { keycapDrawableFor(it, def.variant) }
            val drawShadow = !borderExplicitOff
            appearanceView.background = when {
                keycap != null -> keycap
                spec != null && drawShadow && spec.shadowDepth > 0 -> shadowedKeyBackgroundDrawable(
                    faceColor, theme.keyShadowColor,
                    radius, dp(spec.shadowDepth), hMargin, vMargin
                )
                spec != null -> insetRadiusDrawable(hMargin, vMargin, radius, faceColor)
                borderStroke -> borderedKeyBackgroundDrawable(
                    bkgColor, theme.keyShadowColor,
                    radius, borderOrShadowWidth, hMargin, vMargin
                )
                else -> shadowedKeyBackgroundDrawable(
                    bkgColor, theme.keyShadowColor,
                    radius, borderOrShadowWidth, hMargin, vMargin
                )
            }
            // foreground: press highlight or ripple
            setupPressHighlight()
        } else {
            // normal press highlight for keys without special background
            // special background is handled in `onSizeChanged()`
            if (def.border != Border.Special) {
                setupPressHighlight()
            }
        }
        add(appearanceView, lParams(matchParent, matchParent))
        // 按键特效（按下光带扫过 / 长按光池+纹路+粒子）不放在键位里：
        // Android 会按 View 自己的 bounds 裁掉绘制（RenderNode 默认 clipToBounds），
        // 键位面积装不下要溢出键帽的光晕。特效统一画在键盘根上的 KeyboardFxOverlay
        // （铺满整块键盘，见 BaseKeyboard），这里只记特效名，按下时去 overlay 取层。
        //
        // 特效只来自主题显式配置：无 advanced 块 / 未配特效家族 = 没有特效（不画兜底光池）。
        // 用户可在混搭器里给任意主题挑特效家族（含别的主题包的家族，渲染端查合并表）。
        val fxOn = ThemeManager.prefs.layerEffect.getValue()
        pressFx = if (fxOn) (spec?.pressEffect ?: "none") else "none"
        longFx = if (fxOn) (spec?.longPressEffect ?: "none") else "none"
    }

    /** 从键位往上找键盘根上的特效画布（懒查，避免持有父级引用）。 */
    private fun fxOverlay(): KeyboardFxOverlay? {
        var p = parent
        while (p is android.view.View) {
            if (p is KeyboardFxOverlay) return p
            // 画布是键盘根（BaseKeyboard）的子 View，不是键的祖先，撞到键盘根就向它要。
            if (p is BaseKeyboard) return p.fxOverlay()
            p = p.parent
        }
        return null
    }

    /** 取（必要时向 overlay 申请）本键的特效层；null = 本键没有特效或还没上屏。 */
    private fun ensureEffectView(): KeyEffectsView? {
        if (pressFx == "none" && longFx == "none") return null
        effectView?.let { return it }
        val overlay = fxOverlay() ?: return null
        val adv = theme.advanced
        val fx = overlay.attach(
            this, pressFx, longFx, advGlowColor(), radius,
            // 混搭可以选别的主题包的特效家族：用全主题合并定义表查，
            // 只查本主题的 effects 会查不到 def 而退回光池兜底。
            ThemeManager.allEffectDefs,
            adv?.pressShapePick?.ifEmpty { null },
            adv?.fxScale ?: org.fcitx.fcitx5.android.data.theme.ThemeAdvanced.DEFAULT_FX_SCALE,
            adv?.fxLongScale ?: org.fcitx.fcitx5.android.data.theme.ThemeAdvanced.DEFAULT_FX_LONG_SCALE,
            adv?.fxSpeed ?: org.fcitx.fcitx5.android.data.theme.ThemeAdvanced.DEFAULT_FX_SPEED
        ) ?: return null
        effectView = fx
        return fx
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        removeCallbacks(longFxStarter)
        if (pressed) {
            ensureEffectView()?.startPress()
            // 长按特效 160ms 起（hierarchy/effects.json: holdFxStartMs）
            if (effectView != null) postDelayed(longFxStarter, 160L)
        } else {
            // 松手只收长按特效；按下特效（480ms 光带/光池）播完，不随松手被截断
            // （之前这里调 endAll()，短按一松手就全灭，看起来「一闪就没了」）。
            effectView?.releasePress()
        }
    }

    override fun performLongClick(): Boolean {
        ensureEffectView()?.startLongPress()
        return super.performLongClick()
    }

    override fun performLongClick(x: Float, y: Float): Boolean {
        ensureEffectView()?.startLongPress()
        return super.performLongClick(x, y)
    }

    /**
     * 高级主题的图片键帽：整张铺满键面、圆角裁切，键帽图不透明度按 keycapOpacity。
     * 宽度变体按按键类型选：字母键 letter / 功能键 wide / 回车 accent / 空格 space。
     */
    private fun keycapDrawableFor(
        spec: org.fcitx.fcitx5.android.data.theme.ResolvedKeySpec,
        variant: Variant,
    ): Drawable? {
        if (spec.keycapImage == "none") return null
        // 键帽层开关：关了就不画键帽图（键面退回色底）
        if (!ThemeManager.prefs.layerKeycap.getValue()) return null
        val style = spec.keycapImage
        val kind = when {
            def.viewId == R.id.button_space -> "space"
            variant == Variant.Accent -> "accent"
            variant == Variant.Alternative || variant == Variant.AltForeground -> "wide"
            else -> "letter"
        }
        val fileName = KeycapImages.fileNameFor(style, kind)
        // 混搭可以选别的主题的键帽家族：本主题没有就查全主题合集
        val path = theme.keycaps[fileName] ?: ThemeManager.allKeycapPaths[fileName]
        // 主题没内嵌键帽时，回退到 APK 内置的键帽素材库（assets/theme_keycaps）
        val bmp = path?.let { KeycapImages.decode(it) }
            ?: KeycapImages.decodeAsset(fileName)
            ?: return null
        // 还原为铺满画法：键帽图整张拉伸到键位大小（按用户要求还原上版），
        // 圆角随键面裁切，不透明度按 keycapOpacity。
        val clipped: Drawable = KeycapImages.clipRounded(BitmapDrawable(resources, bmp), radius).also { d ->
            d.alpha = (spec.keycapOpacity.coerceIn(0, 100) * 255 / 100f).roundToInt()
        }
        // 键帽图原来是铺满整个键位格（键与键之间贴死），gap 在这里才生效：
        // 与其它分支同一口径，四边各缩进 hMargin/vMargin。
        return if (hMargin > 0 || vMargin > 0)
            InsetDrawable(clipped, hMargin, vMargin, hMargin, vMargin)
        else clipped
    }

    /**
 * 高级主题的按压发光：沿键边缘向内衰减的辉光（GlowDrawable）。
 * - 有 pressedGlow 的主题：发光铺满键面（spread = 键高的 45%）
 * - pressedGlow=false：只给一圈细边光（spread 8px）
 * 用淡入淡出，长按期间保持亮。
 */
/** 发光色：取主题强调色的亮色版本（多数主题是暖白/暖橙），描边核心仍用白。 */
    private fun advGlowColor(): Int {
        // 主题/变体显式指定了发光色就用它
        theme.advanced?.glowColor?.let { return it }
        val accent = theme.accentKeyBackgroundColor
        return Color.rgb(
            (Color.red(accent) + (255 - Color.red(accent)) * 55 / 100).coerceIn(0, 255),
            (Color.green(accent) + (255 - Color.green(accent)) * 55 / 100).coerceIn(0, 255),
            (Color.blue(accent) + (255 - Color.blue(accent)) * 55 / 100).coerceIn(0, 255)
        )
    }

    private fun setupPressHighlight(mask: Drawable? = null) {
        if (theme.advanced != null) {
            val glow = advSpec?.pressedGlow == true
            val spread = if (glow) dp(22).toFloat() else dp(8).toFloat()
            appearanceView.foreground = GlowDrawable(
                radius = radius,
                spread = spread,
                glowColor = advGlowColor(),
                intensity = if (glow) 1f else 0.55f,
            )
            return
        }
        appearanceView.foreground = if (rippled) {
            RippleDrawable(
                ColorStateList.valueOf(theme.keyPressHighlightColor), null,
                // ripple should be masked with an opaque color
                mask ?: highlightMaskDrawable(Color.WHITE)
            )
        } else if (bordered && borderStroke) {
            StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    borderedKeyBackgroundDrawable(
                        Color.TRANSPARENT, theme.keyShadowColor,
                        radius, dp(2), hMargin, vMargin
                    )
                )
            }
        } else {
            StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    // use mask drawable as highlight directly
                    mask ?: highlightMaskDrawable(theme.keyPressHighlightColor)
                )
            }
        }
    }

    private fun highlightMaskDrawable(@ColorInt color: Int): Drawable {
        return if (bordered) insetRadiusDrawable(hMargin, vMargin, radius, color)
        else InsetDrawable(ColorDrawable(color), hMargin, vMargin, hMargin, vMargin)
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        appearanceView.alpha = if (enabled) 1f else styledFloat(android.R.attr.disabledAlpha)
    }

    fun updateBounds() {
        val (x, y) = cachedLocation.also { appearanceView.getLocationInWindow(it) }
        cachedBounds.set(x, y, x + appearanceView.width, y + appearanceView.height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (layoutMarginLeft != 0f || layoutMarginRight != 0f) {
            val w = right - left
            val h = bottom - top
            val layoutWidth = (w * (1f - layoutMarginLeft - layoutMarginRight)).roundToInt()
            appearanceView.updateLayoutParams<LayoutParams> {
                leftMargin = (w * layoutMarginLeft).roundToInt()
                rightMargin = (w * layoutMarginRight).roundToInt()
            }
            // sets `measuredWidth` and `measuredHeight` of `AppearanceView`
            // https://developer.android.com/guide/topics/ui/how-android-draws#measure
            appearanceView.measure(
                MeasureSpec.makeMeasureSpec(layoutWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
            )
        }
        super.onLayout(changed, left, top, right, bottom)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(longFxStarter)
        effectView?.let { fxOverlay()?.forget(this) }
        effectView = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        effectView?.let { fxOverlay()?.reposition(this) }
        onSizeChangedForKey(w, h, oldw, oldh)
    }

    /** 原 onSizeChanged 的逻辑（空格/回车等特殊键的底图与高亮）。 */
    private fun onSizeChangedForKey(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (bordered) return
        when (def.viewId) {
            R.id.button_space -> {
                val bkgRadius = dp(3f)
                val minHeight = dp(26)
                val hInset = dp(10)
                val vInset = if (h < minHeight) 0 else min((h - minHeight) / 2, dp(16))
                appearanceView.background = insetRadiusDrawable(
                    hInset, vInset, bkgRadius, theme.spaceBarColor
                )
                // InsetDrawable sets padding to container view; remove padding to prevent text from bing clipped
                appearanceView.padding = 0
                // apply press highlight for background area
                setupPressHighlight(
                    insetRadiusDrawable(
                        hInset, vInset, bkgRadius,
                        if (rippled) Color.WHITE else theme.keyPressHighlightColor
                    )
                )
            }
            R.id.button_return -> {
                val drawableSize = min(min(w, h), dp(35))
                val hInset = (w - drawableSize) / 2
                val vInset = (h - drawableSize) / 2
                appearanceView.background = insetOvalDrawable(
                    hInset, vInset, theme.accentKeyBackgroundColor
                )
                appearanceView.padding = 0
                setupPressHighlight(
                    insetOvalDrawable(
                        hInset, vInset, if (rippled) Color.WHITE else theme.keyPressHighlightColor
                    )
                )
            }
        }
    }
}

@SuppressLint("ViewConstructor")
open class TextKeyView(ctx: Context, theme: Theme, def: KeyDef.Appearance.Text) :
    KeyView(ctx, theme, def) {
    val mainText = view(::AutoScaleTextView) {
        isClickable = false
        isFocusable = false
        background = null
        text = def.displayText
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, def.textSize)
        textDirection = View.TEXT_DIRECTION_FIRST_STRONG_LTR
        // keep original typeface, apply textStyle only
        setTypeface(typeface, def.textStyle)
        setTextColor(
            advSpec?.textColor ?: when (def.variant) {
                Variant.Normal -> theme.keyTextColor
                Variant.AltForeground, Variant.Alternative -> theme.altKeyTextColor
                Variant.Accent -> theme.accentKeyTextColor
            }
        )
    }

    init {
        appearanceView.apply {
            add(mainText, lParams(wrapContent, wrapContent) {
                centerInParent()
            })
        }
    }
}

@SuppressLint("ViewConstructor")
class AltTextKeyView(ctx: Context, theme: Theme, def: KeyDef.Appearance.AltText) :
    TextKeyView(ctx, theme, def) {
    val altText = view(::AutoScaleTextView) {
        isClickable = false
        isFocusable = false
        // TODO hardcoded alt text size
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.666667f)
        setTypeface(typeface, Typeface.BOLD)
        text = def.altText
        textDirection = View.TEXT_DIRECTION_FIRST_STRONG_LTR
        setTextColor(
            // 下标符号：主题级 altTextColor（顶层字段）优先 → 主题级 advanced.altTextColor →
            // 主键文字色 → 原有 altKeyTextColor 兜底
            advSpec?.altTextColor ?: (theme as? Theme.Custom)?.altTextColor ?: advSpec?.textColor ?: when (def.variant) {
                Variant.Normal, Variant.AltForeground, Variant.Alternative -> theme.altKeyTextColor
                Variant.Accent -> theme.accentKeyTextColor
            }
        )
    }

    init {
        appearanceView.apply {
            add(altText, lParams(wrapContent, wrapContent))
        }
        applyLayout(resources.configuration.orientation)
    }

    private fun applyTopRightAltTextPosition() {
        mainText.updateLayoutParams<ConstraintLayout.LayoutParams> {
            // reset
            topMargin = 0
            bottomToTop = unset
            // set
            topToTop = parentId
            bottomToBottom = parentId
        }
        altText.visibility = View.VISIBLE
        altText.updateLayoutParams<ConstraintLayout.LayoutParams> {
            // reset
            bottomToBottom = unset; bottomMargin = 0
            // set
            topToTop = parentId; topMargin = vMargin
            leftToLeft = unset
            rightToRight = parentId; rightMargin = hMargin + dp(4)
        }
    }

    private fun applyBottomAltTextPosition() {
        mainText.updateLayoutParams<ConstraintLayout.LayoutParams> {
            // reset
            bottomToBottom = unset
            // set
            topToTop = parentId; topMargin = vMargin
            bottomToTop = altText.existingOrNewId
        }
        altText.visibility = View.VISIBLE
        altText.updateLayoutParams<ConstraintLayout.LayoutParams> {
            // reset
            topToTop = unset; topMargin = 0
            rightMargin = 0
            // set
            leftToLeft = parentId
            rightToRight = parentId
            bottomToBottom = parentId; bottomMargin = vMargin + dp(2)
        }
    }

    private fun applyNoAltTextPosition() {
        mainText.updateLayoutParams<ConstraintLayout.LayoutParams> {
            // reset
            topMargin = 0
            bottomToTop = unset
            // set
            topToTop = parentId
            bottomToBottom = parentId
        }
        altText.visibility = View.GONE
    }

    /** 有效标点位置：主题可覆盖（如键帽图占住底部时强制右上避让），否则用设置。 */
    private fun effectivePunctuationPosition(): PunctuationPosition =
        when (theme.advanced?.punctuationPosition) {
            "topRight" -> PunctuationPosition.TopRight
            "none" -> PunctuationPosition.None
            "bottom" -> PunctuationPosition.Bottom
            else -> ThemeManager.prefs.punctuationPosition.getValue()
        }

    private fun applyLayout(orientation: Int) {
        when (effectivePunctuationPosition()) {
            PunctuationPosition.Bottom -> when (orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> applyTopRightAltTextPosition()
                else -> applyBottomAltTextPosition()
            }
            PunctuationPosition.TopRight -> applyTopRightAltTextPosition()
            PunctuationPosition.None -> applyNoAltTextPosition()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (effectivePunctuationPosition() == PunctuationPosition.TopRight) {
            return
        }
        applyLayout(newConfig.orientation)
    }
}

/**
 * 高级主题的图标：按主题 iconStyle（filled / flame）+ 图标名从 assets/theme_icons 取 PNG。
 * 取不到（图标不在资源包里）返回 null，回退到内置 drawable。
 */
private fun iconAssetBitmapFor(
    spec: org.fcitx.fcitx5.android.data.theme.ResolvedKeySpec?,
    resources: android.content.res.Resources,
    @DrawableRes src: Int
): android.graphics.Bitmap? {
    if (spec == null) return null
    val resName = runCatching { resources.getResourceEntryName(src) }.getOrNull() ?: return null
    val iconName = KeycapImages.ICON_FILES[resName] ?: return null
    return KeycapImages.decodeIconAsset(iconName, spec.iconStyle)
}

@SuppressLint("ViewConstructor")
class ImageKeyView(ctx: Context, theme: Theme, def: KeyDef.Appearance.Image) :
    KeyView(ctx, theme, def) {
    val img = imageView {
        val bmp = iconAssetBitmapFor(advSpec, resources, def.src)
        // 家族渐变图标（advanced.iconStyle = qinghua/flame/...，且不是自定义纯色）：
        // 用色阶渐变替代单色 tint，和键帽/背景/特效同源。
        val gradStyle = advSpec?.iconStyle?.takeIf {
            it != "custom" && IconGradients.hasGradient(it)
        }
        val gradDrawable = gradStyle?.let {
            val size = dp((advSpec?.iconSize ?: 24).toFloat()).toInt().coerceAtLeast(dp(12))
            IconGradients.gradientDrawable(ctx, def.src, it, size)
        }
        if (gradDrawable != null) {
            isClickable = false
            isFocusable = false
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(gradDrawable)
        } else if (bmp != null) {
            isClickable = false
            isFocusable = false
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bmp)
            // 图标 tint：custom 用主题指定色；follow 用文字色
            imageTintList = ColorStateList.valueOf(
                advSpec?.iconColor ?: when (def.variant) {
                    Variant.Normal -> theme.keyTextColor
                    Variant.AltForeground, Variant.Alternative -> theme.altKeyTextColor
                    Variant.Accent -> theme.accentKeyTextColor
                }
            )
        } else {
            configure(theme, def.src, def.variant, advSpec?.iconColor)
        }
    }

    init {
        val size = dp((advSpec?.iconSize ?: 24).toFloat()).toInt().coerceAtLeast(dp(12))
        appearanceView.apply {
            add(img, lParams(size, size) {
                centerInParent()
            })
        }
    }
}

private fun ImageView.configure(
    theme: Theme,
    @DrawableRes src: Int,
    variant: Variant,
    tintOverride: Int? = null
) = apply {
    isClickable = false
    isFocusable = false
    imageTintList = ColorStateList.valueOf(
        tintOverride ?: when (variant) {
            Variant.Normal -> theme.keyTextColor
            Variant.AltForeground, Variant.Alternative -> theme.altKeyTextColor
            Variant.Accent -> theme.accentKeyTextColor
        }
    )
    imageResource = src
}

@SuppressLint("ViewConstructor")
class ImageTextKeyView(ctx: Context, theme: Theme, def: KeyDef.Appearance.ImageText) :
    TextKeyView(ctx, theme, def) {
    val img = imageView {
        configure(theme, def.src, def.variant)
    }

    init {
        appearanceView.apply {
            add(img, lParams(dp(13), dp(13)))
        }
        mainText.updateLayoutParams<ConstraintLayout.LayoutParams> {
            centerHorizontally()
            bottomToBottom = parentId
            bottomMargin = vMargin + dp(4)
            topToTop = unset
        }
        img.updateLayoutParams<ConstraintLayout.LayoutParams> {
            centerHorizontally()
            topToTop = parentId
        }
        updateMargins(resources.configuration.orientation)
    }

    private fun updateMargins(orientation: Int) {
        when (orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> {
                mainText.updateLayoutParams<ConstraintLayout.LayoutParams> {
                    bottomMargin = vMargin + dp(2)
                }
                img.updateLayoutParams<ConstraintLayout.LayoutParams> {
                    topMargin = vMargin + dp(4)
                }
            }
            else -> {
                mainText.updateLayoutParams<ConstraintLayout.LayoutParams> {
                    bottomMargin = vMargin + dp(4)
                }
                img.updateLayoutParams<ConstraintLayout.LayoutParams> {
                    topMargin = vMargin + dp(8)
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        updateMargins(newConfig.orientation)
    }
}
