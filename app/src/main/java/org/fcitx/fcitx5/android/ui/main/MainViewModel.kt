/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.utils.appContext

class MainViewModel : ViewModel() {

    enum class ButtonMode { NONE, EDIT, DELETE }

    val toolbarTitle = MutableLiveData(appContext.getString(R.string.app_name))

    val toolbarShadow = MutableLiveData(true)

    val toolbarButton = MutableLiveData(ButtonMode.NONE)

    /**
     * fcitx 连接：**首次真正用到时才建立**，不是构造时就建。
     *
     * 【为什么必须惰性】FcitxDaemon.connect() 在引擎处于 STOPPED 时会直接
     * `realFcitx.start()`，start 会走到 nativeStartup()：
     *   DataManager.sync() → rime rimeStart(false) → api_->start_maintenance(false)
     * 于是**仅仅打开主应用**就会把引擎拉起来，中州韵随即扫描配置目录、
     * 重新生成 build/ 缓存 —— 用户看到的就是「什么都没做，输入方案却在重新部署」。
     * MainViewModel 由 MainActivity 的 by viewModels() 立刻实例化，非惰性字段
     * 当场求值，所以以前凡进主界面必触发一次。
     *
     * 纯浏览类页面（插件列表、主题列表、关于…）一行 fcitx 代码都不碰，
     * 不需要为它们付这个代价。改成按需连接后，只有真正读写 fcitx 的页面
     * （拼音词典、自定义短语、高级设置等）才会拉起引擎。
     *
     * 【线程安全】主应用侧只在主线程访问，不需要额外加锁。
     */
    private var fcitxConn: FcitxConnection? = null
    /** 本次 ViewModel 生命周期内是否真的连过 fcitx（未连过就不该 disconnect，也不该 save） */
    val hasFcitx: Boolean get() = fcitxConn != null
    val fcitx: FcitxConnection
        get() = fcitxConn ?: FcitxDaemon.connect(javaClass.name).also { fcitxConn = it }

    fun setToolbarTitle(title: String) {
        toolbarTitle.value = title
    }

    fun enableToolbarShadow() {
        toolbarShadow.value = true
    }

    fun disableToolbarShadow() {
        toolbarShadow.value = false
    }

    override fun onCleared() {
        // 没连接过就别 disconnect —— 那会让 FcitxDaemon 认为少了一个客户，
        // 在最后一个客户离开时把引擎停掉，平白多一次启停。
        if (fcitxConn != null) FcitxDaemon.disconnect(javaClass.name)
    }
}