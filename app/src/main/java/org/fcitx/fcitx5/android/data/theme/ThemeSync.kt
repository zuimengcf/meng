/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.content.Context
import io.localsync.files.FolderSpec
import org.fcitx.fcitx5.android.utils.appContext
import java.io.File

/**
 * 主题文件 ↔ localsync 的桥。
 *
 * 主题就是 `files/theme/` 这个目录：每个主题一份 `<name>.json`，外加它引用的
 * 背景图（`-cropped.png` / `-src.webp`）和键盘布局（`Text-layout.json` 等）。
 * 这里把整棵目录挂成一个同步文件夹集合，两台设备之间按文件 LWW 搬运，
 * 装/改/删主题在另一台设备上自动跟着变。
 *
 * 约定：
 * - folder id 固定 `theme`，集合名 `folder:theme`，所有设备一致；
 * - 只排除 localsync 自己的冲突副本（`*.sync-conflict-*`）与临时文件；
 * - 单文件上限 32MB（背景图最大也就几 MB，留足余量）。
 */
object ThemeSync {
    const val FOLDER_ID = "theme"
    const val FOLDER_COLLECTION = "folder:$FOLDER_ID"
    const val MAX_FILE_BYTES = 32L * 1024 * 1024

    private const val PREFS = "theme_sync"
    private const val KEY_ENABLED = "enabled"

    private val OFF_FILTERS = listOf("*")
    private val FILTERS = listOf(
        "*.sync-conflict-*",
        ".temp",
        ".lstmp-*",
        // 换 appId 后内核元数据目录由 `.localsync` 改为 `.ls-mengime`，
        // 旧目录不再内置忽略，显式排掉以免把残留的 pending 暂存同步出去。
        ".localsync",
    )

    /** 主题文件目录（与 [ThemeFilesManager] 的 `dir` 是同一个路径）。 */
    fun themeDir(context: Context = appContext): File =
        File(context.getExternalFilesDir(null), "theme").also { it.mkdirs() }

    private fun prefs(context: Context = appContext) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context = appContext): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(enabled: Boolean, context: Context = appContext) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    private fun filters(context: Context = appContext): List<String> =
        if (isEnabled(context)) FILTERS else OFF_FILTERS

    fun folderSpec(context: Context = appContext): FolderSpec = FolderSpec(
        id = FOLDER_ID,
        root = themeDir(context),
        filters = filters(context),
        maxFileSize = MAX_FILE_BYTES,
    )

    /**
     * 对端主题文件已落到本机 theme 目录（localsync 回调，在 IO 线程）。
     *
     * 只做一件事：刷新 [ThemeManager] 的内存列表并让活动主题重算
     * （[ThemeManager.refreshThemes]）。主题文件变了，键盘布局 revision 也作废，
     * 下次键盘刷新时按新主题重建。
     */
    fun onFolderChanged() {
        runCatching {
            ThemeManager.refreshThemes()
            org.fcitx.fcitx5.android.input.keyboard.config.KeyboardLayoutLoader.invalidate()
        }.onFailure { timber.log.Timber.w(it, "theme sync: refresh failed") }
    }
}
