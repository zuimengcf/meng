/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 原生插件注册表测试。
 *
 * 这张表是「转正」的地基：只要 [NativePlugins.definitions] 里有一条写错，
 * 那个插件在用户设备上就**根本不出现**——没有报错、没有提示，插件列表里
 * 少一行。所以这里把每条定义都过一遍，把「静默消失」变成编译期/测试期的红。
 *
 * 只测纯逻辑（manifest 解析、id 唯一性、实例化），不碰 PluginHost 与 Context。
 */
class NativePluginsTest {

    // ===== manifest 必须真的解析得出来 =====

    /**
     * 每条定义都能被解析成 manifest。
     *
     * 【为什么这条最重要】`discover()` 用的是 `mapNotNull` —— 解析失败的定义
     * 会被安静地跳过。如果没人断言，一个笔误（少个逗号、version 写成 "1.x"）
     * 只会表现为「装了新 APK，某个插件没了」，极难定位。
     */
    @Test
    fun everyDefinitionHasParsableManifest() {
        for (def in NativePlugins.definitions) {
            val manifest = org.fcitx.fcitx5.android.plugin.MengPackage
                .parseManifest(def.manifestJson)
            assertNotNull("manifest 解析失败：${def.manifestJson.take(80)}", manifest)
        }
    }

    // ===== 转正统一点：type 必须是 code =====

    /**
     * 所有原生插件的 `type` 都是 `code`。
     *
     * 宿主靠这个字段选实现路径：`code` → 交给 [NativePlugins]，
     * `script` → 交给 QuickJS。如果某条定义漏改（还写着 script），
     * 宿主会去磁盘上找 plugin.js —— 找不到，插件变成空壳。
     */
    @Test
    fun allNativePluginsDeclareTypeCode() {
        for (def in NativePlugins.definitions) {
            val manifest = NativePlugins.manifestOfId(def) ?: continue
            assertEquals(
                "原生插件 ${manifest.id} 的 type 应为 code",
                "code",
                manifest.type,
            )
        }
    }

    // ===== id 不能撞 =====

    /**
     * id 全局唯一。
     *
     * 撞 id 的后果不是「后者覆盖前者」，而是 `registerSource` 里
     * 「id 已存在即跳过」——第二条定义被静默丢弃。写测试比调试半小时便宜。
     */
    @Test
    fun idsAreUnique() {
        val ids = NativePlugins.definitions.mapNotNull { NativePlugins.manifestOfId(it)?.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    // ===== 装载 =====

    /** 每个可解析的定义都真的能造出实例（构造器里崩了也要发现） */
    @Test
    fun discoverInstantiatesEveryDefinition() {
        val plugins = NativePlugins.discover()
        assertEquals(NativePlugins.definitions.size, plugins.size)
        // 实例的 manifest 与注册表里的解析结果同源
        for (p in plugins) {
            assertEquals(p.manifest.id, NativePlugins.manifestOfId(
                NativePlugins.definitions.first { d ->
                    NativePlugins.manifestOfId(d)?.id == p.manifest.id
                }
            )?.id)
        }
    }

    /** 已转正的三个插件都认得出来（这条同时锁住「一眼看出是原插件」的映射） */
    @Test
    fun knownPluginsAreRegistered() {
        assertTrue(NativePlugins.isNative("tuck-box"))
        assertTrue(NativePlugins.isNative("repeater"))
        assertTrue(NativePlugins.isNative("auto-pair"))
        assertFalse(NativePlugins.isNative("no-such-plugin"))
    }

    /**
     * 转写保留原 id / name / version —— 「简单映射」的核心承诺。
     *
     * 用户升级后看到《复读》还是 v1.3、《成对输入》还是 v1.4，
     * 设置项键名不变，所以之前调过的配置原样生效。
     */
    @Test
    fun transcriptionKeepsOriginalIdentity() {
        val repeater = NativePlugins.manifestOf("repeater")
        assertNotNull(repeater)
        assertEquals("复读", repeater!!.name)
        assertEquals("1.3", repeater.versionText)

        val autoPair = NativePlugins.manifestOf("auto-pair")
        assertNotNull(autoPair)
        assertEquals("成对输入", autoPair!!.name)
        assertEquals("1.4", autoPair.versionText)
    }

    // ===== 面板型插件不能挂 PasteTransform =====

    /**
     * 面板型原生插件必须显式声明 `hooks:[]`。
     *
     * manifest 里省略 hooks 时解析器会默认成 `[PasteTransform]`（向后兼容），
     * 于是粘贴管线会把它当变换插件调用 onPaste —— 它没有那个能力，
     * 结果是每次粘贴都记一次失败，攒够三次熔断，插件自己把自己关掉。
     */
    @Test
    fun panelPluginsDeclareNoPasteHook() {
        for (id in listOf("tuck-box", "repeater")) {
            val m: PluginManifest = NativePlugins.manifestOf(id)!!
            assertEquals("$id 的 action", "panel", m.action)
            assertTrue("$id 不应声明任何 hook", m.hooks.isEmpty())
        }
        // 成对输入是按键层插件，必须声明 KeyCommit
        val autoPair = NativePlugins.manifestOf("auto-pair")!!
        assertEquals(1, autoPair.hooks.size)
    }
}
