/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.utils

import android.content.Context
import android.graphics.drawable.Drawable
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceScreen
import androidx.preference.PreferenceViewHolder
import splitties.resources.drawable
import splitties.resources.styledColor

fun PreferenceScreen.addCategory(title: String, block: PreferenceCategory.() -> Unit) {
    val category = PreferenceCategory(context).apply {
        setTitle(title)
    }
    addPreference(category)
    block.invoke(category)
}

fun PreferenceScreen.addCategory(@StringRes title: Int, block: PreferenceCategory.() -> Unit) {
    addCategory(context.getString(title), block)
}

fun Preference.setup(
    title: String,
    summary: String? = null,
    @DrawableRes icon: Int? = null,
    onClick: (() -> Unit)? = null
) {
    isSingleLineTitle = false
    setTitle(title)
    setSummary(summary)
    if (icon == null) {
        isIconSpaceReserved = false
    } else {
        setIcon(context.drawable(icon)?.apply {
            setTint(context.styledColor(android.R.attr.colorControlNormal))
        })
    }
    onClick?.also {
        setOnPreferenceClickListener { _ ->
            it.invoke()
            true
        }
    }
}

fun PreferenceGroup.addPreference(
    title: String,
    summary: String? = null,
    @DrawableRes icon: Int? = null,
    onClick: (() -> Unit)? = null
) {
    addPreference(Preference(context).apply { setup(title, summary, icon, onClick) })
}

/**
 * 同上，但图标直接给 Drawable 实例。
 *
 * 【为什么必须单开一个重载】插件图标可以是「插件包里自带的 icon.xml」，
 * 它没有资源 id，只有解析出来的 Drawable（见 PluginIcons）。老重载只收
 * `@DrawableRes Int`，遇到自带图标就只能丢图标或退回默认图——那是假的「支持自绘」。
 * 两套图标走同一个视觉处理（统一 setTint 到 colorControlNormal），
 * 深色/浅色主题下表现一致。
 */
fun PreferenceGroup.addPreference(
    title: String,
    summary: String? = null,
    icon: Drawable?,
    onClick: (() -> Unit)? = null
) {
    addPreference(Preference(context).apply {
        setup(title, summary, null, onClick)
        setIcon(icon?.apply {
            setTint(context.styledColor(android.R.attr.colorControlNormal))
        })
    })
}

/** 同上，但返回创建的 Preference——保存设置后就地更新 summary 用（不重建整屏） */
fun PreferenceGroup.addPreferenceEx(
    title: String,
    summary: String? = null,
    onClick: (() -> Unit)? = null
): Preference {
    val p = Preference(context).apply { setup(title, summary, null, onClick) }
    addPreference(p)
    return p
}

fun PreferenceGroup.addPreference(
    @StringRes title: Int,
    summary: String,
    @DrawableRes icon: Int? = null,
    onClick: (() -> Unit)? = null
) {
    addPreference(context.getString(title), summary, icon, onClick)
}

fun PreferenceGroup.addPreference(
    @StringRes title: Int,
    @StringRes summary: Int? = null,
    @DrawableRes icon: Int? = null,
    onClick: (() -> Unit)? = null
) {
    addPreference(context.getString(title), summary?.let(context::getString), icon, onClick)
}

class LongClickPreference(context: Context) : Preference(context) {
    private var onLongClick: (() -> Unit)? = null

    fun setOnPreferenceLongClickListener(callback: (() -> Unit)? = null) {
        onLongClick = callback
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.itemView.setOnLongClickListener {
            onLongClick?.invoke()
            true
        }
    }
}

fun PreferenceGroup.addPreference(
    @StringRes title: Int,
    @StringRes summary: Int? = null,
    @DrawableRes icon: Int? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    addPreference(LongClickPreference(context).apply {
        setup(context.getString(title), summary?.let { context.getString(it) }, icon, onClick)
        setOnPreferenceLongClickListener(onLongClick)
    })
}
