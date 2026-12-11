/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.content.Context
import android.graphics.drawable.Drawable
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.fcitx.fcitx5.android.utils.appContext
import java.io.File

/**
 * 插件图标解析：先找「插件自带 icon.xml」，再按名字查宿主内置 drawable。
 *
 * 【为什么把 when 硬编码表拆掉】
 * 老实现把 28 个图标名写死成一个 `when(icon)`。加一张图要改 Kotlin、重编译、
 * 重发 APK——而「插件用哪张图」本该是插件的自由，不是宿主的开关。
 * 改成按名字查资源后，补图只是往 `res/drawable/` 放一个
 * `ic_baseline_<名字>_24.xml`，与内置图标同一条产线
 * （批量拉图的脚本见 tools/fetch_material_icons.py）。
 *
 * 【为什么可以放心用 getIdentifier】
 * 本工程 release 关闭了 R8 与资源收缩（见 app/build.gradle.kts 那段长注释），
 * 资源名不会被混淆或裁剪，命中率是 100%。若将来开收缩，必须给
 * `drawable/ic_baseline_*` 加 keep 规则，否则插件图标会静默退回拼图。
 *
 * 【名字解析顺序】
 *   ① 插件包根目录 `icon.xml`（插件自绘，Android vector）——最高优先级；
 *   ② 宿主内置 `ic_baseline_<icon>_24`；
 *   ③ 容错：写成全名 `ic_xxx` 或裸名 `xxx` 也认；
 *   ④ 全落空 → 默认扩展图标（绝不返回 0，调用方都按「必有图」写）。
 *
 * 【为什么插件自带图标也有一堆限制】
 * `icon.xml` 是**外部输入**：畸形 vector 会让宿主抛 XmlPullParserException，
 * 超长 pathData 还可能吃掉内存。所以安装时按白名单只收这一个固定名
 * （MengPackage.ICON_ENTRY），加载时先看体积上限，解析全程 runCatching——
 * 坏图标等于没有图标，退回内置，绝不让插件列表整页崩。
 */
object PluginIcons {

    /** 插件自带图标的固定文件名（包根目录，与 manifest.json 同级） */
    const val ENTRY_ICON = "icon.xml"

    /** 内置图标的命名模板：{名字} → drawable/ic_baseline_{名字}_24 */
    private const val BUILTIN_FMT = "ic_baseline_%s_24"

    /** 插件自带图标体积上限。矢量图再复杂也就几 KB，1MB 已经极宽松 */
    private const val MAX_ICON_BYTES = 1024L * 1024L

    /** 全落空时的兜底图标 */
    @DrawableRes
    private val FALLBACK = R.drawable.ic_baseline_extension_24

    // ---- 缓存（只缓存「内置名 → 资源 id」这一半）----
    // 【为什么只缓存这一半】内置名解析只取决于 icon 字符串，与插件是否重装无关，
    // 缓存永不失效也绝不会过期。插件自带图每次都 stat 一次文件（几微秒），
    // 换来的是「插件重装/删图立刻生效」，不需要任何 invalidate 钩子——
    // 少一个「忘了调」就会显示旧图的地方。
    private val cache = HashMap<String, Int>()

    /**
     * manifest.icon → 宿主内置资源 id。
     *
     * 【只认内置名】插件自带图是文件、没有资源 id，走 [resolve]。
     * 两入口分开是为了纯 Kotlin 单测不必碰文件系统。
     */
    @DrawableRes
    fun byName(icon: String?): Int {
        if (icon.isNullOrBlank()) return FALLBACK
        synchronized(cache) { cache[icon] }?.let { return it }
        val res = appContext.resources
        val pkg = appContext.packageName
        var id = res.getIdentifier(BUILTIN_FMT.format(icon), "drawable", pkg)
        // 容错一：用户手写全名（ic_baseline_translate_24）
        if (id == 0 && icon.startsWith("ic_")) {
            id = res.getIdentifier(icon, "drawable", pkg)
        }
        // 容错二：手写裸资源名
        if (id == 0) id = res.getIdentifier(icon, "drawable", pkg)
        if (id == 0) id = FALLBACK
        synchronized(cache) { cache[icon] = id }
        return id
    }

    /**
     * 完整解析：插件自带 icon.xml 优先，其次内置名。
     *
     * @param pluginId 插件 id（定位 files/plugins/<id>/icon.xml）
     * @param icon     manifest.icon（可为 null）
     */
    @DrawableRes
    fun resolve(pluginId: String?, icon: String?): Int {
        // 自带图标没有资源 id，只能返回 0 交给调用方走 Drawable 路径
        if (hasOwn(pluginId)) return 0
        return byName(icon)
    }

    /** 插件自带图标文件是否存在（且体积合法） */
    fun hasOwn(pluginId: String?): Boolean {
        if (pluginId.isNullOrBlank()) return false
        val f = File(File(appContext.filesDir, "plugins/$pluginId"), ENTRY_ICON)
        return f.isFile && f.length() in 1..MAX_ICON_BYTES
    }

    /**
     * 取可直接设给 UI 的 Drawable：插件自带优先，否则内置图。
     *
     * 【为什么两个接口都要】宿主里图标消费点要求不同：
     *   - `Preference.setIcon(Drawable)`
     *   - `StatusAreaEntry(icon: @DrawableRes Int)` → `View.imageDrawable`
     * 自带图是文件、只能是 Drawable 实例；内置图有资源 id。
     */
    fun drawableOf(ctx: Context, pluginId: String?, icon: String?): Drawable? =
        loadOwn(ctx, pluginId) ?: ContextCompat.getDrawable(ctx, byName(icon))

    /**
     * 加载插件自带图标。任何异常都吞掉返回 null（=退回内置图）。
     */
    fun loadOwn(ctx: Context, pluginId: String?): Drawable? {
        if (!hasOwn(pluginId)) return null
        val f = File(File(ctx.filesDir, "plugins/${pluginId!!}"), ENTRY_ICON)
        return runCatching {
            // VectorDrawable 的 XML 与内置同宗，但它在插件目录里，无法用
            // Resources.getDrawable（没有资源 id），只能自己解析。
            //
            // 【为什么先读成字符串再喂解析器】FileInputStream 直接交给 setInput 时，
            // 解析完没人关这个流——每次刷新插件列表就漏一个 fd。先整体读进来
            //（图标就几 KB）再交给 StringReader，流立刻可用 use 关掉。
            val text = f.readText()
            val parser = android.util.Xml.newPullParser()
            parser.setInput(java.io.StringReader(text))
            Drawable.createFromXml(ctx.resources, parser) ?: return null
        }.getOrNull()
    }

    /** 给 Drawable 上色（自带图与内置图统一处理，避免深色主题下看不见） */
    fun tint(d: Drawable, color: Int): Drawable =
        DrawableCompat.wrap(d).also { DrawableCompat.setTint(it, color) }
}

/**
 * 兼容入口：老代码都写 `manifest.iconRes()`。
 *
 * 语义升级为「先插件自带、后内置名」；返回 0 表示要走 [PluginManifest.iconDrawable]。
 */
@DrawableRes
fun PluginManifest.iconRes(): Int = PluginIcons.resolve(id, icon)

/** 需要 Drawable 实例的调用点（Preference.setIcon、状态区 imageDrawable） */
fun PluginManifest.iconDrawable(ctx: Context): Drawable? =
    PluginIcons.drawableOf(ctx, id, icon)