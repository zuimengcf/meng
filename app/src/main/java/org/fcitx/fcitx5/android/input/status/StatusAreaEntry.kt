/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.status

import android.content.Context
import android.graphics.drawable.Drawable
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.Action
import org.fcitx.fcitx5.android.ui.main.PluginIcons

sealed class StatusAreaEntry(
    val label: String,
    @DrawableRes
    val icon: Int,
    val active: Boolean
) {
    /**
     * 稳定排序键：**不能**用 [label]。
     *
     * 【为什么】label 是给用户看的显示文本，会随状态下变：
     * fcitx 的 ToggleAction::shortText 每次翻转都返回
     * 「表情开 → 表情关」/「表情关 → 表情开」，两串完全不同。
     * 排序存的是键，键一变就查不到旧位置 → 被当成新条目插到最前，
     * 于是「点一下开关，条目就跑到第一个」。
     * 同理，静态条目的 label 取自 R.string，切换语言也会变。
     *
     * 所以排序/存盘一律用本键：
     *  - Android 条目：类型名（插件再加 id），与文案无关；
     *  - Fcitx 条目：action.name，即 registerAction 时的注册名
     *    （如 fcitx-rime-wanxiang-full_shape），与状态无关。
     */
    abstract val orderKey: String

    /**
     * 取本条目要显示的图标。
     *
     * 【为什么统一放在这里】三个消费方（输入法状态格、排序页列表）各自写过一遍
     * 「icon != 0 就拿资源」的判断，加上插件自带图之后每处都要多一个分支。
     * 收敛成一个方法：自带图优先，没有才回退资源 id，两边行为天然一致。
     */
    fun drawable(ctx: Context): Drawable? {
        val a = this as? Android
        val own = a?.iconDrawable
        if (own != null) {
            // 【为什么要 constantState.newDrawable】同一个 Drawable 实例被 setTint
            // 改过颜色后，任何再拿到它的地方都会继承那个颜色。自带图是每格一份
            // 新实例（pluginEntries 每次重建），但排序页与状态区可能在同一帧内
            // 先后取同一个 entry 的图——不隔离就是「一处选中，另一处跟着变色」。
            // newDrawable 复制一份独立实例，mutate 保证上色不写回原图。
            return own.constantState?.newDrawable(ctx.resources)?.mutate() ?: own.mutate()
        }
        return icon.takeIf { it != 0 }?.let { ContextCompat.getDrawable(ctx, it) }
    }

    class Android(
        label: String,
        icon: Int,
        val type: Type,
        active: Boolean = false,
        val pluginId: String? = null,
        /**
         * 插件自带图标（包内 icon.xml 解析出来的 Drawable）。
         *
         * 【为什么要单开一个字段】自有图标是**文件**不是资源，没有资源 id，
         * 而 [icon] 是 `@DrawableRes Int`。若强行把自带图也塞进资源 id 里，
         * 就等于逼宿主在运行时把文件"注册"成资源——做不到。
         * 两个字段并存：[iconDrawable] 非空优先用它，否则回退 [icon]。
         */
        val iconDrawable: Drawable? = null,
        /**
         * 图标是否跟随主题上色（manifest.iconTint，仅对自带图有意义）。
         * 多色自绘图标声明 false，宿主原样显示。
         */
        val iconTint: Boolean = true
    ) : StatusAreaEntry(label, icon, active) {
        enum class Type {
            InputMethod,
            ReloadConfig,
            Keyboard,
            KeyboardPosition,
            ThemeList,
            MessagePhraseCipher,
            Plugin,
            PluginSettings,
            TtsAudio
        }

        // 插件条目共用 Type.Plugin，必须带上 pluginId 才唯一
        override val orderKey: String =
            if (type == Type.Plugin && pluginId != null) "a:plugin:$pluginId" else "a:${type.name}"
    }

    class Fcitx(val action: Action, label: String, icon: Int, active: Boolean) :
        StatusAreaEntry(label, icon, active) {
        /** 注册名稳定；匿名注册的 action 名字是 "$<id>"，同样稳定 */
        override val orderKey: String = "f:" + action.name.ifEmpty { "\$" + action.id }
    }

    companion object {
        /**
         * 构造插件条目：自动处理「自带图标 vs 内置图标」。
         *
         * 【为什么收敛到一处】两个调用方（输入法「更多」面板、主应用排序页）
         * 都要拿到同一种条目，若各自写一遍「先看自带、再查内置」的判定，
         * 迟早有一边忘了更新，表现就是「面板有图、排序页是拼图」。
         */
        fun forPlugin(
            ctx: Context,
            id: String,
            name: String,
            icon: String?,
            enabled: Boolean,
            iconTint: Boolean = true
        ): Android {
            val own = PluginIcons.loadOwn(ctx, id)
            return Android(
                label = name,
                // 自带图没有资源 id：置 0 并靠 iconDrawable 兜住
                icon = if (own != null) 0 else PluginIcons.byName(icon),
                type = Android.Type.Plugin,
                active = enabled,
                pluginId = id,
                iconDrawable = own,
                // 只有「自带图 + 声明不染色」才保持原色；
                // 回退到内置图时必须上色，否则深色主题下就是一块黑。
                iconTint = iconTint || own == null
            )
        }

        private fun drawableFromIconName(icon: String) = when (icon) {
            // androidkeyboard
            "tools-check-spelling" -> R.drawable.ic_baseline_spellcheck_24
            // fcitx5-chinese-addons
            "fcitx-chttrans-active" -> R.drawable.ic_fcitx_status_chttrans_trad
            "fcitx-chttrans-inactive" -> R.drawable.ic_fcitx_status_chttrans_simp
            "fcitx-punc-active" -> R.drawable.ic_fcitx_status_punc_active
            "fcitx-punc-inactive" -> R.drawable.ic_fcitx_status_punc_inactive
            "fcitx-fullwidth-active" -> R.drawable.ic_fcitx_status_fullwidth_active
            "fcitx-fullwidth-inactive" -> R.drawable.ic_fcitx_status_fullwidth_inactive
            "fcitx-remind-active" -> R.drawable.ic_fcitx_status_prediction_active
            "fcitx-remind-inactive" -> R.drawable.ic_fcitx_status_prediction_inactive
            // fcitx5-unikey
            "document-edit" -> R.drawable.ic_baseline_edit_24
            "character-set" -> R.drawable.ic_baseline_text_format_24
            "edit-find" -> R.drawable.ic_baseline_search_24
            // fallback
            "" -> 0
            else -> {
                if (icon.endsWith("-inactive")) {
                    R.drawable.ic_baseline_code_off_24
                } else {
                    R.drawable.ic_baseline_code_24
                }
            }
        }

        fun fromAction(it: Action): Fcitx {
            val active = it.icon.endsWith("-active") || it.isChecked
            return Fcitx(it, it.shortText, drawableFromIconName(it.icon), active)
        }
    }
}
