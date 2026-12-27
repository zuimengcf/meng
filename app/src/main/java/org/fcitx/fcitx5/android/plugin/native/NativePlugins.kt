/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.plugin.MengPackage
import org.fcitx.fcitx5.android.plugin.Plugin
import org.fcitx.fcitx5.android.plugin.PluginManifest

/**
 * 原生插件注册表：**宿主内置、随 APK 走的插件都在这张表里**。
 *
 * ## 为什么要有这张表
 *
 * 改造前，插件只有一条来源——用户自己 .meng 装进 files/plugins/ 的脚本包，
 * 由 QuickJS 执行。于是「官方自带的插件」在代码里根本没有容身之处：
 * 它要么得让用户手动装一遍，要么就得假装成外部插件塞进同一个目录。
 *
 * 这张表把官方插件变成**编译期就存在的东西**：它们是本包下的 Kotlin 类，
 * 随 APK 一起编译进 dex，进程起来就在列表里，用户不需要装、也删不掉。
 * 这正好对应「官方插件内置进 apk、自动加载」。
 *
 * ## 转正 = 一次性转写，不是运行时搬家
 *
 * 「转正」在这里只有一件事：**插件的行为从 plugin.js 改成 Kotlin 代码**。
 * 它不是把目录换个位置后继续用 QuickJS 跑——那样解释器还是同一个，
 * 代码还是没执行，等于什么都没变。
 *
 * 转写是**一次性**的：脚本被手工翻译成 Kotlin 类，此后这个插件里没有一个
 * 字符是 JS。所以本表里没有任何「翻译器」「解释器桥接」之类的东西。
 *
 * ## 简单映射：一眼看出这是原来那个插件
 *
 * 转写后的插件**沿用原插件的 id / name / version**，manifest 只有两处不同：
 *   - `type` 从 `"script"` 改成 `"code"`（宿主据此选实现路径）；
 *   - 不再需要 plugin.js（本来也不存在了）。
 *
 * 于是用户在插件列表里看到的还是《复读》v1.3、《成对输入》v1.4，
 * 设置项没变、图标没变、行为没变——只是它现在跑的是 Kotlin。
 * 想确认对应关系，看每个类顶部的 `原插件` 注释即可。
 *
 * ## 接入一个新原生插件（三步）
 *
 *   ① 写一个类，实现 [NativePlugin]（面板型再加 [NativePanelHook]，
 *      成对输入/按键发声类再加对应的 hook 接口）；
 *   ② 在同一文件里定义 `val DEF = NativePlugins.Definition(MANIFEST_JSON) { m -> 类(m) }`；
 *   ③ 在 [definitions] 里加一行。
 *
 * 宿主不认识任何具体插件 id——[org.fcitx.fcitx5.android.plugin.PluginHost]
 * 只问本表「有哪些原生插件」，然后把它们和外部插件放进同一条装载流程：
 * 同样校验 apiVersion、同样受用户开关与熔断管理、同样出现在「更多」面板。
 */
object NativePlugins {

    /**
     * 一条原生插件定义：manifest 文本 + 实例化方式。
     *
     * 【为什么 manifest 存文本而不是直接写 [PluginManifest]】它和 .meng 包里的
     * manifest.json 是**同一种东西**，因此能走同一个解析器（[MengPackage.parseManifest]）。
     * 如果这里绕过解析器直接构造 data class，两条路径迟早会分叉——
     * 比如插件加了个新字段，外部插件能读到、内置插件读不到。
     */
    class Definition(
        /** manifest.json 原文（与 .meng 包里那份格式完全一致，type 写 "code"） */
        val manifestJson: String,
        /** 用解析好的 manifest 造实例；manifest 解析失败时整条定义被跳过 */
        val create: (PluginManifest) -> Plugin,
    )

    /**
     * 全部原生插件。顺序 = 注册顺序 = 插件列表里的默认顺序。
     *
     * ⚠️ 加新插件就在这加一行，别的地方一个字都不用改。
     */
    val definitions: List<Definition> = listOf(
        TuckBoxPlugin.DEF,
        ClipImagePlugin.DEF,
        RepeaterPlugin.DEF,
        AutoPairPlugin.DEF,
        TtsVoicePlugin.DEF,
        org.fcitx.fcitx5.android.plugin.native.ai.AiAssistantDef,
    )

    /** manifest 解析结果缓存：解析一次，之后每次装载复用同一份 */
    private val parsed: Map<Definition, PluginManifest> by lazy {
        definitions.mapNotNull { d ->
            MengPackage.parseManifest(d.manifestJson)?.let { d to it }
        }.toMap()
    }

    /** 装载：实例化全部原生插件（manifest 非法的条目直接不出现，不抛异常） */
    fun discover(): List<Plugin> = definitions.mapNotNull { d ->
        val m = parsed[d] ?: return@mapNotNull null
        runCatching { d.create(m) }.getOrNull()
    }

    /** 某个 id 是否由宿主原生实现（安装流程据此拒绝外部同名包覆盖） */
    fun isNative(pluginId: String): Boolean =
        parsed.values.any { it.id == pluginId }

    /** 取某个原生插件的 manifest（无则 null），用于「已内置」提示文案 */
    fun manifestOf(pluginId: String): PluginManifest? =
        parsed.values.firstOrNull { it.id == pluginId }

    /**
     * 取某条定义解析出的 manifest（解析失败则 null）。
     *
     * 【为什么需要它】单测要逐条核对「注册表里这一条定义本身合法吗」，
     * 而 [manifestOf] 是拿 id 反查——id 都还没解析出来时无从查起。
     * 生产代码不用它（宿主只按 id 问），所以标 internal 而不是 public。
     */
    internal fun manifestOfId(def: Definition): PluginManifest? = parsed[def]
}
