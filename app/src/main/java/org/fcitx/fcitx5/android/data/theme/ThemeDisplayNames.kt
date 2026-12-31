/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.fcitx.fcitx5.android.utils.appContext
import org.json.JSONObject

/**
 * 主题内部名 → 用户可见的显示名。
 *
 * 【名字从哪来，不手写】
 * 主题包 `.meng` 里的 `pack.json` 本来就带 `name` 字段（中文，如「洛天依」），
 * 而主题 json 里的 `name` 只是内部名（`MengLuoTianyi`），用来当文件名和键。
 * 显示名的来源有两条，都不是手写表：
 *   ① `assets/theme_display_names.json`——由 `tools/gen_theme_display_names.py`
 *      从 107 个 `.meng` 的 `pack.json` 直接导出的「内部名 → 包名」。
 *   ② `ThemeMarket.catalog` 的 `ThemeMarketItem.name`——内置商店主题的中文名
 *      （内置 `.meng` 的 pack.json 多为英文名，中文名在 catalog 里）。
 * ③ 运行期记住的：用户导入包时把 pack.json 的 `name` 记下来（不在资产表里的
 *    `.meng` 也能显示中文）。
 * 都没有就原样返回内部名。UUID 形态的名字（旧版本把 UUID 当主题名存过盘）
 * 回落到「自定义主题」——那不是给人看的字。
 */
object ThemeDisplayNames {

    private const val PREFS = "theme_display_names"
    private const val KEY_NAMES = "names"

    private val prefs: SharedPreferences
        get() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val assetNames: Map<String, String> by lazy {
        runCatching {
            val text = appContext.assets.open("theme_display_names.json")
                .bufferedReader().use { it.readText() }
            val o = JSONObject(text)
            HashMap<String, String>(o.length()).apply {
                for (k in o.keys()) put(k, o.optString(k))
            }
        }.getOrDefault(emptyMap())
    }

    private val catalogNames: Map<String, String> by lazy {
        ThemeMarket.catalog.associate { it.themeName to it.name }
    }

    private val UUID_RE =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    private fun remembered(): Map<String, String> {
        memCache?.let { return it }
        val m: Map<String, String> = runCatching {
            val s = prefs.getString(KEY_NAMES, null)
            if (s.isNullOrEmpty()) return@runCatching emptyMap<String, String>()
            val o = JSONObject(s)
            val map = HashMap<String, String>(o.length())
            for (k in o.keys()) map[k] = o.optString(k)
            map
        }.getOrDefault(emptyMap())
        memCache = m
        return m
    }

    @Volatile
    private var memCache: Map<String, String>? = null

    /** 记住某个主题的显示名（导入 `.meng` 时从 pack.json 拿到后落这条）。 */
    fun remember(themeName: String, displayName: String) {
        var name = displayName.trim()
        if (themeName.isBlank() || name.isEmpty() || name == themeName) return
        // 「MengRem（2）」「MengRem（改）」这种撞名派生的内部名：包名没有后缀，
        // 给显示名补上同样的后缀，用户才看得出这是第二份。
        for (marker in listOf("（", " (")) {
            val i = themeName.indexOf(marker)
            if (i > 0) {
                val suffix = themeName.substring(i)
                if (suffix.isNotEmpty() && !name.endsWith(suffix)) name += suffix
                break
            }
        }
        val map = remembered().toMutableMap()
        if (map[themeName] == name) return
        map[themeName] = name
        memCache = map
        prefs.edit {
            putString(KEY_NAMES, toJson(map))
        }
    }

    /** 主题被删除时清掉记忆，避免同名新主题继承旧名。 */
    fun forget(themeName: String) {
        val map = remembered().toMutableMap()
        if (map.remove(themeName) == null) return
        memCache = map
        prefs.edit {
            putString(KEY_NAMES, toJson(map))
        }
    }

    private fun toJson(map: Map<String, String>): String {
        val o = JSONObject()
        map.forEach { (k, v) -> o.put(k, v) }
        return o.toString()
    }

    private fun lookup(name: String, mem: Map<String, String>): String? =
        mem[name]?.takeIf { it.isNotEmpty() }
            ?: catalogNames[name]?.takeIf { it.isNotEmpty() }
            ?: assetNames[name]?.takeIf { it.isNotEmpty() }

    /**
     * 「显示名 · #编号」。
     *
     * 【为什么要把编号露出来】站点那 108 套主题的编号是用户找包时的唯一稳定锚点
     * （文件夹名 `110-meng_px_smile`、商店条目、themes.json 全按它排）。只显示中文名时，
     * 撞名/想按号找都没法对。所以凡是能拿到编号的地方，一律按 `名字 · #编号` 显示；
     * 拿不到编号（内置主题、纯色主题、没写 info.themeId 的旧主题）就只显示名字。
     *
     * @param name 主题内部名（走 [of] 换成中文名）
     * @param id   编号（空 = 没有编号，不显示）
     */
    fun label(name: String, id: String): String {
        val base = of(name)
        val num = id.trim()
        return if (num.isEmpty() || base.contains("#$num")) base else "$base · #$num"
    }

    /** 主题对象版：[label] + 从 `info.themeId` 取编号。 */
    fun of(theme: Theme): String {
        val id = (theme as? Theme.Custom)?.info?.themeId.orEmpty()
        return label(theme.name, id)
    }

    fun of(name: String): String {
        val mem = remembered()
        lookup(name, mem)?.let { return it }
        // 「X（2）」「X（改）」…：只换基名，后缀保留
        for (marker in listOf("（", " (")) {
            val i = name.indexOf(marker)
            if (i > 0) {
                lookup(name.substring(0, i), mem)?.let { return it + name.substring(i) }
            }
        }
        // 旧版本用 UUID 当主题名存过盘（8-4-4-4-12），不是给人看的字
        if (UUID_RE.matches(name)) {
            return "自定义主题"
        }
        return name
    }
}