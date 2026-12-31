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
import org.fcitx.fcitx5.android.utils.snapshot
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

    /**
     * 默认主题 = 商店第一套「梦」（MengDefault）。
     *
     * 用 getter 而不是常量：内置主题是启动后由 ThemeMarket.ensureBuiltinThemes()
     * 落盘的，常量会在落盘前就被求值成 PixelDark。查不到（首次运行落盘前）才退 PixelDark。
     */
    val DefaultTheme: Theme
        get() = getTheme(MengDefaultName) ?: ThemePreset.PixelDark

    const val MengDefaultName = "MengDefault"

    private var monetThemes = listOf(ThemeMonet.getLight(), ThemeMonet.getDark())

    private val customThemes: MutableList<Theme.Custom> = ThemeFilesManager.listThemes()

    fun getTheme(name: String) =
        customThemes.find { it.name == name } ?: BuiltinThemes.find { it.name == name }

    fun getAllThemes() = customThemes + monetThemes + BuiltinThemes

    /**
     * 全部主题特效家族定义的合集（家族名 → 定义）。
     *
     * 混搭器可以给当前主题选**别的主题包**的特效家族；渲染时 KeyView 也用这份
     * 合并表查定义，否则跨主题选中的家族查不到 def 就退回光池兜底。
     * 同名家族先到先得（主题包之间家族名重复时以自定义 > monet > 内置为序）。
     */
    @Volatile
    var allEffectDefs: Map<String, org.fcitx.fcitx5.android.data.theme.ThemeEffectDef> = emptyMap()
        private set

    /**
     * 混搭器的一个选项：资源键 + 它**归属**的主题 + 给用户看的标签。
     *
     * 标签就是「拥有这个资源的主题中文名」，不另起名字（雷姆的按键特效就叫「雷姆」）。
     * 同一主题里有多份同类资源时，第 2、3… 份在名字后加序号（洛天依 / 洛天依2）。
     */
    data class MixEntry(val key: String, val owner: String, val label: String)

    /** 特效家族 → 归属主题（含重复：两个主题各有同名家族就是两条，不合并）。 */
    @Volatile
    var mixEffects: List<MixEntry> = emptyList()
        private set

    /** 键帽样式 → 归属主题。 */
    @Volatile
    var mixKeycaps: List<MixEntry> = emptyList()
        private set

    /** 背景（主题自带那几张）→ 归属主题；key 是背景图绝对路径。 */
    @Volatile
    var mixBackgrounds: List<MixEntry> = emptyList()
        private set

    /**
     * 全主题键帽文件合集（文件名 → 绝对路径）。
     *
     * 混搭可以给当前主题选**别的主题**的键帽样式（如「雷姆」），
     * 渲染时按文件名在当前主题的 keycaps 里查不到，就用这张表兜住。
     */
    @Volatile
    var allKeycapPaths: Map<String, String> = emptyMap()
        private set

/**
     * 三个增强模块（音效 / 动画 / 互动）的混搭数据源。
     *
     * 与特效/键帽/背景不同：增强模块不是「家族名」，一个主题里每样最多一份
     * （`enhance.sfx` / `enhance.anim` / `enhance.interact` 各是一个对象）。
     * 所以 key 就是**提供它的主题名**，标签同样是那个主题的中文名。
     * 混搭器选中后把整块 enhance 子块 + 它引用的连带资源搬进当前主题。
     */
    @Volatile
    var mixSfx: List<MixEntry> = emptyList()
        private set
    @Volatile
    var mixAnim: List<MixEntry> = emptyList()
        private set
    @Volatile
    var mixInteract: List<MixEntry> = emptyList()
        private set

    /** 主题自带键帽文件名 `keycap-<style>[-kind].webp` → 样式名。 */
    private fun keycapStylesOf(t: Theme): List<String> =
        (t as? Theme.Custom)?.keycaps?.keys.orEmpty()
            .filter { it.startsWith("keycap-") && it.endsWith(".webp") }
            .map { it.removePrefix("keycap-").removeSuffix(".webp") }
            .map { it.removeSuffix("-wide").removeSuffix("-accent").removeSuffix("-space") }
            .filter { it.isNotEmpty() }
            .distinct()

    /** 把「主题 → 它自带的资源键」展开成带标签的选项表。 */
    private fun expandMix(perTheme: List<Pair<Theme, List<String>>>): List<MixEntry> {
        val out = ArrayList<MixEntry>()
        for ((t, keys) in perTheme) {
            val base = ThemeDisplayNames.of(t)
            keys.distinct().forEachIndexed { i, key ->
                if (key.isEmpty()) return@forEachIndexed
                out.add(MixEntry(key, t.name, if (i == 0) base else "$base${i + 1}"))
            }
        }
        return out
    }

    /** 重建全主题特效定义合集 + 混搭器归属表；主题增删改后调用。 */
    fun refreshEffectDefs() {
        val merged = LinkedHashMap<String, org.fcitx.fcitx5.android.data.theme.ThemeEffectDef>()
        for (t in getAllThemes()) {
            t.advanced?.effects?.forEach { (k, v) -> merged.putIfAbsent(k, v) }
        }
        allEffectDefs = merged
        // —— 混搭器的数据源：就从这里装的这些主题里读 ——
        val themes = getAllThemes()
        mixEffects = expandMix(themes.map { t -> t to t.advanced?.effects?.keys?.toList().orEmpty() })
        mixKeycaps = expandMix(themes.map { t -> t to keycapStylesOf(t) })
        val keycapPaths = LinkedHashMap<String, String>()
        themes.forEach { t ->
            (t as? Theme.Custom)?.keycaps?.forEach { (name, path) -> keycapPaths.putIfAbsent(name, path) }
        }
        allKeycapPaths = keycapPaths
        mixBackgrounds = expandMix(themes.map { t ->
            val custom = t as? Theme.Custom
            val paths = ArrayList<String>()
            // backgrounds 有内容就只认它：backgrounds[0] 往往就是 backgroundImage 那张，
            // 两边都收会算出一张重复的（Muse 只有 2 张，多出一格「Muse2」其实是同一张图）。
            // backgrounds 为空（单背景主题）才退回 backgroundImage。
            if (custom != null) {
                if (custom.backgrounds.isNotEmpty()) {
                    custom.backgrounds.forEach { paths.add(it.croppedFilePath) }
                } else {
                    custom.backgroundImage?.croppedFilePath?.let { paths.add(it) }
                }
            }
            t to paths
        })
        // 增强三件：一个主题每样最多一份，key 就是主题名，标签 = 主题中文名
        //
        // 【谁算提供方】主题的 `enhance` 里有这一块、且它开着 —— 就列。
        // 不按「有没有外观」卡门槛：一个主题可以带三件增强，也可以是完整主题自带增强。
        // 唯一排除的是**借来的**（混搭器从别人那儿挂过来的，`enhance.borrowed` 记了出处），
        // 否则借用者会以提供方身份多列一项（用户看到的「梦」莫名多了个互动）。
        fun enhanceMix(kind: String, pick: (ThemeEnhance) -> Boolean): List<MixEntry> =
            themes.mapNotNull { t ->
                val c = t as? Theme.Custom ?: return@mapNotNull null
                val e = c.enhance ?: return@mapNotNull null
                if (!pick(e)) return@mapNotNull null
                if (e.borrowed.containsKey(kind)) return@mapNotNull null   // 借来的，不是它自带的
                MixEntry(t.name, t.name, ThemeDisplayNames.of(t))
            }
        mixSfx = enhanceMix("sfx") { it.sfx != null && it.sfx.enabled }
        mixAnim = enhanceMix("anim") { it.anim != null && it.anim.enabled }
        mixInteract = enhanceMix("interact") { it.interact != null && it.interact.enabled }
    }

    /**
     * 供「用户可选主题」UI 用的列表：把此刻不该露面的节令主题剔掉。
     *
     * 【为什么不能直接改 getAllThemes】[ManagedThemePreference.getValue] 靠
     * `getAllThemes().find { it.name == name }` 解析**当前正在用**的主题。
     * 若它也过滤掉 Muse，用户在自动切换窗口内正用着 Muse、一进设置页就会被
     * 判定成「找不到该主题」而回落默认主题。所以隐藏只在 UI 列表这一层做。
     */
    fun getSelectableThemes(now: java.util.Calendar = java.util.Calendar.getInstance()) =
        getAllThemes().filter {
            // 纯增强包（只带 enhance 无外观）是配件不是主题，不进可选列表
            !(it is Theme.Custom && it.isEnhanceOnly) && ThemeSeasonal.isThemeVisible(it.name, now)
        }

    fun refreshThemes() {
        customThemes.clear()
        customThemes.addAll(ThemeFilesManager.listThemes())
        activeTheme = evaluateActiveTheme()
        // 主题列表变了（同步/导入/删盘）→ 混搭器的归属表也要跟着重算
        refreshEffectDefs()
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
        // WeakHashSet 遍历会因 GC 回收弱键抛 ConcurrentModificationException → 先拍快照
        onChangeListeners.snapshot().forEach { runCatching { it.onThemeChange(resolved) } }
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
        // 还没专属文件夹的主题（新建自定义主题）先归拢进 theme/<folder>/ 再落盘，
        // 不然它的图会平铺在 theme/ 根下，跟别的主题混在一起。
        val t = ThemeFilesManager.adoptIntoFolder(theme)
        ThemeFilesManager.saveThemeFiles(t)
        refreshEffectDefs()
        customThemes.indexOfFirst { it.name == t.name }.also {
            if (it >= 0) customThemes[it] = t else customThemes.add(0, t)
        }
        if (activeTheme.name == t.name) {
            activeTheme = t
        }
    }

    fun deleteTheme(name: String) {
        customThemes.find { it.name == name }?.also {
            ThemeFilesManager.deleteThemeFiles(it)
            customThemes.remove(it)
        }
        refreshEffectDefs()
        if (activeTheme.name == name) {
            activeTheme = evaluateActiveTheme()
        }
        // 清掉各主题偏好里指向已删主题的残留名字——否则重新导入同名主题时
        // 会被这些旧记录「复活」，用户没主动选它却自己切了过去。
        // 直接读原始存储判断（getValue 只在找不到时回落，看不出旧值），
        // 命中就显式写成默认主题「梦」。
        for (pref in listOf(prefs.normalModeTheme, prefs.lightModeTheme, prefs.darkModeTheme)) {
            val raw = pref.sharedPreferences.getString(pref.key, null)
            if (raw == name) pref.setValue(DefaultTheme) else pref.setValue(pref.getValue())
        }
    }

    fun setNormalModeTheme(theme: Theme) {
        // 纯增强包是配件，不能被设成当前主题（防止列表之外的路径直设）
        if (theme is Theme.Custom && theme.isEnhanceOnly) return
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
        refreshEffectDefs()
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