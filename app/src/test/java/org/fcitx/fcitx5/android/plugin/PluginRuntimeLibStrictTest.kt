/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 注入到插件源码前/后的两段宿主 JS，必须能在 **strict mode** 下通过求值。
 *
 * ===== 这组测试在守什么 =====
 *
 * `tools/meng-qjs` 的 `nativeLoad` 用的是
 *
 *     JS_EVAL(e->ctx, src, len, fname, JS_EVAL_TYPE_GLOBAL | JS_EVAL_FLAG_STRICT)
 *
 * 也就是说**整个插件脚本（含宿主拼进去的库与 wrap 段）都在 strict mode 下求值**。
 * 而 strict mode 有一条极易踩的规则：给**未声明**的变量赋值直接抛 ReferenceError
 * （非 strict 下它会悄悄建一个全局变量，一切看起来都正常）。
 *
 * 踩中的代价极大：两段代码都在每个插件的源码前面/后面，任何一处抛错，
 * **所有插件的 load 一起失败**。症状是每个面板都只显示「面板渲染失败」，
 * 而插件自己一行代码都没错——排查时几乎所有人都会先去怀疑插件。
 *
 * 所以这里用纯文本断言把规则钉死：宿主往插件作用域里写的每个全局变量，
 * 赋值之前必须先有 `var` 声明。
 *
 * 【为什么不在这里真跑一遍 QuickJS】单元测试跑在 JVM 上，拿不到 native 引擎。
 * 真正的端到端验证在 `plugin-packages/tools/check/strict_load.py`（用 Node 的
 * vm 加 `"use strict"` 前缀模拟同一语义，覆盖 18 个真实插件）。
 * 本测试守的是「宿主编出来的那段字符串」，两者互补。
 */
class PluginRuntimeLibStrictTest {

    /** 库源码里出现的所有「赋值给全局」的语句 */
    private val lib = PluginRuntimeLib.SOURCE

    @Test
    fun `library declares meng before assigning it`() {
        // 库的最后一段做幂等挂载：meng = __meng_global__
        assertTrue(
            "库源码应包含 meng 的挂载逻辑（若已重写，请同步更新本测试）",
            lib.contains("meng = __meng_global__")
        )
        // 赋值之前必须已经声明。declIndex < assignIndex 才是正确顺序：
        // 反过来（先赋值、后 var）在 strict mode 下同样会抛。
        val declIndex = lib.indexOf("var meng;")
        val assignIndex = lib.indexOf("meng = __meng_global__")
        assertTrue("库源码缺少 `var meng;` 声明：strict mode 下会抛 ReferenceError", declIndex >= 0)
        assertTrue("`var meng;` 必须出现在赋值之前", declIndex < assignIndex)
    }

    @Test
    fun `library is not evaluated under sloppy mode assumptions`() {
        // 反向护栏：确认库没有偷偷依赖「未声明变量自动变全局」这种 sloppy 特性。
        // __meng_global__ 是库里第一个赋值目标，它本身必须带 var。
        val globalAssign = lib.indexOf("var __meng_global__ =")
        assertTrue("__meng_global__ 必须用 var 声明后赋值", globalAssign >= 0)
        // 探测/分发函数必须具名声明（引擎 call 只按名字取全局函数）
        assertTrue("缺少 __meng_probe__ 具名函数", lib.contains("function __meng_probe__()"))
        assertTrue("缺少 __meng_dispatch__ 具名函数", lib.contains("function __meng_dispatch__(firstArg, ctxJson)"))
    }

    @Test
    fun `probe returns string not boolean`() {
        // 引擎收结果时要求 JS_IsString，返回布尔会让 call 抛 BAD_RESULT。
        // 这条与 strict mode 无关，但同样是「写错了就所有插件一起坏」的约定，
        // 放在同一个测试类里，改这段代码的人能一次看到。
        val probeBody = lib.substringAfter("function __meng_probe__()").substringBefore("}")
        assertTrue(
            "探测函数必须返回字符串 '1'/'0'，不能返回布尔：$probeBody",
            probeBody.contains("'1'") && probeBody.contains("'0'")
        )
    }

    @Test
    fun `library exposes the four namespaces plugins rely on`() {
        // 库对象是插件唯一能用的宿主能力入口。少一个命名空间，
        // 用到它的插件会在调用那一刻抛 TypeError（不是 load 期，更难定位）。
        listOf("text:", "ui:", "net:", "util:").forEach { ns ->
            assertTrue("库对象缺少命名空间 $ns", lib.contains(ns))
        }
        // brief 属于 meng.text，不在顶层——曾经写错成 meng.brief 导致面板整棵返回失败。
        assertTrue("brief 必须挂在 meng.text 下", lib.contains("brief: brief"))
        // 顶层导出表里不应再出现 brief：一旦有人把它提到顶层，插件就会写出
        // meng.brief(...)，而它在 text 命名空间里，于是调用当场抛 TypeError。
        val topLevelExports = lib.substringAfter("return {").substringBefore("};")
        assertTrue(
            "顶层不应导出 brief（它属于 meng.text）：$topLevelExports",
            !topLevelExports.contains("brief")
        )
    }
}
