/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceScreen
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.plugin.PluginInfo
import kotlin.coroutines.resume
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.data.DataManager
import org.fcitx.fcitx5.android.core.data.FileSource
import org.fcitx.fcitx5.android.core.data.PluginLoadFailed
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import androidx.activity.result.contract.ActivityResultContracts
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import org.fcitx.fcitx5.android.utils.toast
class PluginFragment : PaddingPreferenceFragment() {
    // 安装/更新插件：选择 .meng 独立安装包，或 zip 批量容器
    //
    // 【为什么还是 GetContent，不能用 OpenDocument】OpenDocument 发的是
    // ACTION_OPEN_DOCUMENT，这个 action 只有系统文档界面（DocumentsUI）会应答，
    // 第三方文件管理器（MT 管理器、Solid、Root Explorer…）一个都不会出现在选择列表里
    // ——用户说「不能从其他文件管理器选择了」就是这个。GetContent 发的是
    // ACTION_GET_CONTENT，任何注册了该 action 的应用都能应答，系统会弹出选择器。
    //
    // 【MIME 给 "*/*" 而不是某个具体类型】传 application/octet-stream 时过滤是
    // 严格匹配：.zip（application/zip）会被置灰点不动，.meng 更是没有 MIME 注册、
    // 直接看不见。给 "*/*" 就放行全部；真正的格式判定本来也不在扩展名上——
    // PluginHost.installMengOrZip 靠内容（是不是 zip 容器、里面有没有 manifest）认，
    // 选错了会在弹窗里报无效，不会误装。
    private val installPluginLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) installPlugin(uri)
    }
    private fun installPlugin(uri: Uri) {
        // 兼容 zip 批量容器与单 .meng 包：宿主按内容自动检测，无需区分 mime。
        val r = org.fcitx.fcitx5.android.plugin.PluginHost.installMengOrZip(uri)
        val ok = r.results.filter { it.success }
        val fail = r.results.filter { !it.success }
        if (r.results.isNotEmpty() && ok.isEmpty()) {
            // 全部失败：没有可列的内容，toast 一行错误即可
            val err = fail.firstOrNull()?.error
            requireContext().toast(getString(R.string.plugin_install_invalid) + (err?.let { ": $it" } ?: ""))
            return
        }
        if (ok.isNotEmpty()) loadPluginList(force = true)
        // 成功结果用清单弹窗展示（zip 批量导入时一屏看清装了什么、从什么版本升到什么版本）。
        // 弹窗比 toast 好：批量容器一装十几个包，toast 一行 80 字符根本放不下；
        // 升级场景「A→B」比单报新版本号有用——用户能确认真的升上去了。
        val ctx = requireContext()
        val pad = (resources.displayMetrics.density * 8).toInt()
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad * 2, pad, pad * 2, 0)
        }
        fun line(text: String, color: Int, bold: Boolean = false) {
            container.addView(android.widget.TextView(ctx).apply {
                this.text = text
                textSize = 14f
                setTextColor(color)
                paint.isFakeBoldText = bold
                setPadding(0, pad / 2, 0, pad / 2)
            })
        }
        val colorOk = androidx.core.content.ContextCompat.getColor(ctx, android.R.color.holo_green_dark)
        val colorBad = androidx.core.content.ContextCompat.getColor(ctx, android.R.color.holo_red_dark)
        val colorDim = (0xFF888888).toInt()
        val colorUp = androidx.core.content.ContextCompat.getColor(ctx, android.R.color.holo_blue_dark)

        // ===== 按「这次到底变了什么」分类，而不是按安装结果平铺 =====
        //
        // 【为什么必须分类】批量容器一装十几个包，绝大多数是同版本重刷——
        // 它们和「真的升上去了」在原来那种一行一条的列表里长得一模一样，
        // 用户得逐行比对版本号才知道哪个变了。真正需要确认的只有少数几条，
        // 却被淹在十几行里。所以分三段：版本有变的重点标注，同版本的压成一行。
        val successList = r.results.filter { it.success }
        fun verOf(res: org.fcitx.fcitx5.android.plugin.MengPackage.InstallResult): String =
            res.newVersionText ?: res.version?.toString() ?: "?"
        // 版本没变（含旧版本号读不出来 —— 读不出就没法断言变了，归入「其余」更诚实）
        fun unchanged(res: org.fcitx.fcitx5.android.plugin.MengPackage.InstallResult): Boolean =
            !res.firstInstall && res.oldVersionText != null && res.oldVersionText == verOf(res)
        val newOnes = successList.filter { it.firstInstall }
        val upgraded = successList.filter { !it.firstInstall && !unchanged(it) }
        val sameVer = successList.filter { unchanged(it) }
        val failed = r.results.filter { !it.success }

        fun header(text: String) {
            container.addView(android.widget.TextView(ctx).apply {
                this.text = text
                textSize = 12.5f
                setTextColor(colorDim)
                setPadding(0, pad, 0, pad / 4)
            })
        }

        // ── 第一段：版本更新的（重点）──
        // 用 ↑ 与「v旧 → v新」双写：箭头给一眼扫过的印象，完整版本号给确认依据。
        if (upgraded.isNotEmpty()) {
            header("版本更新 ${upgraded.size} 个")
            for (res in upgraded) {
                val name = res.pluginName ?: res.pluginId ?: "?"
                val tag = if (res.official) "官方" else "第三方"
                line(
                    "↑ $name  v${res.oldVersionText ?: "?"} → v${verOf(res)}  · $tag",
                    colorUp, bold = true
                )
            }
        }
        // 首次安装与「版本更新」同级重要：都是「这个插件以前不在/不一样」
        if (newOnes.isNotEmpty()) {
            header("新装 ${newOnes.size} 个")
            for (res in newOnes) {
                val name = res.pluginName ?: res.pluginId ?: "?"
                val tag = if (res.official) "官方" else "第三方"
                line("+ $name  v${verOf(res)}  · $tag", colorOk, bold = true)
            }
        }
        // ── 第二段：同版本（简单一行，不占视线）──
        if (sameVer.isNotEmpty()) {
            header("版本未变 ${sameVer.size} 个")
            for (res in sameVer) {
                val name = res.pluginName ?: res.pluginId ?: "?"
                line("· $name  v${verOf(res)}", colorDim)
            }
        }
        if (failed.isNotEmpty()) {
            header("安装失败 ${failed.size} 个")
            for (res in failed) {
                line("✕ ${res.pluginId ?: "未知包"}：${res.error ?: "安装失败"}", colorBad)
            }
        }
        // 首次安装默认停用：清单底部提醒一句，别让用户以为「装了怎么没生效」
        if (newOnes.isNotEmpty()) {
            line("新装插件默认停用，请在列表中手动开启", colorDim)
        }

        // 标题只报「变了几个」——同版本重刷不该算进标题数字，否则每次批量导入
        // 都像是升了十几个，用户很快就对这个数字失去信任。
        val changedCount = upgraded.size + newOnes.size
        val title = when {
            changedCount > 0 && sameVer.isNotEmpty() -> "导入完成：$changedCount 项有更新"
            changedCount > 0 -> "导入完成：$changedCount 项"
            sameVer.isNotEmpty() -> "导入完成：版本均未变"
            else -> "导入完成"
        }
        val scroll = android.widget.ScrollView(ctx).apply { addView(container) }
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
    private var firstRun = true

    /** 最近一次探测到的插件集；与「已 sync 的那份」不一致时列表会出现「点此重新加载」 */
    private var detected: DataManager.PluginSet? = null

    /**
     * 上一次渲染的应用级（.meng）插件签名快照，用于检测变化后重建列表。
     *
     * 早期只比 id 集合，于是「在详情页把插件打开/关掉」这种 id 不变、
     * 只有状态变的情况不会触发重建——返回列表看到的还是旧状态。
     * 现在签名里带上版本与运行状态，启停/升级/熔断也一并算作变化。
     */
    private var lastAppPluginSig: List<String>? = null

    /** 当前正在跑的装载任务：重入时先取消上一条，避免两次扫描互相覆盖列表 */
    private var loadJob: Job? = null

    /** 是否已挂「sync 完成后刷新一次」的回调：只挂一次，避免反复装载时重复挂 */
    private var syncWatcherArmed = false

    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshPreferencesWhenNeeded()
        }
    }

    /**
     * 等 fcitx 侧 [DataManager] 完成一次 sync；若引擎尚未启动，先挂回调等它。
     *
     * `synced` 只在 fcitx 的 nativeStartup（fcitx-main 线程）里被置位，所以本进程
     * 若还没拉起过引擎，这里就没得等。回调恰好对这种场景免疫：
     * `addOnNextSyncedCallback` 的注册永远发生在 sync() 末尾 `callbacks.forEach`
     * 之前——因为 fcitx.start() 之前必然先有人 connect，connect 之后我们才挂回调，
     * 时序上不存在「注册晚于消费」的窗口。
     */
    private suspend fun awaitDataSynced() {
        if (DataManager.synced) return
        suspendCancellableCoroutine<Unit> { cont ->
            DataManager.addOnNextSyncedCallback {
                if (cont.isActive) cont.resume(Unit)
            }
        }
    }

    /**
     * 【sync 追赶刷新】引擎此刻可能尚未启动/尚未完成首次 sync，插件列表按
     * 「上一次 sync 的旧数据」先画出来；等下一次 sync 完成后，再静默刷一版。
     *
     * 【为什么不反过来——先等 sync 再画】等 sync 意味着等引擎启动（可能几秒），
     * 页面会一直停在占位屏。而「先画后补」没有任何副作用：旧数据画的列表与
     * sync 完成后的差别只是少了刚安装的引擎插件条目，刷新一次就一致了。
     * 用户第一时间看到完整界面，远比「保证第一屏绝对最新」重要。
     */
    private fun armSyncWatcher() {
        if (syncWatcherArmed || DataManager.synced) return
        syncWatcherArmed = true
        lifecycleScope.launch {
            awaitDataSynced()
            // sync 完成后重扫一次；loadPluginList 内部会先取消当前任务
            loadPluginList(force = true)
        }
    }

    /**
     * 在后台装载插件列表，装完回主线程整体替换 [preferenceScreen]。
     *
     * 【为什么必须离开主线程】这条链路上有三件重活：
     *  1. `detectPlugins()`——`PackageManager.queryIntentActivities` 加逐个解析
     *     命中 APK 里的 plugin.xml；
     *  2. `PluginHost.snapshot()`——首次调用触发 `ensureInitialized()`，
     *     全量扫描 `files/plugins/`，每个插件目录都要读 manifest.json、
     *     plugin.js、规则表与数据表。
     * 这些原来全挤在 `onCreatePreferences` 的主线程里连着跑（`whenSynced`
     * 内部虽然用了 `lifecycleScope.launch`，块内代码仍在 Main），合起来就是
     * 「全新安装后第一次进插件页卡一下」。
     *
     * 【不等 sync】进页面时如果引擎还没起来，`synced` 是 false——等它等于等
     * 引擎启动，可能好几秒。不等：先按上一次 sync 的旧数据把列表画出来，
     * 另由 [armSyncWatcher] 在 sync 完成后静默刷一版。
     *
     * @param force true = 无条件重建（安装完成、点了重新加载、sync 追赶）；
     *              false = 只有检测结果变化才重建（onResume、安装广播）。
     */
    private fun loadPluginList(force: Boolean) {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val (newSynced, newDetected, appPlugins) = withContext(Dispatchers.IO) {
                // PackageManager 查询与插件目录扫描都不该占主线程
                // getSyncedPluginSet() 返回的是 DataManager 内部那两个**可变集合本身**，
                // 拿回主线程画列表时 fcitx 线程可能正在 sync() 里改它。这里拷一份带走。
                val s = DataManager.getSyncedPluginSet()
                Triple(
                    DataManager.PluginSet(s.loaded.toSet(), s.failed.toMap()),
                    DataManager.detectPlugins(),
                    org.fcitx.fcitx5.android.plugin.PluginHost.snapshot()
                )
            }
            val newSig = appPluginSig(appPlugins)
            if (!force && detected == newDetected && lastAppPluginSig == newSig) return@launch
            detected = newDetected
            lastAppPluginSig = newSig
            // 【滚动位置】整屏替换 preferenceScreen 会扔掉 RecyclerView 里所有
            // 已绑定的 ViewHolder，滚动位置随之归零。而这里的重建非常容易被触发：
            // 从插件详情页返回（改了开关 → 签名变）、装完插件、sync 追赶……
            // 用户滑到第 30 个插件、点进去看一眼再退回来，就回到顶部了。
            // 所以替换前后各做一次「记位置 / 回位置」，让内容更新与阅读位置解耦。
            val keep = captureScrollState()
            preferenceScreen = createPreferenceScreen(newSynced, appPlugins)
            restoreScrollState(keep)
            // 引擎若尚未完成本次 sync，挂上追赶刷新；已 sync 则无操作
            armSyncWatcher()
        }
    }

    /** 列表当前滚动位置：第一个可见项下标 + 它被顶掉的高度 */
    private data class ScrollAnchor(val position: Int, val offset: Int)

    /**
     * 记下当前滚动位置。
     *
     * 用 `firstVisibleItemPosition` 而不是 `computeVerticalScrollOffset`：
     * 后者是像素值，替换后条目高度可能因内容变化（比如多了「故障」副标题）
     * 而不同，同样的像素值会落到别的条目上。用「第几个 + 相对偏移」才能
     * 保证替换后看到的还是同一批插件。
     *
     * 视图还没建好（首次进页面，onCreatePreferences 阶段）时返回 null。
     */
    private fun captureScrollState(): ScrollAnchor? {
        val rv = runCatching { listView }.getOrNull() ?: return null
        val lm = rv.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
            ?: return null
        val pos = lm.findFirstVisibleItemPosition()
        // NO_POSITION / 空列表：没有可保存的位置
        if (pos == androidx.recyclerview.widget.RecyclerView.NO_POSITION) return null
        val child = lm.findViewByPosition(pos) ?: return ScrollAnchor(pos, 0)
        return ScrollAnchor(pos, child.top - rv.paddingTop)
    }

    /**
     * 回滚到 [anchor] 记下的位置。
     *
     * 必须 post 到下一个消息：`preferenceScreen = ...` 只是换了 adapter 的数据源，
     * 此刻新 adapter 还没绑任何条目，立刻 scrollToPositionWithOffset 会被随后的
     * 首次 layout 覆盖掉。post 保证在布局之后执行。
     *
     * 越界保护：新列表比旧列表短时（插件被卸载）夹到最后一个，不抛异常也不跳到顶部。
     */
    private fun restoreScrollState(anchor: ScrollAnchor?) {
        if (anchor == null) return
        val rv = runCatching { listView }.getOrNull() ?: return
        rv.post {
            val lm = rv.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
                ?: return@post
            val count = lm.itemCount
            if (count <= 0) return@post
            lm.scrollToPositionWithOffset(anchor.position.coerceAtMost(count - 1), anchor.offset)
        }
    }

    /**
     * 首帧占位屏。
     *
     * `onCreatePreferences` 返回前必须已经 set 过 preferenceScreen，否则列表区
     * 一片空白——用户分不清是在加载还是坏了。先摆一屏「正在加载」，
     * 真正的列表由 [loadPluginList] 扫完后替换。
     */
    private fun createLoadingScreen(): PreferenceScreen =
        preferenceManager.createPreferenceScreen(requireContext()).apply {
            addPreference(
                R.string.plugin_loading_title,
                getString(R.string.plugin_loading_summary),
                icon = R.drawable.ic_baseline_extension_24
            )
        }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        // 先出占位屏，再让后台去付扫描的账
        preferenceScreen = createLoadingScreen()
        loadPluginList(force = true)
    }

    /** 应用级（.meng）插件签名：id + 版本 + 运行状态 */
    private fun appPluginSig(appPlugins: List<PluginInfo>): List<String> =
        appPlugins.map { "${it.manifest.id}:${it.manifest.version}:${it.state}" }

    private fun refreshPreferencesWhenNeeded() {
        loadPluginList(force = false)
    }

    override fun onResume() {
        super.onResume()
        requireContext().registerReceiver(packageChangeReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        })
        /**
         * [onResume] got called after [onCreatePreferences] when the fragment is created and
         * shown for the first time
         */
        if (firstRun) {
            firstRun = false
            return
        }
        // try refresh plugin list when the user navigate back from other apps
        refreshPreferencesWhenNeeded()
    }

    override fun onPause() {
        super.onPause()
        requireContext().unregisterReceiver(packageChangeReceiver)
    }

    private fun createPreferenceScreen(
        syncedSet: DataManager.PluginSet,
        appPlugins: List<PluginInfo>
    ): PreferenceScreen =
        preferenceManager.createPreferenceScreen(requireContext()).apply {
            if (syncedSet != detected) {
                addPreference(R.string.plugin_needs_reload, icon = R.drawable.ic_baseline_info_24) {
                    // 先挂回调再重启引擎：反过来的话可能错过这次 sync，列表就停在旧数据上
                    DataManager.addOnNextSyncedCallback {
                        lifecycleScope.launch { loadPluginList(force = true) }
                    }
                    // DataManager.sync and and restart fcitx
                    FcitxDaemon.restartFcitx()
                }
            }
            val (loaded, failed) = syncedSet
            val hasEnginePlugins = loaded.isNotEmpty() || failed.isNotEmpty()
            if (!hasEnginePlugins && appPlugins.isEmpty()) {
                // use PreferenceCategory to show a divider below the "reload" preference
                addCategory(R.string.no_plugins) {
                    isIconSpaceReserved = false
                    @SuppressLint("PrivateResource")
                    // we can't hide PreferenceCategory's title,
                    // but we can make it looks like a normal preference
                    layoutResource = androidx.preference.R.layout.preference_material
                }
            }
            if (loaded.isNotEmpty()) {
                addCategory(R.string.plugins_loaded) {
                    isIconSpaceReserved = false
                    loaded.forEach {
                        addPreference(it.name, "${it.versionName}\n${it.description}") {
                            startPluginAboutActivity(it.packageName)
                        }
                    }
                }
            }
            if (failed.isNotEmpty()) {
                addCategory(R.string.plugins_failed) {
                    isIconSpaceReserved = false
                    failed.forEach { (packageName, reason) ->
                        val summary = when (reason) {
                            is PluginLoadFailed.DataDescriptorParseError -> {
                                getString(R.string.invalid_data_descriptor)
                            }
                            is PluginLoadFailed.MissingDataDescriptor -> {
                                getString(R.string.missing_data_descriptor)
                            }
                            PluginLoadFailed.MissingPluginDescriptor -> {
                                getString(R.string.missing_plugin_descriptor)
                            }
                            is PluginLoadFailed.PathConflict -> {
                                val owner = when (reason.existingSrc) {
                                    FileSource.Main -> getString(R.string.main_program)
                                    is FileSource.Plugin -> reason.existingSrc.descriptor.name
                                }
                                getString(R.string.path_conflict, reason.path, owner)
                            }
                            is PluginLoadFailed.PluginAPIIncompatible -> {
                                getString(R.string.incompatible_api, reason.api)
                            }
                            PluginLoadFailed.PluginDescriptorParseError -> {
                                getString(R.string.invalid_plugin_descriptor)
                            }
                        }
                        addPreference(packageName, summary) {
                            startPluginAboutActivity(packageName)
                        }
                    }
                }
            }
            // ===== 应用级插件（.meng 独立安装，不随主程序内置）=====
            // 「更多」面板排序入口（静态功能 + 插件 + 引擎状态统一排序）
            addPreference("更多面板排序", "长按拖动调整「更多」面板中功能与插件的顺序", icon = R.drawable.ic_baseline_drag_handle_24) {
                navigateWithAnim(org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute.StatusAreaOrder)
            }
            // 插件联网入口（与排序并列：进入独立页面查看开关状态与请求日志）
            addPreference("插件联网", "网络开关状态与插件请求记录", icon = R.drawable.ic_baseline_language_24) {
                navigateWithAnim(org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute.PluginNetwork)
            }
            // 插件数据管理：使用记录、整包备份/恢复、单个插件的目录浏览
            addPreference("插件数据", "使用记录、备份与恢复、浏览插件目录文件", icon = R.drawable.ic_baseline_folder_24) {
                navigateWithAnim(org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute.PluginData)
            }
            // 常驻「安装插件」入口（不只在空列表时显示）
            addPreference(getString(R.string.plugin_install_prompt), getString(R.string.plugin_install_prompt_hint), icon = R.drawable.ic_baseline_plus_24) {
                installPluginLauncher.launch("*/*")
            }
            // 插件仓库：浏览器打开 GitHub 上的官方插件源码仓库
            addPreference("插件仓库", "github.com/zuimengcf/meng-plugins", icon = R.drawable.ic_baseline_language_24) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/zuimengcf/meng-plugins")).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                })
            }
            addCategory(R.string.plugins_app) {
                isIconSpaceReserved = false
                if (appPlugins.isEmpty()) {
                    // 未安装任何插件：提示
                    addPreference(getString(R.string.plugins_app), getString(R.string.no_plugins), icon = R.drawable.ic_baseline_extension_24)
                } else {
                    // 每个插件一行：名称+版本+状态，点击进详情页
                    appPlugins.forEach { info ->
                        val m = info.manifest
                        val stateText = when (info.state) {
                            org.fcitx.fcitx5.android.plugin.PluginState.Enabled ->
                                getString(R.string.plugin_state_enabled)
                            org.fcitx.fcitx5.android.plugin.PluginState.Disabled ->
                                getString(R.string.plugin_state_disabled)
                            org.fcitx.fcitx5.android.plugin.PluginState.Tripped ->
                                getString(R.string.plugin_state_tripped)
                            org.fcitx.fcitx5.android.plugin.PluginState.Incompatible ->
                                getString(R.string.plugin_state_incompatible)
                        }
                        // 官方徽标：安装时指纹校验已通过（每夜版 x.x.x 一律显示第三方）
                        val officialTag = if (m.versionText.trim().split('.', '-', '+').let { segs -> segs.size < 3 }) {
                            if (org.fcitx.fcitx5.android.plugin.OfficialFingerprints.isOfficialId(m.id)) " · 官方" else ""
                        } else ""
                        addPreference(
                            "${m.name}$officialTag  v${m.versionText.ifEmpty { m.version.toString() }}",
                            stateText,
                            icon = m.iconDrawable(requireContext())
                        ) {
                            navigateWithAnim(org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute.PluginDetail(m.id))
                        }
                    }
                }
            }
        }
    private fun startPluginAboutActivity(pkg: String): Boolean {
        val ctx = requireContext()
        val pm = ctx.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                Intent(DataManager.PLUGIN_INTENT),
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
            )
        } else {
            pm.queryIntentActivities(Intent(DataManager.PLUGIN_INTENT), PackageManager.MATCH_ALL)
        }.firstOrNull {
            it.activityInfo.packageName == pkg
        }?.also {
            ctx.startActivity(Intent().apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                component = ComponentName(it.activityInfo.packageName, it.activityInfo.name)
            })
        } ?: run {
            // fallback to settings app info page if activity not found
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                data = Uri.fromParts("package", pkg, null)
            })
        }
        return true
    }

}
