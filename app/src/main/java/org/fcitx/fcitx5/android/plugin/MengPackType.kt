/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

/**
 * `.meng` 容器能装的三类东西。
 *
 * ===== 为什么需要这个 =====
 *
 * 这个扩展名原先只表示一件事：**插件**。于是「想多发 500 条词库」「想多发一套
 * 键盘主题」都得假装成一个插件——装进去之后它会出现在插件列表里，有开关、
 * 有设置页、可以被启用/停用，而它根本没有代码可跑。用户看到的是一个点了没反应
 * 的插件，作者得写一堆空函数哄宿主。
 *
 * 三类的区别是**归属**，不是内容格式：
 *
 *   - [Plugin]   自带代码/规则的插件，落 `files/plugins/<id>/`，参与管线与面板。
 *   - [DataPack] 附属于某个已装插件的纯数据，落 `files/datapacks/<parent>/<id>/`。
 *   - [Theme]    键盘主题，交给 `ThemeFilesManager` 变成 `Theme.Custom`。
 *
 * ===== 为什么数据包不落在插件目录里 =====
 *
 * 插件的升级语义是「整目录替换」（见 `MengPackage.installFromFile` 的原子安装段）。
 * 如果把外挂数据放进 `files/plugins/<id>/`，用户一升级主插件，数据包就跟着被
 * 删掉——而批量数据包存在的**全部意义**就是「数据比代码更新得快，不该为改
 * 五十条词库重发一个插件包」。落在插件目录外，升级多少次都不动它。
 *
 * 那条路径也正好避开了插件目录里的「升级保值」白名单：那份白名单要枚举
 * dict.db / store.json / 用户导入的图片，多一个数据包就得多枚举一类，永远不全会漏。
 */
enum class MengPackType(
    /** 在 manifest 的 `type` 字段里写的值 */
    val wireName: String,
) {
    /** 插件（默认值，老包不写 type 就是这个） */
    Plugin("data/script/code"),

    /** 外挂数据包：纯数据，挂在某个已装插件下面 */
    DataPack("datapack"),

    /** 键盘主题包 */
    Theme("theme"),
    ;

    companion object {
        /**
         * 从 manifest 的 `type` 字段判断包类别。
         *
         * 【为什么未知值一律当插件】老包（17 个已发布插件）的 type 只写
         * `data`/`script`/`code`，一条都不写 `plugin`。反过来，若把未知值判成
         * 「不认识」而拒装，将来宿主新增类别时旧版本宿主会拒掉新包——那正是
         * 「装不上但理由看不懂」的最坏形态。归到插件路径，最差也是按插件规则
         * 校验失败，错误信息是具体的。
         */
        fun of(type: String?): MengPackType = when (type?.trim()?.lowercase()) {
            "datapack", "data-pack", "datapacks", "数据包" -> DataPack
            "theme", "theme-pack", "themepack", "主题", "主题包" -> Theme
            else -> Plugin
        }
    }
}

/**
 * 包格式版本（数据包 / 主题包专用）。
 *
 * 【为什么不复用 PLUGIN_API_VERSION】那个常量管的是「插件脚本能调哪些宿主 API」，
 * 与「这个包怎么解压」是两件事。数据包里没有代码，谈 apiVersion 没有意义；
 * 若强行复用它，将来插件接口升到 v6 会连带把上一批数据包全判成过期。
 */
const val MENG_PACK_FORMAT = 1

/**
 * 数据包 / 主题包的清单文件名。
 *
 * 【为什么不叫 manifest.json】主题包解压后交给 `ThemeFilesManager.importTheme`，
 * 它靠「找包里第一个 .json」定位主题定义。如果清单也叫 manifest.json，
 * 那次查找可能先命中清单本身，把一个声明文件当主题解码——错误会很晚才以
 * 「JSON 字段缺失」的形式冒出来，且只在某些包的条目顺序下复现。
 * 换个名字，两种文件在同一层 zip 里永不混淆。
 */
const val MENG_PACK_MANIFEST = "pack.json"

/**
 * 一个数据包 / 主题包解析出来的声明。
 *
 * @param id          包内唯一 id（同一 parent 下不可重复）
 * @param name        显示名
 * @param versionText 版本原文（"1.0"），用于「版本没变就别重复装」的比较
 * @param parent      数据包的宿主插件 id；主题包为 null
 */
data class MengPackManifest(
    val id: String,
    val name: String,
    val versionText: String,
    val parent: String? = null,
)