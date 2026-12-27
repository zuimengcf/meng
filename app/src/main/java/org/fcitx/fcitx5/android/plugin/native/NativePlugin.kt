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

/**
 * 原生连通性测试：由 Kotlin 直接实现「打哪个地址、带什么头、怎么算成功」。
 *
 * 【为什么与 [NativePanelHook] 一样不放进契约层】同因：契约层是给**插件作者**
 * 看的抽象（脚本作者写的是一段 JS 函数），而「用 Kotlin 函数做连通性测试」
 * 是宿主内部实现细节。放这里，契约层保持「只有 manifest + hook 小接口」的干净形状。
 *
 * 【与脚本版的语义差在哪】脚本版靠返回 `{type:"net",requests:[...]}` 让宿主
 * 转发请求再回喂结果（它没有网络能力）；原生插件**自己能发请求**，
 * 一次调用就是一次完整往返，不需要 net 指令循环。所以这个方法返回的是
 * **最终报告文本**，宿主原样展示，不再二次处理。
 *
 * @return 人类可读的报告；null = 这个插件不提供连通性测试
 */
interface NativeProbeHook {
    /**
     * 【为什么不是 suspend，与脚本版一致】[ScriptPlugin.probe] 也是阻塞的普通函数
     * （它内部跑完整个 net 指令循环才返回）。两侧签名相同，[PluginHost.probeOf]
     * 才能用一个 `String?` 返回类型把两个分支并列起来——否则这里就得给方法
     * 加 suspend，调用链上每一层都要跟着改，而收益只是「语义上更精确」。
     *
     * 【线程由调用方保证】`probeOf` 的所有调用点都在后台线程（连通性测试是
     * 用户点一下触发的、不在渲染主路径上）。原生实现要发 HTTP 就直接发，
     * 不要在这里再切一次线程——切了反而拿不到结果。
     */
    fun probe(): String?
}

/**
 * 原生面板插件（带进度回调）。
 *
 * ## 为什么需要它
 *
 * 面板窗口有一条「等待动画」通道：[org.fcitx.fcitx5.android.input.picker.PluginPanelWindow]
 * 的 onNetStart 回调 —— 插件一开始发网络请求就挂上带秒表的提示。
 * 脚本插件在 net 指令循环里天然有这么一刻（"我要发请求了"）；
 * 原生插件**自己发请求**，宿主看不见它什么时候开始等，于是那二十秒里面板是空白。
 *
 * 这个接口把同一件事给原生实现：调 onProgress(hint) 就等于「我开始了，文案是 hint」。
 * 不实现它的原生插件（老四个）一行不用改 —— 它们都是毫秒级本地渲染，没有等待期。
 *
 * ## 为什么带默认实现
 *
 * 它继承 [NativePanelHook]，把两参的 panelModel 委托给三参版本（onProgress=null）。
 * 这样插件类只需写三参那一个，宿主调用点也不必分辨两种形状。
 */
interface NativeProgressHook : NativePanelHook {
    /**
     * @param onProgress 宿主提供的进度回调；null = 无进度通道（调用方不关心）
     */
    fun panelModel(query: String?, ctxJson: String?, onProgress: ((String?) -> Unit)?): String?

    override fun panelModel(query: String?, ctxJson: String?): String? = panelModel(query, ctxJson, null)
}
