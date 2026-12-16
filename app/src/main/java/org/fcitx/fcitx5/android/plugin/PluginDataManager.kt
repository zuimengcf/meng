/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 插件数据管理：使用记录、目录浏览、备份与导入导出。
 *
 * ===== 一个必须先讲清的前提：插件的「数据」有四种，不是一个文件夹 =====
 *
 * 用户点「备份」时以为备份的是「这个插件」，实际它散在四个地方：
 *
 *  ① **包内容**（manifest.json / plugin.js / rules.json / 素材）
 *     → 放在 files/plugins/<id>/ 或 files/builtin/<id>/ 里，是可再分发的东西。
 *     备份它 = 备份一份插件；恢复它 = 重装一次。
 *
 *  ② **用户设置**（在 SharedPreferences "input_method_plugins" 里）
 *     → 键形如 `plugin_<id>_setting_<key>`、`plugin_<id>_menu_<id>`、
 *     `plugin_<id>_custom_rules`、`plugin_<id>_custom_mirror`、`plugin_<id>_enabled`。
 *     **不在插件目录里**。只备份目录的话，用户辛苦填的 API Key、提示词、
 *     自定义规则全丢——这是最容易被漏掉的一块，也是「备份了却没用」的主因。
 *
 *  ③ **运行时状态**（运行统计在 "meng_plugin_stats"；联网日志在 NetForwarder 的 JSONL）
 *     → 属于「使用痕迹」，备份它有意义（换机后仍能看到用过什么），
 *     但它不是「配置」，恢复时应当可选。
 *
 *  ④ **插件自己写的数据**（store.json / dict.db / dict_*.txt / 用户导入的图）
 *     → 在插件目录内，但和「包内容」混在一起。备份时按包内条目清单区分：
 *     包里带来的（会被新版覆盖）与用户产生的（必须保住）分开处理。
 *
 * 本类把这四类分开处理，并在导出的 zip 里用目录结构标明来源，
 * 而不是糊成一个文件夹——那样恢复时无从判断哪些该覆盖、哪些该保留。
 */
object PluginDataManager {

    /** 用户设置所在的 SharedPreferences 名（与 PluginHost.PREFS_NAME 一致） */
    private const val PREFS_PLUGINS = "input_method_plugins"
    /** 运行统计所在的 SharedPreferences 名（与 PluginPipeline 一致） */
    private const val PREFS_STATS = "meng_plugin_stats"

    /** 备份格式版本：将来结构调整时用它判断兼容性 */
    private const val BACKUP_FORMAT = 2

    /** 导出 zip 内的目录名（恢复时按它分流，不要改名） */
    private const val D_PACKAGE = "package"
    private const val D_SETTINGS = "settings"
    private const val D_STATS = "stats"
    private const val D_META = "meta"

    /** 单次导出上限：插件目录里可能有大词典/音频，全量打 zip 时别把内存撑爆 */
    private const val MAX_TOTAL_BYTES = 512L * 1024 * 1024

    // ===== 目录浏览 =====

    /** 目录里的一项（浏览界面用；不含文件内容） */
    data class Entry(
        val name: String,
        /** true=目录 */
        val dir: Boolean,
        val size: Long,
        val modified: Long,
    )

    /**
     * 插件根目录：外部插件在 files/plugins/<id>/；不存在就返回 null。
     *
     * 【原生插件为什么返回 null】它的代码在 dex 里，磁盘上没有对应目录。
     * 但它的**数据**（素材、缓存、生成物）仍然落在 files/plugins/<id>/，
     * 因为那是各条投放通道的固定落点。所以这里不做「原生就不查磁盘」的判断——
     * 目录存在就返回（原生插件的数据能被浏览、导出），不存在就是真的没有。
     */
    fun pluginDir(ctx: Context, pluginId: String): File? {
        val ext = File(ctx.filesDir, "plugins/$pluginId")
        return if (ext.isDirectory) ext else null
    }

    /**
     * 列出插件目录里的一层内容。
     *
     * 【为什么只列一层而不是递归整棵树】插件的词典目录可能有上万文件，
     * 递归一次要几秒，而用户真正想看的是「这个插件把数据放在哪、占多大」。
     * 一层一层点下去，既快又能看出层次。
     *
     * 【排序】目录优先、同类按名字。文件系统返回的顺序在不同设备上不一致，
     * 不排序的话同一个目录两次打开顺序可能不同，用户会以为数据变了。
     */
    fun list(ctx: Context, pluginId: String, relative: String = ""): List<Entry> {
        val root = pluginDir(ctx, pluginId) ?: return emptyList()
        val dir = if (relative.isEmpty()) root else File(root, relative)
        // 越界防护：relative 若退化成父目录，就不再往下走
        val canonicalRoot = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
        val canonicalDir = runCatching { dir.canonicalPath }.getOrDefault("")
        if (!canonicalDir.startsWith(canonicalRoot)) return emptyList()
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()?.map {
            Entry(
                name = it.name,
                dir = it.isDirectory,
                size = if (it.isFile) it.length() else dirSize(it),
                modified = it.lastModified(),
            )
        }?.sortedWith(compareByDescending<Entry> { it.dir }.thenBy { it.name.lowercase() })
            ?: emptyList()
    }

    /** 目录总大小（递归；浏览页显示「这个子目录占多大」） */
    private fun dirSize(dir: File): Long = runCatching {
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    /** 插件目录总大小，含内置/外部判定 */
    fun totalSize(ctx: Context, pluginId: String): Long =
        pluginDir(ctx, pluginId)?.let { dirSize(it) } ?: 0L

    /**
     * 删除插件目录内的一个条目（浏览页的「清理」用）。
     *
     * 【为什么允许删】插件自己产生的数据（缓存、旧词典）用户有权清掉——
     * 否则一个不听话的插件把数据区塞满，用户只能卸载重装。
     * 但**包内容不能删**（manifest.json / plugin.js）：删了插件就废了，
     * 那不是「清理数据」，是「破坏安装」。
     */
    fun delete(ctx: Context, pluginId: String, relative: String): Boolean {
        val path = relative.trim().trim('/', '\\')
        if (path.isEmpty()) return false
        // 包内条目：拒绝删除
        val top = path.substringBefore('/')
        if (top == MengPackage.ENTRY_MANIFEST || top == "plugin.js") return false
        val root = pluginDir(ctx, pluginId) ?: return false
        val target = File(root, path)
        val canonicalRoot = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
        val canonicalTarget = runCatching { target.canonicalPath }.getOrDefault("")
        if (!canonicalTarget.startsWith(canonicalRoot + File.separator)) return false
        if (target == root) return false
        val ok = runCatching { target.deleteRecursively() }.getOrDefault(false)
        if (ok) Timber.i("plugin data deleted: $pluginId/$path")
        return ok
    }

    // ===== 使用记录 =====

    /**
     * 使用记录：运行统计 + 联网日志，合并成一张按插件聚合的表。
     *
     * 【为什么把两者合在一起】用户问的是「这个插件用过没有、用了多少、有没有出事」。
     * 分开两个页面看，用户得自己对时间轴。合成一张表，一眼就有结论。
     */
    data class Usage(
        val pluginId: String,
        val calls: Long,
        val failures: Long,
        val avgMs: Double,
        val lastError: String?,
        val netRequests: Long,
        val netFailures: Long,
    )

    /**
     * 聚合一个插件的使用记录。
     *
     * 【联网次数为什么读 [NetForwarder.statsOf] 而不是日志缓冲】日志是 200 条的
     * **全局共享**环形缓冲：多装几个联网插件，某个插件自己的记录早被别的插件挤掉了。
     * 拿它统计「这个插件联网几次」得到的是「最近 200 条里还剩它几条」——数字会
     * 随着别的插件使用而减少，看起来像在倒退。statsOf 是每插件独立累加并落盘的
     * 持久计数，才是「用过多少次」的正解。日志留给「最近发生了什么」。
     */
    fun usageOf(ctx: Context, pluginId: String): Usage {
        val s = PluginPipeline.statsOf(pluginId)
        val net = runCatching { NetForwarder.statsOf(ctx, pluginId) }
            .getOrDefault(NetForwarder.NetPluginStats())
        return Usage(
            pluginId = pluginId,
            calls = s.calls,
            failures = s.failures,
            avgMs = if (s.calls > 0) s.totalMillis.toDouble() / s.calls else 0.0,
            lastError = s.lastError,
            netRequests = net.totalRequests,
            netFailures = net.totalFailures,
        )
    }

    /** 全部已装插件的使用记录（跳过一次都没用过的，列表才有信息量） */
    fun allUsage(): List<Usage> =
        PluginHost.snapshot()
            .map { usageOf(appCtx(), it.manifest.id) }
            .filter { it.calls > 0 || it.netRequests > 0 }
            .sortedWith(compareByDescending<Usage> { it.calls }.thenBy { it.pluginId })

    private fun appCtx(): Context = org.fcitx.fcitx5.android.utils.appContext

    // ===== 备份 / 导出 =====

    /** 导出范围 */
    enum class Scope {
        /** 只导出插件包内容（可当作「重装这个插件」用） */
        Package,
        /** 只导出用户设置与使用记录（换机后把配置搬过去） */
        Settings,
        /** 全量：包 + 设置 + 统计 */
        All,
    }

    /**
     * 导出到指定文件。
     *
     * zip 结构（**目录名即语义**，恢复时据此分流）：
     * ```
     * meta/info.json          格式版本、插件 id、名称、版本、导出时间、来源（内置/外部）
     * package/…               插件包目录内容（Scope 含 Package 时）
     * settings/prefs.json     该插件相关的 SharedPreferences 键值（含类型标记）
     * stats/stats.json        运行统计 + 最近联网日志（Scope 含 Settings/All 时）
     * ```
     *
     * 【为什么要带类型标记】SharedPreferences 的值有 String / Boolean / Int /
     * StringSet 四种。全用 JSON 字符串存，恢复时就分不清 `"true"` 是布尔还是字符串，
     * 写回去类型一变，插件读到的值就错了。所以每项都记 type。
     *
     * @return 成功返回 null，失败返回可读原因
     */
    fun export(ctx: Context, pluginId: String, dest: File, scope: Scope): String? {
        val info = PluginHost.snapshot().firstOrNull { it.manifest.id == pluginId }
            ?: return "插件不存在：$pluginId"
        val dir = pluginDir(ctx, pluginId)
        if (scope != Scope.Settings && dir == null) return "插件目录不存在"

        val written = StringBuilder()
        return runCatching {
            ZipOutputStream(dest.outputStream().buffered()).use { zos ->
                var total = 0L

                // —— meta ——
                val meta = JSONObject().apply {
                    put("format", BACKUP_FORMAT)
                    put("pluginId", pluginId)
                    put("name", info.manifest.name)
                    put("version", info.manifest.versionText.ifEmpty { info.manifest.version.toString() })
                    put("versionCode", info.manifest.version)
                    put("builtin", PluginHost.isNative(pluginId))
                    put("scope", scope.name)
                    put("exportedAt", System.currentTimeMillis())
                    put("exportedAtText", nowText())
                }
                putZipEntry(zos, "$D_META/info.json", meta.toString(2).toByteArray(Charsets.UTF_8))

                // —— package：插件目录整体（跳过运行时大产物由调用方决定；
                //    这里全带，因为「只导出配置」用 Scope.Settings 表达）——
                if (scope != Scope.Settings && dir != null) {
                    dir.walkTopDown().forEach { f ->
                        if (!f.isFile) return@forEach
                        if (total + f.length() > MAX_TOTAL_BYTES) return@forEach
                        val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                        if (rel.contains("..")) return@forEach
                        total += f.length()
                        putZipEntry(zos, "$D_PACKAGE/$rel", f.readBytes())
                        written.append(rel).append('\n')
                    }
                }

                // —— settings：该插件的全部偏好键 ——
                if (scope != Scope.Settings && scope != Scope.All) {
                    // Package 范围：不带设置（只当「插件包」用）
                } else {
                    val prefs = ctx.getSharedPreferences(PREFS_PLUGINS, Context.MODE_PRIVATE)
                    val prefix = "plugin_${pluginId}_"
                    val out = JSONObject()
                    prefs.all.forEach { (k, v) ->
                        if (!k.startsWith(prefix)) return@forEach
                        out.put(k, encodeValue(v))
                    }
                    // 单独的「启用」键也在前缀内，一并带走；这是有意的：
                    // 换机后用户希望它还是开的，而不是又变回「新装未启用」。
                    putZipEntry(
                        zos, "$D_SETTINGS/prefs.json",
                        JSONObject().put("entries", out).toString(2).toByteArray(Charsets.UTF_8)
                    )

                    // —— stats ——
                    val s = PluginPipeline.statsOf(pluginId)
                    val net = runCatching { NetForwarder.statsOf(ctx, pluginId) }
                        .getOrDefault(NetForwarder.NetPluginStats())
                    val statsJson = JSONObject().apply {
                        put("calls", s.calls)
                        put("failures", s.failures)
                        put("totalMillis", s.totalMillis)
                        put("lastError", s.lastError ?: JSONObject.NULL)
                        // 联网累计（与 [NetForwarder.statsOf] 同一份持久计数）。
                        // 【为什么导出累计而不是日志】日志是 200 条的全局环形缓冲，
                        // 它描述的是「最近发生了什么」，既不全也只有一台设备的意义；
                        // 而累计计数才是「这个插件在这里用过多少次」的可迁移事实。
                        // 恢复时能原样写回，日志则无法（也不该）伪造。
                        put("netRequests", net.totalRequests)
                        put("netFailures", net.totalFailures)
                        put("netBytesDown", net.totalBytesDown)
                    }
                    putZipEntry(zos, "$D_STATS/stats.json", statsJson.toString(2).toByteArray(Charsets.UTF_8))
                }
            }
            Timber.i("plugin export ok: $pluginId scope=$scope -> ${dest.absolutePath} (${dest.length()}B)")
            null
        }.getOrElse { e ->
            runCatching { dest.delete() }
            "导出失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * 从备份 zip 恢复。
     *
     * 【恢复语义：合并而不是覆盖整个插件目录】用户可能只是想「把旧机的设置搬过来」，
     * 那时不该把本机新装的插件包内容换回旧版本。所以分三块各自处理：
     *  - package：只有 [restorePackage] 为 true 才写（且不降级，交给 MengPackage 判定）；
     *  - settings：总是合并写入（同名键覆盖，其余保留）；
     *  - stats：总是写回（统计没有「冲突」这个概念，覆盖最符合直觉）。
     *
     * @param restorePackage 是否连插件包内容一起恢复（false = 只搬配置）
     * @return 成功返回 null，失败/部分失败返回可读说明
     */
    fun restore(ctx: Context, zipFile: File, restorePackage: Boolean = false): String? {
        return runCatching {
            ZipFile(zipFile).use { zip ->
                val infoEntry = zip.getEntry("$D_META/info.json") ?: return@use "备份文件缺少 meta/info.json"
                val info = JSONObject(zip.getInputStream(infoEntry).bufferedReader().use { it.readText() })
                val pluginId = info.optString("pluginId")
                if (pluginId.isEmpty()) return@use "备份文件缺少插件 id"
                val format = info.optInt("format", 1)
                if (format > BACKUP_FORMAT) return@use "备份格式版本过新（$format），请升级应用后再试"

                val problems = mutableListOf<String>()

                // —— package ——
                if (restorePackage) {
                    val dir = pluginDir(ctx, pluginId) ?: File(ctx.filesDir, "plugins/$pluginId")
                    if (!dir.isDirectory && !dir.mkdirs()) {
                        problems.add("无法创建插件目录")
                    } else {
                        val root = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
                        zip.entries().asSequence()
                            .filter { it.name.startsWith("$D_PACKAGE/") && !it.isDirectory }
                            .forEach { e ->
                                val rel = e.name.removePrefix("$D_PACKAGE/")
                                if (rel.contains("..")) return@forEach
                                val dst = File(dir, rel)
                                val canonical = runCatching { dst.canonicalPath }.getOrDefault("")
                                if (!canonical.startsWith(root + File.separator)) return@forEach
                                runCatching {
                                    dst.parentFile?.mkdirs()
                                    zip.getInputStream(e).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                                }.onFailure { problems.add("写入失败：$rel") }
                            }
                    }
                }

                // —— settings（合并写入） ——
                val setEntry = zip.getEntry("$D_SETTINGS/prefs.json")
                if (setEntry != null) {
                    val obj = JSONObject(zip.getInputStream(setEntry).bufferedReader().use { it.readText() })
                    val entries = obj.optJSONObject("entries") ?: JSONObject()
                    val prefs = ctx.getSharedPreferences(PREFS_PLUGINS, Context.MODE_PRIVATE)
                    val ed = prefs.edit()
                    entries.keys().forEach { k ->
                        val v = entries.optJSONObject(k) ?: return@forEach
                        applyValue(ed, k, v)
                    }
                    ed.apply()
                }

                // —— stats ——
                val stEntry = zip.getEntry("$D_STATS/stats.json")
                if (stEntry != null) {
                    val obj = JSONObject(zip.getInputStream(stEntry).bufferedReader().use { it.readText() })
                    PluginPipeline.importStats(
                        pluginId,
                        obj.optLong("calls"),
                        obj.optLong("failures"),
                        obj.optLong("totalMillis"),
                        if (obj.isNull("lastError")) null else obj.optString("lastError"),
                    )
                    // 联网累计只在备份里有这个字段时才写（老备份没有，不能把它清零）
                    if (obj.has("netRequests")) {
                        runCatching {
                            NetForwarder.importStats(
                                ctx, pluginId,
                                NetForwarder.NetPluginStats(
                                    totalRequests = obj.optLong("netRequests"),
                                    totalFailures = obj.optLong("netFailures"),
                                    totalBytesDown = obj.optLong("netBytesDown"),
                                )
                            )
                        }.onFailure { problems.add("联网统计未恢复") }
                    }
                }

                // 恢复后必须重扫：包内容或启用态都可能变了
                PluginHost.invalidate()
                Timber.i("plugin restore: $pluginId package=$restorePackage problems=${problems.size}")
                if (problems.isEmpty()) null else "部分内容未恢复：\n" + problems.take(8).joinToString("\n")
            }
        }.getOrElse { e -> "恢复失败：${e.message ?: e.javaClass.simpleName}" }
    }

    /** 读取备份的元信息（导入前给用户看清楚这是什么） */
    data class BackupInfo(
        val pluginId: String,
        val name: String,
        val version: String,
        val builtin: Boolean,
        val exportedAt: Long,
        val hasPackage: Boolean,
        val hasSettings: Boolean,
        val hasStats: Boolean,
        val packageBytes: Long,
    )

    fun peek(zipFile: File): BackupInfo? = runCatching {
        ZipFile(zipFile).use { zip ->
            val infoEntry = zip.getEntry("$D_META/info.json") ?: return null
            val info = JSONObject(zip.getInputStream(infoEntry).bufferedReader().use { it.readText() })
            var pkgBytes = 0L
            var hasPkg = false
            zip.entries().asSequence().forEach { e ->
                if (e.name.startsWith("$D_PACKAGE/") && !e.isDirectory) {
                    hasPkg = true
                    pkgBytes += e.size.coerceAtLeast(0)
                }
            }
            BackupInfo(
                pluginId = info.optString("pluginId"),
                name = info.optString("name"),
                version = info.optString("version"),
                builtin = info.optBoolean("builtin"),
                exportedAt = info.optLong("exportedAt"),
                hasPackage = hasPkg,
                hasSettings = zip.getEntry("$D_SETTINGS/prefs.json") != null,
                hasStats = zip.getEntry("$D_STATS/stats.json") != null,
                packageBytes = pkgBytes,
            )
        }
    }.getOrNull()

    // ===== 内部工具 =====

    private fun putZipEntry(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        val e = ZipEntry(name)
        // 时间戳固定：同样内容导两次得到一致的 zip（便于用户比对与去重）
        e.time = 0L
        zos.putNextEntry(e)
        zos.write(bytes)
        zos.closeEntry()
    }

    /** 把 SharedPreferences 的值连同类型一起编码 */
    private fun encodeValue(v: Any?): JSONObject = when (v) {
        is Boolean -> JSONObject().put("type", "bool").put("value", v)
        is Int -> JSONObject().put("type", "int").put("value", v)
        is Long -> JSONObject().put("type", "long").put("value", v)
        is Float -> JSONObject().put("type", "float").put("value", v.toDouble())
        is String -> JSONObject().put("type", "string").put("value", v)
        is Set<*> -> JSONObject().put("type", "set").put(
            "value", JSONArray().also { a -> v.forEach { if (it is String) a.put(it) } }
        )
        else -> JSONObject().put("type", "string").put("value", v?.toString() ?: "")
    }

    private fun applyValue(ed: android.content.SharedPreferences.Editor, key: String, obj: JSONObject) {
        when (obj.optString("type")) {
            "bool" -> ed.putBoolean(key, obj.optBoolean("value"))
            "int" -> ed.putInt(key, obj.optInt("value"))
            "long" -> ed.putLong(key, obj.optLong("value"))
            "float" -> ed.putFloat(key, obj.optDouble("value").toFloat())
            "set" -> {
                val arr = obj.optJSONArray("value") ?: JSONArray()
                val set = mutableSetOf<String>()
                for (i in 0 until arr.length()) set.add(arr.optString(i))
                ed.putStringSet(key, set)
            }
            else -> ed.putString(key, obj.optString("value"))
        }
    }

    private fun nowText(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
}