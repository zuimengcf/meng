/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import org.fcitx.fcitx5.android.plugin.MENG_PACK_MANIFEST
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 主题分享 / 导出：把主题打成一个 `.meng`（= 主题 zip + pack.json 清单），
 * 供用户发给别人或自己备份。与站点上的 .meng 主题包是同一个格式。
 */
object ThemeExport {

    /** 导出成 `.meng` 字节（IO 线程调用）。 */
    fun toMengBytes(theme: Theme.Custom): ByteArray {
        // 先走已有的 exportTheme 出标准主题 zip，再套一层写 pack.json
        val inner = ByteArrayOutputStream()
        ThemeFilesManager.exportTheme(theme, inner).getOrThrow()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(MENG_PACK_MANIFEST))
            val packId = "theme_" + theme.name.lowercase()
                .replace(Regex("[^a-z0-9_-]"), "_")
                .ifEmpty { "theme" }
            zip.write(
                ("{\n  \"type\": \"theme\",\n  \"id\": \"$packId\",\n  \"name\": \"${theme.name}\"\n}\n")
                    .toByteArray(Charsets.UTF_8)
            )
            zip.closeEntry()
            ZipInputStream(inner.toByteArray().inputStream()).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    if (e.isDirectory) continue
                    zip.putNextEntry(ZipEntry(e.name))
                    zin.copyTo(zip)
                    zip.closeEntry()
                }
            }
        }
        return out.toByteArray()
    }

    /** 直接写到文件（IO 线程调用）。 */
    fun writeMeng(theme: Theme.Custom, dest: File): Boolean = runCatching {
        dest.outputStream().use { it.write(toMengBytes(theme)) }
        true
    }.getOrDefault(false)

    /** 写到输出流（IO 线程调用）。 */
    fun writeMeng(theme: Theme.Custom, dest: OutputStream): Boolean = runCatching {
        dest.write(toMengBytes(theme))
        true
    }.getOrDefault(false)
}