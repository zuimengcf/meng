/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.status

import androidx.annotation.DrawableRes
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.Action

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

    class Android(
        label: String,
        icon: Int,
        val type: Type,
        active: Boolean = false,
        val pluginId: String? = null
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
