/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.plugin.MengPackage
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 联网申请的**声明层**校验。
 *
 * 这里不测网络（没网也能跑，且网络行为靠超时兜底），只钉死一条规矩：
 * **`net` 声明是插件向宿主提出的申请，没有它就没有网络。**
 *
 * 【为什么单独给这个建测试文件】我修这条时最初犯过一个错：看到「短链展开需要网络」，
 * 就在宿主里写了一行 `netEnabled || shortLink` 去推断「这个插件大概要网络」，
 * 于是 link-tools 这种没声明的插件也被放行了。那是把插件的责任揽到宿主身上——
 * 宿主替插件猜「它应该想要网络」，权限就成了一句空话。
 *
 * 所以这组用例的核心是把「宿主不猜」写下来：
 *   · 只有 `net` 才算申请；
 *   · `net.enabled:false` 等于没申请；
 *   · 其它任何能力声明（shortLink / dynamic 设置 / imageUrl 用法）都不构成申请。
 */
class NetDeclarationTest {

    private fun manifestOf(json: String): PluginManifest =
        MengPackage.parseManifest(json) ?: error("manifest 解析失败：$json")

    private fun base(extra: String = ""): String = """
        {"id":"p1","name":"测试","version":"1.0","apiVersion":1,
         "type":"script","action":"link"${if (extra.isEmpty()) "" else ",$extra"}}
    """.trimIndent()

    // ===== 什么算申请 =====

    @Test
    fun netEnabledTrueIsAnApplication() {
        val m = manifestOf(base(""""net":{"enabled":true}"""))
        assertTrue(m.netEnabled)
    }

    /** `net` 对象只写 enabled 以外的字段时，enabled 默认为 true（沿用原解析语义） */
    @Test
    fun netObjectWithoutEnabledDefaultsToTrue() {
        val m = manifestOf(base(""""net":{"timeoutMs":5000}"""))
        assertTrue(m.netEnabled)
    }

    // ===== 什么不算申请 =====

    @Test
    fun noNetFieldIsNotAnApplication() {
        assertFalse(manifestOf(base()).netEnabled)
    }

    /**
     * `net.enabled:false` 是「我暂时不需要」，不是申请。
     *
     * 这个值出现在 music-keyboard 与 todo 的 manifest 里：它们保留了 net 对象
     * （留着超时配置），但明确关掉了能力。宿主必须按「没申请」对待。
     */
    @Test
    fun netDisabledIsNotAnApplication() {
        assertFalse(manifestOf(base(""""net":{"enabled":false}""")).netEnabled)
    }

    /**
     * 这条是本轮修复的靶心：`shortLink:true` 只是「请宿主帮我发一次 HEAD」，
     * 它本身**不构成联网申请**。插件要真的能联网，必须另外写 `net`。
     *
     * 如果哪天有人又想在宿主侧用 `netEnabled || shortLink` 图省事，
     * 这条用例会立刻红掉。
     */
    @Test
    fun shortLinkAloneIsNotAnApplication() {
        val m = manifestOf(base(""""shortLink":true"""))
        assertTrue(m.shortLink)
        assertFalse("shortLink 不等于 net 声明", m.netEnabled)
    }

    @Test
    fun shortLinkWithNetIsAnApplication() {
        // link-tools v1.10 的形态：两者都要
        val m = manifestOf(base(""""net":{"enabled":true,"timeoutMs":5000},"shortLink":true"""))
        assertTrue(m.netEnabled)
        assertTrue(m.shortLink)
    }

    /**
     * 动态选项（`optionsFrom`）由宿主代拉，但设置项的**存在**同样不是申请。
     * tts-voice 的 mttsEngine/mttsVoice 就是这个形态——它 v1.10 才补上 net 声明。
     */
    @Test
    fun dynamicSettingIsNotAnApplication() {
        val m = manifestOf(
            base(
                """"settings":[{"key":"e","label":"引擎","type":"dynamic","group":"g",
                   "optionsFrom":{"url":"{u}/api","list":"engines"}}]"""
            )
        )
        assertEquals(1, m.settings.size)
        assertFalse(m.netEnabled)
    }

    /** 内置原生插件的 manifest 也不声明 net：它们不发网络请求，不需要申请。 */
    @Test
    fun nativePluginsDeclareNoNet() {
        val ids = listOf("tuck-box", "repeater", "auto-pair")
        for (id in ids) {
            val m = NativePlugins.manifestOf(id)
                ?: error("内置插件 $id 的 manifest 找不到")
            assertFalse("内置插件 $id 不该声明 net", m.netEnabled)
        }
    }
}