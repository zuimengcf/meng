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
        // ai-assistant v1.17（图标 smart_toy）—— 由每夜版 1.16.2 收编为正式版
        "ai-assistant:1017000" to "d5651829d8979db14716427ae762748588e76f4397d0197a7747b214ea9101ca",
        // api-console v3.6（图标 terminal）—— 由每夜版 3.5.1 收编为正式版
        // 3.5：MCP 通用客户端（tools/list → tools/call，streamable HTTP + SSE）
        "api-console:3006000" to "da4eba29646217c0473950db83bf92275815794c2b9b7ac9fb7fdfc8ed9aa968",
        // barcode v1.12（图标 qr_code）—— 由每夜版 1.11.1 收编为正式版
        "barcode:1012000" to "e8830527229441a1103357c65f65c571334485fc037cf50110b1f67c31fa5932",
        // art-symbols v2.2（图标 style）
        "art-symbols:2002000" to "aae295a3f27b82fe7e5f1697e93f724a87361f8f33f6485b2527d87748f571de",
        // dreamworks v1.13（图标 auto_fix_high）
        // 1.13：解析入口合并 + 「妹子图」改名「定向抓取」。
        // 面板原本是两个格子「万能解析（Pixiv）」「推文解析（X）」，现在合并成
        // 一个入口，名字**仍是「万能解析」**：粘什么链接都行，插件自己认站
        // （Pixiv 5–12 位 / X 15–25 位，两条正则区间不重叠，不会误判；
        // fixupx/fxtwitter/vxtwitter/fixvx 镜像与 /i/status 短链一并认）。
        // 认出 X 就转到「推文解析」子页，认出 Pixiv 就转「作品页」子页——
        // 两个子页各自保留原名，进去以后还能翻页、看多图。认不出给提示页，
        // 不替用户发一个必然 404 的请求。`.解析 <链接>` 两种链接都接，
        // 「推文」仍是独立命令（老用户敲惯了）。面板因此从七格变六格。
        // 「妹子图」→「定向抓取」：这些站不是「随机给你一张」，是按你给的源 +
        // 分类 + 关键词去指定站点取，随机只是其中一种取法。**没有**为它新增命令名
        // （这条流程从输入框敲命令也只能落到「选源」页，与点格子完全等价）；
        // 旧名「壁纸/girl/妹子图」三条保留为别名。
        // 另修一处死链：写真站（4khd/lovecutes/knit.bid）没有标签体系、只有路径分类，
        // 把关键词虚拟分类 @kw 传进去会拼出 `https://www.4khd.comundefined`。
        // 现在直接明说该源不支持关键词，并列出可搜的五个源。
        //
        // 1.12：多图与影音。解析面板从「一次一张、靠翻页」改成「一屏 9 张」，
        // 缩略图改由宿主按地址下载（不占插件单轮 8 条联网配额）。
        // GIF 与视频走系统分享：宿主那条分享通道原先只认位图，现在放宽到
        // mp4/mov/webm，并改为边下边写盘（视频几十 MB，整段进内存会 OOM）；
        // 所以**这一版必须配新宿主**，旧宿主会把视频判成「不支持的格式」。
        // 包内变化：plugin.js 的 Pixiv/X 两个面板、manifest 版本与说明。
        //
        // 1.11：命令入口落地。manifest.commands 声明 33 个名字（含中文别名
        // 「解析」「抓取」「股价」「汇率」等），敲「.股价 AAPL」点「更多」直接落到那一页；
        // 命令后的参数作为本页第一个操作数，认不出就照常回列表页。
        // 包内多出的是 manifest.commands 与 plugin.js 的别名表（CMD_ALIAS），
        // 数据文件与联网声明未变。
        //
        // 1.10：tag 同义词映射落地。插件目录新增 data.json（4,835 词条 /
        // 21 万字节 TSV，宿主的 buildSource 把它当 __DATA__ 一次注入），
        // 随机壁纸每个图源分类页多一格「🔍 搜输入框里的词」，三套写法分开：
        //   booru 站 → ASCII 下划线（碧蓝档案→blue_archive，可数名词优先复数：
        //             cat_ears，danbooru 上 cat_ear 的 post_count 是 0 已弃用）
        //   wallhaven → 全文检索要空格（blue archive 1576 条 / blue_archive 0 条；
        //             cat ears 2317 / cat_ear 0；genshin impact 5979 / _ 0）
        //   pixiv → 日文且汉字优先（泳装→水着 36 万条，不追 みずぎ 411 条的冷门假名；
        //             初音未来→初音ミク 62 万条、水手服→セーラー服 21 万条）
        // 多词按最长片段优先匹配（blue archive 不会被拆成两个词），空格即 AND。
        // 1.9：新增 pixiv 搜索源（tag 搜索，非解析）、尺寸/收藏/横竖筛选
        // （源级 cap 声明能力）、yande.re 与 safebooru 改单跳 dapi。
        "dreamworks:1015000" to "b00f6afdb765c3b4fb0314295643e4bf74b0d5b197b8535f3b08896e015a0c49",
        // juxueli v1.1（图标 gif）
        "juxueli:1001000" to "fc1db756593397b0dabeb1065ade081ebb1e93b3c362575722ac567d0d8ceada",
        // link-tools v1.10（图标 insert_link）短链展开：manifest 加 shortLink 声明
        "link-tools:1010000" to "b1fa5ef1b84f545f4d2a647931fe7db3525dba9c9e297e44bba2e39fd82a2dcd",
        // music-keyboard v2.5（图标 piano）
        "music-keyboard:2005000" to "a311ff9ea96558a5bae3ce492f3d633571bf80634bc4feedda39f7b1758b141b",
        // smart-dict v1.9：新增七个古文/蒙学词典（诗经/唐诗/宋词/论语/四书/楚辞/蒙学/others）、
        // 出处中文化（〔全唐诗〕而非〔poet〕）、简繁双向可搜
        "smart-dict:1009000" to "b39467298791fa5d633fbe3ce3e7dcc0463ebbe8b1170b9a07cf029b30e70151",
        // smart-phrases v1.15（图标 text_snippet）
        "smart-phrases:1015000" to "98308c3ac60e137c510cdccd1fb026f2d0cb7d3e946e4873b0a3d3f09b3b44f8",
        // stickers-tieba v1.6（图标 add_reaction）
        "stickers-tieba:1006000" to "821d6eb480bceb95da090a6a771166fe7c012b7d0f243bc6054f46fd83a987d1",
        // telebox v2.4（图标 send）—— 由每夜版 2.3.0 收编为正式版
        // 2.0–2.3：语录卡改气泡绘制、头像三档 + 人物模板、面板主题与配色；
        // 每夜版期间未登记指纹，正式版起进本表。
        "telebox:2004000" to "b1b6d5699bb40668e3a517ca02858161233c7752e54838156802b350b785e767",
        // text-to-file v1.15：排图忠于原文——行首空格/全角空格/制表符不再被清掉（缩进能看见了）
        "text-to-file:1015000" to "6df6cd060e09008e8df3f789e7e519518a0b247d506032114425da52f9d5c130",
        // text-tools v1.3（图标 text_format）
        "text-tools:1003000" to "cafb602c4671e4efe7741b4c78c7e41f335c2293652cdb2b3a8d09ccc4f46270",
        // todo v1.4（图标 checklist）
        "todo:1004000" to "1c3de9b62e3f02dc324d4bb6e3bfb997d3806bd56ce309aa7ec264e3fd49e465",
        // translate v2.7（图标 translate）
        "translate:2007000" to "ca82eb5b2b97be3d04c3b255c655c8f64e066bfe9ff23b2a2621f28d3bf443d0",
        // tts-voice v1.10（图标 record_voice_over）
        "tts-voice:1010000" to "2e6ea8c640a4a623e6bbd345200931a9336f00141346fab49db86774bb3667cf",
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
