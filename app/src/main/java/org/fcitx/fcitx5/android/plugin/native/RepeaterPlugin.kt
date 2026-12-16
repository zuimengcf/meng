/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 复读（原生版）。
 *
 * ## 原插件
 *
 * id `repeater`，《复读》v1.3，`action=panel`，原来的 plugin.js 46 行。
 * 转写后 id / name / version / 图标 / 优先级全部照旧，manifest 只把
 * `type` 从 `"script"` 改成 `"code"` —— 这是「一眼看出是原来那个插件」的映射。
 *
 * ## 它做什么
 *
 * 输入「我爱你」→ 打开面板 → 点「×3」→ 输入框全文变成「我爱你我爱你我爱你」。
 * 走宿主的 REPLACE 通道（完整替换输入框），与词典插件同一套交互。
 *
 * ## 为什么这个插件能当模板样板
 *
 * 它把「原生面板插件」的三个要件都占了，而且都很短：
 *   ① 读输入框全文（query）决定渲染什么；
 *   ② 产出宿主通用 UI 树（grid）；
 *   ③ 用宿主的私用区前缀表达「点按之后做什么」。
 * 新插件照这个骨架写，改的只是中间那段业务。
 */
class RepeaterPlugin(
    override val manifest: PluginManifest,
) : NativePlugin, NativePanelHook {

    /**
     * 面板模型：空输入给提示，有输入给倍数格子。
     *
     * 与原 JS 的 renderPanel 逐行对应：
     *   - 倍数 2..9 是主排（cols=5 正好两行不满），10 / 20 补在后面；
     *   - 每个格子的 commit 直接是「REPLACE 前缀 + 重复后的全文」，
     *     重复在**渲染时**算好，点按只是一个字节透传 —— 这与原实现一致。
     */
    override fun panelModel(query: String?, ctxJson: String?): String {
        val text = query?.trim().orEmpty()
        if (text.isEmpty()) {
            return JSONObject()
                .put("type", "label")
                .put("text", "输入框为空：先打几个字，再打开复读面板")
                .put("size", 15)
                .toString()
        }
        val cells = JSONArray()
        // 主排 ×2..×9，大倍数 ×10/×20（弹幕式刷屏）
        for (n in listOf(2, 3, 4, 5, 6, 7, 8, 9, 10, 20)) {
            cells.put(
                JSONObject()
                    .put("text", "×$n")
                    .put("commit", REPLACE_PREFIX + text.repeat(n))
            )
        }
        return JSONObject()
            .put("type", "grid")
            .put("cols", 5)
            .put("cells", cells)
            .toString()
    }

    companion object {
        /** 完整替换输入框全文（宿主 PluginPanelWindow.REPLACE_PREFIX，转写时按值复制） */
        private const val REPLACE_PREFIX = "\uE000REPLACE\uE000"

        /**
         * manifest 原文。对照 plugin-packages/src/repeater/plugin/manifest.json：
         * 除了 `type` 从 script 改成 code，其余字段一个没动。
         */
        private val MANIFEST_JSON = """
            {
              "id": "repeater",
              "name": "复读",
              "version": "1.3",
              "apiVersion": 1,
              "type": "code",
              "action": "panel",
              "hooks": [],
              "icon": "repeat",
              "priority": 10,
              "description": "复读面板：读输入框内容，点按倍数把内容重复 N 次替换上屏（输入「我爱你」点×3 → 「我爱你我爱你我爱你」）。行为由宿主原生代码实现，不经脚本解释器。"
            }
        """.trimIndent()

        val DEF = NativePlugins.Definition(MANIFEST_JSON) { m -> RepeaterPlugin(m) }
    }
}