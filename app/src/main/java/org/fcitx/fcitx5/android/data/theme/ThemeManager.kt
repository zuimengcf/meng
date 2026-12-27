/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.content.res.Configuration
import android.os.Build
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.theme.ThemeManager.activeTheme
import org.fcitx.fcitx5.android.utils.WeakHashSet
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.isDarkMode

object ThemeManager {

    fun interface OnThemeChangeListener {
        fun onThemeChange(theme: Theme)
    }

    val BuiltinThemes = listOf(
        ThemePreset.MaterialLight,
        ThemePreset.MaterialDark,
        ThemePreset.PixelLight,
        ThemePreset.PixelDark,
        ThemePreset.NordLight,
        ThemePreset.NordDark,
        ThemePreset.DeepBlue,
        ThemePreset.Monokai,
        ThemePreset.AMOLEDBlack,
    )

    val DefaultTheme = ThemePreset.PixelDark

    private var monetThemes = listOf(ThemeMonet.getLight(), ThemeMonet.getDark())

    private val customThemes: MutableList<Theme.Custom> = ThemeFilesManager.listThemes()

    fun getTheme(name: String) =
        customThemes.find { it.name == name } ?: BuiltinThemes.find { it.name == name }

    fun getAllThemes() = customThemes + monetThemes + BuiltinThemes

    /**
     * 供「用户可选主题」UI 用的列表：把此刻不该露面的节令主题剔掉。
     *
     * 【为什么不能直接改 getAllThemes】[ManagedThemePreference.getValue] 靠
     * `getAllThemes().find { it.name == name }` 解析**当前正在用**的主题。
     * 若它也过滤掉 Muse，用户在自动切换窗口内正用着 Muse、一进设置页就会被
     * 判定成「找不到该主题」而回落默认主题。所以隐藏只在 UI 列表这一层做。
     */
    fun getSelectableThemes(now: java.util.Calendar = java.util.Calendar.getInstance()) =
        getAllThemes().filter { ThemeSeasonal.isThemeVisible(it.name, now) }

    fun refreshThemes() {
        customThemes.clear()
        customThemes.addAll(ThemeFilesManager.listThemes())
        activeTheme = evaluateActiveTheme()
    }

    /**
     * [backing property](https://kotlinlang.org/docs/properties.html#backing-properties)
     * of [activeTheme]; holds the [Theme] object currently in use
     */
    private lateinit var _activeTheme: Theme

    /** 当前生效的变体（多套搭配）签名；变了要通知重建键盘。 */
    private var activeVariantSig: String = ""

    /** 当前生效主题：先套用「多套搭配」（按日夜/时段/轮换），再做「文字跟随背景」色彩管理。 */
    var activeTheme: Theme
        get() = resolveActive(_activeTheme)
        private set(value) {
            if (_activeTheme == value) return
            _activeTheme = value
            // 主题可能自带键盘布局（Theme.Custom.keyboardLayouts）：换主题后让
            // KeyboardWindow 的 revision 检查感知到，下次刷新时重建键盘。
            org.fcitx.fcitx5.android.input.keyboard.config.KeyboardLayoutLoader.invalidate()
            fireChange()
        }

    private var isDarkMode = false

    private val onChangeListeners = WeakHashSet<OnThemeChangeListener>()

    fun addOnChangedListener(listener: OnThemeChangeListener) {
        onChangeListeners.add(listener)
    }

    fun removeOnChangedListener(listener: OnThemeChangeListener) {
        onChangeListeners.remove(listener)
    }

    private fun fireChange() {
        val resolved = activeTheme
        onChangeListeners.forEach { it.onThemeChange(resolved) }
    }

    /** 套用多套搭配 → 多背景 → 文字跟随背景。 */
    private fun resolveActive(theme: Theme): Theme {
        val withVariant = if (theme is Theme.Custom) {
            val adv = theme.advanced
            if (adv != null && adv.variants.isNotEmpty()) {
                ThemeVariants.apply(theme, ThemeVariants.pick(adv))
            } else theme
        } else theme
        // 多背景（主题内部切换 / 节令限定自动换图）必须排在「文字跟随背景」之前：
        // 自动字色是按当前那张背景的平均色算的，换图之后再算才对。
        val withBackground = if (withVariant is Theme.Custom) {
            ThemeSeasonal.applyBackground(withVariant)
        } else withVariant
        return ThemeAutoColor.resolveForDisplay(withBackground)
    }

    /**
     * 检查当前生效的变体是否变了（日夜切换 / 时段变化 / 轮换到点）。
     * 变了就刷新 _activeTheme 并 fireChange，让键盘重建。
     * 键盘每次弹出、以及系统深色模式变化时调用。
     */
    fun refreshVariantIfNeeded() {
        val t = _activeTheme
        if (t !is Theme.Custom) return
        val adv = t.advanced ?: return
        if (adv.variants.isEmpty()) return
        val sig = ThemeVariants.signature(ThemeVariants.pick(adv))
        if (sig != activeVariantSig) {
            activeVariantSig = sig
            fireChange()
        }
    }

    val prefs = AppPrefs.getInstance().registerProvider(::ThemePrefs)

    fun saveTheme(theme: Theme.Custom) {
        ThemeFilesManager.saveThemeFiles(theme)
        customThemes.indexOfFirst { it.name == theme.name }.also {
            if (it >= 0) customThemes[it] = theme else customThemes.add(0, theme)
        }
        if (activeTheme.name == theme.name) {
            activeTheme = theme
        }
    }

    fun deleteTheme(name: String) {
        customThemes.find { it.name == name }?.also {
            ThemeFilesManager.deleteThemeFiles(it)
            customThemes.remove(it)
        }
        if (activeTheme.name == name) {
            activeTheme = evaluateActiveTheme()
        }
    }

    fun setNormalModeTheme(theme: Theme) {
        // `normalModeTheme.setValue(theme)` would trigger `onThemePrefsChange` listener,
        // which calls `fireChange()`.
        // `activateTheme`'s setter would also trigger `fireChange()` when theme actually changes.
        // write to backing property directly to avoid unnecessary `fireChange()`
        _activeTheme = theme
        prefs.normalModeTheme.setValue(theme)
        // 用户手动设了主题：若是节令限定主题，记「解锁」（永久可见）。
        // 自动切换（applyThemeQuietly）会把 onUserSetTheme 吞掉，不在这里区分。
        ThemeSeasonal.onUserSetTheme(theme)
    }

    /** 供设置页「跟随系统日夜」的两档直接设值时调用（不走 setNormalModeTheme 那套）。 */
    fun setLightDarkTheme(light: Theme, dark: Theme) {
        prefs.lightModeTheme.setValue(light)
        prefs.darkModeTheme.setValue(dark)
        // 手动设值同样要解锁节令主题
        ThemeSeasonal.onUserSetTheme(light)
        ThemeSeasonal.onUserSetTheme(dark)
    }

    private fun evaluateActiveTheme(): Theme {
        return if (prefs.followSystemDayNightTheme.getValue()) {
            if (isDarkMode) prefs.darkModeTheme else prefs.lightModeTheme
        } else {
            prefs.normalModeTheme
        }.getValue()
    }

    @Keep
    private val onThemePrefsChange = ManagedPreferenceProvider.OnChangeListener { key ->
        if (prefs.dayNightModePrefNames.contains(key)) {
            activeTheme = evaluateActiveTheme()
        } else {
            fireChange()
        }
    }

    fun init(configuration: Configuration) {
        isDarkMode = configuration.isDarkMode()
        // fire all `OnThemeChangedListener`s on theme preferences change
        prefs.registerOnChangeListener(onThemePrefsChange)
        _activeTheme = evaluateActiveTheme()
    }

    fun onSystemPlatteChange(newConfig: Configuration) {
        isDarkMode = newConfig.isDarkMode()
        monetThemes = listOf(ThemeMonet.getLight(), ThemeMonet.getDark())
        // `ManagedThemePreference` finds a theme with same name in `getAllThemes()`
        // thus `evaluateActiveTheme()` should be called after updating `monetThemes`
        activeTheme = evaluateActiveTheme()
    }

    @RequiresApi(Build.VERSION_CODES.N)
    fun syncToDeviceEncryptedStorage() {
        val ctx = appContext.createDeviceProtectedStorageContext()
        val sp = PreferenceManager.getDefaultSharedPreferences(ctx)
        sp.edit {
            prefs.managedPreferences.forEach {
                it.value.putValueTo(this@edit)
            }
        }
    }

}