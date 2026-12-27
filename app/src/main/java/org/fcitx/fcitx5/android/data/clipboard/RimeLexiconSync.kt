/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.Context
import android.os.SystemClock
import io.localsync.files.FolderSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File

/**
 * Rime 用户词库同步。
 *
 * Rime 原生的同步模型是「共享目录」：每台设备把自己的 userdb 导出到 sync/<自己的 installation_id>/，
 * 调 sync_user_data 时把 sync/ 下所有其他设备的快照合并进本机 userdb（按词频和时间戳，不会互相覆盖），再导出自己的快照。
 *
 * 这里只做两件事：
 * 1. 搬运：把 [syncDir] 挂成 localsync 的文件夹集合（[FOLDER_ID]），让各设备的 sync/ 内容一致——没有主从、没有房间；
 * 2. 合并：收到对端快照后，在键盘没有显示时请 Rime 自己做一次 sync（[mergeAndExport]）。
 *
 * 安全约束：
 * - 只搬运 `*.userdb.txt` 与 `custom_phrase.dict.yaml`；Rime 顺手备份到 sync/<id>/ 的其他 yaml/txt 配置不传。
 * - localsync 的冲突副本（`*.sync-conflict-*`）是本地保护，不入同步，也不会被当快照。
 * - 合并只在键盘没有显示时触发：fcitx5-rime 的 sync 会结束所有输入会话，正在输入时触发会吞掉未上屏的内容。
 */
object RimeLexiconSync {
    const val MAX_FILE_BYTES = 64L * 1024 * 1024
    /** 词库同步文件夹 id（集合名 [FOLDER_COLLECTION]），所有设备一致。 */
    const val FOLDER_ID = "rime-lexicon"
    const val FOLDER_COLLECTION = "folder:rime-lexicon"
    private const val PREFS = "rime_lexicon_sync"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_SYNC = "last_sync_at"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_LAST_AUTO_ATTEMPT = "last_auto_attempt_at"
    private const val KEY_AUTO_INTERVAL = "auto_interval_min"
    /** 两次自动词库同步的最小间隔（分钟）；手动「立即同步词库」不受限。用户可在设置里改。 */
    const val DEFAULT_AUTO_INTERVAL_MIN = 60
    const val MIN_AUTO_INTERVAL_MIN = 5
    const val MAX_AUTO_INTERVAL_MIN = 720
    private const val EXPORT_WAIT_MS = 90_000L
    private val SAFE_ID = Regex("[A-Za-z0-9_.-]{1,64}")
    private val SAFE_NAME = Regex("[A-Za-z0-9_.+-]{1,96}\\.userdb\\.txt")
    private const val HEADER = "# Rime user dictionary"
    /** 跨设备同步的配置词典：Rime 通用「自定义短语」源文件（非 userdb，静态词典）。
     * 万象/官方方案的 custom_phrase 都从这里编译。 */
    private const val CUSTOM_PHRASE_CONFIG = "custom_phrase.dict.yaml"

    /**
     * 文件夹集合的过滤规则（.localsyncignore 语法，**按顺序最后一条命中的生效**）。
     *
     * 【为什么用黑名单而不是「先 `*` 再 `!` 放行」】`walk()` 里目录一旦被忽略就整棵不递归，
     * 而 `sync/<installation_id>/` 是子目录：`*` 会把这些目录先吃掉，写成白名单时
     * 里面的快照永远扫不到（同步静默地什么都不做）。
     * 所以这里逐类排除，目录本身不命中任何规则就会被正常遍历：
     *   - `*.yaml` / `*.yml` / `*.txt`：Rime 顺手备份到快照目录的配置不传；
     *   - `!*.userdb.txt` / `!custom_phrase.dict.yaml`：这两类是真要传的数据，否掉上一行；
     *   - `*.sync-conflict-*`：localsync 的冲突副本是本地保护，既不外传也不给 Rime 当快照；
     *   - `.temp` / `.lexicon-incoming`：同步自身产生的临时目录。
     */
    private val FOLDER_FILTERS = listOf(
        "*.yaml", "*.yml", "*.txt",
        "!*.userdb.txt",
        "!$CUSTOM_PHRASE_CONFIG",
        "*.sync-conflict-*",
        ".temp", ".lexicon-incoming",
        // 换 appId 后内核的元数据目录从 `.localsync` 变成 `.ls-mengime`：
        // 新目录是内置忽略的，旧的 `.localsync` 却不再命中内置规则，
        // 于是里面残留的 pending 暂存/扫描缓存会被当普通文件传出去。这里显式排掉。
        ".localsync"
    )

    /** 开关关闭时用：整棵目录不共享也不落地。 */
    private val FOLDER_FILTERS_OFF = listOf("*")

    /** 自动词库同步间隔（毫秒）：默认 60 分钟，用户可自定义。 */
    val AUTO_INTERVAL_MS: Long get() = autoIntervalMin() * 60_000L

    /** 自动词库同步间隔（分钟），夹在 [MIN_AUTO_INTERVAL_MIN]..[MAX_AUTO_INTERVAL_MIN]。 */
    fun autoIntervalMin(): Int {
        val stored = prefs().getInt(KEY_AUTO_INTERVAL, DEFAULT_AUTO_INTERVAL_MIN)
        return stored.coerceIn(MIN_AUTO_INTERVAL_MIN, MAX_AUTO_INTERVAL_MIN)
    }

    /** 设置自动词库同步间隔（分钟）；改小立即生效，改大不会打断已在途的等待。 */
    fun setAutoIntervalMin(minutes: Int) {
        prefs().edit().putInt(KEY_AUTO_INTERVAL, minutes.coerceIn(MIN_AUTO_INTERVAL_MIN, MAX_AUTO_INTERVAL_MIN)).apply()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fileLock = Mutex()

    /** 键盘是否正在显示（由 FcitxInputMethodService 维护）。 */
    @Volatile var inputViewActive = false
    /** 收到了新快照但还没能合并（当时正在输入）：键盘收起时补做。 */
    @Volatile private var mergePending = false

    private fun prefs(context: Context = appContext) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs().getBoolean(KEY_ENABLED, false)
        set(value) { prefs().edit().putBoolean(KEY_ENABLED, value).apply() }
    val lastSyncAt: Long get() = prefs().getLong(KEY_LAST_SYNC, 0L)
    val lastError: String? get() = prefs().getString(KEY_LAST_ERROR, null)

    /** 距上次自动词库同步的毫秒数；跨进程重启也有效（持久化）。 */
    fun msSinceLastAutoAttempt(): Long {
        val last = prefs().getLong(KEY_LAST_AUTO_ATTEMPT, 0L)
        // 从未自动同步过（含刚开启开关）视为「已到期限」，让下一次周期到来时立即同步一次
        return if (last == 0L) AUTO_INTERVAL_MS + 1 else System.currentTimeMillis() - last
    }

    /** 标记一次自动词库同步尝试（成功失败都记，避免进程重启后立即重来）。 */
    fun markAutoAttempt() {
        prefs().edit().putLong(KEY_LAST_AUTO_ATTEMPT, System.currentTimeMillis()).apply()
    }

    /** 重置自动限频（开启开关后调用：让下一次自动同步立即生效）。 */
    fun resetAutoAttempt() {
        prefs().edit().remove(KEY_LAST_AUTO_ATTEMPT).apply()
    }

    fun recordResult(error: String?) {
        prefs().edit().apply {
            if (error == null) { putLong(KEY_LAST_SYNC, System.currentTimeMillis()); remove(KEY_LAST_ERROR) }
            else putString(KEY_LAST_ERROR, error.take(200))
        }.apply()
    }

    // ---------------- 目录与身份 ----------------

    fun rimeDir(context: Context = appContext): File =
        File(File(context.getExternalFilesDir(null) ?: context.filesDir, "data"), "rime")

    private fun installationYaml(): File = File(rimeDir(), "installation.yaml")

    private fun yamlValue(key: String): String? = runCatching {
        installationYaml().takeIf { it.isFile && it.length() < 64 * 1024 }?.readLines()
            ?.firstOrNull { it.trimStart().startsWith("$key:") }
            ?.substringAfter(':')?.trim()?.removeSurrounding("\"")?.removeSurrounding("'")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** 本机 Rime installation_id；installation.yaml 缺失或损坏时为 null（部署一次 Rime 会重新生成）。 */
    fun installationId(): String? = yamlValue("installation_id")?.takeIf { SAFE_ID.matches(it) }

    fun syncDir(): File {
        val custom = yamlValue("sync_dir")?.let { File(it) }
        return if (custom != null && custom.isAbsolute) custom else File(rimeDir(), "sync")
    }

    /** 点开头是 Rime 自己的隐藏临时目录（如 .temp），不能当设备 id，也不能被下载落盘。 */
    fun isSafeId(id: String) = SAFE_ID.matches(id) && !id.startsWith(".")
    fun isSafeName(name: String) = SAFE_NAME.matches(name) || name == CUSTOM_PHRASE_CONFIG

    // ---------------- 与 localsync 文件夹集合对接 ----------------

    /** 当前生效的过滤规则：开关关闭时整棵目录不共享。 */
    fun folderFilters(): List<String> = if (enabled) FOLDER_FILTERS else FOLDER_FILTERS_OFF

    /** 词库同步文件夹的规格：把 [syncDir] 整棵目录挂成同步文件夹（localsync 侧按 key 逐文件搬运）。 */
    fun folderSpec(): FolderSpec = FolderSpec(
        id = FOLDER_ID,
        root = syncDir(),
        filters = folderFilters(),
        maxFileSize = MAX_FILE_BYTES
    )

    /**
     * 对端快照已落到本机 sync 目录（localsync 回调）。
     *
     * 【这里只记一笔，不立即合并】词库同步的频率由 [autoIntervalMin]（默认 60 分钟）决定，
     * 合并时机统一由宿主同步循环的「每小时一次」推动（`ClipboardPeerSync.autoLexiconCycle`）。
     * 以前这里收到快照就 10 秒后调 mergeAndExport，而导出又会产生新快照 → 对端收到再合并导出 →
     * 本机又收到…… 两台设备互相触发，把「一小时一次」变成十几秒一次的自激循环。
     */
    fun onFolderChanged(keys: Set<String>) {
        if (!enabled) return
        if (keys.none { it.endsWith(".userdb.txt") || it.endsWith(CUSTOM_PHRASE_CONFIG) }) return
        Timber.i("lexicon: %d remote snapshot(s) arrived, will merge on next scheduled cycle", keys.size)
    }

    /**
     * 同步前的自检：installation.yaml 缺失则触发一次部署让 Rime 生成；
     * 别的设备目录里不是 Rime 快照格式的 *.userdb.txt（历史残留、半截文件）移到 sync_quarantine/，不删除，
     * 否则 Rime 合并时会报错并中断整个同步。
     */
    suspend fun prepare(): String? {
        val me = installationId()
        if (me == null) {
            runRime("deploy")
            return "Rime 尚未生成 installation.yaml，已触发一次部署，稍后会自动重试"
        }
        val dir = syncDir()
        if (!dir.isDirectory && !dir.mkdirs()) return "无法创建 Rime 同步目录"
        fileLock.withLock {
            // Rime 原生 sync 每次都会用 .temp.userdb 做快照恢复验证，但结束后不清理；
            // 残留的 .temp 会被 Rime 当成一个真实词库遍历，打开只读失败报「failed synchronizing N/M」。
            cleanupRimeTemp()
            val stamp = System.currentTimeMillis()
            dir.listFiles().orEmpty().filter { it.isDirectory && it.name != me && !it.name.startsWith(".") }.forEach { sub ->
                sub.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".userdb.txt") }.forEach { f ->
                    // localsync 的冲突副本（conflictName 把 .sync-conflict-<hash8> 插在最后一个点前，
                    // 副本仍以 .userdb.txt 结尾）已被文件夹过滤规则排除在同步之外，但也绝不能让
                    // Rime 把它当快照遍历——会被报 failed synchronizing 并中断整个同步。
                    if (f.name.contains(".sync-conflict-") || !hasRimeHeader(f) || !isSafeId(sub.name) || !isSafeName(f.name)) {
                        val q = File(File(File(rimeDir(), "sync_quarantine"), stamp.toString()), sub.name)
                        q.mkdirs()
                        val moved = f.renameTo(File(q, f.name))
                        Timber.w("lexicon: quarantined invalid snapshot %s/%s (moved=%s)", sub.name, f.name, moved)
                    }
                }
            }
        }
        return null
    }

    /** 删除 Rime 同步自身产生的临时库残留（librime 会把它当真实词库打开并报错）。 */
    private fun cleanupRimeTemp() {
        runCatching {
            File(rimeDir(), ".temp.userdb").deleteRecursively()
            File(syncDir(), ".temp").deleteRecursively()
        }
    }

    private fun hasRimeHeader(f: File): Boolean = runCatching {
        f.inputStream().use { input ->
            val buf = ByteArray(64); val n = input.read(buf)
            n > 0 && String(buf, 0, n, Charsets.UTF_8).trimStart('\uFEFF').startsWith(HEADER)
        }
    }.getOrDefault(false)

    /** 静态词典（custom_phrase 等配置源文件）的文件头：`# Rime dictionary`。 */
    private fun hasRimeDictHeader(f: File): Boolean = runCatching {
        f.inputStream().use { input ->
            val buf = ByteArray(64); val n = input.read(buf)
            n > 0 && String(buf, 0, n, Charsets.UTF_8).trimStart('\uFEFF').startsWith("# Rime dictionary")
        }
    }.getOrDefault(false)

    // ---------------- 与 Rime 交互 ----------------

    private suspend fun runRime(path: String): Boolean {
        val conn = FcitxDaemon.getFirstConnectionOrNull() ?: return false
        return runCatching { conn.runOnReady { setAddonSubConfig("rime", path) }; true }
            .onFailure { Timber.w(it, "lexicon: rime %s failed", path) }.getOrDefault(false)
    }

    /**
     * 让 Rime 合并 sync/ 下其他设备的快照并导出本机快照，等待导出完成（看本机快照目录的修改时间）。
     * 正在输入时不触发，记下待合并，键盘收起后补做。返回 false 表示这次没有做。
     */
    suspend fun mergeAndExport(): Boolean {
        if (inputViewActive) { mergePending = true; return false }
        val me = installationId()
        if (me == null) {
            prepare()
            recordResult("Rime 尚未初始化，请稍后重试")
            return false
        }
        val mine = File(syncDir(), me)
        val before = newestMtime(mine)
        // 上次 sync 残留的 .temp.userdb 会被 librime 当真实词库遍历并报错，sync 前先清掉
        cleanupRimeTemp()
        // 先用流式拷贝把配置备份写到位：内容一致时 librime 判 up-to-date 跳过 copy_file（绕开 0B 问题）
        preBackupConfigFiles(rimeDir(), mine)
        if (!runRime("sync")) {
            mergePending = true
            recordResult("无法调用 Rime 同步")
            return false
        }
        mergePending = false
        // custom_phrase 是静态词典（enable_user_dict=false），Rime sync 只合并 userdb 不会动它：
        // 把其他设备 sync/<id>/ 传来的 custom_phrase.dict.yaml 合并进本机 rime 根目录，变化时重新编译。
        val customChanged = mergeCustomPhraseConfig()
        if (customChanged) runRime("deploy")
        val deadline = SystemClock.elapsedRealtime() + EXPORT_WAIT_MS
        var exported = false
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(1_000)
            // 导出完成后再多等 2 秒，等 Rime 写完同一批里的其他词典
            if (newestMtime(mine) > before) { delay(2_000); exported = true; break }
        }
        if (!exported) Timber.w("lexicon: rime sync did not update %s within %d ms", mine, EXPORT_WAIT_MS)
        recordResult(if (exported) null else "Rime 未在 ${EXPORT_WAIT_MS / 1000} 秒内导出新快照")
        return true
    }

    private fun newestMtime(dir: File): Long =
        dir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".userdb.txt") }.maxOfOrNull { it.lastModified() } ?: 0L

    /**
     * 在 Rime sync 之前把配置流式拷到 sync/<id>/，绕开部分内核上 copy_file 留 0B 的问题。
     * 内容一致时 Rime 会判为 up-to-date 并跳过自己的拷贝。
     */
    private fun preBackupConfigFiles(rimeDir: File, backupDir: File) {
        if (!backupDir.isDirectory && !backupDir.mkdirs()) return
        rimeDir.listFiles().orEmpty()
            .filter { it.isFile && (it.name.endsWith(".yaml") || it.name.endsWith(".txt")) }
            .forEach { src ->
                val dst = File(backupDir, src.name)
                if (dst.isFile && dst.length() == src.length() && dst.lastModified() == src.lastModified()) return@forEach
                val tmp = File(backupDir, ".${src.name}.meng-tmp")
                runCatching {
                    src.inputStream().use { input ->
                        tmp.outputStream().use { output ->
                            input.copyTo(output, 64 * 1024)
                            output.fd.sync()
                        }
                    }
                    if (tmp.length() != src.length()) error("拷贝长度不一致")
                    tmp.setLastModified(src.lastModified())
                    if (!tmp.renameTo(dst)) {
                        dst.delete()
                        if (!tmp.renameTo(dst)) error("改名失败")
                    }
                }.onFailure {
                    tmp.delete()
                    Timber.w(it, "pre-backup ${src.name} failed")
                }
            }
    }

    /**
     * 把其他设备 sync/<id>/ 传来的 custom_phrase.dict.yaml 合并进本机 rime 根目录。
     * custom_phrase 是静态词典（enable_user_dict=false），Rime sync 原生只合并 userdb 不碰它，
     * 这里只能应用层合并：以本机现有文件为基础（保留原有词条与顺序），把各设备文件里
     * 「本机还没有的 词+编码」词条追加进去（按词+编码去重），变化时返回 true（调用方随后 deploy 重新编译）。
     * 本机自己的 sync/<me>/ 是上游导出，不参与合并。
     */
    private fun mergeCustomPhraseConfig(): Boolean {
        val me = installationId() ?: return false
        val target = File(rimeDir(), CUSTOM_PHRASE_CONFIG)
        if (!target.isFile) return false
        val baseLines = target.readLines()
        // 词条只统计 YAML 文档分隔符（---...---）之后、且含 Tab 编码的行；头注释保持原样。
        val bodyStart = baseLines.indexOfFirst { it.trim() == "---" }
        val bodyFrom = (bodyStart + 1).coerceAtLeast(0)
        fun isEntry(line: String) = line.isNotBlank() && !line.trimStart().startsWith('#') && line.split('\t').size >= 2

        // 以本机现有词条为基线集合
        val seen = LinkedHashSet<String>()
        baseLines.drop(bodyFrom).filter { isEntry(it) }.forEach { seen += it.trim() }
        val appended = mutableListOf<String>()
        syncDir().listFiles().orEmpty()
            .filter { it.isDirectory && isSafeId(it.name) && it.name != me }
            .forEach { sub ->
                val src = File(sub, CUSTOM_PHRASE_CONFIG)
                if (!src.isFile || !hasRimeDictHeader(src)) return@forEach
                val srcLines = src.readLines()
                val sBody = srcLines.drop(
                    srcLines.indexOfFirst { it.trim() == "---" }.let { if (it < 0) 0 else it + 1 })
                sBody.forEach { l ->
                    if (!isEntry(l)) return@forEach
                    val t = l.trim()
                    if (seen.add(t)) appended += t // 新词，追加
                }
            }
        if (appended.isEmpty()) return false

        val finalLines = baseLines.toMutableList().apply {
            if (lastOrNull()?.isNotBlank() == true) add("")
            addAll(appended)
        }
        val tmp = File(rimeDir(), ".${CUSTOM_PHRASE_CONFIG}.meng-sync-tmp")
        var ok = false
        runCatching {
            tmp.writeText(finalLines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) error("改名失败")
            }
            ok = true
        }.onFailure {
            Timber.w(it, "lexicon: merge custom_phrase config failed")
        }.also { tmp.delete() }
        if (ok) Timber.i("lexicon: merged custom_phrase, appended %d entries from other devices", appended.size)
        return ok
    }

    /** 键盘收起：有待合并的快照就补做（延迟 3 秒，避免切换输入框时的瞬时收起）。 */
    fun onInputIdle() {
        if (!mergePending || !enabled) return
        scope.launch {
            delay(3_000)
            if (!inputViewActive && mergePending) runCatching { mergeAndExport() }
        }
    }

    fun requestMergeWhenIdle() { mergePending = true; if (!inputViewActive) onInputIdle() }
}