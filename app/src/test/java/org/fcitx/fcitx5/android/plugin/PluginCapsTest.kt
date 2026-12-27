/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.fcitx.fcitx5.android.plugin.native.NativePanelHook
import org.fcitx.fcitx5.android.plugin.native.NativePlugins
import org.fcitx.fcitx5.android.plugin.native.NativeProbeHook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 能力分派表：同一个能力，不同实现要落到同一个出口。
 *
 * 【这组测试在守什么】[PluginCaps] 的价值全在「一处判定」，所以它一旦退化成
 * 「只有某一种实现被识别」，症状是最难发现的那种：
 *
 *   - 原生面板插件在面板里点开 → 白屏（`panelRenderer` 返回 null）
 *   - 脚本插件点「测试连通性」 → 没反应（`probeRunner` 返回 null）
 *
 * 两种情况都不抛异常、不打日志，代码看上去完全正常。所以这里对**每一种**
 * 实现都各断言一次，而不是只测「任意插件能取到某个出口」。
 */
class PluginCapsTest {

    private fun native(id: String): Plugin =
        NativePlugins.discover().first { it.manifest.id == id }

    /** 极简插件替身：只实现契约层根接口，用来验证「不支持任何能力」 */
    private class BarePlugin(override val manifest: PluginManifest) : Plugin

    private val bare = BarePlugin(
        PluginManifest(
            id = "bare",
            name = "Bare",
            version = 1,
            versionText = "1.0",
            apiVersion = 5,
            hooks = emptyList(),
            type = "script",
            action = "panel",
        )
    )

    @Test
    fun nativePanelPluginHasRenderer() {
        // tuck-box 是收纳面板：原生实现里唯一的「纯面板」型（没有 key hook）
        val p = native("tuck-box")
        assertNotNull(PluginCaps.panelRenderer(p))
    }

    @Test
    fun ttsVoicePanelPluginHasRenderer() {
        // 【历史】这条曾经断言 tts-voice 是 action=settings、永不该有 renderer。
        // 现在 TtsVoicePlugin 已经是 NativePanelHook + manifest action=panel（音色选择
        // 面板是它自己的功能，宿主配置里只留开关），所以反过来钉住：它必须有 renderer。
        // 真回归是「它又变回没有面板」= 点音色面板白屏。
        val p = native("tts-voice")
        assertNotNull(PluginCaps.panelRenderer(p))
    }

    @Test
    fun settingsOnlyPluginHasNoRenderer() {
        // 「只做设置、没有面板」的插件：拿真正的 settings 型替身验，不靠某个具体插件现状。
        // 否则每次有插件从 settings 升级成 panel，这里就假红一次。
        val only = BarePlugin(
            PluginManifest(
                id = "settings-only", name = "SettingsOnly", version = 1, versionText = "1.0",
                apiVersion = 5, hooks = emptyList(), type = "script", action = "settings",
            )
        )
        assertNull(PluginCaps.panelRenderer(only))
    }

    @Test
    fun nativePluginWithoutHooksHasNoCaps() {
        // 「取不到」必须是 null 而不是抛。调用点全靠 `?: return null` 兜底。
        val p = bare
        assertNull(PluginCaps.panelRenderer(p))
        assertNull(PluginCaps.probeRunner(p))
        assertNull(PluginCaps.dictSearcher(p))
        assertNull(PluginCaps.ttsSource(p))
        assertTrue(!PluginCaps.isHeavy(p))
    }

    @Test
    fun releaseIsSafeOnAnyImplementation() {
        // 卸载/重扫时会遍历全部插件调它。原生插件没有引擎可关，但也不能抛——
        // 抛了就等于「有一个原生插件时卸载别的插件会失败」。
        PluginCaps.release(bare)
        PluginCaps.release(native("tuck-box"))
        PluginCaps.closeDictDb(bare)
    }

    @Test
    fun everyNativePluginIsDispatchedConsistently() {
        // 【这条是全类的护栏】原生注册表里每一条都必须能被 PluginCaps 认出
        // 「它到底有什么能力」。将来加一个原生插件，忘了实现 hook 接口不会报错，
        // 这里也不会红——但至少「实现了 hook 的插件一定取得到能力」是被钉住的。
        for (p in NativePlugins.discover()) {
            val hasPanel = p is NativePanelHook
            val hasProbe = p is NativeProbeHook
            assertEquals(
                "面板能力判定与接口不一致: ${p.manifest.id}",
                hasPanel,
                PluginCaps.panelRenderer(p) != null,
            )
            assertEquals(
                "连通性能力判定与接口不一致: ${p.manifest.id}",
                hasProbe,
                PluginCaps.probeRunner(p) != null,
            )
        }
    }

    @Test
    fun rendererDelegatesToImplementation() {
        // 出口只是转发，不该在中间改写返回值或吞异常。这里用一个假实现
        // 把「传进去的参数」和「返回出来的东西」都钉住：
        //   - 返回原样：上层靠 null 决定显示失败提示，被包成空串就变成白屏
        //   - 参数原样：onNetStart 必须真的到得了脚本实现，否则等宿主转发的
        //     那段流程永远等不到回调，等待动画起不来
        var gotQuery: String? = "<未传>"
        var gotCtx: String? = "<未传>"
        val fake = object : Plugin, NativePanelHook {
            override val manifest = bare.manifest
            override fun panelModel(query: String?, ctxJson: String?): String? {
                gotQuery = query
                gotCtx = ctxJson
                return null
            }
        }
        val r = PluginCaps.panelRenderer(fake)!!
        assertNull(r.render("q", "c", null))
        assertEquals("q", gotQuery)
        assertEquals("c", gotCtx)
    }

    @Test
    fun ttsSourceReturnsPluginItself() {
        // ttsSource 不包装、直接返回实例：调用点要自己 try/catch 记账
        // （异常语义是「给调用方一句原因」，见 PluginHost.ttsUrlOf）。
        // 若这里改成 lambda 包装，异常就再也传不出来了。
        assertNull(PluginCaps.ttsSource(bare))
        // 原生插件都不声明 Tts hook，所以全表都该取不到
        for (n in NativePlugins.discover()) {
            assertNull("只有实现了接口才取得到: ${n.manifest.id}", PluginCaps.ttsSource(n))
        }
    }
}
