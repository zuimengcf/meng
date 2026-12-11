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
        // ai-assistant v1.15（图标 smart_toy）
        "ai-assistant:1015000" to "ce99fcc30aa002a4b6898e5fb6a042c71549b34b5d5f374912f203d2d22eeaac",
        // api-console v2.2（图标 terminal）
        "api-console:2002000" to "7c61ddc9297e649947cdf2207c0fda55404ef00730de7db5f8770969ab5c4247",
        // art-symbols v2.2（图标 style）
        "art-symbols:2002000" to "aae295a3f27b82fe7e5f1697e93f724a87361f8f33f6485b2527d87748f571de",
        // auto-pair v1.4（图标 format_quote）
        "auto-pair:1004000" to "78d1a6a4dfffb8de93202503d63d28eb126755d21cffb0b06af52d70fb793327",
        // barcode v1.11（图标 qr_code）
        "barcode:1011000" to "d41533928def24c1da5bd9d58e07f23cdedae52096432f6a00da040578dcf006",
        // dreamworks v1.1（图标 auto_fix_high）
        "dreamworks:1001000" to "6d01dd16a6ec8cf93fddd9e9d4bc419303a00dc5464174e4855c3dec43503c3e",
        // juxueli v1.1（图标 gif）
        "juxueli:1001000" to "fc1db756593397b0dabeb1065ade081ebb1e93b3c362575722ac567d0d8ceada",
        // link-tools v1.8（图标 insert_link）
        "link-tools:1008000" to "c4f5ceabdcb744da2c5dbd71a14ae505450e3d9e240770bec3f2f25fbc2f14a6",
        // music-keyboard v2.3（图标 piano）
        "music-keyboard:2003000" to "ad289f5f075b32de24bc868b954600d36f768d8c64a97ad65d4496266cce1344",
        // repeater v1.3（图标 repeat）
        "repeater:1003000" to "81740041fb4288b537b617f8381cbbeeba516fd76128b4b0de28323f303fb7ad",
        // smart-dict v1.3（图标 library_books）
        "smart-dict:1003000" to "f26656acf1012532522182f3bc29b31fc75412db03c5de34104b21bd3bad8505",
        // smart-phrases v1.15（图标 text_snippet）
        "smart-phrases:1015000" to "98308c3ac60e137c510cdccd1fb026f2d0cb7d3e946e4873b0a3d3f09b3b44f8",
        // stickers-tieba v1.6（图标 add_reaction）
        "stickers-tieba:1006000" to "821d6eb480bceb95da090a6a771166fe7c012b7d0f243bc6054f46fd83a987d1",
        // text-to-file v1.10（图标 description）
        "text-to-file:1010000" to "2dbb7ab94b2bad950a8f9c3a9edd088142ebedb4e1237c4f792ed8aa5233ae26",
        // text-tools v1.3（图标 text_format）
        "text-tools:1003000" to "cafb602c4671e4efe7741b4c78c7e41f335c2293652cdb2b3a8d09ccc4f46270",
        // todo v1.2（图标 checklist）
        "todo:1002000" to "2a33858a6ae5da96da8994e738f7aa0ef52547ed3b5a11fd37492d8a1e2f1209",
        // translate v2.2（图标 translate）
        "translate:2002000" to "b0f0347644085684fd23e62a61e86d729a2ae749dd05c2c518776cd5c814bccb",
        // tts-voice v1.6（图标 record_voice_over）
        "tts-voice:1006000" to "52a6738c2d742fd0ff7026acb87e0e0266f2cd0555526c08618a8a3d4464eeb0",
        // wanxiang-assistant v1.15（图标 widgets）
        "wanxiang-assistant:1015000" to "00db2d5fd6ebab829d9fda3a81d39d862f3dc62dc52a470cafce9015ce8ba1ed",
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
