/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager

/**
 * 【实验性】图片分享接收器：其它 App「分享」图片给本应用 → 存入剪贴板库。
 *
 * 【场景】很多 App 的图片不能复制（微信/QQ 长按只有转发/收藏），但都能分享。
 * 用户在聊天 App 里长按图片 → 分享 → 选「梦输入法」→ 图片落进剪贴板库，
 * 回到识图面板（ctx.clipboardImages）就能用——与「系统复制图片」「文件选择器导入」
 * 三条入口汇入同一条通道，识图插件零特判。
 *
 * 只声明图片类型（mimeType 见 manifest）：文本分享已有系统剪贴板捕获，无需重复入口。
 *
 * 透明 Activity：处理完（或失败）立即 finish 回到发起分享的应用。
 */
class ShareReceiverActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri: Uri? = if (intent?.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        } else null
        if (uri == null) {
            Toast.makeText(this, "没有收到图片", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        lifecycleScope.launch {
            val ok = ClipboardManager.importImageFromUri(uri) != null
            Toast.makeText(
                this@ShareReceiverActivity,
                if (ok) "图片已存入剪贴板库，回到识图面板即可使用" else "图片导入失败（不是图片或读取失败）",
                Toast.LENGTH_SHORT
            ).show()
            setResult(Activity.RESULT_OK)
            finish()
        }
    }
}