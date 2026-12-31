/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemePrefs.NavbarBackground
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import org.fcitx.fcitx5.android.input.enhance.EnhanceAnimView
import org.fcitx.fcitx5.android.input.enhance.EnhanceHost
import org.fcitx.fcitx5.android.input.enhance.EnhancePetView
import org.fcitx.fcitx5.android.input.enhance.EnhanceSfxBridge
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.TextKeyboard
import org.fcitx.fcitx5.android.utils.navbarFrameHeight
import splitties.dimensions.dp
import splitties.views.backgroundColor
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.centerInParent
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.startToEndOf
import splitties.views.dsl.constraintlayout.endToStartOf
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.horizontalMargin
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.imageDrawable
import splitties.views.imageResource
import splitties.views.padding

class KeyboardPreviewUi(
    override val ctx: Context,
    val theme: Theme,
    /**
     * 预览要不要**模拟增强模块**（音效/动画/互动）。
     *
     * 【为什么默认关】主题列表/自定义编辑页的预览只是「看看样子」，
     * 不该因为主题带增强就把桌宠/动画强制拉起来（用户没开开关不该看到）。
     * 混搭页（[ThemeMixActivity]）传 true：用户要在那里逐个试音效/动画/互动，
     * 必须能真的看到、听到。
     */
    private val simulateEnhance: Boolean = false,
) : Ui {

    var intrinsicWidth: Int = -1
        private set

    var intrinsicHeight: Int = -1
        private set

    private val keyboardPrefs = AppPrefs.getInstance().keyboard
    private val keyboardHeightPercent by keyboardPrefs.keyboardHeightPercent
    private val keyboardHeightPercentLandscape by keyboardPrefs.keyboardHeightPercentLandscape
    private val keyboardSidePadding by keyboardPrefs.keyboardSidePadding
    private val keyboardSidePaddingLandscape by keyboardPrefs.keyboardSidePaddingLandscape
    private val keyboardBottomPadding by keyboardPrefs.keyboardBottomPadding
    private val keyboardBottomPaddingLandscape by keyboardPrefs.keyboardBottomPaddingLandscape

    private val keyboardSidePaddingPx: Int
        get() {
            val value = when (ctx.resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardSidePaddingLandscape
                else -> keyboardSidePadding
            }
            return ctx.dp(value)
        }

    private val keyboardBottomPaddingPx: Int
        get() {
            val value = when (ctx.resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardBottomPaddingLandscape
                else -> keyboardBottomPadding
            }
            return ctx.dp(value)
        }

    private val navbarBackground = ThemeManager.prefs.navbarBackground
    private val keyBorder by ThemeManager.prefs.keyBorder

    private val navbarBkgChangeListener = ManagedPreference.OnChangeListener<Any> { _, _ ->
        recalculateSize()
    }

    private val bkg = imageView {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }

    private val barHeight = ctx.dp(40)
    // 顶栏：左 expand_more 按钮 + 中间工具栏图标 + 右 arrow_drop_down 按钮（对齐 IdleUi / ButtonsBarUi）
    private val menuButton = ToolButton(ctx, R.drawable.ic_baseline_expand_more_24, theme)
    private val hideKeyboardButton = ToolButton(ctx, R.drawable.ic_baseline_arrow_drop_down_24, theme)
    private val toolbarIcons: List<ImageView> = listOf(
        R.drawable.ic_baseline_undo_24,
        R.drawable.ic_baseline_redo_24,
        R.drawable.ic_cursor_move,
        R.drawable.ic_clipboard,
        R.drawable.ic_baseline_lock_24,
        R.drawable.ic_baseline_more_horiz_24,
    ).map { res ->
        imageView {
            imageResource = res
            scaleType = ImageView.ScaleType.FIT_CENTER
            padding = ctx.dp(9)
        }
    }
    private val toolbarRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        toolbarIcons.forEach {
            addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
    }
    private val fakeKawaiiBar = constraintLayout {
        val size = barHeight
        add(menuButton, lParams(size, size) {
            startOfParent()
            centerVertically()
        })
        add(hideKeyboardButton, lParams(size, size) {
            endOfParent()
            centerVertically()
        })
        add(toolbarRow, lParams(0, size) {
            startToEndOf(menuButton)
            endToStartOf(hideKeyboardButton)
            centerVertically()
        })
    }

    private var keyboardWidth = -1
    private var keyboardHeight = -1
    private lateinit var fakeKeyboardWindow: TextKeyboard

    // ── 增强模块模拟（混搭页：音效/动画/互动三件要真的能试） ──
    // 与 InputView 同法常驻两个渲染层：主题有没有由内部判空，没配就不画。
    private val enhanceAnimView = EnhanceAnimView(ctx)
    private val enhancePetView = EnhancePetView(ctx).apply {
        // 预览里空格键缩放后字太小、也不该改写只读键位 → 台词走气泡
        bubbleMode = true
    }

    private val fakeInputView = constraintLayout {
        add(bkg, lParams {
            centerInParent()
        })
        add(fakeKawaiiBar, lParams(height = dp(40)) {
            centerHorizontally()
        })
        // 增强层：垫在按键之下、候选栏与顶栏之间（与 InputView 的 z 序一致：
        // 动画在下、桌宠在上，都盖住背景、被按键盖住）。
        add(enhanceAnimView, lParams(matchParent, matchParent) {
            centerInParent()
        })
        add(enhancePetView, lParams(matchParent, matchParent) {
            centerInParent()
        })
    }

    override val root = object : FrameLayout(ctx) {
        init {
            add(fakeInputView, lParams())
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            recalculateSize()
            onSizeMeasured?.invoke(intrinsicWidth, intrinsicHeight)
            navbarBackground.registerOnChangeListener(navbarBkgChangeListener)
        }

        override fun onConfigurationChanged(newConfig: Configuration?) {
            recalculateSize()
        }

        override fun onDetachedFromWindow() {
            navbarBackground.unregisterOnChangeListener(navbarBkgChangeListener)
            super.onDetachedFromWindow()
        }
    }

    var onSizeMeasured: ((Int, Int) -> Unit)? = null

    private fun keyboardWindowAspectRatio(): Pair<Int, Int> {
        val resources = ctx.resources
        val displayMetrics = resources.displayMetrics
        val w = displayMetrics.widthPixels
        val h = displayMetrics.heightPixels
        val hPercent = when (resources.configuration.orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> keyboardHeightPercentLandscape
            else -> keyboardHeightPercent
        }
        return w to (h * hPercent / 100)
    }

    init {
        val (w, h) = keyboardWindowAspectRatio()
        keyboardWidth = w
        keyboardHeight = h
        setTheme(theme)
    }

    fun recalculateSize() {
        val (w, h) = keyboardWindowAspectRatio()
        keyboardWidth = w
        keyboardHeight = h
        fakeKeyboardWindow.updateLayoutParams<ConstraintLayout.LayoutParams> {
            height = keyboardHeight
            horizontalMargin = keyboardSidePaddingPx
        }
        intrinsicWidth = keyboardWidth
        // KawaiiBar height + WindowManager view height
        intrinsicHeight = barHeight + keyboardHeight
        // extra bottom padding
        intrinsicHeight += keyboardBottomPaddingPx
        // 底部抬高条（导航栏区域）：只在设置里「导航栏背景 = 键盘背景图片」打开时才有。
        // 预览不是 IME 窗口，拿不到可靠的 insets，所以直接用设置开关 + navbarFrameHeight。
        if (navbarBackground.getValue() == NavbarBackground.Full) {
            intrinsicHeight += ctx.navbarFrameHeight()
        }
        fakeInputView.updateLayoutParams<FrameLayout.LayoutParams> {
            width = intrinsicWidth
            height = intrinsicHeight
        }
    }

    fun setBackground(drawable: Drawable) {
        bkg.imageDrawable = drawable
    }

    fun setTheme(theme: Theme, background: Drawable? = null) {
        setBackground(background ?: theme.backgroundDrawable(keyBorder))
        if (this::fakeKeyboardWindow.isInitialized) {
            fakeInputView.removeView(fakeKeyboardWindow)
        }
        fakeKawaiiBar.backgroundColor = if (keyBorder) Color.TRANSPARENT else theme.barColor
        toolbarIcons.forEach { it.imageTintList = ColorStateList.valueOf(theme.altKeyTextColor) }
        fakeKeyboardWindow = TextKeyboard(ctx, theme).also {
            it.onAttach()
            // 模拟模式：预览键盘的按键也要走真实声效链（主题声效/音乐键盘/自带）。
            // 不设 keyActionListener 时 BaseKeyboard 的 onAction 会静默丢弃，
            // 音效根本没机会响——所以要接一个只负责发声的监听器。
            if (simulateEnhance) {
                it.keyActionListener = KeyActionListener { action, _ -> simulateKeySound(action) }
            }
        }
        fakeInputView.apply {
            add(fakeKeyboardWindow, lParams(matchConstraints, keyboardHeight) {
                below(fakeKawaiiBar)
                centerHorizontally(keyboardSidePaddingPx)
            })
        }
        // 增强模拟：三件强制按「主题自带的」挂载（预览里用户没开全局开关也能试），
        // 只在 simulateEnhance 模式下做；其它预览页维持原样（不碰增强单例）。
        if (simulateEnhance) {
            val custom = theme as? Theme.Custom
            val files = custom?.enhanceFiles.orEmpty()
            if (custom?.enhance != null) {
                EnhanceHost.onTheme(
                    theme,
                    EnhanceHost.Toggles(sfx = true, anim = true, interact = true, animLoop = true)
                )
            } else {
                EnhanceHost.detachAll()
            }
            enhancePetView.setEnhanceFiles(files)
            enhancePetView.reload()
            enhanceAnimView.reload()
        }
    }

    /**
     * 模拟模式的按键发声：把 KeyAction 归一成「用户实际敲下的动作」，
     * 与 [org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener] 同一口径，
     * 但只发声不改输入行为（预览键盘没有 IME 上下文）。
     */
    private fun simulateKeySound(action: KeyAction) {
        if (!EnhanceSfxBridge.hasSfx()) return
        val ch = when (action) {
            is KeyAction.FcitxKeyAction -> action.act
            is KeyAction.CommitAction -> action.text
            is KeyAction.SymAction -> {
                val s = action.sym.sym
                if (s in 0x20..0x7E) s.toChar().toString() else null
            }
            else -> null
        }
        if (ch != null && ch.length == 1) {
            // 模拟模式直接调主题声效桥（全局「主题音效」开关可能没开，
            // 但混搭页要能真的试到声效——不能卡在开关门上）。
            EnhanceSfxBridge.play("click")
            return
        }
        val sfxAction = when (action) {
            is KeyAction.SymAction ->
                if (action.sym.sym == FcitxKeyMapping.FcitxKey_BackSpace) "delete" else "hold"
            else -> "hold"
        }
        EnhanceSfxBridge.play(sfxAction)
    }

    /**
     * 卸载增强模拟：离开混搭页时调。
     *
     * 【为什么必须卸】模拟模式把三件强制挂到「主题自带的」上（全局开关没开也挂），
     * 不卸的话这个单例状态会一直留在增强处理器里，下次键盘弹起会错挂。
     * 卸完清掉 sig，让真实键盘下次 [EnhanceHost.onTheme] 能正常重挂。
     */
    fun releaseEnhance() {
        if (!simulateEnhance) return
        EnhanceHost.detachAll()
        enhancePetView.setEnhanceFiles(emptyMap())
        enhancePetView.reload()
        enhanceAnimView.reload()
    }
}
