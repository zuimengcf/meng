/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.prefs

import androidx.preference.PreferenceScreen
import java.util.ConcurrentModificationException
import org.fcitx.fcitx5.android.utils.WeakHashSet

abstract class ManagedPreferenceProvider {

    fun interface OnChangeListener {
        fun onChange(key: String)
    }

    private val _managedPreferences: MutableMap<String, ManagedPreference<*>> = mutableMapOf()

    private val _managedPreferencesUi: MutableList<ManagedPreferenceUi<*>> = mutableListOf()

    val managedPreferences: Map<String, ManagedPreference<*>>
        get() = _managedPreferences

    val managedPreferencesUi: List<ManagedPreferenceUi<*>>
        get() = _managedPreferencesUi

    open fun createUi(screen: PreferenceScreen) {

    }

    private val onChangeListeners = WeakHashSet<OnChangeListener>()

    fun registerOnChangeListener(listener: OnChangeListener) {
        onChangeListeners.add(listener)
    }

    fun unregisterOnChangeListener(listener: OnChangeListener) {
        onChangeListeners.remove(listener)
    }

    fun fireChange(key: String) {
        val preference = _managedPreferences[key] ?: return
        // WeakHashSet 底层是 WeakHashMap：直接 forEach 时若中途有键被 GC 清掉，
        // 迭代器会抛 ConcurrentModificationException（WeakHashMap$HashIterator.nextEntry）。
        // 先拍快照再遍历，遍历时再被清也不影响。
        snapshotOf(onChangeListeners).forEach {
            runCatching { it.onChange(key) }
        }
        preference.fireChange()
    }

    /** 把弱引用集拍成强引用快照（遍历期间不会被 GC 改结构）。 */
    private fun <T> snapshotOf(set: Set<T>): List<T> = try {
        ArrayList(set)
    } catch (e: ConcurrentModificationException) {
        emptyList()
    }

    fun ManagedPreferenceUi<*>.registerUi() {
        _managedPreferencesUi.add(this)
    }

    fun ManagedPreference<*>.register() {
        _managedPreferences[key] = this
    }

}