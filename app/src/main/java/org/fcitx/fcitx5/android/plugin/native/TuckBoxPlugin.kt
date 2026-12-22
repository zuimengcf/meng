/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.input.status.StatusAreaOrder
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginInfo
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.fcitx.fcitx5.android.plugin.PluginState
import org.fcitx.fcitx5.android.utils.appContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 收纳（原生版，新增插件）。
 *
 * ## 它是什么
 *
 * 一个**容器插件**：它自己没有业务能力，作用是把别的插件收进自己里面，
 * 对外只暴露「收纳」这一个入口。用户在「更多」面板里长按某个插件 →
 * 「收进收纳」，那个插件就从面板上消失，转而出现在本插件里。
 *
 * 换句话说，收纳不是「把格子藏起来」这个 UI 状态，而是一个**插件**：
 * 有 id（`tuck-box`）、有 manifest、能被启用/停用、在 APK 里、
 * 随应用启动自动在列。点它打开面板，面板里就是被收纳插件的入口列表。
 *
 * ## 为什么数据源复用 StatusAreaOrder
 *
 * 「哪些插件被收纳」这件事已经有一个唯一真相：`StatusAreaOrder.KEY_TUCKED`
 * （存的是 orderKey，插件条目形如 `a:plugin:<id>`）。长按菜单已经在写它，
 * 「更多」面板的可见性已经在读它。如果这个插件再自建一份存储，
 * 同一件事就有两个答案：长按收起 A，盒子不知道；盒子里放回 B，面板还藏着 B。
 *
 * 所以这里**只读**那份集合，不另存。取消收纳的唯一入口是「全部取回」
 * （面板底部）——它写回同一份集合，面板那边立刻跟着恢复。
 *
 * ## 为什么它必须在 APK 里
 *
 * 「收纳」是入口管理的基础设施，不是可选功能。用户装了个空输入法，
 * 也该能收纳——所以它不能依赖用户自己去装一个 .meng 包，
 * 而是编进 dex、随应用启动就在列表里（[NativePlugins] 的用意正在此）。
 */
class TuckBoxPlugin(
    override val manifest: PluginManifest,
    /**
     * 被收纳插件的 orderKey 集合来源。默认读 [StatusAreaOrder]；
     * 测试时可注入固定集合（那份存储要 Android Context）。
     */
    internal val tuckedKeys: () -> Set<String> = { StatusAreaOrder.tuckedKeys(appContext) },
    /**
     * 当前已装载插件列表。默认读 [PluginHost.snapshot]；
     * 同样是为单测留的注入点——这里只用到 `manifest.id` / `manifest.name` / `state`。
     */
    internal val plugins: () -> List<PluginInfo> = { PluginHost.snapshot() },
) : NativePlugin, NativePanelHook {

    override fun panelModel(query: String?, ctxJson: String?): String {
        // 被收纳的插件 id：orderKey 形如 a:plugin:<id>，只取插件条目
        val tuckedIds = tuckedKeys()
            .asSequence()
            .filter { it.startsWith(PLUGIN_KEY_PREFIX) }
            .map { it.removePrefix(PLUGIN_KEY_PREFIX) }
            .toSet()
        // 按**插件列表顺序**输出，而不是按集合迭代顺序。
        //
        // 【为什么不能直接用集合顺序】KEY_TUCKED 是 StringSet，哈希序与插入序
        // 都不保证稳定 —— 同一批插件每次打开盒子可能排成不同次序，用户会以为
        // 格子自己乱跳。插件列表（PluginHost.snapshot）本身是稳定顺序（注册序 +
        // 优先级），拿它当基准排序，盒子里的次序就与「更多」面板一致。
        // 同时也顺手过滤掉已卸载残留的 id（列出来点了也没用）。
        val entries = plugins().filter { it.manifest.id in tuckedIds }
        if (entries.isEmpty()) {
            return JSONObject()
                .put("type", "label")
                .put("text", "收纳箱是空的。\n在「更多」面板里长按任意插件图标，选「收进收纳」，它就会出现在这里。")
                .put("size", 15)
                .toString()
        }
        val cells = JSONArray()
        // 首格说明独占一整行（span=cols），不带 commit → 渲染成不可点的一行字。
        // 占满整行才不与图标格挤在一起——它是面板标题，不是一格内容。
        cells.put(
            JSONObject()
                .put("text", "已收纳 ${entries.size} 个 · " + HINT_TAP_ICON)
                .put("commit", "")
                .put("span", 3)
        )
        for (info in entries) {
            val m = info.manifest
            // 停用/熔断的也列出来：收纳是「放到盒子里」，不是「删除」，
            // 用户仍然需要看到它、并且能点进去看状态（否则会以为插件丢了）。
            val suffix = when (info.state) {
                PluginState.Enabled -> ""
                PluginState.Disabled -> "（停用）"
                PluginState.Tripped -> "（熔断）"
                PluginState.Incompatible -> "（不兼容）"
            }
            cells.put(
                JSONObject()
                    .put("text", m.name + suffix)
                    .put("commit", OPEN_PREFIX + m.id)
                    // 图标格子：渲染层按「插件自带 icon.xml → 内置 ic_baseline_* →
                    // extension 兜底」三级解析。pluginId 必传——没有它就找不到
                    // 插件自带的 icon.xml，只剩内置名；icon 缺省时 PluginIcons
                    // 自己会退回 extension，不会画出空白格。
                    .put("icon", m.icon ?: "extension")
                    .put("pluginId", m.id)
            )
        }
        // 「全部取回」独占末行，不与图标格同排——
        // 它是面板级动作，混在格子中间容易被当成一个普通插件误点。
        cells.put(
            JSONObject()
                .put("text", "全部取回")
                .put("commit", RESTORE_ALL)
                .put("span", 3)
        )
        return JSONObject()
            .put("type", "grid")
            .put("cols", 3)
            .put("cells", cells)
            .toString()
    }

    companion object {
        /** 插件条目的 orderKey 前缀（见 StatusAreaEntry.orderKey） */
        private const val PLUGIN_KEY_PREFIX = "a:plugin:"

        /**
         * 首格标题里的动作提示。
         *
         * 【为什么写成常量】这句话原本在实现和单测里各写了一遍，实现后来改成
         * 「点按图标打开」（更准确：可点的是下面的图标格，不是这行标题本身），
         * 单测那份没跟着改，于是两个测试长期红着——而红着没人管，就等于没测。
         * 提成常量后只有一处文案，单测直接引用它，改文案不会再漏。
         */
        internal const val HINT_TAP_ICON = "点按图标打开"

        /**
         * 点按通道：打开另一个插件的面板。
         *
         * 前缀取 \uE014 —— 现有通道已占用 \uE000 ~ \uE013，
         * 且各前缀首字符互不相同（这是它们「互不为前缀」的前提）。
         * 由 PluginPanelWindow 的 commit 分流处理：切到目标插件的面板窗口。
         *
         * 【为什么是 internal 而不是 private】单测要断言格子里的 commit 正是这条通道，
         * 且要和 `PluginPanelWindow.OPEN_PLUGIN_PREFIX` 是同一个值——
         * 两处各写一份字面量、写错一处就变成「点了没反应」。
         */
        internal const val OPEN_PREFIX = "\uE014OPENPLUGIN\uE014"

        /** 点按通道：把盒子里所有插件放回「更多」面板 */
        internal const val RESTORE_ALL = "\uE015UNTUCK\uE015"

        /**
         * manifest。id 用 `tuck-box`；`type` 是 code（原生实现）。
         *
         * `hooks: []` 不是省略——panel 型插件若保留默认的 PasteTransform，
         * 会被粘贴管线当成变换插件去调 onPaste，而它根本没有那个能力。
         * 声明空数组是「我只做面板」的正确写法。
         */
        private val MANIFEST_JSON = """
            {
              "id": "tuck-box",
              "name": "收纳",
              "version": "1.0",
              "apiVersion": 2,
              "type": "code",
              "action": "panel",
              "ui": "frame",
              "hooks": [],
              "icon": "folder",
              "priority": 200,
              "description": "插件收纳箱：把不常用的插件收进来，只留这一个入口。在「更多」面板里长按插件图标选「收进收纳」，插件就会出现在盒子里；点盒子里的一项即可打开那个插件，点「全部取回」把它们放回面板。行为由宿主原生代码实现。"
            }
        """.trimIndent()

        val DEF = NativePlugins.Definition(MANIFEST_JSON) { m -> TuckBoxPlugin(m) }
    }
}