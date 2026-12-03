/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

/**
 * 官方插件指纹表：id → 「id:版本 → 内容指纹」映射。
 *
 * 指纹由 scripts/meng_pack.py 打包时自动计算（dist/RELEASES.tsv 台账），
 * 发布版本时从台账取对应版本指纹填入本表。
 *
 * 校验语义：
 *   - 安装时重算包内容指纹，命中本表 → 标记「官方」，证明包未被修改；
 *   - 未命中（含官方 id 的其他版本、未知 id）→ 标记「第三方」，照常安装（免责：风险自负）。
 *
 * 指纹算法（与打包脚本一致）：zip 条目按名字典序，逐条 "name:sha256(content)\n"，
 * 拼接后整体 sha256。与压缩参数/时间戳无关，改任何一字节即失配。
 */
object OfficialFingerprints {
    /**
     * 指纹表：key = "id:version"（version 为 manifest 解析后的整数值，
     * 与 PluginManifest.version 一致），value = 内容指纹 hex。
     *
     * 版本号规范（与插件仓库打包脚本一致）：
     *   - x.x   = 正式版（major.minor，编码为 major*1000+minor）：需要官方认证，
     *             发布时把指纹登记进本表 → 安装显示「官方」徽标。
     *   - x.x.x = 每夜版（major.minor.patch）：**不登记指纹**，直接装。
     *             新版本随发随装、无需发版 APK 更新本表；未命中指纹表 →
     *             显示「第三方」（免责语义，不代表不可信）。
     *   - 判断依据：PluginManifest.versionText 有第三段（patch）→ 每夜版，
     *             isOfficial 直接返回 false，不查表。
     */
    private val Fingerprints: Map<String, String> = mapOf(
        // ai-assistant v1.6
        "ai-assistant:1006" to "67337039840951a197c1df0ab1ba0f0eaabab2bea47f9669fa070ffb4a4f193a",
        // art-symbols v1.7
        "art-symbols:1007" to "3d04be657037835c42ae17cdbe2c056d67ab5419edf414a2b343ee6faa0e388d",
        // auto-pair v1.3
        "auto-pair:1003" to "42d546a9c3846579c288588e41fdcac71eaafdafd4f94dbd603e28a86baf6058",
        // link-tools v1.3
        "link-tools:1003" to "7e5ceaef7d54431864bbcd00f0b2becc6d671649c11da27085a34c09bfd54ca4",
        // juxueli v1.0
        "juxueli:1000" to "6b8d22dff44c13f37799ef8b8095012c9b0d00af7be0e74210a9beacee573eb2",
        // repeater v1.1
        "repeater:1001" to "4a2f9f7d00503c011bef26b85401760718eae3c780e521681e085f333348c878",
        // smart-dict v1.2
        "smart-dict:1002" to "05d716f055d3ecc6570bd5f7dcd2befd00c2f9f269873f2bd3bdcb4a6bf81ddc",
        // smart-phrases v1.14
        "smart-phrases:1014" to "fd7093ab2d5a132ba8029b02d69f3ed8eef60b54fad0096a9d2d279851c52756",
        // stickers-tieba v1.4
        "stickers-tieba:1004" to "a50f9443c5360bbe680736e36aa85f1b2f3c3b7245007600ac10a02d5073bc9b",
        // text-to-file v1.2
        "text-to-file:1002" to "d9bd849820eb38b7282a80cc77a589a1ee28ecf1221d8f116ee76881e49b7688",
        // text-tools v1.2
        "text-tools:1002" to "69cd665a277ba77c0d1421d6ee42babb9a469857a847431dbad5248cb49f839b",
        // tts-voice v1.3
        "tts-voice:1003" to "9275b368e3ba200a8f8f5e3e8fa28c22ec9e7aecb0b821e6098f98128823357d",
        // wanxiang-assistant v1.5
        "wanxiang-assistant:1005" to "611851bc22ed7c87a471152eee89e8461f39d430b880d6aebcbbc9da71efc37e",
    )
    /** 包指纹是否命中官方表（id + 版本 + 指纹三方一致；每夜版一律不查表） */
    fun isOfficial(pluginId: String, version: Int, fingerprint: String): Boolean =
        Fingerprints["$pluginId:$version"] == fingerprint
    /** 是否为每夜版本号（versionText 形如 x.x.x，含第三段 patch） */
    private fun isNightlyVersion(versionText: String): Boolean =
        versionText.trim().split('.', '-', '+').let { segs ->
            segs.size >= 3 && segs.all { it.isNotEmpty() && it.all(Char::isDigit) }
        }
    /**
     * 安装时的官方校验入口：
     *   - 每夜版（x.x.x）→ 第三方，不查表（新版本随发随装，无需更新 APK）
     *   - 正式版（x.x）→ 查表比对指纹，命中 = 官方（包未被修改）
     */
    fun isOfficial(pluginId: String, version: Int, versionText: String, fingerprint: String): Boolean {
        if (isNightlyVersion(versionText)) return false
        return isOfficial(pluginId, version, fingerprint)
    }
    /** 插件 id 是否官方（不看版本，仅 UI 徽标参考） */
    fun isOfficialId(pluginId: String): Boolean =
        Fingerprints.keys.any { it.startsWith("$pluginId:") }
}
