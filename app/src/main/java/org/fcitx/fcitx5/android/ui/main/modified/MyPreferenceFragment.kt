/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.modified

import android.os.Bundle
import android.view.View
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen

abstract class MyPreferenceFragment : PreferenceFragmentCompat() {

    /**
     * 视图销毁期间收到的 [preferenceScreen]，等视图重建后再应用。
     *
     * 配套 [setPreferenceScreen] 使用，用于挡住「视图已销毁后仍去绑 adapter」的崩溃。
     */
    private var pendingScreen: PreferenceScreen? = null

    /**
     * 视图是否至少建过一次。
     *
     * 【为什么需要它】必须区分两种「没有视图」的处境：
     *  - **还没建视图**（`onCreatePreferences` 阶段）：此时设置 preferenceScreen
     *    是正常且必须的，否则 `onViewCreated` 里 `mHavePrefs` 为 false，
     *    列表永远不绑定，界面一片空白。
     *  - **建过又销毁**（用户离开页面）：此时再设置就会崩，必须推迟。
     * 用 `view != null` 分不出这两者，所以自己记一个标志。
     */
    private var hasBeenShownOnce = false

    /**
     * 拦截所有对 `preferenceScreen` 的赋值，避免「视图已销毁后仍去绑定」的崩溃。
     *
     * ## 崩溃是怎么发生的
     *
     * `PreferenceFragmentCompat` 内部：
     * ```
     * void bindPreferences() {
     *     if (getPreferenceScreen() != null) {
     *         getListView().setAdapter(...);   // ← getListView() 可能是 null
     *     }
     * }
     * ```
     * `mList` 在 `onCreateView` 里赋值、在 `onDestroyView` 里置 null。
     * `setPreferenceScreen()` 在初始化完成后会 `postBindPreferences()` 投一条
     * Handler 消息去调 `bindPreferences()`；`onDestroyView` 会移除**当时**排队的
     * 消息，所以那条路径本身是防住的。
     *
     * 漏洞在时序的另一半：**消息是在 `onDestroyView` 之后才投出来的**。
     * 本项目多个页面在 `lifecycleScope`（Fragment 生命周期，不是 viewLifecycleOwner）
     * 里异步给 preferenceScreen 赋值——设置页要等 `fcitx.runOnReady` 拿配置、
     * 插件页要等磁盘扫描完。用户点进设置、配置还没回来就返回或切走，视图已经销毁
     * （mList = null），协程随后才恢复并赋值 → 投消息 → `bindPreferences()` →
     * `getListView()` 为 null → NullPointerException。
     *
     * ## 修法
     *
     * 视图已销毁时就只记下来、不调 super；等视图重建（`onViewCreated`）时补上。
     * 既不会往已销毁的视图绑 adapter，也不丢更新——用户回来看到的是最新数据，
     * 而不是卡在「加载中」。
     *
     * 【为什么不改成 viewLifecycleOwner.lifecycleScope】那要逐个改调用点，且会把
     * 「扫插件列表」「等引擎就绪」这类本就该跨视图存活的活一起取消掉。在唯一的
     * 赋值入口兜住，覆盖全部子类（插件页、设置页、详情页…），不改变任何加载策略。
     */
    override fun setPreferenceScreen(preferenceScreen: PreferenceScreen?) {
        if (PreferenceScreenGate.shouldDefer(hasBeenShownOnce, view != null)) {
            pendingScreen = preferenceScreen
            return
        }
        super.setPreferenceScreen(preferenceScreen)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // 先把攒下的屏幕交给 super：**必须**在 super.onViewCreated 之前，
        // 因为 super 会读 mHavePrefs 决定要不要 bindPreferences()；
        // 晚一步的话这一帧就是空白列表，要等到下一次赋值才出现内容。
        pendingScreen?.let { p ->
            pendingScreen = null
            super.setPreferenceScreen(p)
        }
        hasBeenShownOnce = true
        super.onViewCreated(view, savedInstanceState)
    }

    override fun onDestroyView() {
        // 丢弃攒下的屏幕：视图销毁后留着没有意义（若 Fragment 真的回来，
        // 页面自己会在 onViewCreated 里重新生成内容）。
        pendingScreen = null
        super.onDestroyView()
    }

    @Suppress("DEPRECATION")
    override fun onDisplayPreferenceDialog(preference: Preference) {
        if (parentFragmentManager.findFragmentByTag(javaClass.name) != null) return
        val f = when (preference) {
            is EditTextPreference -> MyEditTextPreferenceDialogFragment.newInstance(preference.key)
            is ListPreference -> MyListPreferenceDialogFragment.newInstance(preference.key)
            else -> return super.onDisplayPreferenceDialog(preference)
        }
        f.setTargetFragment(this, 0)
        f.show(parentFragmentManager, javaClass.name)
    }
}