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
        // ai-assistant v2.0（图标 smart_toy）
        "ai-assistant:2000000" to "fb582b601f393320c15a1f5020dee74844040900997f98dcb1d34be2ca444365",
        // api-console v4.0（图标 terminal）
        "api-console:4000000" to "eaf15a5e083f72e1d9fa9747a7b9f5213abd4c8e3dae8d70776bc29b080a09d7",
        // art-symbols v3.0（图标 style）
        "art-symbols:3000000" to "1ed098361234a989615690672543df98cf63d8245a01bf9efc0b07bc74f7edba",
        // barcode v2.0（图标 qr_code）
        "barcode:2000000" to "dfd715ee3f3250ce67da4d46aaad9cef6a284706d2cf0b9cc221f363b2b8c3cc",
        // dreamworks v2.0（图标 auto_fix_high）
        "dreamworks:2000000" to "756bfee20a4ca4a13e66183d66220bee35a77766080163c790905fb85684f64e",
        // dreamworks v2.8.7：剪贴板自动解析 + 72h 解析历史 + 严格纯链接
        "dreamworks:2008007" to "2c0fb06abfc0acecb404133872d25e6f9ad249847846e5b1feba71e26dd77feb",
        // dreamworks v2.8.8：X 卡片多图「完整显示」按图比例撑高图片区
        "dreamworks:2008008" to "cde0ace891655bf9b20f1a2b194e074398d9555e716837a14cebd176d3551ad3",
        // dreamworks v2.8.9：多图/竖图高度预算防 OOM + 假名检测送翻 + 手动解析入历史并按 72h 缓存复用
        "dreamworks:2008009" to "3ede55d721d4ff646cc4289db45bac94c75785e4180204ed9750529ecd7c1479",
        // dreamworks v2.8.10：多图还原 mosaic 合成图背后的 4 张原图 + 小型大写字母折回后送翻 + 设置项立刻生效
        "dreamworks:2008010" to "1c7a17cf4cf7839cb66c9e2894b1a4f9870cf7437df600e4837446e25a2dd952",
        // juxueli v2.0（图标 gif）
        "juxueli:2000000" to "c31c6f1ff75af8ff57418b25dea99d6958e01ca1c9f82e996b9d03bb12b2e5ef",
        // link-tools v2.0（图标 insert_link）
        "link-tools:2000000" to "adcfdc223c9382dc32373f7a458a6c3edade166314a2a63c12b8390f181175cd",
        // music-keyboard v3.0（图标 piano）
        "music-keyboard:3000000" to "764c30f73b6d1d8bbd70b36426f5a5f711ea8deeb7680ced541fd775b2948858",
        // smart-dict v2.0（图标 library_books）
        "smart-dict:2000000" to "fa8cdd8b4f5e66a81856e0e5569fa48dabf99c15417e617d3f3e36c94e2e2ea1",
        // smart-phrases v2.0（图标 text_snippet）
        "smart-phrases:2000000" to "01a921d89dacaa739c970a800488d3de8f0de4be5c11977b8100b1e3d3e5984d",
        // stickers-tieba v2.0（图标 add_reaction）
        "stickers-tieba:2000000" to "8f8d488b004ffee4bec661b1f36db2072c7f6194943a3293dcd259949db0da16",
        // telebox v3.0
        "telebox:3000000" to "c822dfc534549f605572f4d57ecd3fffe6da30eae068d7c5d890b22c15b57f5c",
        // text-to-file v2.0（图标 description）
        "text-to-file:2000000" to "505c21be2b722a918be5975565bc431f2f75b870c40cb7d8573090b47a892904",
        // text-tools v2.0（图标 text_format）
        "text-tools:2000000" to "51cf11d4b7fa4738d5565414e00bae7cefc726b143577fe571b39819b22c6ce2",
        // todo v2.0（图标 checklist）
        "todo:2000000" to "a69a239143fb294f5c7e8d47b99253e267c21f3894932ef09bed8e4a581b360a",
        // translate v3.0（图标 translate）
        "translate:3000000" to "3d0ca91ad0d064f9e4298b90cb8de4a94977fcee27223011f59cacb3f183b40f",
        // wanxiang-assistant v2.0（图标 widgets）
        "wanxiang-assistant:2000000" to "0fe6ffdbe80a28a97e987e50367bcb6a622680531e787da596fbbcd5bd0368e5",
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
