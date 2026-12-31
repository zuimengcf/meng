/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2023 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.theme

import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.edit
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreference
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceCategory
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

class ThemePrefs(sharedPreferences: SharedPreferences) :
    ManagedPreferenceCategory(R.string.theme, sharedPreferences) {

    private fun themePreference(
        @StringRes
        title: Int,
        key: String,
        defaultValue: Theme,
        @StringRes
        summary: Int? = null,
        enableUiOn: (() -> Boolean)? = null
    ): ManagedThemePreference {
        val pref = ManagedThemePreference(sharedPreferences, key, defaultValue)
        val ui = ManagedThemePreferenceUi(title, key, defaultValue, summary, enableUiOn)
        pref.register()
        ui.registerUi()
        return pref
    }

    val keyBorder = switch(R.string.key_border, "key_border", false)

    val keyBorderStroke = switch(
        R.string.key_border_stroke, "key_border_stroke", false,
        enableUiOn = { keyBorder.getValue() }
    )

    val keyRippleEffect = switch(R.string.key_ripple_effect, "key_ripple_effect", false)

    /**
     * 层级开关：主题的三个渲染层各自可单独关掉。
     * 关背景层 = 只留色底；关键帽层 = 不画键帽图；关特效层 = 不播按下/长按特效。
     */
    val layerBackground = switch(R.string.layer_background, "layer_background", true)

    val layerKeycap = switch(R.string.layer_keycap, "layer_keycap", true)

    val layerEffect = switch(R.string.layer_effect, "layer_effect", true)

    /**
     * 增强处理器三件套：**三个功能、三个入口、各自独立开关、默认关闭**。
     *
     * 都属于「主题的内容」（写在主题包的 `enhance` 里），所以开关就放在主题设置页里，
     * 而不是藏在高级设置里。默认关：主题带互动包/声效/动画只是「提供」，用户点开
     * 才启用——不给一个装上主题就自己动起来的东西。
     *
     * 三者互不影响：只开声效不显示桌宠；只开互动不播 anim 层。
     */
    val enhanceSfx = switch(
        R.string.enhance_sfx_toggle,
        "enhance_sfx",
        false,
        R.string.enhance_sfx_toggle_hint
    )

    /**
     * 主题音效的音量（百分比，10–200，默认 100）。
     *
     * 【为什么给到 200】很多主题自带的采样本来就录得很轻，1.0 倍还是听不清；
     * SoundPool 的 left/right 音量允许 >1（会削波，但按键音几十毫秒，听感上是「更亮」）。
     * 所以上限放到 2.0，让人自己调。
     */
    val enhanceSfxVolume = int(
        R.string.enhance_sfx_volume,
        "enhance_sfx_volume",
        100,
        10,
        200,
        "%",
        10,
        enableUiOn = { enhanceSfx.getValue() }
    )

    val enhanceAnim = switch(
        R.string.enhance_anim_toggle,
        "enhance_anim",
        false,
        R.string.enhance_anim_toggle_hint
    )

    val enhanceInteract = switch(
        R.string.enhance_interact_toggle,
        "enhance_interact",
        false,
        R.string.enhance_interact_toggle_hint
    )

    /**
     * 增强动画要不要**循环**播放。默认关（播一遍就停在末帧）。
     *
     * 【为什么默认不循环】主题包的 `animations.<名>.loop` 是作者写的，缺省是 true；
     * 但一个「一直在动」的东西贴在键盘上，多数人受不了。所以端上把循环做成用户开关，
     * 默认不循环——想让它一直动再自己打开。循环时首尾拼接带过渡（见
     * `EnhanceFrames.Player.loopFadeMs`），不硬切。
     */
    val enhanceAnimLoop = switch(
        R.string.enhance_anim_loop_toggle,
        "enhance_anim_loop",
        false,
        R.string.enhance_anim_loop_toggle_hint
    )

    /** 增强开关的 key 集合（设置页变动监听 / 键盘重建都要一起判） */
    val enhancePrefNames = setOf(
        enhanceSfx.key, enhanceAnim.key, enhanceInteract.key, enhanceAnimLoop.key
    )

    val keyHorizontalMargin: ManagedPreference.PInt
    val keyHorizontalMarginLandscape: ManagedPreference.PInt

    init {
        val (primary, secondary) = twinInt(
            R.string.key_horizontal_margin,
            R.string.portrait,
            "key_horizontal_margin",
            3,
            R.string.landscape,
            "key_horizontal_margin_landscape",
            3,
            0,
            24,
            "dp"
        )
        keyHorizontalMargin = primary
        keyHorizontalMarginLandscape = secondary
    }

    val keyVerticalMargin: ManagedPreference.PInt
    val keyVerticalMarginLandscape: ManagedPreference.PInt

    init {
        val (primary, secondary) = twinInt(
            R.string.key_vertical_margin,
            R.string.portrait,
            "key_vertical_margin",
            7,
            R.string.landscape,
            "key_vertical_margin_landscape",
            4,
            0,
            24,
            "dp"
        )
        keyVerticalMargin = primary
        keyVerticalMarginLandscape = secondary
    }

    val keyRadius = int(R.string.key_radius, "key_radius", 4, 0, 48, "dp")

    val textEditingButtonRadius =
        int(R.string.text_editing_button_radius, "text_editing_button_radius", 8, 0, 48, "dp")

    val clipboardEntryRadius =
        int(R.string.clipboard_entry_radius, "clipboard_entry_radius", 2, 0, 48, "dp")

    enum class PunctuationPosition(override val stringRes: Int) : ManagedPreferenceEnum {
        None(R.string.punctuation_pos_none),
        Bottom(R.string.punctuation_pos_bottom),
        TopRight(R.string.punctuation_pos_top_right);
    }

    val punctuationPosition = enumList(
        R.string.punctuation_position,
        "punctuation_position",
        PunctuationPosition.Bottom
    )

    enum class NavbarBackground(override val stringRes: Int) : ManagedPreferenceEnum {
        None(R.string.navbar_bkg_none),
        ColorOnly(R.string.navbar_bkg_color_only),
        Full(R.string.navbar_bkg_full);
    }

    val navbarBackground = enumList(
        R.string.navbar_background,
        "navbar_background",
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) NavbarBackground.Full else NavbarBackground.ColorOnly,
        // 35+ forces edge to edge
        enableUiOn = { Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM }
    ).apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            sharedPreferences.edit {
                remove(this@apply.key)
            }
        }
    }

    /**
     * When [followSystemDayNightTheme] is disabled, this theme is used.
     * This is effectively an internal preference which does not need UI.
     */
    val normalModeTheme = ManagedThemePreference(
        sharedPreferences, "normal_mode_theme", ThemeManager.DefaultTheme
    ).also {
        it.register()
    }

    val followSystemDayNightTheme = switch(
        R.string.follow_system_day_night_theme,
        "follow_system_dark_mode",
        true,
        summary = R.string.follow_system_day_night_theme_summary
    )

    val lightModeTheme = themePreference(
        R.string.light_mode_theme,
        "light_mode_theme",
        if (BuildConfig.DEBUG) ThemePreset.MaterialLight else ThemePreset.PixelLight,
        enableUiOn = {
            followSystemDayNightTheme.getValue()
        })

    val darkModeTheme = themePreference(
        R.string.dark_mode_theme,
        "dark_mode_theme",
        if (BuildConfig.DEBUG) ThemePreset.MaterialDark else ThemePreset.PixelDark,
        enableUiOn = {
            followSystemDayNightTheme.getValue()
        })

    val dayNightModePrefNames = setOf(
        followSystemDayNightTheme.key,
        lightModeTheme.key,
        darkModeTheme.key
    )
}
