/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.webdav

import android.content.Context
import org.fcitx.fcitx5.android.data.UserDataManager
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * WebDAV 云备份（备份语义，见 notes/2026-12-31-WebDAV云同步-数据提名.md）。
 *
 * 数据面 = `UserDataManager.export()` 的整包（shared_prefs / databases / external /
 * recently_used / clipboard_images / clipboard_oplog / manual_corrections），
 * 天然覆盖提名清单的 A1~A8 + B 档 prefs。
 *
 * **加密**：整包 zip → [WebDavCrypto.encrypt]（用户主密码端到端）→ 上传。
 * 云端只见一个不透明二进制，服务器沦陷也只泄出密文。
 *
 * **版本策略**（备份语义）：每次上传新建 `v<时间戳>/backup.enc`，保留最近 N 份（默认 7），
 * 超出的从最旧删起。删除不传播、误删可捞回。
 *
 * **恢复**：列出远端版本 → 选一份下载 → 解密 → 走 [UserDataManager.import]
 * （其内部自带 remap / 重加密 / 校验 / 事务化落盘）。
 *
 * **在整包之上追加/剔除（对齐同步清单口径）**：
 * - 追加 `plugin_data/<插件id>/…`：插件设置项与用户数据（store.json / index.json / images/ 等）。
 *   黑名单：logs/、gen/、缓存、cookies.json（登录态，落新机重登）、密钥类字段文件。
 * - 剔除 `external/theme/`（主题本体不进云，对端从主题站重下）与 `external/plugin-backup/`。
 *
 * 【不在第一版做的】：剪贴板 oplog 增量、逐文件实时同步、主题/插件占位回放——
 * 见文档「同步清单 · 完成版」，那是第二版的事。
 */
object WebDavSyncManager {
    private const val TAG = "WebDavSync"

    /** 远端目录：`/meng/backup/v<yyyyMMdd_HHmmss>/backup.enc`。 */
    private const val BACKUP_DIR_PREFIX = "backup/v"

    /** 上传状态回调（UI 进度）。 */
    @Volatile var onProgress: ((String) -> Unit)? = null

    private fun report(msg: String) {
        Timber.tag(TAG).i(msg)
        onProgress?.invoke(msg)
    }

    // ---------------- 上传 ----------------

    /**
     * 做一次加密整包上传。
     * @param masterPassword 用户主密码（端到端加密；同时解出服务器密码）。
     */
    suspend fun backupNow(masterPassword: CharArray, context: Context = appContext): Result<String> = runCatching {
        val client = WebDavSyncStore.client(masterPassword, context)
            ?: error("WebDAV 未配置或主密码不对")
        report("导出用户数据…")
        val baseZip = File(context.cacheDir, "webdav-export-${System.currentTimeMillis()}.zip")
        val repacked = File(context.cacheDir, "webdav-repacked-${System.currentTimeMillis()}.zip")
        val encFile = File(context.cacheDir, "webdav-enc-${System.currentTimeMillis()}.bin")
        try {
            baseZip.outputStream().use { UserDataManager.export(it).getOrElse { e -> throw e } }
            repack(baseZip, repacked)
            baseZip.delete()

            val plainSize = repacked.length()
            report("加密（${plainSize / 1024} KB）…")
            encFile.outputStream().buffered(64 * 1024).use { out ->
                repacked.inputStream().buffered(64 * 1024).use { input ->
                    WebDavCrypto.encryptStream(input, out, masterPassword)
                }
            }
            repacked.delete()

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val remoteDir = "$BACKUP_DIR_PREFIX$stamp"
            report("上传到 $remoteDir …")
            client.ensureDir(WebDavSyncStore.REMOTE_ROOT)
            client.ensureDir("${WebDavSyncStore.REMOTE_ROOT}/backup")
            client.ensureDir("${WebDavSyncStore.REMOTE_ROOT}/$remoteDir")
            val code = client.putFile(
                "${WebDavSyncStore.REMOTE_ROOT}/$remoteDir/backup.enc", encFile
            )
            require(code == null) { "上传失败：HTTP $code" }

            report("清理旧版本…")
            pruneOldVersions(client)
            report("备份完成：$stamp（${encFile.length() / 1024} KB）")
            stamp
        } finally {
            baseZip.delete(); repacked.delete(); encFile.delete()
        }
    }

    // ---------------- 打包口径：剔除黑名单 + 追加插件数据 ----------------

    /** 剔除：主题本体（对端重下）、用户在插件页导出的包、密码库（见下）。 */
    private val EXCLUDED_PREFIXES = listOf("external/theme/", "external/plugin-backup/")

    /**
     * `external/` 下的**白名单**（只传用户资产，不传下载物）。
     *
     * 【为什么必须白名单】之前只剔了 `external/theme/`（25MB），结果
     * `external/` 里还躺着 Rime 方案内容（`data/rime/build/`、`lua/`、`.dict.yaml`
     * 词库、`*.gram`、`essay.txt`）、输入法码表（`data/table`、`data/inputmethod`）、
     * 拼音词典原始库等 —— 全是装好就能重下的东西，实测把整包顶到了 111MB。
     * 按提名清单（notes/2026-12-31-WebDAV云同步-数据提名.md §二）只留 A1~A6：
     *  Rime 用户词库（rime/sync/）、Rime 覆盖层（rime/custom 下的 custom.yaml +
     *  rime/default.custom.yaml）、自建短语 quickphrase.d/、长按预设
     *  longpress_preset.json、用户拼音词典 pinyin/dictionaries/、剪贴板图片。
     */
    private val EXTERNAL_ALLOW_PREFIXES = listOf(
        "external/clipboard_images/",
        "external/longpress_preset.json",
        "external/data/data/quickphrase.d/",
        "external/data/pinyin/dictionaries/",
        "external/data/rime/sync/",
        "external/data/rime/custom/",
    )

    private fun externalAllowed(name: String): Boolean {
        if (!name.startsWith("external/")) return true
        if (name == "external/data/rime/default.custom.yaml") return true
        if (name.startsWith("external/data/rime/custom/")) return name.endsWith(".custom.yaml")
        return EXTERNAL_ALLOW_PREFIXES.any { name.startsWith(it) }
    }

    /**
     * 密码库 prefs 不上云：密钥在 AndroidKeyStore（不进备份），密文搬到新机也解不开——
     * 云里带一份废密文毫无意义，反而扩大攻击面。恢复后密码库为空，属预期行为。
     */
    private const val EXCLUDED_PASSWORD_VAULT = "shared_prefs/password_vault_secure.xml"

    /** 插件目录里允许上云的白名单（相对插件目录）。其余（logs/、gen/、cookies.json、db 等）不传。 */
    private val PLUGIN_DATA_ALLOW_FILES = setOf("store.json", "index.json", "settings.json", "memory.json", "session.json")
    private val PLUGIN_DATA_ALLOW_DIRS = setOf("images")

    private fun excluded(name: String) =
        name == EXCLUDED_PASSWORD_VAULT ||
            EXCLUDED_PREFIXES.any { name.startsWith(it) } ||
            !externalAllowed(name)

    /**
     * 重组整包：逐条复制 [src] 里不在黑名单的条目，再追加 `plugin_data/…`，写到 [dst]。
     *
     * 【为什么是文件到文件】整包 100MB+，返回 ByteArray 会在内存里再放一份
     * （再加上加密的输出、上传的缓冲，三份叠在一起直接 OOM）。改成流式后
     * 内存里只有 64KB 的拷贝缓冲。
     */
    private fun repack(src: File, dst: File) {
        ZipOutputStream(dst.outputStream().buffered(64 * 1024)).use { zos ->
            ZipInputStream(src.inputStream().buffered(64 * 1024)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    if (!excluded(e.name)) {
                        zos.putNextEntry(ZipEntry(e.name).apply { time = e.time })
                        if (!e.isDirectory) zis.copyTo(zos, 64 * 1024)
                        zos.closeEntry()
                    }
                    zis.closeEntry()
                }
            }
            writePluginData(zos)
        }
    }

    /** 把 `files/plugins/<id>/` 白名单内容打进 `plugin_data/<id>/…`。 */
    private fun writePluginData(zos: ZipOutputStream) {
        val pluginsRoot = File(appContext.filesDir, "plugins")
        val pluginDirs = pluginsRoot.listFiles()?.filter { it.isDirectory } ?: return
        for (plugin in pluginDirs) {
            plugin.walkTopDown().forEach { f ->
                if (f == plugin || !f.isFile) return@forEach
                val rel = f.relativeTo(plugin).invariantSeparatorsPath
                val top = rel.substringBefore('/')
                val ok = (rel in PLUGIN_DATA_ALLOW_FILES) ||
                    (top in PLUGIN_DATA_ALLOW_DIRS && "/" in rel) ||
                    (rel == "$top/" )
                if (!ok) return@forEach
                zos.putNextEntry(ZipEntry("plugin_data/${plugin.name}/$rel"))
                f.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
    }

    /**
     * 恢复侧：把包里的 `plugin_data/<id>/…` 合并回 `files/plugins/<id>/`。
     * 只覆盖白名单文件，不整目录替换（避免删掉备份之后新装的插件）。
     * 在 [UserDataManager.import] 成功暂存之后调用。
     */
    private fun restorePluginData(zipFile: File) {
        runCatching {
            ZipFile(zipFile).use { zf ->
                val entries = zf.entries().asSequence().filter { it.name.startsWith("plugin_data/") && !it.isDirectory }
                for (e in entries) {
                    val rel = e.name.removePrefix("plugin_data/")
                    val pluginId = rel.substringBefore('/')
                    val sub = rel.substringAfter('/', "")
                    val top = sub.substringBefore('/')
                    val ok = (sub in PLUGIN_DATA_ALLOW_FILES) || (top in PLUGIN_DATA_ALLOW_DIRS && '/' in sub)
                    if (!ok || pluginId.isBlank() || pluginId.contains("..") || pluginId.contains('/')) continue
                    val dest = File(File(appContext.filesDir, "plugins"), "$pluginId/$sub")
                    if (!dest.canonicalPath.startsWith(File(appContext.filesDir, "plugins").canonicalPath + File.separator)) continue
                    dest.parentFile?.mkdirs()
                    zf.getInputStream(e).use { input -> FileOutputStream(dest).use { input.copyTo(it) } }
                }
            }
        }.onFailure { Timber.tag(TAG).w(it, "restorePluginData failed (non-fatal)") }
    }

    // ---------------- 自动备份（默认 7 天一次） ----------------

    private const val KEY_LAST_AUTO_BACKUP = "last_auto_backup_at"
    private const val PREFS_AUTO = "webdav_sync"
    /** 默认自动备份间隔：7 天。 */
    const val DEFAULT_AUTO_INTERVAL_DAYS = 7L

    private fun autoPrefs(context: Context) = context.getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE)

    fun lastAutoBackupAt(context: Context = appContext): Long =
        autoPrefs(context).getLong(KEY_LAST_AUTO_BACKUP, 0L)

    private fun markAutoBackup(context: Context) {
        autoPrefs(context).edit().putLong(KEY_LAST_AUTO_BACKUP, System.currentTimeMillis()).apply()
    }

    /** 自动备份间隔（毫秒）。 */
    fun autoIntervalMs(days: Long = DEFAULT_AUTO_INTERVAL_DAYS): Long = days * 24 * 3600 * 1000

    /**
     * 自动备份检查（在键盘弹出 / 应用冷启动这类「必然触发点」调用，见 ThemeSeasonal 同款策略）。
     *
     * 到点且已配置时，用**保存的服务器密码**直接备份（服务器密码本身就是主密码加密存的，
     * 解出来就能上传，不需要用户再输主密码）。
     * 静默：成功不弹 UI，只打日志；失败也不打扰，下个周期再试。
     *
     * @return 是否真的执行了一次备份
     */
    suspend fun maybeAutoBackup(context: Context = appContext): Boolean {
        if (!WebDavSyncStore.autoBackup(context)) return false
        if (!WebDavSyncStore.isConfigured(context)) return false
        val last = lastAutoBackupAt(context)
        val now = System.currentTimeMillis()
        if (last > 0 && now - last < autoIntervalMs()) return false
        // 主密码从 Keystore 缓存取（开启自动备份时存入；设备绑定，换机失效）
        val master = WebDavSyncStore.cachedMasterPassword(context) ?: return false
        return runCatching {
            backupNow(master, context).getOrThrow()
            markAutoBackup(context)
            true
        }.onFailure { Timber.tag(TAG).w(it, "auto backup failed, will retry next cycle") }
            .getOrDefault(false)
    }

    // ---------------- 版本管理 ----------------

    /**
     * 列出远端可用版本（时间戳字符串，新→旧）。
     * 实现：PROPFIND backup 目录 Depth:1 解 `<D:response><D:href>`。
     */
    fun listVersions(masterPassword: CharArray, context: Context = appContext): Result<List<String>> = runCatching {
        val client = WebDavSyncStore.client(masterPassword, context)
            ?: error("WebDAV 未配置或主密码不对")
        client.listDir("${WebDavSyncStore.REMOTE_ROOT}/backup")
            .filter { it.startsWith("v") }
            .sortedDescending()
    }

    /** 删掉超出保留数的旧版本（最旧先删）。 */
    private fun pruneOldVersions(client: WebDavClient) {
        runCatching {
            val keep = WebDavSyncStore.keepVersions()
            val versions = client.listDir("${WebDavSyncStore.REMOTE_ROOT}/backup")
                .filter { it.startsWith("v") }
                .sortedDescending()
            versions.drop(keep).forEach { v ->
                runCatching { client.delete("${WebDavSyncStore.REMOTE_ROOT}/backup/$v") }
                    .onFailure { Timber.tag(TAG).w(it, "prune failed: %s", v) }
            }
        }.onFailure { Timber.tag(TAG).w(it, "pruneOldVersions failed") }
    }

    // ---------------- 恢复 ----------------

    /**
     * 下载指定版本并暂存到本地，返回暂存文件路径（交给 [UserDataManager.import] 流程）。
     * 这里只做「下载 + 解密 + 校验 zip 头」，真正的落盘走 UserDataManager 的事务化导入。
     */
    fun downloadForRestore(
        version: String,
        masterPassword: CharArray,
        context: Context = appContext,
    ): Result<File> = runCatching {
        val client = WebDavSyncStore.client(masterPassword, context)
            ?: error("WebDAV 未配置或主密码不对")
        report("下载 $version …")
        val encFile = File(context.cacheDir, "webdav-restore-$version.enc")
        val ok = client.readTo("${WebDavSyncStore.REMOTE_ROOT}/$BACKUP_DIR_PREFIX$version/backup.enc") { input ->
            encFile.outputStream().buffered(64 * 1024).use { out -> input.copyTo(out, 64 * 1024) }
        }
        if (!ok) { encFile.delete(); error("远端没有版本 $version") }
        report("解密…")
        val staging = File(context.cacheDir, "webdav-restore-$version.zip")
        try {
            encFile.inputStream().buffered(64 * 1024).use { input ->
                staging.outputStream().buffered(64 * 1024).use { out ->
                    WebDavCrypto.decryptStream(input, out, masterPassword)
                }
            }
        } finally { encFile.delete() }
        // 解密后必须是合法 zip（PK 头）——否则说明密码不对或文件被截断
        val head = ByteArray(2)
        require(staging.inputStream().use { it.read(head) == 2 } &&
            head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) {
            "解密后不是合法的备份包（主密码不对？）"
        }
        report("回放插件数据…")
        restorePluginData(staging)
        report("已暂存到 ${staging.name}，等待导入")
        staging
    }

    /** 删除一个远端版本（用户手动清理）。 */
    fun deleteVersion(version: String, masterPassword: CharArray, context: Context = appContext): Result<Unit> = runCatching {
        val client = WebDavSyncStore.client(masterPassword, context)
            ?: error("WebDAV 未配置或主密码不对")
        client.delete("${WebDavSyncStore.REMOTE_ROOT}/$BACKUP_DIR_PREFIX$version")
            ?.let { code -> error("DELETE -> $code") }
    }
}