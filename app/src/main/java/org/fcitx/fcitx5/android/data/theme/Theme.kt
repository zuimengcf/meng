/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import org.fcitx.fcitx5.android.utils.DarkenColorFilter
import org.fcitx.fcitx5.android.utils.RectSerializer
import org.fcitx.fcitx5.android.utils.alpha
import org.fcitx.fcitx5.android.utils.appContext
import java.io.File

/**
 * 主题详情页用的可选描述字段（ json 里写作 `"info": {...}` ）。
 * 名称用 [Theme.name] 本身，这里只放“作者/简介/来源/编号”这类附加信息。
 */
@Parcelize
@Serializable
data class ThemeInfo(
    /** 主题编号（站点的数字 id 或自定义字符串编号） */
    val themeId: String = "",
    val author: String = "",
    val description: String = "",
    /** 来源链接（详情页可点开） */
    val sourceUrl: String = "",
    /** 作者头像（站点相对路径或绝对 URL，可空） */
    val authorAvatar: String = "",
    /** 作者主页（如 GitHub） */
    val authorUrl: String = "",
    /** 主题包版本号（如 1.0.0） */
    val version: String = "",
    /** 需要的最低输入法版本（如 1.0.0） */
    val minAppVersion: String = "",
    /** 使用许可说明 */
    val license: String = "",
    /** 备注（展示用，可空） */
    val note: String = "",
    /** 备注别名，兼容旧字段名 */
    val remark: String = "",
    /** 更新日期 yyyy-MM-dd */
    val updatedAt: String = "",
    /** 留言反馈链接（如 GitHub Issues） */
    val feedbackUrl: String = "",
) : Parcelable

@Serializable
sealed class Theme : Parcelable {

    abstract val name: String
    abstract val isDark: Boolean

    abstract val backgroundColor: Int
    abstract val barColor: Int
    abstract val keyboardColor: Int

    abstract val keyBackgroundColor: Int
    abstract val keyTextColor: Int

    //  Color of candidate text
    abstract val candidateTextColor: Int
    abstract val candidateLabelColor: Int
    abstract val candidateCommentColor: Int

    abstract val altKeyBackgroundColor: Int
    abstract val altKeyTextColor: Int

    abstract val accentKeyBackgroundColor: Int
    abstract val accentKeyTextColor: Int

    abstract val keyPressHighlightColor: Int
    abstract val keyShadowColor: Int

    abstract val popupBackgroundColor: Int
    abstract val popupTextColor: Int

    abstract val spaceBarColor: Int
    abstract val dividerColor: Int
    abstract val clipboardEntryColor: Int

    abstract val genericActiveBackgroundColor: Int
    abstract val genericActiveForegroundColor: Int

    /** 高级主题的图片键帽（文件名 → 绝对路径）；普通主题为空 */
    open val keycaps: Map<String, String> get() = emptyMap()

    open fun backgroundDrawable(keyBorder: Boolean = false): Drawable {
        return ColorDrawable(if (keyBorder) backgroundColor else keyboardColor)
    }

    @Serializable
    @Parcelize
    data class Custom(
        override val name: String,
        /**
         * 增强包（纯 enhance、无外观字段的主题包，如 110 像素笑脸）没有配色与背景，
         * 这些字段缺省：isDark=false、颜色全 0（透明）、无背景。
         * 增强包不参与外观渲染（用户把它当配件叠在别的主题上），透明色无副作用。
         */
        override val isDark: Boolean = false,

        /**
         * absolute paths of cropped and src png files
         */
        val backgroundImage: CustomBackground? = null,
        override val backgroundColor: Int = 0,
        override val barColor: Int = 0,
        override val keyboardColor: Int = 0,
        override val keyBackgroundColor: Int = 0,
        override val keyTextColor: Int = 0,
        override val candidateTextColor: Int = 0,
        override val candidateLabelColor: Int = 0,
        override val candidateCommentColor: Int = 0,
        override val altKeyBackgroundColor: Int = 0,
        override val altKeyTextColor: Int = 0,
        override val accentKeyBackgroundColor: Int = 0,
        override val accentKeyTextColor: Int = 0,
        override val keyPressHighlightColor: Int = 0,
        override val keyShadowColor: Int = 0,
        override val popupBackgroundColor: Int = 0,
        override val popupTextColor: Int = 0,
        override val spaceBarColor: Int = 0,
        override val dividerColor: Int = 0,
        override val clipboardEntryColor: Int = 0,
        override val genericActiveBackgroundColor: Int = 0,
        override val genericActiveForegroundColor: Int = 0,
        /**
         * 下标符号色（字母键角上的小符号，有符号 ARGB）。
         * null = 跟随主键文字色（自动按背景对比度选）。主题/用户在编辑器可单独指定。
         */
        val altTextColor: Int? = null,
        /**
         * 主题自带的键盘布局：布局名（`Text` / `English` / `Number`）→ 主题目录里布局 json 的绝对路径。
         * 缺省空 map：旧主题 json 没有该字段也能正常解码。
         */
        val keyboardLayouts: Map<String, String> = emptyMap(),
        /**
         * 高级主题配置（按键背景/图标/字体/按键特效）。null = 普通主题，按老逻辑渲染。
         * 缺省 null：旧主题 json 没有该字段也能正常解码。
         */
        val advanced: ThemeAdvanced? = null,
        /**
         * 高级主题的图片键帽：文件名（`keycap-flame.webp` 等）→ 主题目录里图片的绝对路径。
         * 缺省空 map：旧主题 json 没有该字段也能正常解码。
         */
        override val keycaps: Map<String, String> = emptyMap(),
        /**
         * 多背景：一个主题可以挂多张背景（主背景 + 限定第二背景…）。
         *
         * 【为什么另开一个数组而不是复用 backgroundImage】backgroundImage 是
         * 全局唯一「正在用的那张」，几十处代码（toDrawable / 自动字色 / 导出）
         * 都直接读它。多背景的意义是「有得选」而不是「同时画两张」，所以：
         * backgrounds 是候选清单，backgroundImage 仍然是当前生效的那张。
         *
         * 缺省空：旧主题 json 没有该字段也能正常解码（多背景视为只有主背景）。
         */
        val backgrounds: List<CustomBackground> = emptyList(),
        /**
         * 主题详情信息（可选字段，随主题 json / 主题包走）：
         * themeId / author / description / sourceUrl。全缺省也能正常解码。
         */
        val info: ThemeInfo? = null,
        /**
         * 增强主题（可选）：声效 / 动画 / 互动三件可选叠加模块。
         * null = 普通主题，不加载任何增强处理器。
         */
        val enhance: ThemeEnhance? = null,
        /**
         * 增强包随包的资源（文件名 → 主题目录里的绝对路径）。
         * 缺省空 map：旧主题没有该字段也能正常解码。
         */
        val enhanceFiles: Map<String, String> = emptyMap(),
        /**
         * 视频背景（`.meng` 根目录的 mp4 循环视频）落盘后的绝对路径；空 = 不用视频背景。
         *
         * 【为什么是「路径」而不是「文件名」】`backgroundImage` 的 croppedFilePath 也是
         * 绝对路径（导出时再剥成文件名）——同一口径最省事；导入时把包里的 mp4 拷进
         * 主题目录并写回这里。
         *
         * 视频作**背景层**：键盘面板里垫在色底之上、键帽之下，静音循环播放。
         * 视频解不了/文件没了/系统不给用就自动退回 [backgroundImage]（静态海报），
         * 所以带视频包必须同时带一张静态图（哪套都是 poster 或 background）。
         */
        val backgroundVideo: String = "",
        /**
         * 主题专属资源文件夹名（在主题根目录下的子目录，如 `01-meng_rem`）。
         *
         * 一个主题的所有资源（背景图/键帽/布局/符效包/视频）都放进这个文件夹里，
         * 不再跟其它主题平铺在一起。空 = 旧版平铺主题（读到时自动迁进文件夹）。
         */
        val folder: String = "",
    ) : Theme() {
        /**
         * 纯增强包（如 110 像素笑脸 / 111 梦 / 112 星奈）：只带 enhance、没有任何外观资源。
         *
         * 它是「配件」不是主题：不进可选列表、不能被应用（见 getSelectableThemes / applyTheme）。
         *
         * 【判据是「有没有外观资源」，不是「颜色是不是 0」】
         * 早先按「三个主色都为 0」判——包作者只要给包写了一个底色，就会被当成完整主题
         * 放进可选列表并被应用（一次真实事故：像素笑脸被套成透明键盘）。反过来，
         * 只要包**没有任何外观资源**（背景图 / 多背景 / 键帽 / 视频 / 键盘布局都没有），
         * 它给不出外观，就算写了颜色也应该按增强包装。
         *
         * 【三件模块并存】判据只看「有没有外观」，与 enhance 里带了几件（1/2/3）无关：
         * 一个包同时带 sfx + anim + interact 是合法形态；完整主题自带的 enhance
         * 也照样能装能混搭（那时 isEnhanceOnly = false，因为它有外观）。
         */
        val isEnhanceOnly: Boolean
            get() = enhance != null &&
                backgroundImage == null && backgrounds.isEmpty() &&
                keycaps.isEmpty() && backgroundVideo.isEmpty() && keyboardLayouts.isEmpty() &&
                backgroundColor == 0 && keyboardColor == 0 && keyBackgroundColor == 0

        @Parcelize
        @Serializable
        data class CustomBackground(
            val croppedFilePath: String,
            val srcFilePath: String,
            val brightness: Int = 70,
            val cropRect: @Serializable(RectSerializer::class) Rect?,
            val cropRotation: Int = 0,
            /** 背景名（多背景里给用户看的名字，如「圣诞限定」）；空 = 无名 */
            val label: String = "",
            /**
             * 节令标记：非空表示这张背景只在该节令的时间窗内自动启用。
             * 目前只有 "christmas"（12-24 22:00 → 12-25 08:00）。空 = 普通候选。
             */
            val season: String = ""
        ) : Parcelable {
            fun toDrawable(brightnessOverride: Int? = null): Drawable? {
                val cropped = File(croppedFilePath)
                if (!cropped.exists()) return null
                val bitmap = BitmapFactory.decodeStream(cropped.inputStream()) ?: return null
                return BitmapDrawable(appContext.resources, bitmap).apply {
                    colorFilter = DarkenColorFilter(100 - (brightnessOverride ?: brightness))
                }
            }
        }

        override fun backgroundDrawable(keyBorder: Boolean): Drawable {
            // 背景层开关：关掉后只留色底（不画背景图/内置素材）
            if (!ThemeManager.prefs.layerBackground.getValue()) {
                return super.backgroundDrawable(keyBorder)
            }
            val brightnessOverride = advanced?.backgroundBrightness
            // 高级主题可指定内置背景素材（混搭用），优先于背景图
            advanced?.backgroundAsset?.let { asset ->
                KeycapImages.decodeBackgroundAsset(asset)?.let { bmp ->
                    return BitmapDrawable(appContext.resources, bmp).apply {
                        colorFilter = DarkenColorFilter(100 - (brightnessOverride ?: backgroundImage?.brightness ?: 70))
                    }
                }
            }
            if (backgroundImage != null && brightnessOverride != null) {
                backgroundImage.toDrawable(brightnessOverride)?.let { return it }
            }
            return backgroundImage?.toDrawable() ?: super.backgroundDrawable(keyBorder)
        }

    }

    @Parcelize
    data class Builtin(
        override val name: String,
        override val isDark: Boolean,
        override val backgroundColor: Int,
        override val barColor: Int,
        override val keyboardColor: Int,
        override val keyBackgroundColor: Int,
        override val keyTextColor: Int,
        override val candidateTextColor: Int,
        override val candidateLabelColor: Int,
        override val candidateCommentColor: Int,
        override val altKeyBackgroundColor: Int,
        override val altKeyTextColor: Int,
        override val accentKeyBackgroundColor: Int,
        override val accentKeyTextColor: Int,
        override val keyPressHighlightColor: Int,
        override val keyShadowColor: Int,
        override val popupBackgroundColor: Int,
        override val popupTextColor: Int,
        override val spaceBarColor: Int,
        override val dividerColor: Int,
        override val clipboardEntryColor: Int,
        override val genericActiveBackgroundColor: Int,
        override val genericActiveForegroundColor: Int
    ) : Theme() {

        // an alias to use 0xAARRGGBB color literal in code
        // because kotlin compiler treats `0xff000000` as Long, not Int
        constructor(
            name: String,
            isDark: Boolean,
            backgroundColor: Number,
            barColor: Number,
            keyboardColor: Number,
            keyBackgroundColor: Number,
            keyTextColor: Number,
            candidateTextColor: Number,
            candidateLabelColor: Number,
            candidateCommentColor: Number,
            altKeyBackgroundColor: Number,
            altKeyTextColor: Number,
            accentKeyBackgroundColor: Number,
            accentKeyTextColor: Number,
            keyPressHighlightColor: Number,
            keyShadowColor: Number,
            popupBackgroundColor: Number,
            popupTextColor: Number,
            spaceBarColor: Number,
            dividerColor: Number,
            clipboardEntryColor: Number,
            genericActiveBackgroundColor: Number,
            genericActiveForegroundColor: Number
        ) : this(
            name,
            isDark,
            backgroundColor.toInt(),
            barColor.toInt(),
            keyboardColor.toInt(),
            keyBackgroundColor.toInt(),
            keyTextColor.toInt(),
            candidateTextColor.toInt(),
            candidateLabelColor.toInt(),
            candidateCommentColor.toInt(),
            altKeyBackgroundColor.toInt(),
            altKeyTextColor.toInt(),
            accentKeyBackgroundColor.toInt(),
            accentKeyTextColor.toInt(),
            keyPressHighlightColor.toInt(),
            keyShadowColor.toInt(),
            popupBackgroundColor.toInt(),
            popupTextColor.toInt(),
            spaceBarColor.toInt(),
            dividerColor.toInt(),
            clipboardEntryColor.toInt(),
            genericActiveBackgroundColor.toInt(),
            genericActiveForegroundColor.toInt()
        )

        fun deriveCustomNoBackground(name: String) = Custom(
            name,
            isDark,
            null,
            backgroundColor,
            barColor,
            keyboardColor,
            keyBackgroundColor,
            keyTextColor,
            candidateTextColor,
            candidateLabelColor,
            candidateCommentColor,
            altKeyBackgroundColor,
            altKeyTextColor,
            accentKeyBackgroundColor,
            accentKeyTextColor,
            keyPressHighlightColor,
            keyShadowColor,
            popupBackgroundColor,
            popupTextColor,
            spaceBarColor,
            dividerColor,
            clipboardEntryColor,
            genericActiveBackgroundColor,
            genericActiveForegroundColor
        )

        fun deriveCustomBackground(
            name: String,
            croppedBackgroundImage: String,
            originBackgroundImage: String,
            brightness: Int = 70,
            cropBackgroundRect: Rect? = null,
            cropBackgroundRotation: Int = 0
        ) = Custom(
            name,
            isDark,
            Custom.CustomBackground(
                croppedBackgroundImage,
                originBackgroundImage,
                brightness,
                cropBackgroundRect,
                cropBackgroundRotation
            ),
            backgroundColor,
            barColor,
            keyboardColor,
            keyBackgroundColor,
            keyTextColor,
            candidateTextColor,
            candidateLabelColor,
            candidateCommentColor,
            altKeyBackgroundColor,
            altKeyTextColor,
            accentKeyBackgroundColor,
            accentKeyTextColor,
            keyPressHighlightColor,
            keyShadowColor,
            popupBackgroundColor,
            popupTextColor,
            spaceBarColor,
            dividerColor,
            clipboardEntryColor,
            genericActiveBackgroundColor,
            genericActiveForegroundColor
        )
    }

    @Parcelize
    data class Monet(
        override val name: String,
        override val isDark: Boolean,
        override val backgroundColor: Int,
        override val barColor: Int,
        override val keyboardColor: Int,
        override val keyBackgroundColor: Int,
        override val keyTextColor: Int,
        override val candidateTextColor: Int,
        override val candidateLabelColor: Int,
        override val candidateCommentColor: Int,
        override val altKeyBackgroundColor: Int,
        override val altKeyTextColor: Int,
        override val accentKeyBackgroundColor: Int,
        override val accentKeyTextColor: Int,
        override val keyPressHighlightColor: Int,
        override val keyShadowColor: Int,
        override val popupBackgroundColor: Int,
        override val popupTextColor: Int,
        override val spaceBarColor: Int,
        override val dividerColor: Int,
        override val clipboardEntryColor: Int,
        override val genericActiveBackgroundColor: Int,
        override val genericActiveForegroundColor: Int
    ) : Theme() {
        constructor(
            isDark: Boolean,
            surfaceContainer: Int,
            surfaceContainerHigh: Int,
            surfaceBright: Int,
            onSurface: Int,
            primary: Int,
            onPrimary: Int,
            secondaryContainer: Int,
            onSurfaceVariant: Int,
        ) : this(
            name = "Monet" + if (isDark) "Dark" else "Light",
            isDark = isDark,
            backgroundColor = surfaceContainer,
            barColor = surfaceContainerHigh,
            keyboardColor = surfaceContainer,
            keyBackgroundColor = surfaceBright,
            keyTextColor = onSurface,
            candidateTextColor = onSurface,
            candidateLabelColor = onSurface,
            candidateCommentColor = onSurfaceVariant,
            altKeyBackgroundColor = secondaryContainer,
            altKeyTextColor = onSurfaceVariant,
            accentKeyBackgroundColor = primary,
            accentKeyTextColor = onPrimary,
            keyPressHighlightColor = onSurface.alpha(if (isDark) 0.2f else 0.12f),
            keyShadowColor = 0x000000,
            popupBackgroundColor = surfaceContainer,
            popupTextColor = onSurface,
            spaceBarColor = surfaceBright,
            dividerColor = surfaceBright,
            clipboardEntryColor = surfaceBright,
            genericActiveBackgroundColor = primary,
            genericActiveForegroundColor = onPrimary
        )

        @OptIn(ExperimentalStdlibApi::class)
        fun toCustom() = Custom(
            name = name + "#" + this.accentKeyBackgroundColor.toHexString(), // Use primary color as identifier
            isDark = isDark,
            backgroundImage = null,
            backgroundColor = backgroundColor,
            barColor = barColor,
            keyboardColor = keyboardColor,
            keyBackgroundColor = keyBackgroundColor,
            keyTextColor = keyTextColor,
            candidateTextColor = candidateTextColor,
            candidateLabelColor = candidateLabelColor,
            candidateCommentColor = candidateCommentColor,
            altKeyBackgroundColor = altKeyBackgroundColor,
            altKeyTextColor = altKeyTextColor,
            accentKeyBackgroundColor = accentKeyBackgroundColor,
            accentKeyTextColor = accentKeyTextColor,
            keyPressHighlightColor = keyPressHighlightColor,
            keyShadowColor = keyShadowColor,
            popupBackgroundColor = popupBackgroundColor,
            popupTextColor = popupTextColor,
            spaceBarColor = spaceBarColor,
            dividerColor = dividerColor,
            clipboardEntryColor = clipboardEntryColor,
            genericActiveBackgroundColor = genericActiveBackgroundColor,
            genericActiveForegroundColor = genericActiveForegroundColor
        )
    }
}
