/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.modified

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `preferenceScreen` 赋值时机判定测试。
 *
 * 对应一个线上崩溃：
 * ```
 * java.lang.NullPointerException: Attempt to invoke virtual method
 *   'void androidx.recyclerview.widget.RecyclerView.setAdapter(...)'
 *   on a null object reference
 *     at androidx.preference.PreferenceFragmentCompat.bindPreferences
 * ```
 * 成因是「视图已销毁（mList = null）之后，协程才回来给 preferenceScreen 赋值，
 * 触发了 postBindPreferences()」。这组测试把修复点的判定钉死。
 */
class PreferenceScreenGateTest {

    /** 正常显示中：直接设，不推迟 */
    @Test
    fun whileViewAliveAppliesImmediately() {
        assertFalse(PreferenceScreenGate.shouldDefer(hasBeenShownOnce = true, viewAlive = true))
    }

    /**
     * 视图已销毁、页面还活着：**必须推迟**。
     *
     * 这就是崩溃那一条路：用户离开设置页 → `onDestroyView` 把 mList 置 null →
     * `withLoadingDialog` 里等 `runOnReady` 的协程这时才恢复并赋值 →
     * 若直接交给 super 就会 `getListView().setAdapter(...)` → NPE。
     */
    @Test
    fun afterViewDestroyedDefers() {
        assertTrue(PreferenceScreenGate.shouldDefer(hasBeenShownOnce = true, viewAlive = false))
    }

    /**
     * `onCreatePreferences` 阶段（视图还没建）：**不能推迟**。
     *
     * 【为什么这条和上面那条同样重要】这两个输入都是「没有视图」，但处境相反：
     * 推迟了会让 `onViewCreated` 读到的 mHavePrefs 为 false，于是
     * `bindPreferences()` 根本不被调用——列表永远空白，而且没有任何报错。
     * 修一个崩溃时顺手造出一个「静默空白页」是最容易犯的错，所以单独测。
     */
    @Test
    fun beforeFirstViewAppliesImmediately() {
        assertFalse(PreferenceScreenGate.shouldDefer(hasBeenShownOnce = false, viewAlive = false))
    }

    /** 理论不会出现的组合，按「不推迟」处理（保持与从未建过视图一致） */
    @Test
    fun shownFlagFalseWithAliveViewAppliesImmediately() {
        assertFalse(PreferenceScreenGate.shouldDefer(hasBeenShownOnce = false, viewAlive = true))
    }
}