/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import android.content.Context
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.data.theme.CustomThemeSerializer
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeFilesManager
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemeMarket
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 键盘主题包：把 `.meng` 当主题 zip 装进 `ThemeManager`。
 *
 * ===== 为什么不直接让用户选 .zip =====
 *
 * 主题本来就是要 zip 的，用户从群里下到一个 `梦幻紫.zip` 直接导入也能用。
 * 但那样分发有三个问题，正是 `.meng` 这个容器存在的理由：
 *
 *   ① **文件名不可信**。`theme.zip` 里装的可能是任意东西，用户装之前没法判断。
 *      `.meng` 里有一份 `pack.json` 说明「我是主题、我叫什么、版本多少」，
 *      装之前就能在确认框里读出来。
 *   ② **没有版本概念**。改一版主题只能靠「再发一次文件，用户自己记得删旧的」。
 *   ③ **没有校验入口**。`.meng` 走的是统一的准入链路，将来加签名/指纹
 *      只改一处，而不是给每种内容各留一条路。
 *
 * ===== 与 ThemeFilesManager 的接缝 =====
 *
 * `importTheme` 的判据是「解开后找第一个 .json 当主题定义」。我们的
 * `pack.json` 也在同一层，会跟它抢这一次查找（见 [MENG_PACK_MANIFEST] 注释）。
 * 所以这里**不把原包直接丢过去**，而是先把它重打成一份「只剩主题文件」的
 * zip——把 pack.json 拆出来单独解析。代价是一次内存内的重打包（主题包
 * 通常几十 KB 到几 MB），换来两条链路的判据都保持单一。
 */
object MengThemePack {

    /** 主题包安装结果（与插件安装结果同构，UI 可复用提示链） */
    data class Result(
        val success: Boolean,
        val themeName: String? = null,
        val displayName: String? = null,
        val versionText: String? = null,
        val error: String? = null,
        /** true = 新装；false = 覆盖了同名旧主题 */
        val firstInstall: Boolean = false,
    )

    /**
     * 读主题包的声明，不落盘（装之前给用户看一眼「这是什么」）。
     *
     * @return 解析失败返回 null（缺 pack.json / id 非法）
     */
    fun peek(file: File): MengPackManifest? = runCatching {
        ZipFile(file).use { zip ->
            val e = zip.getEntry(MENG_PACK_MANIFEST) ?: return null
            val o = JSONObject(zip.getInputStream(e).bufferedReader().use { it.readText() })
            val id = o.optString("id", "").trim()
            if (id.isEmpty() || !ID_OK.matches(id)) return null
            MengPackManifest(
                id = id,
                name = o.optString("name", "").ifEmpty { id },
                versionText = o.optString("version", ""),
                parent = null,
            )
        }
    }.getOrNull()

    private val ID_OK = Regex("^[A-Za-z0-9_-]+$")

    /**
     * 安装主题包并把主题写进 [ThemeManager]。
     *
     * @param apply true = 装完立刻应用（用户是冲着「我想用这个主题」来的）
     */
    fun install(file: File, ctx: Context, apply: Boolean = true): Result = runCatching {
        val meta = peek(file) ?: return Result(false, error = "主题包缺少 $MENG_PACK_MANIFEST 或 id 非法")

        // 重打包一份「纯主题」zip：踢掉 pack.json，其余原样保留。
        //
        // 【为什么保留条目顺序】importTheme 找 json 时取第一个命中的。主题 zip
        // 里只有一个主题 json（导入时导出的就那一份），踢掉 pack.json 后
        // 「第一个 json」必然就是它——不需要猜，也不会因为条目顺序变化而时好时坏。
        val pure = ByteArrayOutputStream()
        ZipOutputStream(pure).use { out ->
            ZipFile(file).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.isDirectory) continue
                    if (entry.name == MENG_PACK_MANIFEST) continue
                    // 主题 zip 的条目名不许带路径：导出侧（exportTheme）写的是
                    // `<name>.json` 与两张图片，全是平铺的。带路径的条目说明
                    // 这个包不是按主题格式打的，继续往下走只会在解码时炸得更晚。
                    if (entry.name.contains('/') || entry.name.contains('\\')) {
                        return Result(false, error = "主题包内含路径条目：${entry.name}")
                    }
                    out.putNextEntry(ZipEntry(entry.name))
                    zip.getInputStream(entry).use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        }
        val bytes = pure.toByteArray()
        // 同名主题是否已存在：importTheme 对**内置主题名**会直接抛「名称冲突」，
        // 对自定义主题则是覆盖。这里先探一次，好把「新装/更新」如实回报给 UI。
        val existingBefore = readThemeName(bytes)?.let { ThemeManager.getTheme(it) as? Theme.Custom }

        val (_, theme, _) = ThemeFilesManager
            .importTheme(ByteArrayInputStream(bytes))
            .getOrThrow()
        ThemeManager.saveTheme(theme)
        ThemeManager.refreshThemes()
        if (apply) {
            // 与应用主题页同一个入口：跟随系统时同步写亮/暗两档，
            // 否则只改普通模式。自己写一遍 setNormalModeTheme 会让
            // 「开了跟随系统」的用户装完主题却看不出变化。
            org.fcitx.fcitx5.android.data.theme.ThemeMarket.applyTheme(theme)
        }
        Result(
            success = true,
            themeName = theme.name,
            displayName = meta.name,
            versionText = meta.versionText.ifEmpty { null },
            firstInstall = existingBefore == null,
        )
    }.getOrElse { e ->
        // 中文错误直出，不吞成 "null"：主题导入最常见的失败是「json 里名字和
        // 内置主题撞了」与「缺背景图」，两种都必须让用户看懂，否则他只能反复重试。
        Result(false, error = e.message ?: "主题包解析失败")
    }

    /** 只读出主题 json 里的 name 字段（不落盘，用来判「同名已装」） */
    private fun readThemeName(bytes: ByteArray): String? = runCatching {
        java.util.zip.ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                if (e.isDirectory || !e.name.endsWith(".json", ignoreCase = true)) continue
                // 与 importTheme 同一套解码器（含版本迁移），不自己读 JSONObject：
                // 主题 json 的字段名会随版本改名，用 CustomThemeSerializer 解码才
                // 与真正安装时看到的 name 一致。手写 optString("name") 在旧格式上
                // 会读到 null，于是「已装」被判成「新装」，UI 上的 A→B 就成了假话。
                val text = zin.readBytes().toString(Charsets.UTF_8)
                return@runCatching Json
                    .decodeFromString(CustomThemeSerializer.WithMigrationStatus, text)
                    .first.name
            }
            null
        }
    }.getOrNull()

    /**
     * 卸载主题包（等价于删掉那个自定义主题）。
     *
     * 【为什么按 themeName 而不是 packId】主题装进 ThemeManager 之后就只剩
     * 「主题名」这一个身份了——ThemeFilesManager 落盘的文件名就是 `<name>.json`。
     * packId 只在「这个包是谁发的」这一层有意义，卸载时用不上。
     */
    fun uninstall(themeName: String): Boolean = runCatching {
        if (ThemeManager.getTheme(themeName) !is Theme.Custom) return false
        ThemeManager.deleteTheme(themeName)
        ThemeManager.refreshThemes()
        true
    }.getOrDefault(false)
}