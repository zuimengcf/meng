/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * 主题批量导入：一个 zip 容器里可以塞多个 `.meng` / `.zip` 主题包，一次全装。
 *
 * 与插件侧的 `PluginHost.installMengOrZip` 同一套思路（对齐「批量容器」心智），
 * 但主题的落盘走 [ThemeFilesManager.importTheme]，所以这里只做「拆包 → 逐个喂」：
 *
 *   - 容器 zip 内有 `.meng` / `.zip` 条目 → 逐个解出来当主题包导入（批量）
 *   - 容器 zip 内没有这些条目 → 它自己就是单个主题包（旧行为，原样导入）
 *
 * 每个条目的成败分别记录，一个坏包不会拖累其余（和插件批量一致）。
 */
object ThemeBatchImport {

    /** 单条目导入结果 */
    data class Item(
        val sourceName: String,
        val success: Boolean,
        val themeName: String? = null,
        /** 新装（true） / 覆盖同名旧主题（false） */
        val created: Boolean = false,
        /** 主题版本升級（旧 json 版本 != 当前），UI 可提示已迁移 */
        val migrated: Boolean = false,
        val error: String? = null,
    )

    data class Result(val items: List<Item>) {
        val ok: List<Item> get() = items.filter { it.success }
        val failed: List<Item> get() = items.filter { !it.success }
    }

    /**
     * 只装成功了一套时，返回它的主题名；装了多套或全失败返回 null。
     *
     * 设计基线是「点一下就用上」（对应单包安装 `MengThemePack.install(apply = true)`），
     * 所以只有一个成功项时由调用方在主线程 `ThemeMarket.applyTheme`；批量装了多套
     * 则不自动应用——10 套里挑哪一套纯属瞎猜，留给用户自己点。
     */
    fun singleImportedThemeName(result: Result): String? {
        val ok = result.ok
        if (ok.size != 1) return null
        return ok.first().themeName
    }

    /** 单条目大小上限（防 zip 炸弹：主题包正常几十 KB ~ 几 MB） */
    private const val MAX_ENTRY_BYTES = 32L * 1024 * 1024

    /**
     * 从文件批量导入（会自动判断「容器 zip」还是「单个主题包」）。
     * 调用方负责在 IO 线程执行。
     */
    fun importFromFile(file: File): Result {
        val innerEntries = containerEntries(file)
        if (innerEntries.isEmpty()) {
            // 它自己就是一个主题包（.meng / 主题 zip），按旧逻辑单包导入
            return Result(listOf(importOne(file, file.name)))
        }
        val tmpDir = File(file.parentFile ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp"),
            "themebatch_${System.currentTimeMillis()}").also { it.mkdirs() }
        try {
            val items = ArrayList<Item>()
            ZipFile(file).use { zip ->
                for (entryName in innerEntries) {
                    val entry = zip.getEntry(entryName) ?: continue
                    val tmp = File(tmpDir, entryName.substringAfterLast('/').ifEmpty { "theme.zip" })
                    try {
                        zip.getInputStream(entry).use { i ->
                            tmp.outputStream().use { o ->
                                val copied = i.copyTo(o)
                                if (copied > MAX_ENTRY_BYTES) {
                                    throw IllegalStateException("条目过大（$copied 字节）")
                                }
                            }
                        }
                        items += importOne(tmp, entryName)
                    } catch (e: Exception) {
                        items += Item(entryName, false, error = e.message ?: "导入失败")
                    } finally {
                        tmp.delete()
                    }
                }
            }
            return Result(items)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    /** 从输入流批量导入（先把流落到临时文件；调用方负责关流） */
    fun importFromStream(input: InputStream): Result {
        val tmp = File.createTempFile("themebatch_in_", ".zip")
        try {
            input.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            return importFromFile(tmp)
        } finally {
            tmp.delete()
        }
    }

    /** 容器里可当作「子主题包」的条目（.meng / .zip）。空 = 不是容器 */
    private fun containerEntries(file: File): List<String> = runCatching {
        ZipFile(file).use { zip ->
            zip.entries().asSequence()
                .filter { !it.isDirectory }
                .map { it.name }
                .filter { n ->
                    val low = n.lowercase()
                    (low.endsWith(".meng") || low.endsWith(".zip")) &&
                        !n.contains("..") && !n.startsWith("/")
                }
                .toList()
        }
    }.getOrDefault(emptyList())

    /** 喂给 ThemeFilesManager 单个包；成功后刷新 ThemeManager 并登记「用户改过」不必 */
    private fun importOne(file: File, sourceName: String): Item = runCatching {
        val (created, theme, migrated) = FileInputStream(file).use { ins ->
            // 批量导入 = 用户主动装包：撞任何同名主题（内置/自定义）都自动改名 (2)，
            // 不报错、不覆盖。内置主题升级重落盘（ThemeMarket.installFromAsset）
            // 走的是另一个入口，不经过这里。
            ThemeFilesManager.importTheme(ins, renameOnClash = true).getOrThrow()
        }
        ThemeManager.saveTheme(theme)
        Item(sourceName, true, themeName = theme.name, created = created, migrated = migrated)
    }.getOrElse { e ->
        Item(sourceName, false, error = e.message ?: "导入失败")
    }
}
