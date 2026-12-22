/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.app.AlertDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.plugin.PluginDataManager
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginSourceKind
import org.fcitx.fcitx5.android.plugin.PluginState
import splitties.dimensions.dp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 插件数据管理页：使用记录 / 目录浏览 / 备份与导入导出。
 *
 * ===== 为什么这三件事在一个页面 =====
 *
 * 它们服务同一个问题：「我的插件占了多少、都干了什么、能不能带走」。
 * 分散到三个页面，用户要来回跳；而且「备份」和「看目录里有什么」本来就
 * 是一件事的两面——不知道里面有什么，就没法判断备份该不该做。
 *
 * ===== 页面结构（自上而下）=====
 * 1. 导入备份：选一个 .backup.zip，先显示它的元信息，再让用户决定
 *    是「只恢复配置」还是「连插件包一起恢复」；
 * 2. 使用记录：每个用过的插件一行（调用数 / 失败 / 平均耗时 / 联网请求）；
 * 3. 各插件数据：每个插件一块，显示总大小 + 「浏览目录」「导出」两条入口。
 *
 * 目录浏览用二级页面（点进去看一层，可以返回上一层），不做递归展开——
 * 词典类插件目录里可能上万文件，一次全列会卡住。
 */
class PluginDataFragment : Fragment() {

    /** 导入备份：选 zip 后先 peek 元信息，再问用户怎么恢复 */
// GetContent（ACTION_GET_CONTENT）而不是 OpenDocument：只有它能唤起第三方文件
    // 管理器，OpenDocument 只会开系统文档界面。MIME 给 "*/*" 避免 .zip 被置灰。
    private val importLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = requireContext().applicationContext
            val tmp = File(ctx.cacheDir, "import_${System.currentTimeMillis()}.zip")
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openInputStream(uri)?.use { i ->
                        tmp.outputStream().use { o -> i.copyTo(o) }
                    } != null
                }.getOrDefault(false)
            }
            if (!ok) {
                toast("读取备份文件失败")
                return@launch
            }
            val info = withContext(Dispatchers.IO) { PluginDataManager.peek(tmp) }
            if (info == null) {
                toast("这不是本应用的插件备份文件")
                tmp.delete()
                return@launch
            }
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date(info.exportedAt))
            val parts = mutableListOf<String>()
            if (info.hasPackage) parts.add("插件包（${fmtSize(info.packageBytes)}）")
            if (info.hasSettings) parts.add("设置")
            if (info.hasStats) parts.add("使用记录")
            AlertDialog.Builder(requireContext())
                .setTitle("导入备份")
                .setMessage(
                    "插件：${info.name}（${info.pluginId}）\n" +
                        "版本：${info.version}\n" +
                        "导出于：$date\n" +
                        "内容：" + parts.joinToString("、").ifEmpty { "（空）" } + "\n\n" +
                        "选择恢复方式：\n" +
                        "· 只恢复设置 —— 把配置搬回来，本机插件包不动（推荐换机时用）\n" +
                        "· 全部恢复 —— 连插件包一起写回，会覆盖本机同名插件的内容"
                )
                .setPositiveButton("只恢复设置") { _, _ ->
                    doRestore(tmp, includePackage = false)
                }
                .setNeutralButton("全部恢复") { _, _ ->
                    doRestore(tmp, includePackage = true)
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> tmp.delete() }
                .show()
        }
    }

    private fun doRestore(tmp: File, includePackage: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = requireContext().applicationContext
            val err = withContext(Dispatchers.IO) {
                PluginDataManager.restore(ctx, tmp, restorePackage = includePackage)
            }
            tmp.delete()
            toast(err ?: "恢复完成")
            rebuild()
        }
    }

    private lateinit var body: LinearLayout

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val root = ScrollView(ctx)
        body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(24))
        }
        root.addView(body)
        // 数据统计与目录扫描都要读盘，后台做
        rebuild()
        return root
    }

    private fun rebuild() {
        viewLifecycleOwner.lifecycleScope.launch {
            val ctx = requireContext()
            val fg = themeColor(android.R.attr.textColorPrimary)
            val sub = themeColor(android.R.attr.textColorSecondary)
            val data = withContext(Dispatchers.IO) {
                val plugins = PluginHost.snapshot().map { info ->
                    Triple(info, PluginDataManager.totalSize(ctx, info.manifest.id),
                        PluginDataManager.usageOf(ctx, info.manifest.id))
                }
                // 内置数量直接从快照的来源字段数，不用再查一次转正索引
                Triple(plugins, PluginDataManager.allUsage(),
                    plugins.count { it.first.source == PluginSourceKind.Native })
            }
            body.removeAllViews()

            // ===== 1. 导入 =====
            body.addView(sectionTitle(ctx, "导入备份", fg))
            body.addView(row(ctx, "从备份文件恢复", "选择 .zip 备份，可只恢复设置或全部恢复", fg, sub) {
                importLauncher.launch("*/*")
            })

            // ===== 2. 使用记录 =====
            val (plugins, usageList, builtinCount) = data
            body.addView(sectionTitle(ctx, "使用记录", fg))
            if (usageList.isEmpty()) {
                body.addView(hintText(ctx, "还没有使用记录。插件被真正用到之后（粘贴处理、打开面板、联网请求）才会出现在这里。", sub))
            } else {
                usageList.forEach { u ->
                    val name = plugins.firstOrNull { it.first.manifest.id == u.pluginId }
                        ?.first?.manifest?.name ?: u.pluginId
                    val line = buildString {
                        append("调用 ${u.calls} 次")
                        if (u.failures > 0) append(" · 失败 ${u.failures} 次")
                        if (u.calls > 0) append(" · 平均 %.1f ms".format(u.avgMs))
                        if (u.netRequests > 0) {
                            append("\n联网 ${u.netRequests} 次")
                            if (u.netFailures > 0) append("（其中 ${u.netFailures} 次未成功）")
                        }
                        if (!u.lastError.isNullOrBlank()) append("\n最近错误：${u.lastError.take(80)}")
                    }
                    body.addView(infoBlock(ctx, name, line, fg, sub))
                }
            }

            // ===== 3. 各插件数据 =====
            body.addView(sectionTitle(ctx, "插件数据", fg))
            if (plugins.isEmpty()) {
                body.addView(hintText(ctx, "还没有安装任何插件。", sub))
            }
            if (builtinCount > 0) {
                body.addView(hintText(ctx, "内置插件 $builtinCount 个：由宿主维护，不可卸载。", sub))
            }
            plugins.sortedBy { it.first.manifest.name }.forEach { (info, size, _) ->
                val m = info.manifest
                val builtin = PluginHost.isNative(m.id)
                val stateText = when (info.state) {
                    PluginState.Enabled -> "已启用"
                    PluginState.Disabled -> "已停用"
                    PluginState.Tripped -> "已熔断"
                    PluginState.Incompatible -> "不兼容"
                }
                val title = "${m.name}   ${fmtSize(size)}"
                val summary = buildString {
                    append("v${m.versionText.ifEmpty { m.version.toString() }} · $stateText")
                    if (builtin) append(" · 内置")
                    append("\n浏览目录可看到它把数据存在哪；导出可带走包内容或只带设置")
                }
                val block = infoBlock(ctx, title, summary, fg, sub)
                val actions = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, ctx.dp(8), 0, ctx.dp(4))
                }
                actions.addView(chip(ctx, "浏览目录", fg) { openBrowser(m.id, m.name) })
                actions.addView(chip(ctx, "文件管理器", fg) { openInFileManager(m.id) })
                actions.addView(chip(ctx, "导出备份", fg) { exportDialog(m.id, m.name, builtin) })
                block.addView(actions)
                body.addView(block)
            }
        }
    }

    // ===== 导出 =====

    private fun exportDialog(pluginId: String, name: String, builtin: Boolean) {
        val choices = arrayOf(
            "全部（插件包 + 设置 + 使用记录）",
            "只导出设置与使用记录",
            "只导出插件包",
        )
        AlertDialog.Builder(requireContext())
            .setTitle("导出《$name》")
            .setItems(choices) { _, which ->
                val scope = when (which) {
                    1 -> PluginDataManager.Scope.Settings
                    2 -> PluginDataManager.Scope.Package
                    else -> PluginDataManager.Scope.All
                }
                // 目标路径：应用外部私有目录，不需要存储权限，用户也能用文件管理器找到
                val dir = requireContext().getExternalFilesDir("plugin-backup")
                    ?: File(requireContext().filesDir, "plugin-backup")
                if (!dir.isDirectory) dir.mkdirs()
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                val dest = File(dir, "${pluginId}_${scope.name.lowercase()}_$stamp.zip")
                viewLifecycleOwner.lifecycleScope.launch {
                    val ctx = requireContext().applicationContext
                    val err = withContext(Dispatchers.IO) {
                        PluginDataManager.export(ctx, pluginId, dest, scope)
                    }
                    if (err == null) {
                        val kb = dest.length() / 1024
                        AlertDialog.Builder(requireContext())
                            .setTitle("导出完成")
                            .setMessage(
                                "已保存到：\n${dest.absolutePath}\n\n大小：${kb} KB\n\n" +
                                    (if (builtin) "这是内置插件；导出的包内容可以直接当插件包再用。\n" else "")
                            )
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    } else {
                        toast(err)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ===== 目录浏览（二级页面）=====

    /**
     * 用系统文件管理器打开该插件的目录。
     *
     * 【为什么单独给这条入口】「浏览目录」是本页自带的只读浏览（能看层级、能删数据，
     * 但不能拷进拷出）。真要往里放素材、把日志拖出来，还是得靠文件管理器。
     * 而插件目录在应用私有区，普通文件管理器从 `Android/data` 进不去——
     * 唯一的路是走我们自己的 DocumentsProvider，所以这里直接把那个 URI 抛出去。
     */
    private fun openInFileManager(pluginId: String) {
        val ctx = requireContext()
        runCatching {
            ctx.startActivity(org.fcitx.fcitx5.android.utils.buildPluginDirIntent(pluginId))
        }.onFailure {
            toast("没有可用的文件管理器")
        }
    }

    private fun openBrowser(pluginId: String, name: String) {
        val ctx = requireContext()
        val fg = themeColor(android.R.attr.textColorPrimary)
        val sub = themeColor(android.R.attr.textColorSecondary)
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(16))
        }
        val scroll = ScrollView(ctx).apply { addView(container) }
        // 当前路径（插件目录内的相对路径），空 = 根
        var cur = ""
        lateinit var dialog: AlertDialog

        fun render() {
            container.removeAllViews()
            val pathText = if (cur.isEmpty()) "/" else "/$cur"
            container.addView(hintText(ctx, "位置：$pluginId$pathText", sub))
            if (cur.isNotEmpty()) {
                container.addView(row(ctx, "↑ 返回上一层", "", fg, sub) {
                    cur = cur.substringBeforeLast('/', "")
                    render()
                })
            }
            val items = PluginDataManager.list(ctx, pluginId, cur)
            if (items.isEmpty()) {
                container.addView(hintText(ctx, "（空目录）", sub))
                return
            }
            val df = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
            items.forEach { e ->
                val label = (if (e.dir) "📁 " else "📄 ") + e.name
                val detail = buildString {
                    append(fmtSize(e.size))
                    if (e.modified > 0) append(" · ${df.format(Date(e.modified))}")
                }
                val line = TextView(ctx).apply {
                    text = "$label\n$detail"
                    textSize = 14f
                    setTextColor(fg)
                    setPadding(0, ctx.dp(10), 0, ctx.dp(10))
                    setOnClickListener {
                        if (e.dir) {
                            cur = if (cur.isEmpty()) e.name else "$cur/${e.name}"
                            render()
                        } else {
                            // 文件不打开（插件数据多半是二进制/内部格式），只给删除
                            confirmDelete(pluginId, cur, e.name) { render() }
                        }
                    }
                    setOnLongClickListener {
                        confirmDelete(pluginId, cur, e.name) { render() }
                        true
                    }
                }
                container.addView(line)
            }
            container.addView(hintText(ctx, "点目录进入 · 长按文件删除（包内容不可删）", sub))
        }

        render()
        dialog = AlertDialog.Builder(ctx)
            .setTitle("《$name》数据目录")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .create()
        dialog.show()
    }

    private fun confirmDelete(pluginId: String, dir: String, name: String, onDone: () -> Unit) {
        val rel = if (dir.isEmpty()) name else "$dir/$name"
        AlertDialog.Builder(requireContext())
            .setTitle("删除 $name")
            .setMessage("这会删除插件目录里的这一项，无法撤销。\n\n$rel")
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val ok = PluginDataManager.delete(requireContext(), pluginId, rel)
                toast(if (ok) "已删除" else "删除失败（插件包内容不可删）")
                onDone()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ===== 小工具 =====

    private fun themeColor(attr: Int): Int {
        val a = requireContext().obtainStyledAttributes(intArrayOf(attr))
        val c = a.getColor(0, 0xFF333333.toInt())
        a.recycle()
        return c
    }

    private fun sectionTitle(ctx: android.content.Context, text: String, color: Int) =
        TextView(ctx).apply {
            this.text = text
            textSize = 13f
            setTextColor(color)
            alpha = 0.7f
            setPadding(0, ctx.dp(20), 0, ctx.dp(8))
        }

    private fun hintText(ctx: android.content.Context, text: String, color: Int) =
        TextView(ctx).apply {
            this.text = text
            textSize = 13f
            setTextColor(color)
            alpha = 0.75f
            setPadding(0, ctx.dp(6), 0, ctx.dp(6))
        }

    private fun row(
        ctx: android.content.Context,
        title: String,
        summary: String,
        fg: Int,
        sub: Int,
        onClick: () -> Unit
    ) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, ctx.dp(12), 0, ctx.dp(12))
        addView(TextView(ctx).apply {
            text = title
            textSize = 16f
            setTextColor(fg)
        })
        if (summary.isNotEmpty()) {
            addView(TextView(ctx).apply {
                text = summary
                textSize = 13f
                setTextColor(sub)
                setPadding(0, ctx.dp(4), 0, 0)
            })
        }
        setOnClickListener { onClick() }
    }

    private fun infoBlock(
        ctx: android.content.Context,
        title: String,
        summary: String,
        fg: Int,
        sub: Int,
    ) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, ctx.dp(10), 0, ctx.dp(10))
        addView(TextView(ctx).apply {
            text = title
            textSize = 15f
            setTextColor(fg)
        })
        addView(TextView(ctx).apply {
            text = summary
            textSize = 13f
            setTextColor(sub)
            setPadding(0, ctx.dp(4), 0, 0)
        })
    }

    private fun chip(ctx: android.content.Context, text: String, color: Int, onClick: () -> Unit) =
        TextView(ctx).apply {
            this.text = text
            textSize = 13f
            setTextColor(color)
            setPadding(ctx.dp(14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
            setOnClickListener { onClick() }
        }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun toast(msg: String) {
        if (!isAdded) return
        android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
    }
}