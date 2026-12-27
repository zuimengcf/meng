/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable

/**
 * 高级主题（`advanced` 块）。
 *
 * 结构对齐「输入法主题资源包」的 `keyDesign` / `iconDesign` / `hierarchy`：
 * - 按键背景：图片键帽 [keycapImage] + 键面渲染 [keyStyle] + 圆角/间距/阴影深度
 * - 图标：尺寸 / 颜色模式（跟随文字色 or 自定）
 * - 字体颜色：由 [hierarchy] 的 `textColor` / `faceColor` 逐层覆盖
 * - 按键特效：按下发光 [pressedGlow]
 *
 * 全部字段可选 + 带默认值：旧主题 json 没有 advanced 时解码为 null，渲染回退原逻辑。
 */
@Parcelize
@Serializable
data class ThemeAdvanced(
    /** 图片键帽：none / flame / gold / ice / sakura / jade / nebula */
    val keycapImage: String = "none",
    /** 键帽图不透明度 30..100 (%) */
    val keycapOpacity: Int = 100,
    /** 键面渲染：flat / raised / glass / gradient */
    val keyStyle: String = "flat",
    /** 按键圆角（px）。null = 沿用设置里的「圆角」 */
    val radius: Int? = null,
    /** 键间距（px），决定 margin 收缩量。null = 沿用设置 */
    val gap: Int? = null,
    /** 阴影深度（px） */
    val shadowDepth: Int = 1,
    /** 按下时键帽提亮发光 */
    val pressedGlow: Boolean = false,
    /** 键面底色（有符号 ARGB）。null = 用主题原有 keyBackgroundColor */
    val faceColor: Int? = null,
    /** 键面文字色（有符号 ARGB）。null = 用主题原有 keyTextColor */
    val textColor: Int? = null,
    /**
     * 下标符号色（字母键角上的小符号，有符号 ARGB）。null = 跟随主键文字色。
     * 主题可单独指定，避免小符号在花哨键帽/背景上看不清。
     */
    val altTextColor: Int? = null,
    /**
     * 文字跟随背景：true（默认）= 按背景/键面亮度自动选亮字或深字。
     * 主题或用户显式指定的 textColor（主题级 / hierarchy 任一节点）优先，不受此项影响。
     */
    val followBackgroundColor: Boolean = true,
    /** 图标尺寸（px，16..30） */
    val iconSize: Int = 24,
    /** 图标颜色模式：follow（跟随文字色）/ custom（用 [iconColor]） */
    val iconColorMode: String = "follow",
    /** 图标颜色（有符号 ARGB） */
    val iconColor: Int? = null,
    /** 图标风格：filled（单色描边）/ bold / flame（火焰渐变） */
    val iconStyle: String = "filled",
    /** 按键边框/阴影开关：覆盖设置里的「按键描边」。false = 不要边框阴影。null = 用设置 */
    val keyBorder: Boolean? = null,
    /** 涟漪开关：覆盖设置里的「涟漪」。false = 关闭。null = 用设置 */
    val keyRippleEffect: Boolean? = null,
    /** 背景素材名（assets/theme_backgrounds 下的文件名）。null = 用主题自带背景图/纯色 */
    val backgroundAsset: String? = null,
    /** 背景亮度 20..100（覆盖 backgroundImage.brightness）。null = 用主题自带亮度 */
    val backgroundBrightness: Int? = null,
    /**
     * 标点位置覆盖（字母键右上角副标点）：
     * null = 用设置；"bottom" / "topRight" / "none" 强制指定。
     * 例：带键帽图、底部被键帽纹样占住的主题可设 "topRight" 避让。
     */
    val punctuationPosition: String? = null,
    /**
     * 资源层级覆盖：节点名 → 该节点覆盖的字段。
     * 节点名：`theme` / `category:keycap` / `keyType:letter|function|accent|space` / `key:<id>`。
     * 解析链：global(内置默认 + 上面这些字段) → theme → category:keycap → keyType:* → key:*。
     */
    val hierarchy: Map<String, ResourceSettings> = emptyMap(),
    /** 按下发光颜色（有符号 ARGB）。null = 用强调色自动提亮 */
    val glowColor: Int? = null,
    /** 按下特效（家族特效 id，见 [effects]）：none / rem / ogpt / flame …（107 套主题自定义） */
    val pressEffect: String = "none",
    /** 长按特效：家族特效 id 或 none */
    val longPressEffect: String = "none",
    /**
     * 多形态主题当前选用的形态名（pressShape 里列的之一）。
     * 空 = 用 pressShape 里第一个。选错/不匹配时渲染端也回落第一个。
     */
    val pressShapePick: String = "",
    /**
     * 家族特效定义（随主题包自带，不另配）：家族名 → 定义。
     * 由 tools/gen_theme_effects.py 从设计源写入包内的 `advanced.effects`。
     * 渲染只读这里的数据；缺定义 = 该家族没设计，退回光池兜底。
     */
    val effects: Map<String, ThemeEffectDef> = emptyMap(),
    /**
     * 同一个主题的多套搭配（键帽 / 背景 / 特效 / 强调色…）。
     * 空 = 单套，按 [keycapImage] 等字段渲染。
     */
    val variants: List<ThemeVariant> = emptyList(),
    /** 多套搭配的自动切换方式：off / dayNight / hour / rotate */
    val autoSwitch: String = "off",
    /**
     * 按下特效整体缩放倍率（1.0 = 不缩）。null = 用渲染端默认 0.82。
     * 在编辑主题页「特效」区可调，写进主题 json（随主题包走）。
     */
    val fxScale: Float? = null,
    /** 长按特效整体缩放倍率。null = 用渲染端默认 0.86。 */
    val fxLongScale: Float? = null,
    /** 特效速度倍率（1.0 = 原速；>1 更快）。null = 1.0。 */
    val fxSpeed: Float? = null,
) : Parcelable {

    companion object {
        /** 渲染端默认（站点 site/css .kb-press-fx scale: .82 同口径） */
        const val DEFAULT_FX_SCALE = 0.82f
        const val DEFAULT_FX_LONG_SCALE = 0.86f
        const val DEFAULT_FX_SPEED = 1f
        val EMPTY = ThemeAdvanced()
    }
}

/**
 * 主题的一套搭配（变体）：与主题级 advanced 字段同名的部分覆盖。
 * 全部可选：null = 沿用主题当前值，不覆盖。
 */
@Parcelize
@Serializable
data class ThemeVariant(
    val name: String = "",
    /**
     * 触发条件：
     * - "any"：任意时候都可用（默认 / 轮换用）
     * - "light" / "dark"：跟随日/夜（autoSwitch = dayNight）
     * - "hour:6-12"：该时间段生效（左闭右开，支持跨午夜如 22-6）
     */
    val trigger: String = "any",
    val keycapImage: String? = null,
    val keycapOpacity: Int? = null,
    /** 背景素材名；空串 "" 表示「不用素材，回到主题自带背景」 */
    val backgroundAsset: String? = null,
    val backgroundBrightness: Int? = null,
    val pressedGlow: Boolean? = null,
    val glowColor: Int? = null,
    val faceColor: Int? = null,
    val textColor: Int? = null,
    /** 下标符号色覆盖（有符号 ARGB）。null = 沿用主键文字色 */
    val altTextColor: Int? = null,
    val accentKeyBackgroundColor: Int? = null,
) : Parcelable

/**
 * 家族特效定义（主题包自带，`advanced.effects.<家族名>`）。
 * 字段取自设计源 spec/effects.json 的 newFx 与 source/App.tsx / theme.css：
 * - mid / stroke：主色与纹样描边色（#RRGGBB）
 * - particle：粒子形（star / heart / bubble / petal / ember / none）
 * - pcolors：粒子色（#RRGGBB，按序轮流用）
 * - paths：长按纹样路径（viewBox 0 0 100 100）
 * - pressShape：按压形态（13 种：ripple / bubble / starburst / petal / ember / ink /
 *   frost / heart / note / bolt / swirl / slash / coin）
 * - sheen：光带渐变色标 ["0.36:#AARRGGBB", ...]，空 = 该家族不做光带
 */
@Parcelize
@Serializable
data class ThemeEffectDef(
    val mid: String = "#8A5FE8",
    val stroke: String = "#8A5FE8",
    val particle: String = "star",
    val pcolors: List<String> = emptyList(),
    val paths: List<String> = emptyList(),
    val pressShape: String = "starburst",
    val sheen: List<String> = emptyList(),
    /**
     * 同一家族的备用按压形态：主题包可说 pressShape 里哪一个算首选（旧版 app 只读它，
     * 现在多形态靠 pressShape 空格分隔 + 本字段供界面标注首选）。
     */
    val altPressShape: String = "",
    /** 新十形态专用调色板（main / sub / deep）；空 = 回退 mid/stroke 色体系 */
    val palette: Map<String, String> = emptyMap(),
    /** 形态名 → 该形态总时长(ms)。主题包不带时回落 [DEFAULT_PRESS_TTL] */
    val pressTtl: Map<String, Int> = emptyMap(),
) : Parcelable {
    companion object {
        // 主题包没给 pressTtl、或包里没这个形态时的兜底总时长（ms）。
        const val DEFAULT_PRESS_TTL = 900
        // 只读包里的 pressTtl，缺项走兜底常量（app 不内置形态→时长表）。
        fun ttlOf(pressTtl: Map<String, Int>, shape: String): Float {
            val v = pressTtl[shape] ?: DEFAULT_PRESS_TTL
            return (if (v > 0) v else DEFAULT_PRESS_TTL).toFloat()
        }
    }
}

/** 一个层级节点的「部分设置」：没写的字段 = 继承上层。 */
@Parcelize
@Serializable
data class ResourceSettings(
    val keycapImage: String? = null,
    val keycapOpacity: Int? = null,
    val keyStyle: String? = null,
    val radius: Int? = null,
    val gap: Int? = null,
    val shadowDepth: Int? = null,
    val pressedGlow: Boolean? = null,
    /** 按下特效覆盖（家族名 / none …） */
    val pressEffect: String? = null,
    /** 长按特效覆盖 */
    val longPressEffect: String? = null,
    /** 键面底色覆盖（有符号 ARGB） */
    val faceColor: Int? = null,
    /** 文字色覆盖（有符号 ARGB） */
    val textColor: Int? = null,
    /** 下标符号色覆盖（有符号 ARGB）。null = 沿用主键文字色 */
    val altTextColor: Int? = null,
    val iconStyle: String? = null,
    val iconSize: Int? = null,
    val iconColorMode: String? = null,
    val iconColor: Int? = null,
    val buttonBg: Boolean? = null,
    val buttonBgColor: Int? = null,
    val activeShape: String? = null,
    val appGlyph: String? = null,
    /** 该层关闭「按键边框/阴影」 */
    val keyBorder: Boolean? = null,
    /** 该层关闭「涟漪/按下高亮」 */
    val keyRippleEffect: Boolean? = null,
    /**
     * 资源包第二背景（仅 05/15 主题）：bg2Ref = 背景素材 id（tianyi-alt / sherry-alt），
     * bgSlot = main / second。宿主暂未渲染第二背景，但必须能解析——
     * Json 默认 ignoreUnknownKeys=false，少一个字段整个主题 json 就解不开。
     */
    val bg2Ref: String? = null,
    val bgSlot: String? = null,
    /** 材质层（仅烈焰机甲等）：texture = carbon，textureOpacity 为不透明度 */
    val texture: String? = null,
    val textureOpacity: Int? = null,
) : Parcelable

/** 单颗键解析后的生效值。 */
data class ResolvedKeySpec(
    val keycapImage: String,
    val keycapOpacity: Int,
    val keyStyle: String,
    val radius: Int?,
    val gap: Int?,
    val shadowDepth: Int,
    val pressedGlow: Boolean,
    /** 按下特效（家族特效 id；"none" = 无） */
    val pressEffect: String = "none",
    /** 长按特效（家族特效 id；"none" = 无） */
    val longPressEffect: String = "none",
    val faceColor: Int?,
    val textColor: Int?,
    /** 下标符号色（有符号 ARGB）。null = 沿用主键文字色 */
    val altTextColor: Int?,
    val iconSize: Int,
    val iconColor: Int?,
    /** 图标风格：filled / bold / flame */
    val iconStyle: String = "filled",
    /** 本键是否画边框/阴影（null = 用设置） */
    val keyBorder: Boolean? = null,
    /** 本键是否用涟漪/按下高亮（null = 用设置） */
    val keyRippleEffect: Boolean? = null,
)

/**
 * 沿解析链合并：主题级（[ThemeAdvanced] 自身字段） → hierarchy 节点。
 * 节点顺序与资源包一致：theme → category:keycap → keyType:* → key:*。
 */
fun ThemeAdvanced.resolveKey(
    keyKind: String,
    keyId: String,
): ResolvedKeySpec {
    var s = ResolvedKeySpec(
        keycapImage = keycapImage,
        keycapOpacity = keycapOpacity,
        keyStyle = keyStyle,
        radius = radius,
        gap = gap,
        shadowDepth = shadowDepth,
        pressedGlow = pressedGlow,
        pressEffect = pressEffect,
        longPressEffect = longPressEffect,
        faceColor = faceColor,
        textColor = textColor,
        altTextColor = altTextColor,
        iconSize = iconSize,
        iconColor = if (iconColorMode == "custom") iconColor else null,
        iconStyle = iconStyle,
        keyBorder = keyBorder,
        keyRippleEffect = keyRippleEffect,
    )
    val chain = listOf("theme", "category:keycap", "keyType:$keyKind", "key:$keyId")
    for (node in chain) {
        val layer = hierarchy[node] ?: continue
        s = s.copy(
            keycapImage = layer.keycapImage ?: s.keycapImage,
            keycapOpacity = layer.keycapOpacity ?: s.keycapOpacity,
            keyStyle = layer.keyStyle ?: s.keyStyle,
            radius = layer.radius ?: s.radius,
            gap = layer.gap ?: s.gap,
            shadowDepth = layer.shadowDepth ?: s.shadowDepth,
            pressedGlow = layer.pressedGlow ?: s.pressedGlow,
            pressEffect = layer.pressEffect ?: s.pressEffect,
            longPressEffect = layer.longPressEffect ?: s.longPressEffect,
            faceColor = layer.faceColor ?: s.faceColor,
            textColor = layer.textColor ?: s.textColor,
            altTextColor = layer.altTextColor ?: s.altTextColor,
            iconSize = layer.iconSize ?: s.iconSize,
            iconStyle = layer.iconStyle ?: s.iconStyle,
            iconColor = when (layer.iconColorMode) {
                "custom" -> layer.iconColor ?: s.iconColor
                "follow" -> null
                else -> layer.iconColor ?: s.iconColor
            },
            keyBorder = layer.keyBorder ?: s.keyBorder,
            keyRippleEffect = layer.keyRippleEffect ?: s.keyRippleEffect,
        )
    }
    return s
}

/** 取主题的高级配置（非 Custom 主题或旧 json 返回 null）。 */
val Theme.advanced: ThemeAdvanced?
    get() = (this as? Theme.Custom)?.advanced