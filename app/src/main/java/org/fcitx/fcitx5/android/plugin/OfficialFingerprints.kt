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
        // ai-assistant v1.14：新增 Tavily/Brave/Serper/Exa/Firecrawl/Jina 搜索与
        // OpenAI/Claude/Gemini/Grok/Mistral/Groq/OpenRouter/Together 模型；
        // 每家认证头/入参/响应逐一对齐；降级只在 408/429/5xx/传输层换家
        "ai-assistant:1014000" to "5bc0fbaa13dbc2fd526b5b0a5ab63ee563bf98644c0de737ce95cbc12bd080d6",
        // art-symbols v2.1：标签压到 ≤4 字（宿主页签平分屏宽，第 5 字起被裁）、
        // 中文题签并入花体题签、链纹纹章并入分隔链纹、删掉与网名装饰重复的一条模板
        "art-symbols:2001000" to "fd556f936900fb7ae250093b42784cfdefde3cf75d465a3db9e80ab314d79fb0",
        // auto-pair v1.3
        "auto-pair:1003000" to "42d546a9c3846579c288588e41fdcac71eaafdafd4f94dbd603e28a86baf6058",
        // barcode v1.10
        "barcode:1010000" to "6f51ec580f5694eb9c6e6307e84a1f0f9990cc5ff4c5d1a66f055bef51dfb341",
        // link-tools v1.7：v1.6.1/1.6.2 两个每夜版合并入正式版
        "link-tools:1007000" to "b3227f59802aa74cbfd8db7f45a2098ad4d8a6182c14e0a10d532361024128ba",
        // juxueli v1.0
        "juxueli:1000000" to "6b8d22dff44c13f37799ef8b8095012c9b0d00af7be0e74210a9beacee573eb2",
        // repeater v1.2
        "repeater:1002000" to "c47b27dce82343be8df27f897ccff784a2a1e323dc4d5b9ed423806b10ea6ce4",
        // smart-dict v1.2
        "smart-dict:1002000" to "05d716f055d3ecc6570bd5f7dcd2befd00c2f9f269873f2bd3bdcb4a6bf81ddc",
        // smart-phrases v1.14
        "smart-phrases:1014000" to "fd7093ab2d5a132ba8029b02d69f3ed8eef60b54fad0096a9d2d279851c52756",
        // stickers-tieba v1.5
        "stickers-tieba:1005000" to "3e68397ebfb66ed86dcf7c73258efdbc7972f6ffe39ba9aafee06e8b2371c3c8",
        // text-to-file v1.8：首行颜色指令/渐变(含角度)/背景图；v1.7.1 修句尾颜色词被当背景色；
        // v1.8 颜色语义定稿（句首管整图背景、正文颜色词管其前方那段、一段一色取最后一个）
        "text-to-file:1008000" to "75a2f8c462a362eb7d0971ea8aea78c1537586da2abb018ada202f604c6f815e",
        // text-tools v1.2
        "text-tools:1002000" to "69cd665a277ba77c0d1421d6ee42babb9a469857a847431dbad5248cb49f839b",
        // tts-voice v1.4
        "tts-voice:1004000" to "2357575d145cd3e8fb642dbcd1fedade9aaac8dfdc919af9359b59e7351f3eeb",
        // api-console v2.1：接口列表（profiles 多条目），点哪个就发哪个；
        // {text}/{text:json}/{text:url} 变量扩展到地址/请求头/请求体三处模板
        "api-console:2001000" to "c3a759944edba13bad66377d5f2e051b7536423043655bc9d89aa1321565040a",
        // dreamworks v1.0：天气/汇率/股票/虚拟币；v1.0.1 起「默认城市」设置项真正生效
        "dreamworks:1000000" to "a6330eaeb4eb0afd15c12eee6d5c853537d85b4554de65c8ba9d46530fbb312b",
        // music-keyboard v2.0：不再自绘键盘面板，改为按键发声（apiVersion 4 / KeySound 钩子）
        "music-keyboard:2000000" to "9c47c3640e712bd41295bc9c8651220de74f8759c36139ae98356f27901ff885",
        // todo v1.1：首屏改为「快速添加 + 今日概览 + 提醒/任务直出」，空列表给上手引导
        "todo:1001000" to "091a97f6c5198afc50579811b3d0c6c175cf7ad5591769ec26820a0f9aeb857e",
        // translate v2.0：中英日韩互译 + 双语/三语显示，面板内可直接改引擎/目标语言/样式
        "translate:2000000" to "e163f6f08cc30c094a8ac3fd0c8f3c33bc837540d51f02fc75e1e3b821a3f3b3",
        // wanxiang-assistant v1.14：v1.12/1.13/1.13.1 累积后合入正式版
        "wanxiang-assistant:1014000" to "8631ec5c15291c9bf912846c9baa454cc6bc8b0c732b6543184391e444d004c5",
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
