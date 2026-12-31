/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import androidx.preference.PreferenceViewHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeDisplayNames
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemeBatchImport
import org.fcitx.fcitx5.android.data.theme.CloudTheme
import org.fcitx.fcitx5.android.data.theme.ThemeMarket
import org.fcitx.fcitx5.android.data.theme.ThemeSeasonal
import org.fcitx.fcitx5.android.plugin.MengPackage
import org.fcitx.fcitx5.android.plugin.MengThemePack
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.settings.theme.CustomThemeActivity
import org.fcitx.fcitx5.android.ui.main.settings.theme.ThemeStoreActivity
import org.fcitx.fcitx5.android.ui.main.settings.theme.showThemeBatchResult
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.toast

/**
 * 梦 · 主题商店
 *
 * 与「插件」页同一套骨架（PreferenceScreen + 分类 + 条目），结构通用：
 *   1. 内置主题库：assets 打包的官方主题，缩略图+名称，点按安装/应用，
 *      已安装的自定义主题可点「编辑」进入背景编辑页（CustomThemeActivity），
 *      长按卸载；
 *   2. 安装主题包：文件选择器导入 `.meng` 主题包（MengPackage 统一分流 →
 *      MengThemePack 装完立即应用）；
 *   3. 主题仓库：浏览器打开官方仓库。
 */
class ThemeMarketFragment : PaddingPreferenceFragment() {

    private val installThemeLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) installThemePack(uri)
        }

    private val editThemeLauncher =
        registerForActivityResult(CustomThemeActivity.Contract()) { result ->
            if (result == null) return@registerForActivityResult
            when (result) {
                is CustomThemeActivity.BackgroundResult.Created -> {
                    ThemeManager.saveTheme(result.theme)
                }
                is CustomThemeActivity.BackgroundResult.Updated -> {
                    ThemeManager.saveTheme(result.theme)
                    // 用户手动编辑过：APK 升级时不再用内置资产覆盖
                    ThemeMarket.markUserModified(result.theme.name)
                }
                is CustomThemeActivity.BackgroundResult.Deleted -> {
                    ThemeManager.deleteTheme(result.name)
                }
            }
            rebuild()
        }

    /** 正在等待编辑结果的主题名（卸载/刷新时列表重建用） */
    private var editingThemeName: String? = null

    /** 上次构屏时页首「当前主题」卡片上写的主题名，用来判断回来时要不要重建 */
    private var shownActiveName: String? = null
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = createScreen()
    }
    override fun onResume() {
        super.onResume()
        // 从主题库/云主题/内置主题页（ThemeStoreActivity）里选中主题后返回，
        // 本页的「当前主题」卡片是上一次 createScreen() 生成的，不重建就是旧名。
        val cur = ThemeManager.activeTheme.name
        val shown = shownActiveName
        if (shown != null && shown != cur) rebuild()
    }

    private fun createScreen(): PreferenceScreen =
        preferenceManager.createPreferenceScreen(requireContext()).apply {
            // ① 当前正在使用的主题（只有一条：卡片 + 点开详情）
            addCategory("当前主题") {
                isIconSpaceReserved = false
                val cur = ThemeManager.activeTheme
                shownActiveName = cur.name
                val curCustom = cur as? Theme.Custom
                val entry = object : Preference(requireContext()) {
                    init {
                        layoutResource = R.layout.item_theme_market_entry
                    }
                    override fun onBindViewHolder(holder: PreferenceViewHolder) {
                        super.onBindViewHolder(holder)
                        val root = holder.itemView
                        val thumb = root.findViewById<ImageView>(R.id.theme_entry_thumb)
                        val title = root.findViewById<TextView>(R.id.theme_entry_title)
                        val summary = root.findViewById<TextView>(R.id.theme_entry_summary)
                        val edit = root.findViewById<TextView>(R.id.theme_entry_edit)
                        title.text = ThemeDisplayNames.of(cur)
                        summary.text = "正在使用 · 点按查看详情"
                        val bg = curCustom?.backgroundImage
                        val bmp = bg?.croppedFilePath?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
                        if (bmp != null) {
                            thumb.setImageBitmap(bmp)
                        } else {
                            thumb.setImageDrawable(null)
                            thumb.setBackgroundColor(cur.keyboardColor.takeIf { it != 0 } ?: cur.backgroundColor)
                        }
                        edit.visibility = View.GONE
                    }
                }
                entry.setOnPreferenceClickListener {
                    ThemeStoreActivity.open(requireContext(), ThemeStoreActivity.MODE_CURRENT)
                    true
                }
                addPreference(entry)
            }
            // ② 两个入口：内置主题 / 自定义主题（里面再展示 + 搜索）
            addCategory("主题库") {
                isIconSpaceReserved = false
                addPreference(
                    "内置主题",
                    "官方主题库，共 ${ThemeMarket.visibleCatalog().size} 套；点按进入可搜索",
                    icon = R.drawable.ic_baseline_style_24
                ) {
                    ThemeStoreActivity.open(requireContext(), ThemeStoreActivity.MODE_BUILTIN)
                }
                addPreference(
                    "自定义主题",
                    "自己导入 / 修改的主题；点按进入可搜索",
                    icon = R.drawable.ic_baseline_brush_24
                ) {
                    ThemeStoreActivity.open(requireContext(), ThemeStoreActivity.MODE_CUSTOM)
                }
                addPreference(
                    "云主题",
                    "在线主题站里的全部主题（需联网）；点按进入可搜索",
                    icon = R.drawable.ic_baseline_cloud_24
                ) {
                    ThemeStoreActivity.open(requireContext(), ThemeStoreActivity.MODE_CLOUD)
                }
            }
            addCategory(getString(R.string.theme_market_cat_more)) {
                isIconSpaceReserved = false
                addPreference(
                    getString(R.string.theme_market_install_pkg),
                    getString(R.string.theme_market_install_pkg_hint),
                    icon = R.drawable.ic_baseline_plus_24
                ) {
                    installThemeLauncher.launch("*/*")
                }
                addPreference(
                    "主题混搭",
                    "背景 / 键帽 / 图标 / 颜色 自由拆开组合",
                    icon = R.drawable.ic_baseline_palette_24
                ) {
                    startActivity(
                        Intent(requireContext(), org.fcitx.fcitx5.android.ui.main.settings.theme.ThemeMixActivity::class.java)
                    )
                }
                addPreference(
                    "试打当前主题",
                    "弹出输入框唤起键盘，打几个字直接看效果",
                    icon = R.drawable.ic_baseline_keyboard_24
                ) {
                    startActivity(
                        Intent(requireContext(), org.fcitx.fcitx5.android.ui.main.settings.theme.ThemeTryActivity::class.java)
                    )
                }
                addPreference(
                    getString(R.string.theme_market_repo),
                    getString(R.string.theme_market_repo_url),
                    icon = R.drawable.ic_baseline_language_24
                ) {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL)).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                    )
                }
            }
        }

    /**
     * 已导入的自定义主题条目：大缩略图 + 名称摘要，点按应用，编辑按钮可用，长按卸载。
     */
    private fun addCustomThemeEntry(category: PreferenceCategory, theme: Theme.Custom) {
        if (!ThemeSeasonal.isThemeVisible(theme.name)) return
        val entry = object : Preference(requireContext()) {
            init {
                layoutResource = R.layout.item_theme_market_entry
            }
            override fun onBindViewHolder(holder: PreferenceViewHolder) {
                super.onBindViewHolder(holder)
                val root = holder.itemView
                val thumb = root.findViewById<ImageView>(R.id.theme_entry_thumb)
                val title = root.findViewById<TextView>(R.id.theme_entry_title)
                val summary = root.findViewById<TextView>(R.id.theme_entry_summary)
                val edit = root.findViewById<TextView>(R.id.theme_entry_edit)
                title.text = ThemeDisplayNames.of(theme)
                summary.text = "已导入 · 自定义主题"
                val bg = theme.backgroundImage
                if (bg != null) {
                    val bmp = BitmapFactory.decodeFile(bg.croppedFilePath)
                    if (bmp != null) {
                        thumb.setImageBitmap(bmp)
                    } else {
                        thumb.setImageDrawable(null)
                        thumb.setBackgroundColor(theme.keyboardColor.takeIf { it != 0 } ?: theme.backgroundColor)
                    }
                } else {
                    thumb.setImageDrawable(null)
                    thumb.setBackgroundColor(theme.keyboardColor.takeIf { it != 0 } ?: theme.backgroundColor)
                }
                edit.visibility = View.VISIBLE
                edit.setOnClickListener { editCustomTheme(theme) }
                root.setOnLongClickListener {
                    confirmUninstallCustom(theme)
                    true
                }
            }
        }
        entry.setOnPreferenceClickListener {
            ThemeMarket.applyTheme(theme)
            requireContext().toast("已应用：${ThemeDisplayNames.of(theme)}")
            // 页首「当前主题」卡片是 rebuild() 时按 ThemeManager.activeTheme 生成的，
            // 不重建的话点完这里卡片还写着上一个主题。
            rebuild()
            true
        }
        category.addPreference(entry)
    }

    private fun editCustomTheme(theme: Theme.Custom) {
        editingThemeName = theme.name
        editThemeLauncher.launch(theme)
    }

    private fun confirmUninstallCustom(theme: Theme.Custom) {
        val shown = ThemeDisplayNames.of(theme)
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.theme_market_uninstall))
            .setMessage(getString(R.string.theme_market_uninstall_confirm, shown))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) { MengThemePack.uninstall(theme.name) }
                    if (ok) requireContext().toast(getString(R.string.theme_market_uninstall_ok, shown))
                    else requireContext().toast(R.string.theme_market_uninstall_fail)
                    rebuild()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 一个主题条目：大缩略图 + 名称摘要，点按装/用；自定义主题有「编辑」；长按卸载 */
    private fun addThemeEntry(category: PreferenceCategory, item: ThemeMarket.ThemeMarketItem) {
        // 节令主题（Muse）：只在 12-24 / 12-25 或用户解锁后出现在列表里。
        // 这里的过滤其实是防御性的——visibleCatalog() 已经滤过一遍，但「解锁后
        // 正在浏览商店」这个窗口里再重建列表时仍会带进来，所以双保险。
        if (!ThemeSeasonal.isThemeVisible(item.themeName)) return
        // 内置主题：随时可直接应用（assets 里自带），不存在「未安装」状态
        val builtin = ThemeMarket.isBuiltinTheme(item.themeName)
        val installed = builtin || ThemeManager.getTheme(item.themeName) != null
        val entry = ThemeMarketEntryPreference(
            requireContext(),
            item,
            installed,
            thumbnailPath = thumbnailPathFor(item),
            onEdit = { editTheme(item) },
            builtin = builtin,
        )
        entry.setOnPreferenceClickListener {
            applyItem(item)
            true
        }
        // 只有用户自己装的主题（非内置）才可卸载
        if (installed && !builtin) {
            entry.onLongClick = { confirmUninstall(item) }
        }
        category.addPreference(entry)
    }

    /** 缩略图文件：已安装且有背景图 → cropped 图；未安装 → 解 zip 找不到路径，返回 null 显示色块 */
    private fun thumbnailPathFor(item: ThemeMarket.ThemeMarketItem): String? {
        val theme = ThemeManager.getTheme(item.themeName) as? Theme.Custom ?: return null
        val bg = theme.backgroundImage ?: return null
        return bg.croppedFilePath.takeIf { java.io.File(it).exists() }
    }

    private fun editTheme(item: ThemeMarket.ThemeMarketItem) {
        val theme = ThemeManager.getTheme(item.themeName) as? Theme.Custom ?: return
        editingThemeName = item.themeName
        editThemeLauncher.launch(theme)
    }

    private fun installAndApply(item: ThemeMarket.ThemeMarketItem) {
        val ctx = requireContext()
        lifecycleScope.launch {
            val theme = withContext(Dispatchers.IO) {
                ThemeMarket.installFromAsset(item).getOrNull()
            }
            if (theme != null) {
                ThemeMarket.applyTheme(theme)
                ctx.toast(ctx.getString(R.string.theme_market_install_ok, theme.name))
            } else {
                ctx.toast(R.string.theme_market_install_fail)
            }
            rebuild()
        }
    }

    private fun applyItem(item: ThemeMarket.ThemeMarketItem) {
        val ctx = requireContext()
        lifecycleScope.launch {
            val theme = withContext(Dispatchers.IO) { ThemeMarket.obtainBuiltin(item) }
            if (theme != null) {
                ThemeMarket.applyTheme(theme)
                ctx.toast(ctx.getString(R.string.theme_market_apply_ok, theme.name))
                // 应用完直接弹出试打窗口（唤起输入法），不用再回桌面找输入框
                startActivity(
                    Intent(requireContext(), org.fcitx.fcitx5.android.ui.main.settings.theme.ThemeTryActivity::class.java)
                )
            } else {
                ctx.toast(R.string.theme_market_install_fail)
            }
            rebuild()
        }
    }

    private fun installThemePack(uri: Uri) {
        val ctx = requireContext()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val ins = ctx.contentResolver.openInputStream(uri)
                    if (ins == null) null else ThemeBatchImport.importFromStream(ins)
                } catch (e: Exception) {
                    ThemeBatchImport.Result(
                        listOf(ThemeBatchImport.Item("主题包", false, error = e.message ?: "导入失败"))
                    )
                }
            }
            if (result == null) {
                ctx.toast(R.string.theme_market_install_fail)
            } else {
                ThemeManager.refreshThemes()
                // 只装成一套 —— 「点一下就用上」；多套批量时不瞎猜，让用户自己点。
                ThemeBatchImport.singleImportedThemeName(result)?.let { name ->
                    ThemeManager.getTheme(name)?.let { ThemeMarket.applyTheme(it) }
                }
                ctx.showThemeBatchResult(result)
            }
            rebuild()
        }
    }

    private fun confirmUninstall(item: ThemeMarket.ThemeMarketItem) {
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.theme_market_uninstall))
            .setMessage(getString(R.string.theme_market_uninstall_confirm, item.name))
            .setPositiveButton(android.R.string.ok) { _, _ -> uninstall(item) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun uninstall(item: ThemeMarket.ThemeMarketItem) {
        val ctx = requireContext()
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { MengThemePack.uninstall(item.themeName) }
            if (ok) {
                ctx.toast(ctx.getString(R.string.theme_market_uninstall_ok, item.name))
            } else {
                ctx.toast(R.string.theme_market_uninstall_fail)
            }
            rebuild()
        }
    }

    private fun rebuild() {
        preferenceScreen = createScreen()
    }

    /**
     * 主题条目 Preference：自定义布局（120x80 缩略图 + 标题/摘要 + 编辑按钮）。
     * 继承 LongClickPreference 以保留长按卸载。
     */
    private class ThemeMarketEntryPreference(
        context: Context,
        private val item: ThemeMarket.ThemeMarketItem,
        private val installed: Boolean,
        private val thumbnailPath: String?,
        private val onEdit: () -> Unit,
        private val builtin: Boolean = false,
    ) : Preference(context) {

        /** 长按回调（仅已安装主题设置） */
        var onLongClick: (() -> Unit)? = null

        init {
            layoutResource = R.layout.item_theme_market_entry
        }

        override fun onBindViewHolder(holder: PreferenceViewHolder) {
            super.onBindViewHolder(holder)
            val root = holder.itemView
            root.setOnLongClickListener {
                onLongClick?.invoke()
                onLongClick != null
            }
            val thumb = root.findViewById<ImageView>(R.id.theme_entry_thumb)
            val title = root.findViewById<TextView>(R.id.theme_entry_title)
            val summary = root.findViewById<TextView>(R.id.theme_entry_summary)
            val edit = root.findViewById<TextView>(R.id.theme_entry_edit)

            title.text = item.name
            summary.text = context.getString(
                if (installed) R.string.theme_market_summary_installed
                else R.string.theme_market_summary_not
            )

            // 缩略图：背景图 → 裁剪图；否则主题主色色块（避免空白方块）
            val path = thumbnailPath
            val theme = ThemeManager.getTheme(item.themeName)
            if (path != null) {
                val bmp = BitmapFactory.decodeFile(path)
                if (bmp != null) {
                    thumb.setImageBitmap(bmp)
                } else {
                    thumb.setBackgroundColor(theme?.keyboardColor?.takeIf { it != 0 } ?: theme?.backgroundColor ?: 0)
                    thumb.setImageDrawable(null)
                }
            } else if (theme != null) {
                thumb.setImageDrawable(null)
                thumb.setBackgroundColor(
                    (if (theme.keyboardColor != 0) theme.keyboardColor else theme.backgroundColor)
                )
            } else {
                // 未安装且无主题对象：用中性占位色
                thumb.setImageDrawable(null)
                thumb.setBackgroundColor(0x33888888)
            }

            // 编辑按钮：仅已安装的自定义主题可编辑
            val canEdit = installed && theme is Theme.Custom
            edit.visibility = if (canEdit) View.VISIBLE else View.GONE
            if (canEdit) {
                edit.setOnClickListener { onEdit() }
            }
        }
    }

    companion object {
        /** 主题展示站（GitHub Pages，108 套主题墙 + 在线试用）。 */
        const val REPO_URL = "https://zuimengcf.github.io/meng-plugins/"
    }
}