/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

/**
 * 原生插件模板骨架。
 *
 * ## 什么是「原生插件」
 *
 * 原生插件是**行为由宿主 Kotlin 代码实现**的插件。它不加载 plugin.js、不建
 * QuickJS 运行时、不跑任何脚本——`renderPanel` / `pairRules` 这些名字背后
 * 直接就是 Kotlin 函数。
 *
 * ## 为什么还要保留 manifest
 *
 * 因为对用户而言「入口还是插件」：它仍要出现在「更多」面板、有名字有图标、
 * 有设置项、能被停用。manifest 是这套入口元数据的唯一来源，所以原生插件
 * 也必须有一份 manifest.json 文本——只是 `type` 写 `"code"`，宿主据此
 * 走 [NativePlugins] 而不是 [org.fcitx.fcitx5.android.plugin.ScriptPlugin]。
 *
 * ## 模板化：接入一个新原生插件要做的事
 *
 *   ① 在本包下写一个类，实现 [NativePlugin] 与所需 hook 接口；
 *   ② 在同一文件里写 `val DEF = NativePlugins.Definition(MANIFEST_JSON) { m -> 你的类(m) }`；
 *   ③ 在 [NativePlugins.definitions] 里加一行。
 *
 * 就这三步。宿主不认识任何具体插件 id，[org.fcitx.fcitx5.android.plugin.PluginHost]
 * 只是从注册表取「有哪些原生插件」并实例化，与外部 .meng 插件走完全相同的纳管流程。
 */
interface NativePlugin : org.fcitx.fcitx5.android.plugin.Plugin

/**
 * 原生面板型插件：`action=panel` 且由 Kotlin 直接产出 UI 模型。
 *
 * [panelModel] 的返回语义与脚本版 `renderPanel(query, ctx)` 完全一致：
 * 返回一棵 JSON UI 树（label/grid/tabs）的字符串，或 null 表示无法渲染。
 *
 * 【为什么不在 [org.fcitx.fcitx5.android.plugin.Plugin] 契约层加这个方法】
 * 契约层是给**插件作者**看的抽象（脚本作者看到的是一段 JS 函数），
 * 而「面板模型由 Kotlin 函数返回」是宿主内部实现细节。放这里，
 * 契约层保持「只有 manifest + hook 小接口」的干净形状。
 */
interface NativePanelHook {
    /**
     * @param query 输入框全文（面板打开/点按重渲染时由宿主读取，可能为空）
     * @param ctxJson 宿主透传的上下文 JSON（`{"action":{...}}`），null 表示首次渲染
     * @return UI 树 JSON；null = 面板不可用（宿主显示失败提示）
     */
    fun panelModel(query: String?, ctxJson: String?): String?
}
