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

/**
 * 梦 · 主题商店
 *
 * 内置一个「内置主题库」（打包进 assets），用户可从商店列表中一键安装并应用。
 * 当前内置两号主题：01「梦」（透明深色 + 背景图）、02「昼」（梦的浅色调色版，纯色无图）。
 */
object ThemeMarket {

    /** 商店条目：一个可安装的主题 */
    data class ThemeMarketItem(
        val id: String,
        val name: String,
        val index: Int,
        /** assets 内相对路径，如 theme_store/meng_default.meng */
        val assetZip: String,
        /** 安装后主题在 [ThemeManager] 里的内部名（见 zip 内 json 的 name 字段） */
        val themeName: String,
    )

    /**
     * 所有上架的基础主题（离线打包在 assets，无需网络）。
     * 后续可在 [ThemeMarketItem.assetZip] 指向网络下载时再扩展在线源。
     */
    val catalog: List<ThemeMarketItem> = listOf(
        ThemeMarketItem(
            id = "meng_default",
            name = "梦",
            index = 1,
            assetZip = "theme_store/meng_default.meng",
            themeName = "MengDefault",
        ),
        ThemeMarketItem(
            id = "meng_daylight",
            name = "昼",
            index = 2,
            assetZip = "theme_store/meng_daylight.meng",
            themeName = "MengDaylight",
        ),
        ThemeMarketItem(
            id = "meng_candy",
            name = "蜜糖猫",
            index = 4,
            assetZip = "theme_store/meng_candy.meng",
            themeName = "MengCandy",
        ),
        ThemeMarketItem(
            id = "meng_nebula",
            name = "星云",
            index = 5,
            assetZip = "theme_store/meng_nebula.meng",
            themeName = "MengNebula",
        ),
        ThemeMarketItem(
            id = "meng_tide",
            name = "潮汐",
            index = 6,
            assetZip = "theme_store/meng_tide.meng",
            themeName = "MengTide",
        ),
        ThemeMarketItem(
            id = "meng_ink",
            name = "水墨",
            index = 7,
            assetZip = "theme_store/meng_ink.meng",
            themeName = "MengInk",
        ),
        ThemeMarketItem(
            id = "meng_flame_mecha",
            name = "烈焰机甲",
            index = 9,
            assetZip = "theme_store/meng_flame_mecha.meng",
            themeName = "MengFlameMecha",
        ),
        ThemeMarketItem(
            id = "meng_cream",
            name = "奶油纸",
            index = 10,
            assetZip = "theme_store/meng_cream.meng",
            themeName = "MengCream",
        ),
        ThemeMarketItem(
            id = "meng_deep_night",
            name = "深蓝夜",
            index = 11,
            assetZip = "theme_store/meng_deep_night.meng",
            themeName = "MengDeepNight",
        ),
        ThemeMarketItem(
            id = "meng_sage",
            name = "鼠尾草",
            index = 12,
            assetZip = "theme_store/meng_sage.meng",
            themeName = "MengSage",
        ),
        ThemeMarketItem(
            id = "meng_botanical",
            name = "纸纹植物",
            index = 13,
            assetZip = "theme_store/meng_botanical.meng",
            themeName = "MengBotanical",
        ),
        ThemeMarketItem(
            id = "meng_night_mountains",
            name = "夜空远山",
            index = 14,
            assetZip = "theme_store/meng_night_mountains.meng",
            themeName = "MengNightMountains",
        ),
        ThemeMarketItem(
            id = "meng_sakura",
            name = "樱花粉",
            index = 15,
            assetZip = "theme_store/meng_sakura.meng",
            themeName = "MengSakura",
        ),
        ThemeMarketItem(
            id = "meng_qinghua",
            name = "青花瓷",
            index = 16,
            assetZip = "theme_store/meng_qinghua.meng",
            themeName = "MengQinghua",
        ),
        ThemeMarketItem(
            id = "meng_muse",
            name = "Muse",
            index = 51,
            assetZip = "theme_store/meng_muse.meng",
            themeName = "MengMuse",
        ),
    )

    /**
     * 商店里此刻**看得见**的条目。
     *
     * 节令主题（Muse）平时不出现在列表里——不是灰掉、不是点不了，是这一条根本不存在；
     * 到了 12-24 / 12-25 两天全天、或者用户手动用过一次（永久解锁）之后才出现。
     * 详见 [ThemeSeasonal]。
     */
    fun visibleCatalog(now: java.util.Calendar = java.util.Calendar.getInstance()): List<ThemeMarketItem> =
        catalog.filter { item ->
            item.themeName != ThemeSeasonal.THEME_NAME || ThemeSeasonal.isVisible(now)
        }

    /** 标记「首启默认主题」是否已初始化，避免每次启动覆盖用户选择 */
    private const val KEY_FIRST_RUN_DONE = "theme_market_first_run_done"

    /** 上次同步内置主题时的 APK 安装时间戳（变了说明 APK 升级了，要刷内置主题） */
    private const val KEY_ASSET_STAMP = "theme_market_asset_stamp"

    /** 用户手动改过（混搭/编辑）的内置主题名：升级时不覆盖 */
    private const val KEY_USER_MODIFIED = "theme_market_user_modified"

    private val prefs: SharedPreferences
        get() = appContext.getSharedPreferences("theme_market", Context.MODE_PRIVATE)

    fun isFirstRunDone(): Boolean = prefs.getBoolean(KEY_FIRST_RUN_DONE, false)

    fun setFirstRunDone() {
        prefs.edit { putBoolean(KEY_FIRST_RUN_DONE, true) }
    }

    /** 是否为内置主题（catalog 里的）——内置主题不需要「安装」，点按直接用。 */
    fun isBuiltinTheme(themeName: String): Boolean = catalog.any { it.themeName == themeName }

    /**
     * 是否属于「内置家族」：内置商店主题（catalog）或系统预置主题（BuiltinThemes）
     * 本身，以及从它们派生/复制出来的名字（「梦（改）」「X（2）」…）。
     *
     * 判定「已导入主题」区就靠它：内置主题（含复制品）不该出现在「已导入」里，否则
     * 商店里同一套主题会出现两遍，用户分不清哪个是官方哪个是自己导的。
     */
    /**
     * 与 [isBuiltinFamily] 不同：只算「名字就是这个内置主题本身」的那一个实例，
     * 不算「（2）」「（改）」这类撞名复制品。
     *
     * 用途：自定义主题列表。撞名复制品（例如用户从云端重装一遍青花瓷得到
     * 的「MengQinghua（2）」，或自己改过的副本）确实是用户装进来的主题，
     * 必须能在自定义里看见、能编辑/卸载；只有内置原身不该混进去。
     */
    fun isBuiltinExact(themeName: String): Boolean =
        isBuiltinTheme(themeName) || ThemeManager.BuiltinThemes.any { it.name == themeName }

    fun isBuiltinFamily(themeName: String): Boolean {
        val base = themeName.substringBefore('（').substringBefore(" (").trim()
        return isBuiltinTheme(base) || ThemeManager.BuiltinThemes.any { it.name == base }
    }

    /**
     * 从 assets 解压并安装主题 zip。
     * 复用 [ThemeFilesManager.importTheme]，成功后把主题加入 [ThemeManager] 并刷新列表。
     * @return 安装得到的已应用主题
     */
    fun installFromAsset(item: ThemeMarketItem): Result<Theme.Custom> =
        runCatching {
            val ctx = appContext
            val input = ctx.assets.open(item.assetZip)
            val (_, theme, _) = ThemeFilesManager.importTheme(input).getOrThrow()
            // 让内存列表感知新主题（同时写入文件；若同名列已存在则覆盖）
            ThemeManager.saveTheme(theme)
            ThemeManager.refreshThemes()
            theme
        }

    /**
     * 确保内置主题全部就位（落盘到主题目录）：启动时后台跑一次，
     * 这样内置主题在主题列表里始终是「可用/可应用」状态，不需要用户手动「安装」。
     */
    fun ensureBuiltinThemes() {
        // APK 升级后（安装时间戳变了）要把内置主题重新落盘，否则用户手机上还是旧版 json
        // （例如旧 MengNebula 没有 advanced 块 → 黑字、无键帽）。
        // 用户手动改过的（混搭器保存过）保留，不覆盖。
        val stamp = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime
        }.getOrNull() ?: 0L
        val upgraded = stamp != prefs.getLong(KEY_ASSET_STAMP, 0L)
        val userModified = prefs.getStringSet(KEY_USER_MODIFIED, emptySet()) ?: emptySet()
        var changed = false
        catalog.forEach { item ->
            val isModified = item.themeName in userModified
            if (isModified) return@forEach
            if (upgraded || ThemeManager.getTheme(item.themeName) == null) {
                if (installFromAsset(item).isSuccess) changed = true
            }
        }
        if (changed) {
            ThemeManager.refreshThemes()
            // 当前正在用的若是内置主题，把新落盘的版本重新应用上（否则 prefs 里还是旧版对象）
            val activeName = ThemeManager.activeTheme.name
            ThemeManager.getTheme(activeName)?.let { fresh ->
                if (fresh is Theme.Custom && catalog.any { it.themeName == fresh.name }) {
                    // 这是「升级后把新版本重新落上」的基础设施动作，不是用户选择 →
                    // 走静默路径，否则节令主题会被这次重应用当成「用户切过一次」而解锁
                    ThemeSeasonal.applyThemeQuietly(fresh)
                }
            }
        }
        if (upgraded) prefs.edit { putLong(KEY_ASSET_STAMP, stamp) }
    }

    /** 记录某个内置主题被用户手动改过（混搭器保存时调用），之后 APK 升级不再覆盖它。 */
    fun markUserModified(themeName: String) {
        val cur = prefs.getStringSet(KEY_USER_MODIFIED, emptySet()) ?: emptySet()
        prefs.edit { putStringSet(KEY_USER_MODIFIED, cur + themeName) }
    }

    /** 取消「手动改过」标记（恢复内置原版）。 */
    fun clearUserModified(themeName: String) {
        val cur = prefs.getStringSet(KEY_USER_MODIFIED, emptySet()) ?: emptySet()
        prefs.edit { putStringSet(KEY_USER_MODIFIED, cur - themeName) }
    }

    /**
     * 取内置主题：已落盘就直接返回；没有则当场从 assets 解出（静默，不当作「安装」）。
     * 供主题商店点按应用时使用。
     */
    fun obtainBuiltin(item: ThemeMarketItem): Theme.Custom? =
        ThemeManager.getTheme(item.themeName) as? Theme.Custom
            ?: installFromAsset(item).getOrNull()

    /**
     * 应用主题：若用户未开启「跟随系统日夜」，直接设为普通模式主题。
     * 若开启了跟随系统，则同步写入亮/暗模式主题（当前主题为深色带背景图，两种模式一致）。
     */
    fun applyTheme(theme: Theme) {
        // 纯增强包是配件：不能被「应用」成当前主题（它没有配色背景，套上去是透明键盘）
        if (theme is Theme.Custom && theme.isEnhanceOnly) return
        if (ThemeManager.prefs.followSystemDayNightTheme.getValue()) {
            // 跟随系统开启：把亮/暗两档都设成该主题，保证无论深浅都生效
            ThemeManager.setLightDarkTheme(theme, theme)
        } else {
            ThemeManager.setNormalModeTheme(theme)
        }
    }

    /**
     * 首次启动时执行：
     * 1. 若自定义主题尚未安装，自动从 assets 安装默认主题「梦」。
     * 2. 将「梦」设为默认主题（关闭跟随系统，使用普通模式主题）。
     * 仅执行一次，之后用户可自由更换。
     */
    fun ensureDefaultThemeOnFirstRun() {
        // 内置主题（catalog）全部静默落盘：内置即「已在」，不存在「安装」这一步
        try {
            ensureBuiltinThemes()
        } catch (t: Throwable) {
            Timber.w(t, "ThemeMarket: ensureBuiltinThemes failed")
        }
        if (isFirstRunDone()) return
        try {
            val defaultItem = catalog.firstOrNull() ?: return
            // 已安装则无需重复导入
            val installed = ThemeManager.getTheme(defaultItem.themeName) as? Theme.Custom
            val theme = installed ?: installFromAsset(defaultItem).getOrNull() ?: run {
                Timber.w("ThemeMarket: fail to install default theme from asset")
                return
            }
            // 设为默认：关闭跟随系统并使用普通模式主题，这样无论系统深浅都默认「梦」
            ThemeManager.prefs.followSystemDayNightTheme.setValue(false)
            ThemeManager.setNormalModeTheme(theme)
            setFirstRunDone()
            Timber.i("ThemeMarket: default theme '%s' installed & applied", theme.name)
        } catch (t: Throwable) {
            Timber.w(t, "ThemeMarket: ensureDefaultThemeOnFirstRun failed")
        }
    }
}