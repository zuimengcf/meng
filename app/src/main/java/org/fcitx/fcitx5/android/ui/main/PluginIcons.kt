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

    /**
     * 插件自带图标的**位图**形态（包根目录 `icon.png`）。
     *
     * 【为什么除了 icon.xml 还要留一条 PNG 路】
     * `icon.xml` 必须交给 `android.util.Xml` 解析成 `VectorDrawable`，
     * 这是**外部输入**：pathData 里任何一处不合法（含只对 aapt 合法、
     * 对运行时解析器不合法的写法）、`fillColor` 里一个解析不到的资源引用，
     * 都会让整个解析抛异常。而 `loadOwn` 全程 runCatching —— 异常被吞掉、
     * 返回 null、静默退回内置图，**用户只看到图标没变，宿主一个提示都不给**。
     * 这类失败在没有 root 的机器上几乎无法定位。
     *
     * PNG 走 `BitmapFactory.decodeFile`：不解析 XML、不查资源表、不依赖
     * VectorDrawable 的兼容层，只要字节是张能解码的图就一定成功。
     * 所以 PNG 优先级高于 XML —— 想自定义图标的插件用 PNG，永远不会踩解析坑。
     *
     * PNG 不需要额外安装逻辑：`MengPackage.IMAGE_ENTRY` 早就把 `.png` 列入白名单，
     * 安装时整份流式拷到插件目录根，与 icon.xml 同级。
     */
    // 顺序 = 优先级：icon.xml（矢量，任意缩放清晰）优先，icon.png 兜底。
    // 两者都在插件包内、都算「外置图标」，只是解码方式不同：
    // xml 走 pull parser（必须开 namespace，见 loadOwn），png 走 BitmapFactory。
    private val OWN_ICON_FILES = listOf(ENTRY_ICON, "icon.png")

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

    /** 插件是否自带图标（任一格式存在且体积合法即算） */
    fun hasOwn(pluginId: String?): Boolean {
        if (pluginId.isNullOrBlank()) return false
        val dir = File(appContext.filesDir, "plugins/$pluginId")
        return OWN_ICON_FILES.any { name ->
            val f = File(dir, name)
            f.isFile && f.length() in 1..MAX_ICON_BYTES
        }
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
     * 加载插件自带图标：按 [OWN_ICON_FILES] 的顺序逐个尝试，第一个成功的胜出。
     *
     * 【为什么是「逐个尝试」而不是「挑一个」】两种格式各有独立的失败可能
     * （xml 解析异常 / png 解码失败）。只挑第一个存在的文件，一旦它坏了
     * 就整条外置链路失败、直接摔回内置图——明明是外置图标的权益，
     * 却被一个坏文件否决。逐个回退让「另一个文件」还有机会。
     *
     * 全部失败才返回 null（调用方转内置名）。所有异常吞掉：坏图标等于没图标，
     * 但绝不让插件列表整页崩。
     */
    fun loadOwn(ctx: Context, pluginId: String?): Drawable? {
        if (pluginId.isNullOrBlank()) return null
        val dir = File(ctx.filesDir, "plugins/$pluginId")
        for (name in OWN_ICON_FILES) {
            val f = File(dir, name)
            if (!f.isFile || f.length() !in 1..MAX_ICON_BYTES) continue
            val d = runCatching { decodeIcon(ctx, f) }.getOrNull()
            if (d != null) return d
        }
        return null
    }

    /** 按扩展名解码单个图标文件；失败返回 null（由 loadOwn 继续试下一个） */
    private fun decodeIcon(ctx: Context, f: File): Drawable? =
        if (f.name.endsWith(".png", ignoreCase = true)) {
            // 位图：交给 BitmapFactory，不经过 XML 解析器。
            // 【为什么必须手动定尺寸】decode 出来的 bitmap 的 density 是
            // DENSITY_NONE，BitmapDrawable 会把它按「原始像素」算固有尺寸，
            // 192px 的图塞进 24dp 的图标槽会大得离谱。这里统一缩到
            // 24dp 对应的实际像素（density * 24），并把 density 标成屏幕密度，
            // 于是固有尺寸恰好是 24dp——与内置 vector 的 24dp 完全一致。
            val bmp = android.graphics.BitmapFactory.decodeFile(f.absolutePath)
                ?: return null
            val dm = ctx.resources.displayMetrics
            val target = (24 * dm.density).toInt().coerceAtLeast(1)
            val scaled = if (bmp.width == target && bmp.height == target) bmp
            else android.graphics.Bitmap.createScaledBitmap(bmp, target, target, true)
            android.graphics.drawable.BitmapDrawable(ctx.resources, scaled).apply {
                setTargetDensity(dm)
            }
        } else {
            // Vector：插件自绘图标的原始形态。
            // 【为什么先读成字符串再喂解析器】FileInputStream 直接交给 setInput 时，
            // 解析完没人关这个流——每次刷新插件列表就漏一个 fd。先整体读进来
            //（图标就几 KB）再交给 StringReader，流立刻可用 use 关掉。
            val text = f.readText()
            val parser = android.util.Xml.newPullParser()
            // 【关键】必须显式打开命名空间处理。
            //
            // 不开这个特性时，`android:width` 这类带前缀的属性会被报成
            // **带前缀的原始名（"android:width"）**，而 VectorDrawable 的
            // inflate 是按不带前缀的 "width" 去属性表里找的——一个都匹配不上，
            // 于是 width/height/pathData 全部读成空，抛异常。
            // loadOwn 全程 runCatching，异常被吞成 null，静默退回内置图，
            // 用户只看到「图标没变」，日志里什么都没有。
            // 这就是外置 icon.xml 一直不生效的真正原因。
            parser.setFeature(
                org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, true
            )
            parser.setInput(java.io.StringReader(text))
            Drawable.createFromXml(ctx.resources, parser)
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