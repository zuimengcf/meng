/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import org.fcitx.fcitx5.android.utils.appContext
import java.io.File

/**
 * 人设（persona）：独立文件，不写死在代码里。
 *
 * ## 为什么是文件而不是常量
 *
 * 人设是要反复改的东西（换个性格、改一段口吻、临时加条禁忌），写进 Kotlin 常量或
 * manifest 就等于每次改都要重新编译一个 APK——这不成话。所以正文全部放在
 * `persona.md` 里，改文件即生效，连设置页都不用进。
 *
 * ## 读哪几个位置（按优先级）
 *
 * 1. `Android/data/<pkg>/files/ai-assistant/persona.md` —— 外置目录，文件管理器可直接改
 * 2. `files/plugins/ai-assistant/persona.md` —— 与 store.json 同一处，跟插件数据放一起
 * 3. 设置项 `personaDoc` —— 兜底：不想碰文件系统时，在「插件设置 → AI 助手」里填
 *
 * 前面有内容就不再往后看：文件存在即以文件为准，避免「设置了但没生效」的歧义。
 */
internal object AiPersona {
    private const val FILE_NAME = "persona.md"
    /** 上限：人设是基调不是正文，超过这个字数说明放错地方了（该放进 chatPrompt） */
    private const val MAX_CHARS = 4000

    /** 按优先级列出候选文件（不检查存在性） */
    private fun candidates(): List<File> = listOfNotNull(
        runCatching {
            appContext.getExternalFilesDir(null)?.let { File(File(it, AiConst.PLUGIN_ID), FILE_NAME) }
        }.getOrNull(),
        runCatching { File(AiContext.pluginDir(), FILE_NAME) }.getOrNull(),
    )

    /** 设置项 `personaDoc` 的内容（文件也不存在时的兜底） */
    private fun inlineOf(inline: String): String = inline.trim()

    /** 随 APK 带一份默认人设（assets/ai/persona.md），用户没建文件时用它 */
    private fun assetText(): String = runCatching {
        appContext.assets.open("ai/$FILE_NAME").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrDefault("")

    /** 随 APK 带的那份默认人设原文（面板「默认提示词」页展示用；读不到返回空串） */
    fun defaultText(): String = assetText().trim()

    /** 当前生效的人设文件（找不到返回 null） */
    fun file(): File? = candidates().firstOrNull { it.isFile && it.length() > 0L }

    /**
     * 取人设正文：文件 → 设置项 → assets 默认，取到第一个非空的。
     *
     * @param inline 设置项 `personaDoc` 的内容
     * @return 空串 = 没有人设，调用方不注入任何段落
     */
    fun text(inline: String): String {
        val fromFile = file()?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            ?.trim().orEmpty()
        val raw = fromFile.ifEmpty { inlineOf(inline) }.ifEmpty { assetText().trim() }
        if (raw.isEmpty()) return ""
        return if (raw.length > MAX_CHARS) raw.take(MAX_CHARS) + "\n…（人设过长已截断）" else raw
    }
}
