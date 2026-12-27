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
     * 版本号编码（唯一权威是 MengPackage.parsePluginVersion，三段各占 3 位十进制）：
     *   "1.2"      → 1*1000^2 + 2*1000 + 0   = 1002000
     *   "1.10"     → 1*1000^2 + 10*1000 + 0  = 1010000
     *   "1.1.111"  → 1*1000^2 + 1*1000 + 111 = 1001111
     *   表里的 key 必须用这个值，不是 "1.2"→1200 这种拼接。写错一位，装了也永远
     *   命中不了，插件白白掉成「第三方」——且没有任何报错，静默失效。
     *
     * 版本号规范（与插件仓库打包脚本一致）：
     *   - x.x   = 正式版（major.minor）：需要官方认证，发布时把指纹登记进本表 →
     *             安装显示「官方」徽标。
     *   - x.x.x = 每夜版（major.minor.patch）：**不登记指纹**，直接装。
     *             新版本随发随装、无需发版 APK 更新本表；未命中指纹表 →
     *             显示「第三方」（免责语义，不代表不可信）。
     *   - 判断依据：PluginManifest.versionText 有第三段（patch）→ 每夜版，
     *             isOfficial 直接返回 false，不查表。
     *
     * 维护提醒：本表只放当前发布的版本。改插件内容 → 重打包 → 用
     * tools/meng_fingerprint.py 算值 → 连 key 带指纹一起换掉旧行。
     * 旧版本行留着没有意义：装旧包的人本来就该看到「第三方」。
     */
    private val Fingerprints: Map<String, String> = mapOf(
        // —— 16 个插件的当前发布版本（一次性统一升版后的指纹）——
        // api-console v4.9（图标 terminal）
        "api-console:4009000" to "96c1561e1e58d06e12b6005a0dd556175df901c847ac0a9016cfa4ca7849ed00",
        // art-symbols v3.3（图标 style）
        "art-symbols:3003000" to "4a2e554bfc09e19ef9847ded19bd019d7709cb33267e610a6251cac580317ffd",
        // barcode v2.4（图标 qr_code）
        "barcode:2004000" to "398e860f435d12db0d4ed67f4761466c3118f4641e7555ebbd736d5b595d9f47",
        // dreamworks v2.10（图标 auto_fix_high）：Pixiv R-18 引导（閲覧制限）+ 搜索按分级档与登录态切 mode
        "dreamworks:2010000" to "91a69cebb64f1e85d0acd8655bc56397a071be452b217b68f691a7f669295b3d",
        // juxueli v2.3（图标 gif）
        "juxueli:2003000" to "ea291612b84065ebaa6c1c6c08883e6015126a724a4b9c54ab3b251d0771f845",
        // link-tools v2.3（图标 insert_link）
        "link-tools:2003000" to "b6f037e6611ddc9148f811b0d500b3363f5a5fc5913a69156a0e3a5408d4d1a9",
        // music-keyboard v3.3（图标 piano）
        "music-keyboard:3003000" to "4c241d6c5d5e6a3e0531f62e50d618b94f2c792dff85c40f889000af0246f404",
        // smart-dict v2.5（图标 library_books）
        "smart-dict:2005000" to "98442cba62e6b1cc7f176337c166e6ca381a01bee3849ca257535e83be7260ad",
        // smart-phrases v2.4（图标 text_snippet）
        "smart-phrases:2004000" to "80bcf1af669f6047252b3b1a0c41f4ef3eed2aa95eecfd12af6d6c43817e740a",
        // stickers-tieba v2.2（图标 add_reaction）
        "stickers-tieba:2002000" to "f62e692d61361e049c172c1b4e935e3e06d789c409813d6b3e6bb1cecf2b6b97",
        // telebox v3.8
        "telebox:3008000" to "aeeae9a7fd1938dd7f2e77454bbb60678b75814d9e1ba5c7e8e58d162ef1be21",
        // text-to-file v2.5（图标 description）
        "text-to-file:2005000" to "0b1d4b3cad241eae3838ce0347089df9243d73e7368263ac4c4caabbb530e148",
        // text-tools v2.3（图标 text_format）
        "text-tools:2003000" to "ba99a5f9d87f246372bd6252d0da0b501a2457a2dabb2b2a32df2af090318ba8",
        // todo v2.5（图标 checklist）
        "todo:2005000" to "11226883cfd709db118b40e48c60fb5d92fd74dda970af68f65798e528ba492f",
        // translate v3.5（图标 translate）
        "translate:3005000" to "c6ab6810652dec3bf8e5d12cd8ac5673ae9c55cb0c5584f09be101301abc54d4",
        // wanxiang-assistant v2.3（图标 widgets）
        "wanxiang-assistant:2003000" to "e5ab0641be9cae23f588a9110b9c8c21f9c5f66cc4a48d6a7b688f9129bbf04a",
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
