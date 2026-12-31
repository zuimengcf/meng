/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable

/**
 * 增强主题（`enhance` 块）：三件互相独立、可选叠加的增强。
 *
 * 缺哪个键 = 不提供那个模块 = 不覆盖。三件都不是「必须有」，一个包可以只带其中一件。
 * 全部字段可选：旧主题没有 `enhance` 也照常解码。
 */
@Parcelize
@Serializable
data class ThemeEnhance(
    /** 声效：按键声音 */
    val sfx: EnhanceSfx? = null,
    /** 动画：动态资源（图集 + manifest） */
    val anim: EnhanceAnim? = null,
    /** 互动：行为层（桌宠等） */
    val interact: EnhanceInteract? = null,
    /**
     * 混搭出处：`kind` → 提供方主题名。
     *
     * 【为什么要有它】混搭器把别的主题的增强模块**复制**进当前主题（见
     * `ThemeFilesManager.borrowEnhance`），复制完两边的 `enhance` 块长得一模一样。
     * 若只按「有没有 interact」判断谁是提供方，借用者（比如「梦」默认主题借了
     * 像素笑脸的桌宠）就会被当成提供方列进混搭列表——它只是借的，不是它自带的。
     * 所以借用时记下出处，`ThemeManager.refreshEffectDefs` 只把**没记出处**的算提供方。
     */
    val borrowed: Map<String, String> = emptyMap(),
) : Parcelable

@Parcelize
@Serializable
data class EnhanceSfx(
    val enabled: Boolean = true,
    /** 动作名 → 包内音频文件名（click / delete / hold / send）；直接提供采样的包用这个 */
    val files: Map<String, String> = emptyMap(),
    /**
     * 合成配方（与 [files] 二选一，[synth] 非空时优先）。
     *
     * 声效只有两种提供方式：**音频**（[files]，包内 wav）与**合成**（[synth]，端上现场算）。
     * 端上**不内置**任何配方数据：发声机制表（sources）与动作谱随包携带。
     */
    val synth: SfxSynthSpec? = null,
    /** 连按最小间隔（毫秒） */
    val minIntervalMs: Int = 110,
) : Parcelable

/**
 * 合成配方（主题包内 json 的 `enhance.sfx.synth` 块）。
 *
 * 所有字段随包携带；App 只认这套格式，不内置任何一种具体配方。
 */
@Parcelize
@Serializable
data class SfxSynthSpec(
    /** 主材质名（仅标记；纯合成不读任何采样） */
    val material: String = "",
    /** 速度百分比（100 = 原速） */
    val speed: Int = 100,
    /** 轮廓（命名轮廓；空 = 不改形） */
    val gesture: String = "",
    /** 辅助材质名（可空） */
    val aux: List<String> = emptyList(),
    /** 四动作分谱（click / hold / delete / send） */
    val actions: Map<String, String> = emptyMap(),
    /** 发声机制表：源名 → {mode, hz, tail, b}（随包携带，App 不内置） */
    val sources: Map<String, Source> = emptyMap(),
) : Parcelable {
    @Parcelize
    @Serializable
    data class Source(val mode: String = "", val hz: Float = 0f, val tail: Float = 0f, val b: Int = 0) : Parcelable
}

@Parcelize
@Serializable
data class EnhanceAnim(
    val enabled: Boolean = true,
    val kind: String = "",
    val atlas: String = "",
    val manifest: String = "",
    val interpolate: String = "nearest",
    /** 动画层倍率（与 interact 的 scale 同一套语义，缺省 1.0） */
    val scale: Float = 1.0f,
) : Parcelable

@Parcelize
@Serializable
data class EnhanceInteract(
    val enabled: Boolean = true,
    /** 行为类型：pet / fx / … */
    val kind: String = "pet",
    /** 桌宠的逐帧图集与帧表（桌宠动画属于互动，不单列 anim 模块） */
    val atlas: String = "",
    val manifest: String = "",
    val interpolate: String = "nearest",
    /** 台词表 JSON */
    val speech: String = "",
    /** 成长配置 JSON */
    val growth: String = "",
    val personalities: List<String> = emptyList(),
    /** 挂在哪个键上方（目前只用 space） */
    val anchor: String = "space",
    val scale: Float = 1.0f,
    /**
     * 互动背景（可选）：包内背景图清单，按好感门槛解锁。
     *
     * 【为什么是可选的】增强包「有什么用什么」：带了就多一个能在键盘会话内临时换的
     * 背景，没带就整块不出现——绝不强制所有包都补齐。
     * 换上的背景只在「键盘弹着」这段时间生效，输入法收起即还原主题背景
     * （见 EnhanceBackdrop / InputView.endEnhanceSession），不写回主题 json。
     */
    val backgrounds: List<EnhanceBackground> = emptyList(),
) : Parcelable

/**
 * 互动背景的一条：包内文件名 + 展示名。
 *
 * `file` 是 zip 根里平铺的文件名（与 interact.atlas / manifest 同一口径，
 * 装包后落进主题目录、在 `Theme.Custom.enhanceFiles` 里按文件名查绝对路径）。
 */
@Parcelize
@Serializable
data class EnhanceBackground(
    val file: String = "",
    val name: String = "",
) : Parcelable
