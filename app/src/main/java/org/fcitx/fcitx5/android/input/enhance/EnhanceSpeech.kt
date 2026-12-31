/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import org.json.JSONObject

/**
 * 台台词本：解析主题包的 `speech`（`px_dialog.json`），并按站点版同一套规则挑句子。
 *
 * 表的结构是三层：`文件(类别) → 场景 key → 人格 → 台词数组`。
 * 例：`interaction.tap.sharp = ["手欠是吧。", …]`。
 *
 * 挑句规则（与站点 `pickNamed` 逐字对应，改了手感就变）：
 *  1) 该人格没有就用 `standard`；
 *  2) 优先挑最近没说过的那句（去重历史 12 条）；
 *  3) 全都说过就避开最近那一条。
 *
 * 【为什么去重历史不落盘】它只是「别连续重复」的即时手感，不需要跨天记住；
 * 落盘反而会让「昨天说过的话」阻止今天的挑句，让台上只剩冷门句。
 */
class EnhanceSpeech(private val table: Map<String, Map<String, Map<String, List<String>>>>) {

    private val recent = ArrayDeque<String>()

    val isEmpty: Boolean get() = table.isEmpty()

    /** 可用的类别 → 场景 key（给 agent 看有哪些能说） */
    fun keysBrief(): String =
        table.entries.joinToString("；") { (file, keys) ->
            "$file: " + keys.keys.joinToString("/")
        }

    /** 挑一句。返回 null = 该 key/人格没有台词。 */
    fun pick(file: String, key: String, persona: String = "standard"): String? {
        val choices = table[file]?.get(key) ?: return null
        val lines = (choices[persona] ?: choices["standard"]).orEmpty()
            .filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        val fresh = lines.filter { it !in recent }
        val pool = when {
            fresh.isNotEmpty() -> fresh
            recent.isNotEmpty() -> {
                val last = recent.lastOrNull()
                lines.filter { it != last }.ifEmpty { lines }
            }
            else -> lines
        }
        val sel = pool.random()
        recent.addLast(sel)
        while (recent.size > 12) recent.removeFirst()
        return sel
    }

    companion object {
        /** 解析 speech JSON。失败返回空表（= 没有台词，不是崩）。 */
        fun parse(text: String?): EnhanceSpeech {
            if (text.isNullOrBlank()) return EnhanceSpeech(emptyMap())
            val out = LinkedHashMap<String, Map<String, Map<String, List<String>>>>()
            runCatching {
                val root = JSONObject(text)
                for (file in root.keys()) {
                    val f = root.optJSONObject(file) ?: continue
                    val keys = LinkedHashMap<String, Map<String, List<String>>>()
                    for (key in f.keys()) {
                        val k = f.optJSONObject(key) ?: continue
                        val personas = LinkedHashMap<String, List<String>>()
                        for (p in k.keys()) {
                            val arr = k.optJSONArray(p) ?: continue
                            val lines = ArrayList<String>(arr.length())
                            for (i in 0 until arr.length()) {
                                val s = arr.optString(i, "")
                                if (s.isNotBlank()) lines.add(s)
                            }
                            if (lines.isNotEmpty()) personas[p] = lines
                        }
                        if (personas.isNotEmpty()) keys[key] = personas
                    }
                    if (keys.isNotEmpty()) out[file] = keys
                }
            }
            return EnhanceSpeech(out)
        }
    }
}