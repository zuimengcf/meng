/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.modified

/**
 * `preferenceScreen` 赋值时机的判定——纯逻辑，可离线单测。
 *
 * 抽出来是因为真正的 bug 只在「视图已销毁 + 协程稍后回来赋值」这个时序窗口里
 * 触发，而那需要 Android 运行时（Fragment 生命周期、Handler、RecyclerView）。
 * 本地 JVM 单测没有 Robolectric，跑不起那段；但判定本身只有两个布尔输入，
 * 完全可以在这里钉死。
 */
object PreferenceScreenGate {

    /**
     * 这次赋值是否必须推迟到视图重建之后。
     *
     * @param hasBeenShownOnce 这个 Fragment 是否已经建过视图
     * @param viewAlive        此刻视图是否还在（`view != null`）
     *
     * ## 四种组合
     *
     * | hasBeenShownOnce | viewAlive | 处境 | 结论 |
     * |---|---|---|---|
     * | false | false | `onCreatePreferences` 阶段，视图还没建 | **直接设** |
     * | false | true  | 理论不会出现 | 直接设 |
     * | true  | true  | 正常显示中 | 直接设 |
     * | true  | false | **视图已销毁，但页面还活着** | **必须推迟** |
     *
     * 只有最后一行是崩溃的入口。
     *
     * ## 为什么「还没建视图」不能推迟
     *
     * `onCreatePreferences` 在 `onCreateView` **之前**调用，那时本来就没有视图。
     * 若把它也推迟，`PreferenceFragmentCompat.onViewCreated` 里读到的 `mHavePrefs`
     * 是 false，就**不会**调 `bindPreferences()`——结果不是崩溃，而是列表永远空白。
     * 这比崩溃更难查（没有堆栈，只是「设置页什么都没有」）。
     */
    fun shouldDefer(hasBeenShownOnce: Boolean, viewAlive: Boolean): Boolean =
        hasBeenShownOnce && !viewAlive
}