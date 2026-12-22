/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2023 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.utils

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Parcelable
import android.provider.DocumentsContract
import androidx.annotation.RequiresApi
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.provider.FcitxDataProvider

inline fun <reified T : Parcelable> Intent.parcelable(key: String): T? {
    // https://issuetracker.google.com/issues/240585930#comment6
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        getParcelableExtra(key, T::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(key) as? T
    }
}

inline fun <reified T : Parcelable> Intent.parcelableArray(key: String): Array<T>? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        getParcelableArrayExtra(key, T::class.java)
    } else {
        @Suppress("DEPRECATION", "UNCHECKED_CAST")
        getParcelableArrayExtra(key) as? Array<T>
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
fun buildPrimaryStorageIntent(path: String = ""): Intent {
    val initialUri = appContext.storageManager.primaryStorageVolume.createOpenDocumentTreeIntent()
        .parcelable<Uri>(DocumentsContract.EXTRA_INITIAL_URI)!!
    val uri = Uri.Builder()
        .scheme(initialUri.scheme)
        .authority(initialUri.authority)
        .encodedPath(
            initialUri.path!!.replaceFirst("/root/", "/document/") +
                    Uri.encode(":Android/data/${BuildConfig.APPLICATION_ID}/files/$path")
        ).build()
    return Intent(Intent.ACTION_VIEW, uri)
}

fun buildDocumentsProviderIntent(): Intent {
    val uri = DocumentsContract.buildRootUri("${BuildConfig.APPLICATION_ID}.provider", FcitxDataProvider.ROOT_RIME)
    return Intent(Intent.ACTION_VIEW, uri)
}

/**
 * 直接跳到某个插件在文件管理器里的目录。
 *
 * 【为什么给插件单独一个入口】插件目录是第二个根，用户从「梦输入法」根逐层点进去
 * 也能找到，但那条路径是 `plugins/<id>`——在插件数据页看到「TeleBox 占 3.2 MB」
 * 之后还要自己记住 id 再去文件管理器翻，是没必要的往返。
 */
fun buildPluginDirIntent(pluginId: String): Intent {
    val uri = DocumentsContract.buildDocumentUri(
        "${BuildConfig.APPLICATION_ID}.provider",
        "${FcitxDataProvider.ROOT_PLUGINS}:$pluginId"
    )
    return Intent(Intent.ACTION_VIEW, uri)
}
