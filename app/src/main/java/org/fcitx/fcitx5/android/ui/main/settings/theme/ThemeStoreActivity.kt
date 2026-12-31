/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.FileProvider
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.CloudTheme
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeDisplayNames
import org.fcitx.fcitx5.android.data.theme.ThemeExport
import org.fcitx.fcitx5.android.data.theme.ThemeInfo
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemeMarket
import org.fcitx.fcitx5.android.data.theme.ThemeSeasonal
import org.fcitx.fcitx5.android.data.theme.advanced
import org.fcitx.fcitx5.android.plugin.MengThemePack
import org.fcitx.fcitx5.android.utils.toast
import java.io.File

/**
 * 主题商店的子页：某一类主题（内置 / 自定义 / 当前）的列表 + 搜索。
 *
 * 每个条目：缩略图 + 名称 + 标签（如「多背景」「多形态」）+ 编辑按钮；
 * 点条目弹主题详情（名称 / 编号 / 作者 / 简介 / 来源链接），详情里可
 * 应用、编辑、分享导出 `.meng` 主题包。
 */
class ThemeStoreActivity : AppCompatActivity() {

    private var mode: String = MODE_CUSTOM
    private var query: String = ""
    private val rows = ArrayList<Row>()

    private lateinit var adapter: RowsAdapter
    private lateinit var emptyView: TextView
    private lateinit var headerSubtitle: TextView

    private val editLauncher =
        registerForActivityResult(CustomThemeActivity.Contract()) { result ->
            if (result == null) return@registerForActivityResult
            when (result) {
                is CustomThemeActivity.BackgroundResult.Created -> ThemeManager.saveTheme(result.theme)
                is CustomThemeActivity.BackgroundResult.Updated -> {
                    ThemeManager.saveTheme(result.theme)
                    ThemeMarket.markUserModified(result.theme.name)
                }
                is CustomThemeActivity.BackgroundResult.Deleted -> ThemeManager.deleteTheme(result.name)
            }
            reload()
        }

    private data class Row(
        val key: String,
        val title: String,
        val tags: List<String>,
        val thumbPath: String?,
        val theme: Theme.Custom?,
        val item: ThemeMarket.ThemeMarketItem? = null,
        val extraId: String = "",
        val cloud: CloudTheme.Entry? = null,
        /** 该条对应的主题此刻是否已装在本机（云主题列表打「已安装」标记） */
        val installed: Boolean = false,
        /** 是否正是当前正在使用的主题（打「使用中」标记） */
        val active: Boolean = false,
    )

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 与 LogActivity 一致：让内容画到状态栏底下，再自己按 insets 留白，
        // 这样顶部渐变可以整条铺到屏幕顶端（而不是被状态栏截出一个色块）。
        enableEdgeToEdge()
        mode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_CUSTOM

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF6F6FA.toInt())
        }
        // 顶部色带：品牌紫渐变 → 白（用简单线性渐变 Drawable）
        // 用 paddingTop 撑出状态栏高度：渐变块本身仍铺到屏幕最顶端
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF6B4FD8.toInt(), 0xFF8A5FE8.toInt(), 0xFFB49CF5.toInt())
            ).apply { cornerRadius = 0f }
            setPadding(0, 0, 0, dp(14))
        }
        val toolbar = Toolbar(this).apply {
            setBackgroundColor(0x00000000)
            setTitle(
                when (mode) {
                    MODE_BUILTIN -> "内置主题"
                    MODE_CURRENT -> "当前主题"
                    MODE_CLOUD -> "云主题"
                    else -> "自定义主题"
                }
            )
            setTitleTextColor(Color.WHITE)
            navigationIcon = androidx.appcompat.content.res.AppCompatResources.getDrawable(
                this@ThemeStoreActivity, R.drawable.ic_baseline_arrow_back_24
            )?.mutate()?.apply { setTint(Color.WHITE) }
            setNavigationOnClickListener { finish() }
        }
        // 云主题专用：手动刷新索引（无视 12 小时缓存，强制联网拉最新的 themes.json）
        if (mode == MODE_CLOUD) {
            val refresh = TextView(this).apply {
                text = "刷新"
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener { forceRefreshCloud() }
            }
            toolbar.addView(
                refresh,
                androidx.appcompat.widget.Toolbar.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.END or Gravity.CENTER_VERTICAL
                ).apply { rightMargin = dp(8) }
            )
        }
        header.addView(toolbar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        headerSubtitle = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 13f
            setPadding(dp(18), 0, dp(18), 0)
        }
        header.addView(headerSubtitle, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // 搜索框：圆角白底 + 放大镜前缀
        val searchWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = getDrawable(R.drawable.bg_theme_search)
            setPadding(dp(12), 0, dp(12), 0)
            elevation = dp(2).toFloat()
        }
        val searchIcon = ImageView(this).apply {
            setImageDrawable(androidx.appcompat.content.res.AppCompatResources.getDrawable(this@ThemeStoreActivity, R.drawable.ic_baseline_search_24))
            setColorFilter(0xFF9A9AAC.toInt())
        }
        searchWrap.addView(searchIcon, LinearLayout.LayoutParams(dp(18), dp(18)).apply {
            marginStart = dp(2)
        })
        val search = EditText(this).apply {
            hint = "搜索主题名 / 标签"
            setHintTextColor(0xFF9A9AAC.toInt())
            setTextColor(0xFF1A1A24.toInt())
            textSize = 15f
            isSingleLine = true
            background = null
            setPadding(dp(10), dp(11), 0, dp(11))
        }
        searchWrap.addView(search, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        header.addView(searchWrap, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(16); marginEnd = dp(16); topMargin = dp(4)
        })
        root.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim()?.lowercase() ?: ""
                applyFilter()
            }
        })

        emptyView = TextView(this).apply {
            text = "没有匹配的主题"
            gravity = Gravity.CENTER
            setTextColor(0xFF9A9AAC.toInt())
            textSize = 14f
            setPadding(dp(16), dp(32), dp(16), dp(32))
        }
        root.addView(emptyView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        adapter = RowsAdapter(
            onOpen = { showDetail(it) },
            onEdit = { r -> r.theme?.let { editTheme(it) } },
            onLongPress = { r ->
                val t = r.theme
                if (t != null && !isBuiltinFamily(t.name)) confirmUninstall(t)
            },
        )
        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ThemeStoreActivity)
            this.adapter = this@ThemeStoreActivity.adapter
        }
        root.addView(list, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)

        // Android 15+ 强制 edge-to-edge：按 insets 自己让位。
        // · 顶部：status.top / 刘海 加在 header 的 paddingTop 上——渐变块本身仍铺到
        //   屏幕最顶端，只是内容（返回键 + 标题）往下让出状态栏；
        // · 底部：列表留 nav.bottom，最后一条能滚到导航栏上方；
        // · 左右：刘海左右 + 导航栏左右（横屏手势条）一起避。
        val baseHeaderPadBottom = header.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { _, bars ->
            val status = bars.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars())
            val cutout = bars.getInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            val nav = bars.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            header.setPadding(
                cutout.left,
                status.top,
                cutout.right,
                baseHeaderPadBottom
            )
            root.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = nav.left
                rightMargin = nav.right
            }
            list.setPadding(0, 0, 0, nav.bottom)
            list.clipToPadding = false
            bars
        }
        androidx.core.view.ViewCompat.requestApplyInsets(root)

        reload()
    }

    private fun isBuiltinFamily(name: String) = ThemeMarket.isBuiltinExact(name)

    /**
     * 云主题条目 ↔ 本机已装自定义主题的对应关系。
     *
     * 【为什么不能只比名字】本机主题的 `name` 是内部名（`MengGptDragon`），
     * 而云主题的 `name` 是站点展示名（`ChatGPT龙娘`）——`contains` 永远匹配不上，
     * 于是「装过了」的云主题在列表里还是素的。三条线索任一命中即算已装：
     *   ① 包里带的 `info.themeId` 就是站点编号（新版 `.meng` 都有）；
     *   ② 显示名（ThemeDisplayNames）去掉撞名后缀后与站点名相同；
     *   ③ 内部名与站点名相同（英文名主题）。
     */
    private fun localForCloud(e: CloudTheme.Entry): Theme.Custom? {
        val locals = ThemeManager.getAllThemes().filterIsInstance<Theme.Custom>()
        return locals.firstOrNull { t ->
            t.info?.themeId == e.id.toString() ||
                sameBaseName(ThemeDisplayNames.of(t.name), e.name) ||
                sameBaseName(t.name, e.name)
        }
    }

    /** 去掉「（2）」「 (2)」这类撞名后缀后忽略大小写比较。 */
    private fun sameBaseName(a: String, b: String): Boolean {
        fun base(s: String) = s.substringBefore('（').substringBefore(" (").trim()
        return base(a).equals(base(b), ignoreCase = true)
    }

    /** 本机此刻在用的主题名（用于给列表条目打「使用中」）。 */
    private fun activeThemeName(): String? = ThemeManager.activeTheme.name

    // ── 数据 ────────────────────────────────────────────────

    private fun reload() {
        ThemeManager.refreshThemes()
        loadRows()
    }

    private fun loadRows() {
        rows.clear()
        when (mode) {
            MODE_BUILTIN -> {
                ThemeMarket.visibleCatalog().forEach { item ->
                    if (!ThemeSeasonal.isThemeVisible(item.themeName)) return@forEach
                    val t = ThemeManager.getTheme(item.themeName) as? Theme.Custom
                    rows += Row(
                        key = "b:" + item.id,
                        title = item.name,
                        tags = themeTags(t),
                        thumbPath = t?.backgroundImage?.croppedFilePath?.takeIf { File(it).exists() },
                        theme = t,
                        item = item,
                        extraId = item.id,
                        installed = t != null || ThemeMarket.isBuiltinTheme(item.themeName),
                        active = ThemeManager.activeTheme.name == item.themeName,
                    )
                }
            }
            MODE_CURRENT -> {
                val cur = ThemeManager.activeTheme
                if (cur is Theme.Custom) {
                    rows += customRow(cur)
                }
            }
            MODE_CLOUD -> {
                // 云主题：先拿缓存（内存 → 磁盘）把列表画出来，再在后台补一次网络。
                // 缓存 12 小时有效（CloudTheme.INDEX_TTL_MS）：没到期 fetchIndex() 直接回缓存、
                // 根本不联网；过期了也先用旧的顶着，联网回来再刷新。要立刻拿最新索引
                // 走工具栏的「刷新」按钮 → fetchIndex(force = true)。
                lifecycleScope.launch {
                    // 缓存读盘也是 IO：一起丢到 IO 线程，别在主线程读文件
                    val cached = withContext(Dispatchers.IO) { CloudTheme.cachedIndex() }
                    if (mode != MODE_CLOUD) return@launch
                    if (cached != null) {
                        fillCloudRows(cached)
                    } else {
                        emptyView.text = "正在加载云主题…"
                        emptyView.visibility = View.VISIBLE
                    }
                    // 没到期 → 直接回缓存、不联网；过期或没缓存 → 联网（失败退回旧缓存）
                    val list = withContext(Dispatchers.IO) { CloudTheme.fetchIndex() }
                    if (mode != MODE_CLOUD) return@launch
                    if (list == null) {
                        emptyView.text = "云主题加载失败，请检查网络后重试"
                        emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                        return@launch
                    }
                    if (cached != null && list === cached) return@launch // 同一个缓存对象：不用重画
                    fillCloudRows(list)
                }
            }
            else -> {
                ThemeManager.getAllThemes()
                    .filterIsInstance<Theme.Custom>()
                    .filter { !ThemeMarket.isBuiltinExact(it.name) }
                    .filter { ThemeSeasonal.isThemeVisible(it.name) }
                    .forEach { rows += customRow(it) }
            }
        }
        applyFilter()
    }

    /** 正在强制刷新（防连点重复拉） */
    private var refreshingCloud = false

    /**
     * 工具栏「刷新」：无视 12 小时缓存强制联网拉一次索引。
     *
     * 也兼容「云主题首次打开就失败」的情况：此时没缓存，走这里能立刻重试，
     * 不用退出重进页面。
     */
    private fun forceRefreshCloud() {
        if (refreshingCloud) return
        refreshingCloud = true
        if (::headerSubtitle.isInitialized) headerSubtitle.text = "正在刷新云主题…"
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { CloudTheme.fetchIndex(force = true) }
            refreshingCloud = false
            if (mode != MODE_CLOUD) return@launch
            if (list == null) {
                toast("刷新失败，请检查网络")
                emptyView.text = "云主题加载失败，请检查网络后重试"
                emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                applyFilter()
                return@launch
            }
            fillCloudRows(list)
            toast("已刷新（共 ${list.size} 条）")
        }
    }

    /**
     * 用一份索引把云主题列表填出来（缓存与网络结果共用）。
     *
     * 必须 `rows.clear()`：缓存先画一遍、网络回来再画一遍，不清理会条目翻倍。
     * 已经下过缩略图的条目不会重复下（loadRemoteThumbs 里判了 cachedThumb）。
     */
    private fun fillCloudRows(list: List<CloudTheme.Entry>) {
        rows.clear()
        // 内置主题（站点标记 builtin / category=内置）已经在「内置主题」里，
        // 不放进云主题列表，避免同一套主题出现两遍。
        list.filterNot { it.builtin || ThemeMarket.isBuiltinExact(it.name) }.forEach { e ->
            // 装了就算装了：本机主题（本地导入或云）与站点条目对上号。
            // 老版本含只比它自带的 themeId / name，三条线索都在 localForCloud 里。
            val local = localForCloud(e)
            val tags = ArrayList(e.tags)
            if (local != null) tags.add("已安装")
            rows += Row(
                key = "cloud:" + e.id,
                // 云主题名后面挂上站点编号：站点的编号是找包的唯一锚点（列表/详情都能对上号）
                title = e.name + " · #${e.id}",
                tags = tags,
                thumbPath = local?.backgroundImage?.croppedFilePath?.takeIf { File(it).exists() },
                theme = local,
                extraId = e.id.toString(),
                cloud = e,
                installed = local != null,
                active = local != null && activeThemeName() == local.name,
            )
        }
        emptyView.text = "没有匹配的主题"
        applyFilter()
        loadRemoteThumbs()
    }

    private fun customRow(t: Theme.Custom) = Row(
        key = "c:" + t.name,
        // 本机主题：有编号就把编号也带上（`名字 · #编号`）
        title = ThemeDisplayNames.of(t),
        tags = themeTags(t),
        thumbPath = t.backgroundImage?.croppedFilePath?.takeIf { File(it).exists() },
        theme = t,
        item = null,
        extraId = t.info?.themeId ?: "",
        installed = true,
        active = activeThemeName() == t.name,
    )

    /**
     * 云主题列表的缩略图：后台预下载（最多 4 张并发，避免一次拉 108 张把网络打满）。
     * 每回来一张就刷新列表；已下载的在 [CloudTheme.thumbCache] 里，重进页面秒显。
     */
    private fun loadRemoteThumbs() {
        val snapshot = rows.mapNotNull { it.cloud }
        if (snapshot.isEmpty()) return
        lifecycleScope.launch {
            coroutineScope {
                val sem = Semaphore(4)
                for (e in snapshot) {
                    if (CloudTheme.cachedThumb(e.id) != null) continue
                    launch {
                        sem.withPermit {
                            val bmp = withContext(Dispatchers.IO) { CloudTheme.loadThumb(e) }
                            if (bmp != null) adapter.notifyDataSetChanged()
                        }
                    }
                }
            }
        }
    }

    private fun applyFilter() {
        val list = if (query.isEmpty()) rows else rows.filter { r ->
            r.title.lowercase().contains(query) ||
                r.tags.any { it.lowercase().contains(query) } ||
                r.key.lowercase().contains(query)
        }
        adapter.submit(list)
        emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        if (::headerSubtitle.isInitialized) {
            headerSubtitle.text = if (query.isEmpty()) "共 ${list.size} 套主题"
            else "找到 ${list.size} 套（搜索：$query）"
        }
    }

    /** 标签：多背景 / 多形态 / 多键帽 / 多套搭配 / 特效 / 节令 */
    private fun themeTags(t: Theme.Custom?): List<String> {
        if (t == null) return emptyList()
        val out = ArrayList<String>()
        if (t.backgrounds.size > 1) out += "多背景"
        val adv = t.advanced
        if (adv != null) {
            val shapes = adv.effects[adv.pressEffect]?.pressShape
                ?.split(' ', ',', '\t')?.filter { it.isNotBlank() }?.size ?: 0
            if (shapes > 1) out += "多形态"
            val styles = t.keycaps.keys
                .filter { it.startsWith("keycap-") && it.endsWith(".webp") }
                .map { it.removePrefix("keycap-").removeSuffix(".webp") }
                .map { it.removeSuffix("-wide").removeSuffix("-accent").removeSuffix("-space") }
                .filter { it.isNotEmpty() }.distinct()
            if (styles.size > 1) out += "多键帽"
            if (adv.variants.isNotEmpty()) out += "多套搭配"
            if (adv.pressEffect != "none") out += "按下特效"
            if (adv.longPressEffect != "none") out += "长按特效"
        }
        if (t.backgroundImage == null && adv?.backgroundAsset == null) out += "纯色"
        if (ThemeMarket.isBuiltinExact(t.name)) out += "内置"
        return out
    }

    // ── 操作 ────────────────────────────────────────────────

    private fun editTheme(t: Theme.Custom) {
        editLauncher.launch(t)
    }

    private fun applyRow(r: Row) {
        val cloudEntry = r.cloud
        if (cloudEntry != null) {
            installCloud(cloudEntry)
            return
        }
        val t = r.theme
        lifecycleScope.launch {
            val target = if (t != null) t else withContext(Dispatchers.IO) {
                r.item?.let { ThemeMarket.obtainBuiltin(it) }
            }
            if (target is Theme.Custom) {
                ThemeMarket.applyTheme(target)
                toast("已应用：${r.title}")
            } else {
                toast("主题不可用")
            }
            reload()
        }
    }

    /** 云主题：下载 .meng → 安装（撞名自动改名）→ 应用。 */
    private fun installCloud(e: CloudTheme.Entry) {
        val ctx = this
        lifecycleScope.launch {
            toast("正在下载「${e.name}」…")
            val res = withContext(Dispatchers.IO) {
                val tmp = File(ctx.cacheDir, "cloud_theme_${e.id}.meng")
                if (!CloudTheme.download(e, tmp)) return@withContext null
                val r = MengThemePack.install(tmp, ctx, apply = true)
                tmp.delete()
                r
            }
            if (res == null) {
                toast("下载失败：${e.name}")
            } else if (res.success) {
                ThemeManager.refreshThemes()
                toast("已安装并应用：${e.name}")
            } else {
                toast("安装失败：${res.error ?: ""}")
            }
            reload()
        }
    }

    private fun showDetail(r: Row) {
        val ctx = this
        val t = r.theme
        val info: ThemeInfo? = t?.info
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        // 缩略图
        val thumb = ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(140)
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val bmp = r.cloud?.let { CloudTheme.cachedThumb(it.id) }
            ?: r.thumbPath?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
        if (bmp != null) thumb.setImageBitmap(bmp)
        else thumb.setBackgroundColor(
            t?.keyboardColor?.takeIf { it != 0 } ?: t?.backgroundColor ?: 0x33888888
        )
        col.addView(thumb)

        fun line(label: String, value: String?) {
            if (value.isNullOrBlank()) return
            col.addView(TextView(ctx).apply {
                text = "$label：$value"
                textSize = 14f
                setPadding(0, dp(6), 0, 0)
            })
        }
        col.addView(TextView(ctx).apply {
            text = r.title
            textSize = 18f
            setPadding(0, dp(12), 0, 0)
        })
        line("编号", info?.themeId?.ifBlank { r.extraId })
        line("作者", info?.author)
        line("简介", info?.description)
        r.cloud?.let { ce ->
            if (ce.category.isNotBlank()) line("分类", ce.category)
            if (ce.effect.isNotBlank()) line("特效", ce.effect)
            if (ce.downloadSize > 0) line("大小", "%.1f KB".format(ce.downloadSize / 1024f))
        }
        if (r.tags.isNotEmpty()) line("标签", r.tags.joinToString(" · "))

        // 来源链接：可点开（云主题指向站内详情页）
        val url = (info?.sourceUrl?.takeIf { it.startsWith("http") } ?: r.cloud?.sourceUrl)
        if (url != null) {
            col.addView(TextView(ctx).apply {
                text = "来源：$url"
                textSize = 13f
                setTextColor(Color.parseColor("#4D6BFE"))
                setPadding(0, dp(8), 0, 0)
                setOnClickListener {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            })
        }

        // 按钮行：应用 / 编辑 / 分享导出
        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        fun btn(label: String, onClick: () -> Unit): TextView =
            TextView(ctx).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener { onClick() }
            }
        if (r.cloud != null) {
            btnRow.addView(btn("下载并安装") { installCloud(r.cloud!!) })
        } else {
            btnRow.addView(btn("应用") { applyRow(r) })
        }
        if (t != null) {
            btnRow.addView(btn("编辑") { editTheme(t) })
            btnRow.addView(btn("分享导出") { shareExport(t, r.title) })
        }
        col.addView(btnRow)

        AlertDialog.Builder(ctx)
            .setView(ScrollView(ctx).apply { addView(col) })
            .setNegativeButton(android.R.string.cancel, null)
            .show()

        // 云主题缩略图还没下到：弹窗先出色块，后台下载完再补上
        val cloudEntry = r.cloud
        if (bmp == null && cloudEntry != null) {
            lifecycleScope.launch {
                val loaded = withContext(Dispatchers.IO) { CloudTheme.loadThumb(cloudEntry) }
                if (loaded != null) thumb.setImageBitmap(loaded)
            }
        }
    }

    /** 把主题打成 `.meng` 放到 files/documents/，走系统分享面板发出去。 */
    private fun shareExport(t: Theme.Custom, shown: String) {
        val ctx = this
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                val dir = File(ctx.filesDir, "documents").apply { mkdirs() }
                val safe = shown.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").ifEmpty { "theme" }
                val f = File(dir, "meng-theme-$safe.meng")
                if (ThemeExport.writeMeng(t, f)) f else null
            }
            if (file == null || !file.exists()) {
                toast("导出失败")
                return@launch
            }
            try {
                val uri: Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
                val it = Intent(Intent.ACTION_SEND).apply {
                    type = "application/octet-stream"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TEXT, "梦输入法 · 主题包「$shown」")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = ClipData.newUri(ctx.contentResolver, "theme", uri)
                }
                startActivity(Intent.createChooser(it, "分享主题包"))
            } catch (e: Exception) {
                toast("分享失败：${e.message ?: ""}")
            }
        }
    }

    private fun confirmUninstall(t: Theme.Custom) {
        val shown = ThemeDisplayNames.of(t)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.theme_market_uninstall))
            .setMessage(getString(R.string.theme_market_uninstall_confirm, shown))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) { MengThemePack.uninstall(t.name) }
                    if (ok) toast(getString(R.string.theme_market_uninstall_ok, shown))
                    else toast(R.string.theme_market_uninstall_fail)
                    reload()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ── 列表 ────────────────────────────────────────────────

    private inner class RowsAdapter(
        private val onOpen: (Row) -> Unit,
        private val onEdit: (Row) -> Unit,
        private val onLongPress: (Row) -> Unit,
    ) : RecyclerView.Adapter<RowsAdapter.VH>() {

        private var data: List<Row> = emptyList()

        fun submit(list: List<Row>) {
            data = list
            notifyDataSetChanged()
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.theme_entry_thumb)
            val title: TextView = v.findViewById(R.id.theme_entry_title)
            val badge: TextView = v.findViewById(R.id.theme_entry_badge)
            val summary: TextView = v.findViewById(R.id.theme_entry_summary)
            val edit: TextView = v.findViewById(R.id.theme_entry_edit)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = layoutInflater.inflate(R.layout.item_theme_market_entry, parent, false)
            return VH(v)
        }

        override fun getItemCount() = data.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val r = data[position]
            holder.title.text = r.title
            holder.summary.text = if (r.tags.isEmpty()) " " else r.tags.joinToString(" · ")
            // 标记：使用中 > 已安装
            when {
                r.active -> {
                    holder.badge.visibility = View.VISIBLE
                    holder.badge.text = "使用中"
                    holder.badge.setBackgroundColor(0xFF2FB36B.toInt())
                }
                r.installed -> {
                    holder.badge.visibility = View.VISIBLE
                    holder.badge.text = "已安装"
                    holder.badge.setBackgroundColor(0xFF6B4FD8.toInt())
                }
                else -> {
                    holder.badge.visibility = View.GONE
                    holder.badge.text = ""
                }
            }
            val bmp = r.cloud?.let { CloudTheme.cachedThumb(it.id) }
                ?: r.thumbPath?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
            if (bmp != null) {
                holder.thumb.setImageBitmap(bmp)
            } else {
                holder.thumb.setImageDrawable(null)
                holder.thumb.setBackgroundColor(
                    r.theme?.keyboardColor?.takeIf { it != 0 }
                        ?: r.theme?.backgroundColor ?: 0x33888888
                )
            }
            val canEdit = r.theme != null
            holder.edit.visibility = if (canEdit) View.VISIBLE else View.GONE
            holder.edit.setOnClickListener { onEdit(r) }
            holder.itemView.setOnClickListener { onOpen(r) }
            holder.itemView.setOnLongClickListener {
                onLongPress(r)
                true
            }
        }
    }

    companion object {
        const val EXTRA_MODE = "mode"
        const val MODE_BUILTIN = "builtin"
        const val MODE_CUSTOM = "custom"
        const val MODE_CURRENT = "current"
        const val MODE_CLOUD = "cloud"

        fun open(ctx: Context, mode: String) {
            ctx.startActivity(
                Intent(ctx, ThemeStoreActivity::class.java).putExtra(EXTRA_MODE, mode)
            )
        }
    }
}