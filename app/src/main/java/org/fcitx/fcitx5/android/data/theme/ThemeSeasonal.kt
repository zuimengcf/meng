/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.util.Calendar

/**
 * 节日限定主题：Muse 的圣诞皮肤。
 *
 * ===== 规则 =====
 *
 * 1. **到点自动换**：12-24 22:00 起自动切到圣诞主题，12-25 08:00 起自动换回原主题。
 * 2. **只在这两天露脸**：主题商店里，Muse 只在 12-24 / 12-25 两天出现；
 *    其余时间**直接不显示**（不是锁着——用户根本看不见这一条）。
 * 3. **用过就永久解锁**：只要用户手动切过一次 Muse，`seasonal_unlocked` 写死，
 *    之后常年可见。
 * 4. **没用过就等下一年**：没切过就只在明年 12-24 / 12-25 再出现。
 *
 * ===== 为什么「隐藏」而不是「锁定」 =====
 *
 * 锁定（显示但点不了）会让人惦记；隐藏才是节日限定该有的样子——平时它不存在，
 * 到了那天自己冒出来。这也是用户明确要求的口径。
 *
 * ===== 为什么每次键盘弹出都调一次 =====
 *
 * 输入法没有常驻定时器：AlarmManager 对 IME 属于杀鸡用牛刀，而且进程被系统回收后
 * 定时器就没了。键盘弹出（onStartInputView）是用户必然触发的时刻，在这里比一次
 * 当前时间最省事也最可靠。app 启动时也顺手比一次。
 */
object ThemeSeasonal {
    /** 限定主题在 ThemeManager 里的内部名（.meng 里 json 的 name） */
    const val THEME_NAME = "MengMuse"

    /** 自动切换的起止：12-24 22:00 换上；12-25 08:00 换回 */
    private const val START_MONTH = Calendar.DECEMBER
    private const val START_DAY = 24
    private const val START_HOUR = 22
    private const val END_MONTH = Calendar.DECEMBER
    private const val END_DAY = 25
    private const val END_HOUR = 8

    private const val KEY_UNLOCKED = "seasonal_unlocked"
    private const val KEY_AUTO_YEAR = "seasonal_auto_year"
    private const val KEY_PREV_THEME = "seasonal_prev_theme"

    private val prefs: SharedPreferences
        get() = appContext.getSharedPreferences("theme_seasonal", Context.MODE_PRIVATE)

    /** 用 [Calendar] 判断「现在是否在自动切换窗口内」（跨年不涉及，窗口只跨 12-24 ~ 12-25） */
    internal fun inAutoWindow(now: Calendar): Boolean {
        val month = now.get(Calendar.MONTH)
        if (month != Calendar.DECEMBER) return false
        val day = now.get(Calendar.DAY_OF_MONTH)
        val hour = now.get(Calendar.HOUR_OF_DAY)
        if (day == START_DAY) return hour >= START_HOUR
        if (day == END_DAY) return hour < END_HOUR
        return false
    }

    /**
     * 「现在能不能看见 Muse」：用户在 12-24 / 12-25 两天内，或已经手动切过一次。
     *
     * 【为什么是「两天整」而不是只按自动窗口】用户说「24 日 25 日打开都能切换」，
     * 所以可见窗口是这两天全天，比自动换上的 22:00 更宽——白天就能先去挑。
     */
    internal fun isVisibleNow(now: Calendar): Boolean {
        if (prefs.getBoolean(KEY_UNLOCKED, false)) return true
        if (now.get(Calendar.MONTH) != Calendar.DECEMBER) return false
        val d = now.get(Calendar.DAY_OF_MONTH)
        return d == START_DAY || d == END_DAY
    }

    /** 主题商店里该不该显示这一条 */
    fun isVisible(now: Calendar = Calendar.getInstance()): Boolean = isVisibleNow(now)

    /**
     * 某个主题名此刻该不该出现在任何「可选主题」列表里。
     *
     * 非节令主题一律 true；只有 [THEME_NAME] 受隐藏规则约束。
     * 商店（[ThemeMarket.visibleCatalog]）与主题选择列表（[ThemeManager.getAllThemes]）走同一条判断，
     * 否则「商店里藏起来了，却在列表里能选」等于没藏。
     */
    fun isThemeVisible(themeName: String, now: Calendar = Calendar.getInstance()): Boolean =
        themeName != THEME_NAME || isVisibleNow(now)

    /** 用户手动用过 → 永久解锁，之后常年可见 */
    fun markUnlocked() {
        if (prefs.getBoolean(KEY_UNLOCKED, false)) return
        prefs.edit { putBoolean(KEY_UNLOCKED, true) }
        Timber.i("ThemeSeasonal: %s unlocked", THEME_NAME)
    }

    fun isUnlocked(): Boolean = prefs.getBoolean(KEY_UNLOCKED, false)

    /** 自动切换的守卫：自动换上不算「用户切过一次」 */
    private var autoApplying = false

    /**
     * 到点自动切 / 到点换回。
     *
     * 【为什么记「去年切过」】判断「要不要切」不能只看时间：现在正处于窗口内，
     * 但可能是用户自己刚切了别的主题。所以要记「今年自动切过了」这个标记——
     * 切过一次就只再等换回那一步。
     */
    fun maybeAutoSwitch(now: Calendar = Calendar.getInstance()) {
        if (!isVisibleThemeInstalled()) return
        val year = now.get(Calendar.YEAR)
        val autoYear = prefs.getInt(KEY_AUTO_YEAR, 0)
        val inWindow = inAutoWindow(now)
        if (inWindow && autoYear != year) {
            // 换上：先记下当前主题（换回时用），再切
            val prev = ThemeManager.activeTheme.name
            if (prev == THEME_NAME) {
                // 用户已经手动选了 Muse（解锁）或已在这个窗口内被自动切过：
                // 不需要再切一次，也不记「今年自动切过」——否则窗口结束后会被强还原，
                // 把用户主动的选择覆盖成默认主题。
                return
            }
            prefs.edit { putString(KEY_PREV_THEME, prev) }
            val target = ThemeManager.getTheme(THEME_NAME) ?: return
            applyThemeQuietly(target)
            prefs.edit { putInt(KEY_AUTO_YEAR, year) }
            Timber.i("ThemeSeasonal: auto applied %s for %d", THEME_NAME, year)
        } else if (!inWindow && autoYear == year) {
            // 换回：只有今年自动切过、且当前正停在这个主题上才动。
            // 若用户已经永久解锁并继续用着 Muse，不还原（用户选择优先）。
            if (ThemeManager.activeTheme.name == THEME_NAME && !isUnlocked()) {
                val prevName = prefs.getString(KEY_PREV_THEME, null)
                val prev = prevName?.let { ThemeManager.getTheme(it) }
                    ?: ThemeMarket.catalog.firstOrNull()?.let { ThemeManager.getTheme(it.themeName) }
                if (prev != null) {
                    applyThemeQuietly(prev)
                    Timber.i("ThemeSeasonal: auto restored %s", prev.name)
                }
            }
            prefs.edit { remove(KEY_AUTO_YEAR) }
        }
    }

    private fun isVisibleThemeInstalled(): Boolean = ThemeManager.getTheme(THEME_NAME) is Theme.Custom

    /**
     * 应用主题但**不**触发「用户解锁」（自动切换 / 升级后重落盘走这条）。
     *
     * 守卫 [autoApplying] 在这里自己置位，调用方不必再管：
     * 早先的实现只在外层（[maybeAutoSwitch]）置位，`ThemeMarket.ensureBuiltinThemes`
     * 升级后重应用也会调用本函数，那条路没有置位 → 会把节令主题误判成「用户切过一次」
     * 而永久解锁。所以把守卫收进函数内部。
     */
    internal fun applyThemeQuietly(theme: Theme) {
        val prev = autoApplying
        autoApplying = true
        try {
            if (ThemeManager.prefs.followSystemDayNightTheme.getValue()) {
                ThemeManager.prefs.lightModeTheme.setValue(theme)
                ThemeManager.prefs.darkModeTheme.setValue(theme)
            } else {
                ThemeManager.setNormalModeTheme(theme)
            }
        } finally {
            autoApplying = prev
        }
    }

    /** 供 ThemeManager 在「用户手动设了主题」时调用 */
    internal fun onUserSetTheme(theme: Theme) {
        if (autoApplying) return
        if (theme.name == THEME_NAME) markUnlocked()
    }

    // ===== 多背景（主题内部的背景切换） =====
    //
    // 与主题级节令切换同一套逻辑，只是粒度降到「主题内部的一张背景」：
    // - 主题自带多张背景（backgrounds 数组），每张可以带 season（节令）与 label（名字）
    // - 用户可在主题编辑页手动切（[setUserBackground]），选择写进 prefs
    // - 到节令窗口（12-24 22:00 → 12-25 08:00），带 season="christmas" 的背景
    //   自动覆盖当前背景；窗口一过自动回到用户选的那张

    private const val KEY_BG_USER_PREFIX = "bg_user_"

    private fun bgUserKey(themeName: String) = KEY_BG_USER_PREFIX + themeName

    /** 用户手动选的背景（返回 croppedFileName）；没选过返回 null */
    fun userBackgroundName(themeName: String): String? =
        prefs.getString(bgUserKey(themeName), null)

    /** 用户手动切了某张背景 → 记住它 */
    fun setUserBackground(themeName: String, background: Theme.Custom.CustomBackground) {
        prefs.edit { putString(bgUserKey(themeName), background.croppedFilePath) }
    }

    /** 用户切回「跟随节令自动」→ 清掉手选，让节令/兜底规则决定 */
    fun clearUserBackground(themeName: String) {
        prefs.edit { remove(bgUserKey(themeName)) }
    }

    /** 这张背景当前是不是「处于节令窗口内」的限定背景 */
    private fun seasonMatches(season: String, now: Calendar): Boolean = when (season) {
        "christmas" -> inAutoWindow(now)
        else -> false
    }

    /**
     * 解析出「此刻该用哪张背景」。
     *
     * @return 该用的那张；主题只有一张/没有多背景时返回 null（调用方不动 backgroundImage）
     */
    fun pickBackground(theme: Theme.Custom, now: Calendar = Calendar.getInstance()): Theme.Custom.CustomBackground? {
        val list = theme.backgrounds
        if (list.isEmpty()) return null
        // ① 节令限定优先（窗口内）
        list.firstOrNull { it.season.isNotEmpty() && seasonMatches(it.season, now) }?.let { return it }
        // ② 用户手选过的（按 croppedFilePath 匹配，文件被换掉就落到下一条）
        userBackgroundName(theme.name)?.let { want ->
            list.firstOrNull { it.croppedFilePath == want }?.let { return it }
        }
        // ③ 兜底：第一张不带 season 的（主背景）；全是限定就取第一张
        return list.firstOrNull { it.season.isEmpty() } ?: list.first()
    }

    /**
     * 把「此刻该用的背景」写进 theme.backgroundImage。
     *
     * 只改 backgroundImage（其余字段原样），所以可以安全地在 resolveActive 里每帧调用。
     */
    fun applyBackground(theme: Theme.Custom, now: Calendar = Calendar.getInstance()): Theme.Custom {
        val picked = pickBackground(theme, now) ?: return theme
        // 已经是这张（按路径比）就不用重建对象，避免 ThemeAutoColor 的缓存键抖动
        if (theme.backgroundImage?.croppedFilePath == picked.croppedFilePath &&
            theme.backgroundImage?.brightness == picked.brightness
        ) return theme
        return theme.copy(backgroundImage = picked)
    }
}
