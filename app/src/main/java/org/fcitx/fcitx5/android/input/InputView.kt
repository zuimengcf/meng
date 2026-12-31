/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Path
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.SeekBar
import org.fcitx.fcitx5.android.input.dialog.keyboardPositionDialogBuilder
import androidx.core.view.WindowInsetsCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.layout.KeyboardMode
import org.fcitx.fcitx5.android.input.layout.KeyboardPlacement
import org.fcitx.fcitx5.android.input.layout.CompactKeyboardSizing
import kotlin.math.abs
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.ImageView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.view.updateLayoutParams
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcaster
import org.fcitx.fcitx5.android.input.broadcast.PreeditEmptyStateComponent
import org.fcitx.fcitx5.android.input.broadcast.PunctuationComponent
import org.fcitx.fcitx5.android.input.broadcast.ReturnKeyDrawableComponent
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateComponent
import org.fcitx.fcitx5.android.input.clipboard.ClipboardWindow
import org.fcitx.fcitx5.android.input.enhance.EnhancePet
import org.fcitx.fcitx5.android.input.enhance.EnhancePetView
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.KeyboardHeightPercentBase.DisplayMetrics
import org.fcitx.fcitx5.android.input.keyboard.KeyboardHeightPercentBase.RealSize
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.picker.emojiPicker
import org.fcitx.fcitx5.android.input.picker.emoticonPicker
import org.fcitx.fcitx5.android.input.picker.symbolPicker
import org.fcitx.fcitx5.android.input.popup.PopupComponent
import org.fcitx.fcitx5.android.input.preedit.PreeditComponent
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.utils.unset
import org.fcitx.fcitx5.android.utils.windowManager
import org.mechdancer.dependency.DynamicScope
import org.mechdancer.dependency.manager.wrapToUniqueComponent
import org.mechdancer.dependency.plusAssign
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.above
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.endToStartOf
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.startToEndOf
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.imageDrawable
import timber.log.Timber

private class CompactPanelLayout(context: Context) : ConstraintLayout(context) {
    var cornerMode = KeyboardMode.Standard
    var requestedCornerRadius = 0f
    var clipHeightInset = 0
    var clippingEnabled = false

    override fun dispatchDraw(canvas: Canvas) {
        if (!clippingEnabled || width <= 0 || height <= clipHeightInset) {
            super.dispatchDraw(canvas)
            return
        }
        val path = Path().apply {
            addRoundRect(
                RectF(0f, 0f, width.toFloat(), (height - clipHeightInset).toFloat()),
                org.fcitx.fcitx5.android.input.layout.CompactPanelCorners.radii(
                    cornerMode, requestedCornerRadius, width, height - clipHeightInset
                ),
                Path.Direction.CW
            )
        }
        val saveCount = canvas.save()
        canvas.clipPath(path)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(saveCount)
    }
}

@SuppressLint("ViewConstructor")
class InputView(
    service: FcitxInputMethodService,
    fcitx: FcitxConnection,
    theme: Theme
) : BaseInputView(service, fcitx, theme) {

    private val keyBorder by ThemeManager.prefs.keyBorder

    private val customBackground = imageView {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }
    /**
     * 视频背景层（`Theme.Custom.backgroundVideo`）：垫在静态背景之上、按键之下。
     *
     * 常驻一个 View（与 petView/animView 同法）：主题有没有视频由内部判空——
     * 没视频时它 GONE 且不解码，不占资源。
     */
    private val videoBackground = ThemeVideoBackground(themedContext)

    private val placeholderOnClickListener = OnClickListener { }

    // use clickable view as padding, so MotionEvent can be split to padding view and keyboard view
    private val leftPaddingSpace = view(::View) {
        setOnClickListener(placeholderOnClickListener)
    }
    private val rightPaddingSpace = view(::View) {
        setOnClickListener(placeholderOnClickListener)
    }
    private val bottomPaddingSpace = view(::View) {
        // height as keyboardBottomPadding
        // bottomMargin as WindowInsets (Navigation Bar) offset
        setOnClickListener(placeholderOnClickListener)
    }

    private val scope = DynamicScope()
    private val broadcaster = InputBroadcaster()
    private val popup = PopupComponent()
    private val punctuation = PunctuationComponent()
    private val returnKeyDrawable = ReturnKeyDrawableComponent()
    private val preeditEmptyState = PreeditEmptyStateComponent()
    private val preedit = PreeditComponent()
    private val commonKeyActionListener = CommonKeyActionListener()
    private val windowManager = InputWindowManager()
    private val kawaiiBar = KawaiiBarComponent()
    private val horizontalCandidate = HorizontalCandidateComponent()
    private val keyboardWindow = KeyboardWindow()
    private val symbolPicker = symbolPicker()
    private val emojiPicker = emojiPicker()
    private val emoticonPicker = emoticonPicker()

    /**
     * 桌宠渲染层（增强主题的 `enhance.interact` kind=pet）。
     *
     * 【为什么常驻一个 View、由内部自己判空】主题可能在运行中被换掉
     * （`replaceInputView` 会重建 InputView），但「这一层是否存在」若跟着主题走，
     * 就要在每次主题变化时动态 add/remove View —— 那多一条容易错的路径。
     * 常驻 + 内部 `EnhancePet.config() == null` 直接 return，代价只有一次空绘制。
     */
    private val petView = EnhancePetView(themedContext)

    /**
     * 互动背景换了（选了一张 / 会话结束还原）→ 重设底图。
     * 换成监听器而不是让调用方直接改 imageDrawable：改的地方再多，都只走 [applyBackdrop] 一条。
     */
    private val onBackdropChange =
        org.fcitx.fcitx5.android.input.enhance.EnhanceBackdrop.OnBackdropChange { applyBackdrop() }

    /**
     * `anim` 件的渲染层（增强主题的 `enhance.anim`）：纯装饰动画，不消费触摸。
     * 与桌宠同法常驻，内部 `EnhanceAnimLayer.config() == null` 直接 return。
     */
    private val animView = org.fcitx.fcitx5.android.input.enhance.EnhanceAnimView(themedContext)

    private fun setupScope() {
        scope += this@InputView.wrapToUniqueComponent()
        scope += service.wrapToUniqueComponent()
        scope += fcitx.wrapToUniqueComponent()
        scope += theme.wrapToUniqueComponent()
        scope += themedContext.wrapToUniqueComponent()
        scope += broadcaster
        scope += popup
        scope += punctuation
        scope += returnKeyDrawable
        scope += preeditEmptyState
        scope += preedit
        scope += commonKeyActionListener
        scope += windowManager
        scope += kawaiiBar
        scope += horizontalCandidate
        broadcaster.onScopeSetupFinished(scope)
    }

    private val keyboardPrefs = AppPrefs.getInstance().keyboard

    private val focusChangeResetKeyboard by keyboardPrefs.focusChangeResetKeyboard

    private val keyboardHeightPercent = keyboardPrefs.keyboardHeightPercent
    private val keyboardHeightPercentLandscape = keyboardPrefs.keyboardHeightPercentLandscape
    private val keyboardSidePadding = keyboardPrefs.keyboardSidePadding
    private val keyboardSidePaddingLandscape = keyboardPrefs.keyboardSidePaddingLandscape
    private val keyboardBottomPadding = keyboardPrefs.keyboardBottomPadding
    private val keyboardBottomPaddingLandscape = keyboardPrefs.keyboardBottomPaddingLandscape

    private val advancedPrefs = AppPrefs.getInstance().advanced
    private val keyboardHeightPercentBase = advancedPrefs.keyboardHeightPercentBase

    private val themePrefs = ThemeManager.prefs

    /**
     * 三个增强开关（主题设置页的 sfx / anim / 互动）变了 → 立即同步，不用重弹键盘。
     */
    @Keep
    private val onEnhanceToggleChange = ManagedPreferenceProvider.OnChangeListener { key ->
        if (key in themePrefs.enhancePrefNames) applyEnhance()
        // 动画循环开关：视频背景也走它（播到末帧停/循环），拨动立即推给正在播的视频
        if (key == themePrefs.enhanceAnimLoop.key) videoBackground.applyLoop()
        // 背景层开关同时管视频层：关掉背景层 = 只留色底（视频也要让位）
        if (key == themePrefs.layerBackground.key) applyBackdrop()
    }

    /** 「允许 AI 操控桌宠」变了 → 只是 AI 工具门的重算，不需要重装三件 */
    @Keep
    private val onEnhanceAiChange = ManagedPreferenceProvider.OnChangeListener { key ->
        if (key == advancedPrefs.enhancePetAi.key) applyEnhance()
    }

    private val keyboardSizePrefs = listOf(
        keyboardHeightPercent,
        keyboardHeightPercentLandscape,
        keyboardSidePadding,
        keyboardSidePaddingLandscape,
        keyboardBottomPadding,
        keyboardBottomPaddingLandscape,
        keyboardHeightPercentBase,
        keyboardPrefs.keyboardMode,
        keyboardPrefs.oneHandWidthPercent,
        keyboardPrefs.oneHandEdgeMargin,
        keyboardPrefs.oneHandBottomMargin,
        keyboardPrefs.floatingWidthPercent,
        keyboardPrefs.floatingXPercent,
        keyboardPrefs.floatingYPercent,
        keyboardPrefs.floatingXPercentLandscape,
        keyboardPrefs.floatingYPercentLandscape,
        keyboardPrefs.oneHandCornerRadius,
        keyboardPrefs.floatingCornerRadius,
    )

    private val keyboardHeightPx: Int
        get() {
            val baseType = keyboardHeightPercentBase.getValue()
            val base = when (baseType) {
                DisplayMetrics -> resources.displayMetrics.heightPixels
                RealSize -> Point().also {
                    @Suppress("DEPRECATION")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        context.display
                    } else {
                        context.windowManager.defaultDisplay
                    }.getRealSize(it)
                }.y
            }
            val percent = when (resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardHeightPercentLandscape
                else -> keyboardHeightPercent
            }.getValue()
            Timber.d("keyboardHeightPx get(): baseType=${baseType}, base=${base}, percent=${percent}")
            return base * percent / 100
        }

    private val keyboardSidePaddingPx: Int
        get() {
            val value = when (resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardSidePaddingLandscape
                else -> keyboardSidePadding
            }.getValue()
            return dp(value)
        }

    private val keyboardBottomPaddingPx: Int
        get() {
            val value = when (resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardBottomPaddingLandscape
                else -> keyboardBottomPadding
            }.getValue()
            return dp(value)
        }

    @Keep
    private val onKeyboardSizeChangeListener = ManagedPreferenceProvider.OnChangeListener { key ->
        if (keyboardSizePrefs.any { it.key == key }) {
            if (key == keyboardPrefs.keyboardMode.key) {
                positionPointer = -1
                positionDragging = false
                dragXPercent = null
                dragYPercent = null
            }
            updateKeyboardSize()
        }
    }

    private var safeLeftInset = 0
    private var safeRightInset = 0
    private var safeTopInset = 0
    private var safeBottomInset = 0
    private var navBottomInset = 0
    private var dragXPercent: Int? = null
    private var dragYPercent: Int? = null
    private var positionPointer = -1
    private var dragDownX = 0f
    private var dragDownY = 0f
    private var dragStartLeft = 0
    private var dragStartTop = 0
    private var positionDragging = false

    private val landscape: Boolean
        get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private val floatingXPreference
        get() = if (landscape) keyboardPrefs.floatingXPercentLandscape else keyboardPrefs.floatingXPercent
    private val floatingYPreference
        get() = if (landscape) keyboardPrefs.floatingYPercentLandscape else keyboardPrefs.floatingYPercent

    private val compactPreeditReserve: Int
        get() = maxOf(preedit.ui.root.measuredHeight, dp((48 * resources.configuration.fontScale).toInt()))
    private val floatingSafeLeft: Int get() = safeLeftInset + dp(8)
    private val floatingSafeRight: Int get() = safeRightInset + dp(8)
    private val floatingSafeTop: Int get() = safeTopInset + compactPreeditReserve + dp(8)
    private val floatingSafeBottom: Int get() = safeBottomInset + dp(8)

    val isFloatingKeyboard: Boolean
        get() = keyboardPrefs.keyboardMode.getValue() == KeyboardMode.Floating

    private val positionHandle = LinearLayout(themedContext).apply {
        id = View.generateViewId()
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(theme.barColor)
    }
    private val moveHandle = TextView(themedContext).apply {
        gravity = Gravity.CENTER
        setTextColor(theme.altKeyTextColor)
        textSize = 12f
        setSingleLine(true)
        ellipsize = android.text.TextUtils.TruncateAt.END
        contentDescription = context.getString(R.string.position_drag_handle)
        isClickable = true
        isFocusable = true
        setOnClickListener { showKeyboardPositionMenu() }
    }

    val keyboardView: View

    private var compactCornerRadiusPx = 0f
    private var panelNavigationInset = 0

    init {
        // MUST call before any operation
        setupScope()

        // restore punctuation mapping in case of InputView recreation
        fcitx.launchOnReady {
            punctuation.updatePunctuationMapping(it.statusAreaActionsCached)
        }

        // make sure KeyboardWindow's view has been created before it receives any broadcast
        windowManager.addEssentialWindow(keyboardWindow, createView = true)
        windowManager.addEssentialWindow(symbolPicker)
        windowManager.addEssentialWindow(emojiPicker)
        windowManager.addEssentialWindow(emoticonPicker)
        // show KeyboardWindow by default
        windowManager.attachWindow(KeyboardWindow)

        broadcaster.onImeUpdate(fcitx.runImmediately { inputMethodEntryCached })

        customBackground.imageDrawable = theme.backgroundDrawable(keyBorder)

        keyboardView = CompactPanelLayout(themedContext).apply {
            // allow MotionEvent to be delivered to keyboard while pressing on padding views.
            // although it should be default for apps targeting Honeycomb (3.0, API 11) and higher,
            // but it's not the case on some devices ... just set it here
            isMotionEventSplittingEnabled = true
            // 背景图必须铺满整个键盘面板（含底部导航栏留白带）。
            // 只居中不约束尺寸时 ImageView 会按图片固有尺寸摆放，面板比图高时
            // 上下留出空白带（用户看到的「键盘底部空白」）；matchParent 后
            // CENTER_CROP 始终以面板为单位裁切，背景从顶到底连续。
            add(customBackground, lParams(matchParent, matchParent) {
                centerVertically()
                centerHorizontally()
            })
            // 视频背景：紧跟静态背景之上（z 序即在静态图之上、按键之下）。
            // 交互上不拦截触摸（TextureView 默认不消费点击以外的触摸，
            // 而这里整块都在按键之下，触摸只会落到按键上）。
            add(videoBackground, lParams(matchParent, matchParent) {
                centerVertically()
                centerHorizontally()
            })
            // 桌宠层 / 动画层：垫在背景之上、按键与候选栏之下（用户要求「桌宠在下层」）。
            // 先 add animView 再 add petView：动画在桌宠之下。
            // 触摸：桌宠只在自身上消费（其余点透），而且它此刻在按键层下面——
            // 键帽盖住的那部分触摸归键帽，露在键帽外的部分才归桌宠。
            add(animView, lParams(matchParent, matchParent))
            add(petView, lParams(matchParent, matchParent))
            add(positionHandle, lParams(matchParent, dp(44)) {
                topOfParent()
                centerHorizontally()
            })
            add(kawaiiBar.view, lParams(matchParent, dp(KawaiiBarComponent.HEIGHT)) {
                below(positionHandle)
                centerHorizontally()
            })
            add(leftPaddingSpace, lParams {
                below(kawaiiBar.view)
                startOfParent()
                bottomOfParent()
            })
            add(rightPaddingSpace, lParams {
                below(kawaiiBar.view)
                endOfParent()
                bottomOfParent()
            })
            add(windowManager.view, lParams {
                below(kawaiiBar.view)
                above(bottomPaddingSpace)
                /**
                 * set start and end constrain in [updateKeyboardSize]
                 */
            })
            add(bottomPaddingSpace, lParams {
                startToEndOf(leftPaddingSpace)
                endToStartOf(rightPaddingSpace)
                bottomOfParent()
            })
            applyEnhance()
        }

        setupPositionHandle()
        updateKeyboardSize()

        add(preedit.ui.root, lParams(0, wrapContent) {
            above(keyboardView)
            startToStart = keyboardView.id
            endToEnd = keyboardView.id
        })
        add(keyboardView, lParams(matchParent, wrapContent) {
            centerHorizontally()
            bottomOfParent()
        })
        add(popup.root, lParams(matchParent, matchParent) {
            centerVertically()
            centerHorizontally()
        })

        preedit.ui.root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop && keyboardPrefs.keyboardMode.getValue() != KeyboardMode.Standard) {
                post { updateKeyboardSize() }
            }
        }
        updateKeyboardSize()
        keyboardPrefs.registerOnChangeListener(onKeyboardSizeChangeListener)
        advancedPrefs.registerOnChangeListener(onKeyboardSizeChangeListener)
        advancedPrefs.registerOnChangeListener(onEnhanceAiChange)
        themePrefs.registerOnChangeListener(onEnhanceToggleChange)
        org.fcitx.fcitx5.android.input.enhance.EnhanceBackdrop.addListener(onBackdropChange)
    }

    private fun updateKeyboardSize() {
        val mode = keyboardPrefs.keyboardMode.getValue()
        val standard = mode == KeyboardMode.Standard
        val floating = mode == KeyboardMode.Floating
        // One-handed typing does not pay for a permanent control row. All modes
        // remain reachable through the normal tools menu (long press is a shortcut).
        positionHandle.visibility = if (floating) VISIBLE else GONE
        preedit.ui.setCompactLayout(!standard)
        val parentHeight = height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val parentWidth = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val safeTop = if (standard) safeTopInset + dp(64)
            else safeTopInset + compactPreeditReserve + dp(8)
        val safeBottom = if (floating) floatingSafeBottom else 0
        val navPadding = if (floating) 0 else if (standard) navBottomInset else maxOf(navBottomInset, safeBottomInset)
        val barHeight = dp(KawaiiBarComponent.HEIGHT)
        val preferredHandle = if (floating) dp(maxOf(24f, 20f * resources.configuration.fontScale).toInt()) else 0
        val sizing = if (standard) null else CompactKeyboardSizing.calculate(
            availableHeight = (parentHeight - safeTop - safeBottom - navPadding).coerceAtLeast(0),
            desiredContentHeight = keyboardHeightPx,
            barHeight = barHeight,
            handleHeight = preferredHandle,
            desiredBottomPadding = if (floating) 0 else keyboardBottomPaddingPx,
            desiredBottomMargin = if (floating) 0 else dp(keyboardPrefs.oneHandBottomMargin.getValue().coerceIn(0, 100)),
            preferredMinimumContentHeight = dp(144)
        )
        // Keep standard mode's established dimensions and padding unchanged.
        val bottomPadding = sizing?.bottomPadding ?: keyboardBottomPaddingPx
        val handleHeight = sizing?.handleHeight ?: 0
        val contentHeight = sizing?.contentHeight ?: keyboardHeightPx.coerceIn(
            1, (parentHeight - safeTop - barHeight - bottomPadding - navPadding).coerceAtLeast(1))
        positionHandle.updateLayoutParams { height = handleHeight }
        moveHandle.updateLayoutParams { height = handleHeight }
        windowManager.view.updateLayoutParams { height = contentHeight }
        bottomPaddingSpace.updateLayoutParams<LayoutParams> {
            height = bottomPadding
            bottomMargin = navPadding
        }
        val panelHeight = contentHeight + barHeight + handleHeight + bottomPadding + navPadding
        compactCornerRadiusPx = if (standard) 0f else dp(
            (if (floating) keyboardPrefs.floatingCornerRadius else keyboardPrefs.oneHandCornerRadius)
                .getValue().coerceIn(0, 40)
        ).toFloat()
        panelNavigationInset = navPadding
        // Clip only the visible keyboard body. Preedit and long-press popups are
        // siblings, so rounded corners never cut off the popup or its touch area.
        (keyboardView as CompactPanelLayout).apply {
            cornerMode = mode
            requestedCornerRadius = compactCornerRadiusPx
            clipHeightInset = panelNavigationInset
            clippingEnabled = !standard && compactCornerRadiusPx > 0f
            invalidate()
        }
        val placement = KeyboardPlacement.calculate(
            mode, parentWidth, parentHeight, panelHeight, safeTop, safeBottom, dp(240),
            if (floating) keyboardPrefs.floatingWidthPercent.getValue() else keyboardPrefs.oneHandWidthPercent.getValue(),
            dp(keyboardPrefs.oneHandEdgeMargin.getValue().coerceIn(0, 80)),
            sizing?.bottomMargin ?: 0,
            dragXPercent ?: floatingXPreference.getValue(),
            dragYPercent ?: floatingYPreference.getValue(),
            if (floating) floatingSafeLeft else safeLeftInset,
            if (floating) floatingSafeRight else safeRightInset
        )
        if (keyboardView.layoutParams != null) {
            keyboardView.updateLayoutParams<LayoutParams> {
                width = placement.width
                height = placement.height
                startToStart = unset
                endToEnd = unset
                topToTop = unset
                bottomToBottom = unset
                leftToLeft = LayoutParams.PARENT_ID
                rightToRight = unset
                leftMargin = placement.left
                rightMargin = 0
                if (floating) {
                    topToTop = LayoutParams.PARENT_ID
                    topMargin = placement.top
                    bottomMargin = 0
                } else {
                    bottomToBottom = LayoutParams.PARENT_ID
                    bottomMargin = (parentHeight - placement.top - placement.height).coerceAtLeast(0)
                    topMargin = 0
                }
            }
        }
        // Compact modes have one shared horizontal boundary: preedit, candidate
        // bar and every window (keys, tools, clipboard and emoji). Standard keeps
        // the user's old symmetric padding.
        val sidePadding = if (standard) keyboardSidePaddingPx.coerceIn(
            0, ((placement.width - dp(180)) / 2).coerceAtLeast(0)) else 0
        leftPaddingSpace.visibility = if (sidePadding == 0) GONE else VISIBLE
        rightPaddingSpace.visibility = if (sidePadding == 0) GONE else VISIBLE
        leftPaddingSpace.updateLayoutParams { width = sidePadding }
        rightPaddingSpace.updateLayoutParams { width = sidePadding }
        windowManager.view.updateLayoutParams<LayoutParams> {
            startToStart = unset
            endToEnd = unset
            startToEndOf(leftPaddingSpace)
            endToStartOf(rightPaddingSpace)
        }
        preedit.ui.root.setPadding(sidePadding, 0, sidePadding, 0)
        kawaiiBar.view.setPadding(sidePadding, 0, sidePadding, 0)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        positionPointer = -1
        positionDragging = false
        dragXPercent = null
        dragYPercent = null
        updateKeyboardSize()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) updateKeyboardSize()
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val compat = WindowInsetsCompat.toWindowInsetsCompat(insets)
        val safe = compat.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val gestures = compat.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())
        safeLeftInset = maxOf(safe.left, gestures.left)
        safeRightInset = maxOf(safe.right, gestures.right)
        safeTopInset = safe.top
        safeBottomInset = maxOf(safe.bottom, gestures.bottom)
        navBottomInset = getNavBarBottomInset(insets)
        updateKeyboardSize()
        return insets
    }

    /** Only the visible panel, preedit and actual popup children receive touches.
     * In floating mode the rest of the IME window passes through to the app. */
    fun computeTouchableRegion(region: Region) {
        region.setEmpty()
        fun include(view: View) {
            if (view.visibility != VISIBLE || view.width <= 0 || view.height <= 0) return
            val location = IntArray(2)
            view.getLocationInWindow(location)
            if (view === keyboardView && keyboardView.clipToOutline) {
                val visibleHeight = (view.height - panelNavigationInset).coerceAtLeast(0)
                val radius = org.fcitx.fcitx5.android.input.layout.CompactPanelCorners.radius(
                    compactCornerRadiusPx, view.width, visibleHeight)
                val path = Path().apply {
                    addRoundRect(location[0].toFloat(), location[1].toFloat(),
                        (location[0] + view.width).toFloat(), (location[1] + visibleHeight).toFloat(),
                        radius, radius, Path.Direction.CW)
                }
                val rounded = Region().apply {
                    setPath(path, Region(location[0], location[1], location[0] + view.width,
                        location[1] + visibleHeight))
                }
                region.op(rounded, Region.Op.UNION)
            } else {
                region.op(Rect(location[0], location[1], location[0] + view.width,
                    location[1] + view.height), Region.Op.UNION)
            }
        }
        include(keyboardView)
        include(preedit.ui.root)
        for (i in 0 until popup.root.childCount) include(popup.root.getChildAt(i))
    }

    private fun setupPositionHandle() {
        positionHandle.addView(moveHandle, LinearLayout.LayoutParams(matchParent, dp(24)))
        moveHandle.setText(R.string.position_drag_handle)
        moveHandle.setOnLongClickListener { showKeyboardPositionMenu(); true }
        moveHandle.setOnTouchListener { view, event ->
            if (!isFloatingKeyboard) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    positionPointer = event.getPointerId(0)
                    dragDownX = event.rawX
                    dragDownY = event.rawY
                    dragStartLeft = keyboardView.left
                    dragStartTop = keyboardView.top
                    positionDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (positionPointer < 0) return@setOnTouchListener false
                    val index = event.findPointerIndex(positionPointer)
                    if (index < 0) {
                        finishPositionDrag(view, false)
                        return@setOnTouchListener true
                    }
                    // rawX(index) is API 29+. Derive the tracked pointer's screen
                    // coordinate from pointer zero for Android 6+ compatibility.
                    // Only a screen-space delta is added to the parent-space origin,
                    // so non-zero IME window offsets do not introduce a position bias.
                    val dx = event.rawX + event.getX(index) - event.getX(0) - dragDownX
                    val dy = event.rawY + event.getY(index) - event.getY(0) - dragDownY
                    if (!positionDragging && (abs(dx) > ViewConfiguration.get(context).scaledTouchSlop ||
                                abs(dy) > ViewConfiguration.get(context).scaledTouchSlop)) positionDragging = true
                    if (positionDragging) {
                        val travelY = height - floatingSafeBottom - floatingSafeTop - keyboardView.height
                        dragXPercent = KeyboardPlacement.percentForOffset(
                            (dragStartLeft + dx).toInt() - floatingSafeLeft,
                            width - floatingSafeLeft - floatingSafeRight - keyboardView.width)
                        dragYPercent = KeyboardPlacement.percentForOffset(
                            (dragStartTop + dy).toInt() - floatingSafeTop, travelY)
                        updateKeyboardSize()
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == positionPointer) finishPositionDrag(view, false)
                    true
                }
                MotionEvent.ACTION_UP -> { finishPositionDrag(view, true); true }
                MotionEvent.ACTION_CANCEL -> { finishPositionDrag(view, false, commit = false); true }
                else -> true
            }
        }
    }

    private fun finishPositionDrag(view: View, allowClick: Boolean, commit: Boolean = true) {
        if (positionPointer < 0) return
        positionPointer = -1
        if (positionDragging && commit) {
            dragXPercent?.let { floatingXPreference.setValue(it) }
            dragYPercent?.let { floatingYPreference.setValue(it) }
        } else if (!positionDragging && allowClick) view.performClick()
        dragXPercent = null
        dragYPercent = null
        positionDragging = false
        updateKeyboardSize()
    }

    fun showKeyboardPositionMenu() {
        val modes = KeyboardMode.entries
        val labels = modes.map { context.getString(it.stringRes) }.toTypedArray()
        val builder = keyboardPositionDialogBuilder(context)
            .setTitle(R.string.keyboard_position_mode)
            .setSingleChoiceItems(labels, modes.indexOf(keyboardPrefs.keyboardMode.getValue())) { dialog, index ->
                keyboardPrefs.keyboardMode.setValue(modes[index])
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (keyboardPrefs.keyboardMode.getValue() != KeyboardMode.Standard) {
            builder.setNeutralButton(R.string.position_adjust) { _, _ -> showPositionAdjustment() }
        }
        service.showDialog(builder.create())
    }

    private fun showPositionAdjustment() {
        val floating = isFloatingKeyboard
        // Capture the orientation's preference objects for the lifetime of this
        // dialog; rotating must not write portrait sliders into landscape keys.
        val xPreference = floatingXPreference
        val yPreference = floatingYPreference
        val orientationLabel = context.getString(if (landscape) R.string.landscape else R.string.portrait)
        val builder = keyboardPositionDialogBuilder(context)
        val dialogContext = builder.context
        val container = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val changes = mutableListOf<() -> Unit>()
        fun slider(title: Int, pref: org.fcitx.fcitx5.android.data.prefs.ManagedPreference.PInt,
                   min: Int, max: Int, unit: String) {
            val label = TextView(dialogContext)
            val bar = SeekBar(dialogContext).apply {
                this.max = max - min
                progress = pref.getValue().coerceIn(min, max) - min
            }
            fun labelValue(value: Int) { label.text = context.getString(title) + "：" + value + unit }
            labelValue(bar.progress + min)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { labelValue(progress + min) }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            container.addView(label)
            container.addView(bar, LinearLayout.LayoutParams(matchParent, dp(44)))
            changes += { pref.setValue(bar.progress + min) }
        }
        if (floating) {
            slider(R.string.position_width, keyboardPrefs.floatingWidthPercent, 55, 95, "%")
            slider(R.string.position_horizontal, xPreference, 0, 100, "%")
            slider(R.string.position_vertical, yPreference, 0, 100, "%")
        } else {
            slider(R.string.position_width, keyboardPrefs.oneHandWidthPercent, 55, 95, "%")
            slider(R.string.position_edge_margin, keyboardPrefs.oneHandEdgeMargin, 0, 80, "dp")
            slider(R.string.position_bottom_margin, keyboardPrefs.oneHandBottomMargin, 0, 100, "dp")
        }
        slider(R.string.position_corner_radius,
            if (floating) keyboardPrefs.floatingCornerRadius else keyboardPrefs.oneHandCornerRadius,
            0, 40, "dp")
        val scroll = android.widget.ScrollView(dialogContext).apply { addView(container) }
        service.showDialog(builder
            .setTitle(if (floating) context.getString(R.string.position_floating_adjust) + " · " + orientationLabel
                else context.getString(R.string.position_one_hand_adjust))
            .setView(scroll)
            .setPositiveButton(android.R.string.ok) { _, _ -> changes.forEach { it() } }
            .setNeutralButton(R.string.position_reset) { _, _ ->
                if (floating) {
                    keyboardPrefs.floatingWidthPercent.setValue(78)
                    xPreference.setValue(50)
                    yPreference.setValue(85)
                    keyboardPrefs.floatingCornerRadius.setValue(AppPrefs.DEFAULT_COMPACT_CORNER_RADIUS_DP)
                } else {
                    keyboardPrefs.oneHandWidthPercent.setValue(AppPrefs.DEFAULT_ONE_HAND_WIDTH_PERCENT)
                    keyboardPrefs.oneHandEdgeMargin.setValue(0)
                    keyboardPrefs.oneHandBottomMargin.setValue(0)
                    keyboardPrefs.oneHandCornerRadius.setValue(AppPrefs.DEFAULT_COMPACT_CORNER_RADIUS_DP)
                }
            }
            .setNegativeButton(android.R.string.cancel, null).create())
    }

    /**
     * called when [InputView] is about to show, or restart
     */
    /**
     * 重新展示剪切板窗口（搜索结果/取消搜索后调用）。
     * 搜索输入窗口是独立 Activity，聚焦时会切回键盘窗口；搜索完成后需回到剪切板窗口展示过滤结果。
     */
    fun showClipboardWindow() {
        windowManager.attachWindow(ClipboardWindow())
    }

    fun startInput(info: EditorInfo, capFlags: CapabilityFlags, restarting: Boolean = false) {
        val editorFlags = CapabilityFlags.fromEditorInfo(info)
        commonKeyActionListener.startCalculatorInput(
            !capFlags.has(CapabilityFlag.Password) && !capFlags.has(CapabilityFlag.Sensitive) &&
                !editorFlags.has(CapabilityFlag.Password) && !editorFlags.has(CapabilityFlag.Sensitive)
        )
        broadcaster.onStartInput(info, capFlags)
        returnKeyDrawable.updateDrawableOnEditorInfo(info)
        if (focusChangeResetKeyboard || !restarting) {
            windowManager.attachWindow(KeyboardWindow)
        }
    }

    override fun onStartHandleFcitxEvent() {
        val inputPanelData = fcitx.runImmediately { inputPanelCached }
        val inputMethodEntry = fcitx.runImmediately { inputMethodEntryCached }
        val statusAreaActions = fcitx.runImmediately { statusAreaActionsCached }
        arrayOf(
            FcitxEvent.InputPanelEvent(inputPanelData),
            FcitxEvent.IMChangeEvent(inputMethodEntry),
            FcitxEvent.StatusAreaEvent(
                FcitxEvent.StatusAreaEvent.Data(statusAreaActions, inputMethodEntry)
            )
        ).forEach { handleFcitxEvent(it) }
    }

    override fun handleFcitxEvent(it: FcitxEvent<*>) {
        when (it) {
            is FcitxEvent.CandidateListEvent -> {
                broadcaster.onCandidateUpdate(it.data)
            }
            is FcitxEvent.ClientPreeditEvent -> {
                preeditEmptyState.updatePreeditEmptyState(clientPreedit = it.data)
                broadcaster.onClientPreeditUpdate(it.data)
            }
            is FcitxEvent.InputPanelEvent -> {
                preeditEmptyState.updatePreeditEmptyState(preedit = it.data.preedit)
                broadcaster.onInputPanelUpdate(it.data)
            }
            is FcitxEvent.IMChangeEvent -> {
                broadcaster.onImeUpdate(it.data)
            }
            is FcitxEvent.StatusAreaEvent -> {
                punctuation.updatePunctuationMapping(it.data.actions)
                broadcaster.onStatusAreaUpdate(it.data.actions)
            }
            else -> {}
        }
    }

    fun updateSelection(start: Int, end: Int) {
        broadcaster.onSelectionUpdate(start, end)
    }

    /** 只在服务确认是外部光标变化时失效，正常上屏的预测回调不清空表达式。 */
    fun invalidateCalculator() = commonKeyActionListener.clearCalculator()

    fun endCalculatorInput() = commonKeyActionListener.endCalculatorInput()

    @RequiresApi(Build.VERSION_CODES.R)
    fun handleInlineSuggestions(response: InlineSuggestionsResponse): Boolean {
        return kawaiiBar.handleInlineSuggestions(response)
    }

    /**
     * 把当前主题的增强处理器装上去（声效 / 动画 / 桌宠三件各自独立）。
     *
     * 【为什么在 InputView 里做】InputView 是「主题」这个参数的持有者
     * （构造参数 `theme`），也是键盘每次弹起时重建的对象。增强处理器的生命周期
     * 就是「跟着这块键盘走」：弹起时装、重建时重装、卸下时收尾。
     *
     * 三个开关都在主题设置页（`ThemePrefs`，默认全关）——三件都是「主题的内容」。
     * 一次 [EnhanceHost.Toggles.read] 读全，三个 Boolean 不分开传（顺序写反没人看得见）。
     */
    private fun applyEnhance() {
        val toggles = org.fcitx.fcitx5.android.input.enhance.EnhanceHost.Toggles.read()
        val custom = theme as? org.fcitx.fcitx5.android.data.theme.Theme.Custom
        org.fcitx.fcitx5.android.input.enhance.EnhanceHost.onTheme(theme, toggles)
        val files = custom?.enhanceFiles.orEmpty()
        petView.setEnhanceFiles(files)
        petView.reload()
        petView.visibility = if (toggles.interact && EnhancePet.isActive()) VISIBLE else GONE
        animView.reload()
        animView.visibility =
            if (toggles.anim && org.fcitx.fcitx5.android.input.enhance.EnhanceAnimLayer.isActive()) VISIBLE
            else GONE
        // 互动背景：装上的那一下先把底图对齐一次（可能是换主题/拨开关之后）
        applyBackdrop()
    }

    /**
     * 把底图设成「此刻该有的那张」：互动背景临时换上的就用它，否则为主题自己的背景。
     *
     * 【为什么只在这一个方法里动 `customBackground.imageDrawable`】
     * 主题背景的唯一赋值点原本在 init 里；互动背景是临时叠加层，若再加一处直赋值，
     * 「还原」一定会被漏掉。所以统一走这里：谁都不是直接写 imageDrawable，
     * 而是改状态（[EnhanceBackdrop] 的 tempPath）然后调这个方法取当前值。
     */
    private fun applyBackdrop() {
        val bd = org.fcitx.fcitx5.android.input.enhance.EnhanceBackdrop
        // 视频背景（主题自带）：互动背景临时换上的那张是静图，它优先——
        // 临时背景在时视频层让位（GONE + 释放解码），收起键盘/换回主题时再恢复。
        val custom = theme as? org.fcitx.fcitx5.android.data.theme.Theme.Custom
        val layerOn = ThemeManager.prefs.layerBackground.getValue()
        val video = if (layerOn) custom?.backgroundVideo.orEmpty() else ""
        if (bd.isTemp() || video.isEmpty()) videoBackground.setVideo("")
        else videoBackground.setVideo(video)
        if (bd.isTemp()) {
            val bmp = runCatching {
                android.graphics.BitmapFactory.decodeFile(bd.tempPath)
            }.getOrNull()
            if (bmp != null) {
                customBackground.imageDrawable =
                    android.graphics.drawable.BitmapDrawable(resources, bmp).apply {
                        // 与主题多背景同一个压暗口径（brightness 默认 70 → 压 30%）
                        colorFilter = org.fcitx.fcitx5.android.utils.DarkenColorFilter(30)
                    }
                return
            }
        }
        // 没换（或图读不出来）→ 主题背景。这就是「输入法收起即还原」的落点。
        customBackground.imageDrawable = theme.backgroundDrawable(keyBorder)
    }

    /** 输入法弹起：开始一次键盘会话（互动背景按日期/好感挑一张临时换上） */
    fun beginEnhanceSession() {
        // 视频背景：弹起就接着播（收起时只是暂停，不是释放）
        videoBackground.resume()
        val bd = org.fcitx.fcitx5.android.input.enhance.EnhanceBackdrop
        if (!bd.hasItems()) return
        if (!EnhancePet.isActive()) return
        bd.beginSession(EnhancePet.currentAffinity())
        applyBackdrop()
    }

    /** 输入法收起：临时背景交还给主题（不写回主题 json） */
    fun endEnhanceSession() {
        org.fcitx.fcitx5.android.input.enhance.EnhanceBackdrop.endSession()
        applyBackdrop()
        // 收起键盘：视频暂停（还在解码烧电就没道理了），下次弹起 resume 接着播
        videoBackground.pause()
    }

    /**
     * 桌宠触摸直送。
     *
     * 【为什么需要】桌宠层垫在键帽之下（用户要求「桌宠在下层」），按 z 序正常分发的话
     * 这一块反而先被键帽吃掉，桌宠永远点不到。所以按下时先问 [EnhancePetView.hitTest]：
     * 命中就把这一条手势整条交给桌宠（自己不敲字），没命中就一点也不干扰键盘。
     */
    private var petStealing = false
    private val petLoc = IntArray(2)
    private val selfLoc = IntArray(2)

    /** 把事件坐标从 InputView 系平移到 petView 系（两层中间隔着 keyboardView） */
    private fun petEvent(ev: MotionEvent): MotionEvent {
        petView.getLocationInWindow(petLoc)
        getLocationInWindow(selfLoc)
        return MotionEvent.obtain(ev).apply {
            offsetLocation(selfLoc[0] - petLoc[0].toFloat(), selfLoc[1] - petLoc[1].toFloat())
        }
    }

    /**
     * 这个窗口坐标点落在某个键位上吗？
     *
     * 【为什么要问这一句】桌宠的定位是「站在空格键上沿」，数字/符号键盘上它退回
     * 本层底部中央——两处都正压在键帽上。旧逻辑是「命中桌宠就整条手势交出去」，
     * 于是被压住的那几个键永远收不到 ACTION_DOWN，点不动（数字键盘尤其明显：它没有
     * 空格键，桌宠必落底部中央）。
     *
     * 现在的判定是「**键优先**」：点在键帽上就一点不抢，只有点在键与键之外的
     * 空处时才归桌宠——这正是 z 序上「桌宠在按键之下」本来该有的语义。
     */
    private fun keyAt(x: Float, y: Float): Boolean {
        val root = petView.parent as? ViewGroup ?: return false
        if (containsKey(root, x, y)) return true
        // 候选栏 / 顶部 bar：不是 KeyView，但一样**优先于桌宠**。
        // 否则桌宠（垫在按键之下）会抢先吃掉候选点击 → 选词变成戳桌宠。
        val loc = IntArray(2)
        kawaiiBar.view.getLocationInWindow(loc)
        val left = loc[0] - petLoc[0]
        val top = loc[1] - petLoc[1]
        if (kawaiiBar.view.visibility == View.VISIBLE && kawaiiBar.view.height > 0 &&
            x >= left && x < left + kawaiiBar.view.width &&
            y >= top && y < top + kawaiiBar.view.height
        ) return true
        return false
    }

    /** 坐标是 petView 系（与 hitTest 同一套）——键的位置也换算到这一系比较 */
    private fun containsKey(v: View, x: Float, y: Float): Boolean {
        if (v is org.fcitx.fcitx5.android.input.keyboard.KeyView) {
            val loc = IntArray(2)
            v.getLocationInWindow(loc)
            val left = loc[0] - petLoc[0]
            val top = loc[1] - petLoc[1]
            return x >= left && x < left + v.width && y >= top && y < top + v.height
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.visibility != View.VISIBLE) continue
                if (containsKey(c, x, y)) return true
            }
        }
        return false
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (petView.visibility == VISIBLE) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                val e = petEvent(ev)
                // 键优先：压在键帽上的那一下一点不抢（见 keyAt 的注释）
                val hit = petView.hitTest(e.x, e.y) && !keyAt(e.x, e.y)
                e.recycle()
                petStealing = hit
                if (hit) {
                    val d = petEvent(ev)
                    petView.dispatchTouchEvent(d)
                    d.recycle()
                    return true
                }
            } else if (petStealing) {
                val d = petEvent(ev)
                petView.dispatchTouchEvent(d)
                d.recycle()
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL)
                    petStealing = false
                return true
            }
        } else {
            petStealing = false
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        // 键盘被卸下＝这次会话结束：临时背景立刻交还主题（不写回主题 json）
        endEnhanceSession()
        // 视频背景：停播并释放解码器（键盘不再显示就没必要继续解码）
        videoBackground.releasePlayer()
        org.fcitx.fcitx5.android.input.enhance.EnhanceBackdrop.removeListener(onBackdropChange)
        themePrefs.unregisterOnChangeListener(onEnhanceToggleChange)
        advancedPrefs.unregisterOnChangeListener(onEnhanceAiChange)
        commonKeyActionListener.endCalculatorInput()
        advancedPrefs.unregisterOnChangeListener(onKeyboardSizeChangeListener)
        keyboardPrefs.unregisterOnChangeListener(onKeyboardSizeChangeListener)
        // clear DynamicScope, implies that InputView should not be attached again after detached.
        scope.clear()
        super.onDetachedFromWindow()
    }

}
