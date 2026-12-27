/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.Context
import io.localsync.LocalSyncNode
import io.localsync.files.FolderSpec
import io.localsync.files.IgnoreRules
import org.fcitx.fcitx5.android.plugin.PluginFs
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File

/**
 * 插件数据 ↔ localsync 的桥：**按插件逐个开关**，只同步插件自己写的「用户数据」，
 * 不同步插件包内容（manifest.json / plugin.js / commands.json / rules.json…）。
 *
 * 为什么放在剪贴板同步体系里：
 * 图片剪贴板（内置插件 `clip-images`）的数据就在 `files/plugins/clip-images/`（index.json + images/），
 * 分组功能也已并入插件。宿主 `clipboard` 表只剩文字，所以这类数据必须跟剪贴板一起同步。
 *
 * 结构：每个「已开启同步的插件」= localsync 的一个文件夹集合，collection 名 `folder:plugin-<id>`。
 * root 是插件数据目录；过滤规则只放行用户数据文件，包内容一律不传。
 *
 * 安全约束：
 * - 关闭的插件 = 过滤规则 `*`（整棵目录不共享、不落地），不是删注册——localsync 没有反向注册接口。
 * - 只对 `files/plugins/<id>/` 目录已存在的插件注册，避免给没装的插件凭空造目录。
 * - `index.json` 里写的是 `images/<name>` 相对名，图片文件走同一文件夹集合的块同步，
 *   两条路径都到了才在界面出现（[ClipImageStore.list] 会跳过文件缺失的条目）。
 */
object PluginDataSync {
    private const val PREFS = "plugin_data_sync"
    private const val KEY_ENABLED = "enabled_ids"
    /** folder id 前缀（相对 localsync 的 folder id，非 collection 名） */
    private const val FOLDER_PREFIX = "plugin-"
    /** 单个插件数据同步的大小上限（图片多时可能很大） */
    private const val MAX_FILE_BYTES = 64L * 1024 * 1024

    /**
     * 只同步「用户数据」，用**黑名单**排除包内容与派生缓存（.localsyncignore 语法，最后命中的生效）。
     *
     * 【为什么不能写成「先 `*` 再 `!` 放行白名单」】`FolderCollection.walk()` 里目录一旦被忽略就
     * 整棵不递归——`images/` 是子目录，`*` 会先把它吃掉，`! 放行再走也已经走不进去，
     * 结果图片一张都同步不了。
     *
     * 排除的东西分两类：
     *   - 包内容（manifest.json / plugin.js / commands.json / rules.json / data.json / pinyin.json /
     *     icon.xml / dict_*.txt / 图片音频素材）：属于插件本体，换机时该由 .meng 包装，不该走数据同步；
     *   - 派生缓存（dict.db* / dictsync.json / code_*.png）：本机可重建，传过去只会和本机版本打架。
     *
     * 放行的是：`store.json`、`data/store.json`（脚本插件 STORE 通道）、`index.json`（图片索引）、
     * `images/` 下的图片文件以及其它插件自建的数据文件。
     */
    private val DATA_FILTERS = listOf(
        "manifest.json", "plugin.js", "commands.json", "rules.json",
        "data.json", "pinyin.json", "icon.xml", "README.txt", "README.md",
        "LICENSE", "LICENSE.txt",
        "dict*.txt", "dict.db", "dict.db-wal", "dict.db-shm", "dictsync.json",
        "data/dict.db", "data/dict.db-wal", "data/dict.db-shm", "data/dictsync.json",
        "code_*.png", "*.tgs", "*.mp3", "*.wav", "*.ogg", "*.m4a",
        // index.json 是图片插件的索引，**不能走文件同步**：文件级 LWW 会让两台设备
        // 各加一张图时互相覆盖（后来的整份盖掉前一份，先加的那张索引消失）。
        // 它由 [ClipImagePeerCollection] 按「一张图一条记录」逐条合并。
        "index.json",
        "*.sync-conflict-*", ".temp", ".lstmp-*",
        // 换 appId 后内核元数据目录由 `.localsync` 改为 `.ls-mengime`，
        // 旧目录不再内置忽略，显式排掉以免把残留的 pending 暂存传出去。
        ".localsync",
    )

    private val OFF_FILTERS = listOf("*")

    private fun prefs(context: Context = appContext) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 当前开启数据同步的插件 id 集合。 */
    fun enabledPlugins(context: Context = appContext): Set<String> =
        prefs(context).getStringSet(KEY_ENABLED, emptySet())?.toSet() ?: emptySet()

    /** 开/关某个插件的数据同步；返回最新集合。 */
    fun setEnabled(pluginId: String, enabled: Boolean, context: Context = appContext): Set<String> {
        val next = enabledPlugins(context).toMutableSet()
        if (enabled) next += pluginId else next -= pluginId
        prefs(context).edit().putStringSet(KEY_ENABLED, next).apply()
        return next
    }

    fun isEnabled(pluginId: String, context: Context = appContext): Boolean =
        pluginId in enabledPlugins(context)

    /** folder id（双方一致，不随开关变化）。 */
    fun folderId(pluginId: String): String = FOLDER_PREFIX + pluginId

    /** 对应的 localsync 集合名（`folder:<id>`）。 */
    fun collectionName(pluginId: String): String = "folder:" + folderId(pluginId)

    /** 该插件数据目录（不存在就返回 null，不 mkdirs）。 */
    private fun dataDir(pluginId: String, context: Context = appContext): File? =
        PluginFs.root(context, pluginId).takeIf { it.isDirectory }

    /**
     * 把一个插件的数据目录挂到节点上（重复调用 = 替换同名集合）。
     * 关闭的插件用 `*` 规则注册，保证「关掉之后对端改的也不会落地」。
     */
    fun attach(node: LocalSyncNode, pluginId: String, context: Context = appContext) {
        val dir = dataDir(pluginId, context) ?: return
        val filters = if (isEnabled(pluginId, context)) DATA_FILTERS else OFF_FILTERS
        runCatching {
            node.registerFolder(
                FolderSpec(
                    id = folderId(pluginId),
                    root = dir,
                    filters = filters,
                    maxFileSize = MAX_FILE_BYTES,
                )
            )
        }.onFailure {
            Timber.w(it, "plugin data sync attach failed: %s", pluginId)
        }
    }

    /**
     * 节点就绪后调用：注册全部「已开启同步」的插件；并把旧的已关闭插件的规则刷新一次。
     * 副作用：只会注册目录已存在的插件。
     */
    fun attachAll(node: LocalSyncNode, installedIds: Collection<String>, context: Context = appContext) {
        val enabled = enabledPlugins(context)
        for (id in installedIds) {
            if (id in enabled || dataDir(id, context) != null) attach(node, id, context)
        }
    }

    /** 开关切换后，把新的过滤规则推给已注册的文件夹。 */
    fun applyFilters(node: LocalSyncNode, context: Context = appContext) {
        for (id in enabledPlugins(context)) {
            val dir = dataDir(id, context) ?: continue
            runCatching {
                node.setFolderFilters(folderId(id), DATA_FILTERS, MAX_FILE_BYTES)
            }.onFailure { Timber.w(it, "plugin data sync filter update failed: %s", id) }
        }
    }

    /** 当前可选的插件里，哪些的 localsync 文件夹已经注册（诊断 / UI 用）。 */
    fun isRegistered(node: LocalSyncNode, pluginId: String): Boolean =
        node.folders().containsKey(folderId(pluginId))

    /** 便于排除打包内容：判定这个相对路径是不是包内容（备份/导出界面用）。 */
    fun isPackageEntry(relative: String): Boolean {
        val top = relative.substringBefore('/')
        return top == "manifest.json" || top == "plugin.js" || top == "commands.json" ||
            top == "rules.json" || top == "icon.xml" || top == "data.json" || top == "pinyin.json" ||
            IgnoreRules.isBuiltin(relative)
    }
}