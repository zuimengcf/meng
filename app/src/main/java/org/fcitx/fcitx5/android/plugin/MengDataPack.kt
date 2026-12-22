/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * 外挂数据包：挂在某个已装插件下面的一坨**纯数据**。
 *
 * ===== 它解决什么问题 =====
 *
 * 插件的「数据」原先只有两条路：
 *
 *   ① 打进插件包（`dict_car.txt`、`data/xxx.json`）——改五十条词库也得重发一个
 *      完整插件包，版本号得往上走，用户得重装一遍，装上还要重建 dict.db。
 *   ② 用户自己导入（LUADICT 通道 / 素材选择器）——只对会操作的用户有效，
 *      而且导入的东西绑在这台机器上，换台设备就没了。
 *
 * 数据包是第三条路：**一个能单独分发、单独升级、不会随插件升级消失的数据捆**。
 * 它没有代码，宿主不为它建插件条目、不给它开关，它只是「某个插件的额外数据根」。
 *
 * ===== 落盘位置 =====
 *
 *   files/datapacks/<parentId>/<packId>/...
 *
 * 为什么不是 `files/plugins/<parentId>/` 下：那是插件的整目录替换区，升级即清。
 * 为什么不是 `files/datapacks/<packId>/`：不同插件可能撞 id（都叫 `dict`），
 * 按 parent 分一层，命名空间天然隔离，卸载插件时也能一个目录端掉它的全部数据包。
 *
 * ===== 插件怎么看到它 =====
 *
 * 数据包的根目录会被当作**插件的附加只读根**参与解析（见 [PluginFs.resolveInRoots]）：
 *
 *   - `ctx.assets` / `ctx.files` / `ctx.dictFiles` 里出现 `@<packId>/x.png`；
 *   - 面板里 `{"image":"@<packId>/x.png"}` 能直接渲染；
 *   - 插件自己拼 `File(dir, "@<packId>/x.png")` 也能读到。
 *
 * 前缀用 `@` 的理由：插件目录里不可能有以 `@` 开头的文件名——`MengPackage`
 * 的 [PATH_SEGMENT] 只允许字母数字下划线短横开头，运行期插件自己写文件也走
 * 同一套校验。所以 `@` 是一个**永远不会与真实文件名撞车**的命名空间分隔符。
 * 换成 `packs/` 这类看着更自然的名字反而危险：某天某个插件真在根目录建了个
 * `packs/`，两个来源就混成一片，谁覆盖谁说不清。
 */
object MengDataPack {

    /** 数据包根目录：`files/datapacks/` */
    fun baseDir(ctx: Context): File = File(ctx.filesDir, "datapacks")

    /**
     * 某个插件名下所有数据包的父目录：`files/datapacks/<parent>/`。
     *
     * [parentId] 允许**多级**（`telebox/stickers`），于是同一个插件可以把自己的
     * 数据包按用途分到不同分类目录里，而不是全部平铺在一层。
     *
     * ===== 为什么需要分类 =====
     *
     * 一个插件可能有几类完全不相干的外挂内容：贴纸一套、词库一套、皮肤一套。
     * 平铺在 `datapacks/telebox/` 下时，用户在数据页看到的是十几个 `xxx-stickers`、
     * `xxx-dict`、`xxx-skin` 挤在一起，只能靠命名前缀自己分辨——而命名约束
     * 是软的，谁都可以不遵守。分成 `datapacks/telebox/stickers/` 之后，
     * 「这是哪一类」由**位置**表达，不依赖作者起名。
     *
     * ===== 多级不放松路径安全 =====
     *
     * 每一段都必须过 [ID_OK]，因此 `..`、绝对路径、空白段全部进不来。
     * 校验放在这里而不是只放在安装入口：运行期读文件也会走到这个函数，
     * 而那时 `parentId` 可能来自已经落盘的 manifest —— 落盘内容也要当外部输入看。
     */
    fun parentDir(ctx: Context, parentId: String): File {
        val clean = normalizeParent(parentId)
            ?: throw IllegalArgumentException("非法 parent: $parentId")
        return File(baseDir(ctx), clean)
    }

    /** [parentDir] 的可空版本：非法时返回 null，不抛 */
    fun parentDirOrNull(ctx: Context, parentId: String): File? =
        normalizeParent(parentId)?.let { File(baseDir(ctx), it) }

    /**
     * 把多级 parent 归一成安全的相对路径（`a/b/c`）；非法返回 null。
     *
     * 空串视为「没有分类」——数据包直接挂在 `datapacks/<packId>` 下。
     * 留这个口子是为了让**旧包**（manifest 里 parent 只写插件 id）继续可装，
     * 而不是强迫所有作者改一遍。
     */
    fun normalizeParent(parentId: String?): String? {
        val raw = parentId?.trim().orEmpty()
        if (raw.isEmpty()) return null
        // 【为什么先判绝对路径】下面那步会过滤掉空段，于是 "/etc" 会被
        // 归一成 "etc"——一个合法的相对路径。安全上它仍在 datapacks/ 之内，
        // 但作者写的是绝对路径，静默改写只会让他以为宿主拼错了路径。
        if (raw.startsWith("/")) return null
        val segs = raw.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return null
        if (segs.size > MAX_PARENT_DEPTH) return null
        if (segs.any { !ID_OK.matches(it) }) return null
        return segs.joinToString("/")
    }

    /** parent 最多几级（`<插件id>/<分类>/<子分类>` 够用了，再深是自找麻烦） */
    private const val MAX_PARENT_DEPTH = 3

    /** 单个数据包目录：`files/datapacks/<parent>/<packId>/` */
    fun packDir(ctx: Context, parentId: String, packId: String): File =
        File(parentDir(ctx, parentId), packId)

    /** 相对路径里的数据包前缀 */
    const val PREFIX = "@"

    /**
     * 从「`@packId/路径`」里拆出 packId 和剩余路径；不是这个形态就返回 null。
     *
     * 【为什么要求后面必须还有一段】`@abc` 单独出现时语义不明：是数据包 abc 的
     * 根目录，还是一个叫 `@abc` 的文件？前者需要目录列表，后者在插件目录里
     * 不可能存在。判成「不是数据包路径」最安全——调用方会退回普通解析，
     * 结果是「找不到这个文件」，而不是「打开了一个目录」。
     */
    fun split(rel: String?): Pair<String, String>? {
        if (rel == null || !rel.startsWith(PREFIX)) return null
        val rest = rel.substring(PREFIX.length)
        val slash = rest.indexOf('/')
        if (slash <= 0 || slash == rest.length - 1) return null
        val id = rest.substring(0, slash)
        val tail = rest.substring(slash + 1)
        if (!ID_OK.matches(id) || tail.contains("..")) return null
        return id to tail
    }

    private val ID_OK = Regex("^[A-Za-z0-9_-]+$")

    /** 一个已装数据包的概要（给插件列表 / 数据页展示） */
    data class Installed(
        val id: String,
        val name: String,
        val versionText: String,
        val dir: File,
        /**
         * 这个包挂在哪个分类下（`datapacks/` 之后的相对路径，含插件 id）。
         *
         * 【为什么要它】分类目录使包 id 可能重名（两个分类下各有一个 `stickers`）。
         * 卸载、解析 `@packId/...` 都必须知道「是哪一个」，光靠 id 做不到。
         * 默认值让所有既有构造点零改动——不填就等于「包 id 就是它的父」。
         */
        val parentId: String = "",
    ) {
        /** 这个包带了几个文件（懒算，只在展示时用） */
        val fileCount: Int get() = runCatching {
            dir.walkTopDown().count { it.isFile }
        }.getOrDefault(0)
    }

    /**
     * 列出某个插件名下的全部数据包（按 id 排序，顺序稳定）。
     *
     * 会**递归进分类目录**（`datapacks/<插件>/<分类>/`），因为分类只是容器，
     * 用户关心的是「这个插件一共有哪些数据包」，而不是「它在第几层」。
     *
     * 【为什么不把分类本身也当成一条】分类目录没有 pack.json，它不是包。
     * 判据统一为那个文件——与 [countPacks] 完全同一套口径。
     *
     * 【包 id 现在可能重名】两个分类下各有一个 `stickers`。返回值仍带包目录名，
     * 但 [Installed.parentId] 带出了它的分类路径；定位与卸载必须用
     * `parentId + id` 这一对，光用 id 会删错。
     */
    fun list(ctx: Context, parentId: String): List<Installed> {
        val dir = parentDirOrNull(ctx, parentId) ?: return emptyList()
        return walkPacks(dir, parentId)
    }

    /** 全部已装数据包（数据页/统计用），按分类路径再按包 id 排序 */
    fun listAll(ctx: Context): List<Installed> {
        val base = baseDir(ctx)
        if (!base.isDirectory) return emptyList()
        val out = ArrayList<Installed>()
        base.listFiles()?.sortedBy { it.name }?.forEach { f ->
            if (f.isDirectory) out.addAll(walkPacks(f, f.name))
        }
        return out.sortedWith(compareBy({ it.parentId }, { it.id }))
    }

    /**
     * 递归一个目录，收集其中的数据包。
     *
     * @param dir     要扫的目录
     * @param relPath 该目录相对 `datapacks/` 的路径，原样写进 [Installed.parentId]
     */
    private fun walkPacks(dir: File, relPath: String): List<Installed> {
        val out = ArrayList<Installed>()
        dir.listFiles()?.sortedBy { it.name }?.forEach { d ->
            if (!d.isDirectory) return@forEach
            if (File(d, MENG_PACK_MANIFEST).isFile) {
                val meta = runCatching {
                    JSONObject(File(d, MENG_PACK_MANIFEST).readText(Charsets.UTF_8))
                }.getOrNull()
                out.add(
                    Installed(
                        id = d.name,
                        name = meta?.optString("name", "")?.ifEmpty { d.name } ?: d.name,
                        versionText = meta?.optString("version", "") ?: "",
                        dir = d,
                        parentId = relPath,
                    )
                )
            } else {
                // 没有 pack.json 就当分类目录，继续往下
                out.addAll(walkPacks(d, "$relPath/${d.name}"))
            }
        }
        return out.sortedBy { it.id }
    }

    /**
     * 按包 id 找它的实际目录（在已装列表里查）。
     *
     * ===== 为什么不能直接拼路径 =====
     *
     * 有了分类目录之后，`packDir(ctx, parent, id)` 拼出来的只是
     * `datapacks/<parent>/<id>`——那是**没有分类**时的位置。包若装在
     * `datapacks/telebox/stickers/<id>` 里，拼出来的目录根本不存在。
     * 而插件侧看到的仍是 `@<id>/...`（它不该关心分类），所以宿主必须
     * 自己把 id 解析成真实目录。
     *
     * 【重名取第一条】两个分类下各有一个 `stickers` 时，[list] 的排序是
     * 稳定且确定的（分类路径序 + id 序），取第一条保证「读到的」与
     * 「数据页第一条」永远是同一个，而不是随 listFiles 顺序飘。
     *
     * @return 解析到的目录；没装过这个 id 返回 null
     */
    fun dirOf(ctx: Context, parentId: String, packId: String): File? =
        list(ctx, parentId).firstOrNull { it.id == packId }?.dir

    /**
     * 安装一个数据包（zip 已在本地临时文件上）。
     *
     * @param parentId 宿主插件 id（来自 manifest 的 `parent` 字段）
     * @return 安装结果。语义与 [MengPackage.InstallResult] 对齐，方便 UI 复用同一条提示链。
     */
    fun install(file: File, ctx: Context, parentId: String, packId: String, versionText: String): MengPackage.InstallResult {
        // parent 允许 `a/b` 这种多级分类，所以不能再用单段正则；
        // 归一失败（含 `..`、绝对路径、段太深）一律拒装。
        val parentClean = normalizeParent(parentId)
            ?: return MengPackage.InstallResult(false, error = "数据包 parent 含非法字符: $parentId")
        if (!ID_OK.matches(packId)) {
            return MengPackage.InstallResult(false, error = "数据包 id 含非法字符")
        }
        // 【为什么必须要求宿主插件已存在】数据包的全部用途是「给某个插件补数据」。
        // 插件不在，装进去的东西没有任何读者：用户在数据页看到一坨文件，
        // 却没有任何界面会用到它。这种「装成功了但什么也没发生」的状态最难排查，
        // 所以在门口就拦下，并说清楚该先装什么。
        // 宿主插件 id 是 parent 的**第一段**（多级 parent 的其余段只是分类目录，
        // 它们不需要插件存在——分类是用户/作者新建的）。
        val hostId = parentClean.substringBefore('/')
        if (!PluginFs.root(ctx, hostId).isDirectory) {
            return MengPackage.InstallResult(
                false,
                error = "宿主插件 $hostId 尚未安装，数据包无处挂载",
            )
        }
        val target = packDir(ctx, parentId, packId)
        // 拒绝降级：同 id 已装且版本更高 → 不装。
        // 版本号是自由文本（"1.0"、"2024-06"），只做「完全相同的字符串就跳过」的弱比较：
        // 数据包不像插件那样有 API 兼容问题，强行走版本大小比较只会挡住「用日期当版本」的合法用法。
        val oldMf = File(target, MENG_PACK_MANIFEST)
        if (oldMf.isFile) {
            val oldVer = runCatching {
                JSONObject(oldMf.readText(Charsets.UTF_8)).optString("version", "")
            }.getOrDefault("")
            if (oldVer.isNotEmpty() && oldVer == versionText) {
                return MengPackage.InstallResult(
                    true, pluginId = packId, error = null,
                    pluginName = packId, oldVersionText = oldVer, newVersionText = versionText,
                )
            }
        }
        val firstInstall = !target.isDirectory
        val tmpDir = File(ctx.cacheDir, "meng_dp_${parentId}_${packId}_${System.currentTimeMillis()}")
        try {
            tmpDir.mkdirs()
            var total = 0L
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                var count = 0
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory) continue
                    if (++count > MAX_ENTRIES) {
                        return MengPackage.InstallResult(false, error = "数据包条目过多 (>$MAX_ENTRIES)")
                    }
                    val name = e.name
                    // 数据包的准入规则与插件包**刻意不同**：这里不认固定文件名、
                    // 不按扩展名分类，只要求「路径安全」。
                    //
                    // 【为什么】数据包的内容宿主一概不解析——它只被插件读。
                    // 若也套插件那套白名单，插件作者每加一种数据格式都要等宿主发版，
                    // 而数据包存在的意义正是「不用等宿主」。
                    // 唯一不能放松的是路径安全（下面这段），因为它决定宿主会不会
                    // 在别的目录里写文件。
                    if (name.startsWith("/") || name.contains("..") || name.startsWith("\\")) {
                        return MengPackage.InstallResult(false, error = "bad entry: $name")
                    }
                    val segs = name.split('/')
                    if (segs.any { !SEGMENT.matches(it) }) {
                        return MengPackage.InstallResult(false, error = "bad entry: $name")
                    }
                    if (segs.size > MAX_DEPTH + 1) {
                        return MengPackage.InstallResult(false, error = "路径过深: $name")
                    }
                    if (e.size > MAX_ENTRY) {
                        return MengPackage.InstallResult(false, error = "entry too large: $name")
                    }
                    total += e.size
                    if (total > MAX_TOTAL) {
                        return MengPackage.InstallResult(false, error = "数据包过大 (>${MAX_TOTAL / 1024 / 1024}MB)")
                    }
                    val dst = MengPackage.dstOf(tmpDir, name)
                    zip.getInputStream(e).use { i ->
                        dst.outputStream().use { o -> copyBounded(i, o) }
                    }
                }
            }
            if (!File(tmpDir, MENG_PACK_MANIFEST).isFile) {
                return MengPackage.InstallResult(false, error = "数据包缺少 $MENG_PACK_MANIFEST")
            }
            target.parentFile?.mkdirs()
            target.deleteRecursively()
            if (!tmpDir.renameTo(target)) {
                target.mkdirs()
                tmpDir.copyRecursively(target, overwrite = true)
            }
        } catch (e: Exception) {
            return MengPackage.InstallResult(false, error = e.message)
        } finally {
            tmpDir.deleteRecursively()
        }
        return MengPackage.InstallResult(
            true,
            pluginId = packId,
            firstInstall = firstInstall,
            pluginName = packId,
            newVersionText = versionText,
        )
    }

    /** 卸载：删目录。只删这一个包，不碰同插件的其它包 */
    fun uninstall(ctx: Context, parentId: String, packId: String): Boolean {
        if (normalizeParent(parentId) == null || !ID_OK.matches(packId)) return false
        val ok = packDir(ctx, parentId, packId).deleteRecursively()
        // 父目录空了就顺手清掉，别在 files/ 里留一堆空壳。
        // 【多级时逐层往上收】`telebox/stickers` 删空后，`telebox` 可能也空了；
        // 只收一层会留下空的分类壳，而空壳在数据页仍会显示成一个可点的分类。
        runCatching {
            val base = baseDir(ctx).canonicalFile
            var dir: File? = parentDir(ctx, parentId).canonicalFile
            while (dir != null && dir != base && dir.path.startsWith(base.path)) {
                if (!dir.delete()) break   // 非空就停，别删别人的
                dir = dir.parentFile
            }
        }
        return ok
    }

    /** 卸载某个插件的全部数据包（插件被卸载时调用） */
    fun uninstallAll(ctx: Context, parentId: String): Int {
        if (normalizeParent(parentId) == null) return 0
        // 【多级要连分类一起清】`uninstallAll("telebox")` 必须把
        // `datapacks/telebox/` 整个删掉——那里现在装着 stickers/ 之类的分类目录。
        // list() 只列直系子目录（会把一个分类当成一个「包」），数量因此对不上
        // 真实包数，所以这里直接数文件系统。
        val n = countPacks(parentDir(ctx, parentId))
        parentDir(ctx, parentId).deleteRecursively()
        return n
    }

    /**
     * 数一个 parent 目录下真实的包数（递归进分类目录）。
     *
     * 「是包」的判据统一为「目录里有 pack.json」——这是把它与分类目录区分开的
     * 唯一办法。分类目录自己没有 manifest，它只是容器。
     */
    fun countPacks(dir: File): Int {
        if (!dir.isDirectory) return 0
        return dir.listFiles()?.sumOf { f ->
            when {
                !f.isDirectory -> 0
                File(f, MENG_PACK_MANIFEST).isFile -> 1
                else -> countPacks(f)   // 分类目录：继续往下数
            }
        } ?: 0
    }

    private val SEGMENT = Regex("^[A-Za-z0-9_.\\-\\u4e00-\\u9fa5]+$")
    private const val MAX_ENTRIES = 20000
    private const val MAX_DEPTH = 4
    private const val MAX_ENTRY = 128L * 1024 * 1024
    private const val MAX_TOTAL = 512L * 1024 * 1024

    /** 与 [MengPackage.copyBounded] 同一套「按真实字节封顶」逻辑（防虚报体积） */
    private fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream) {
        val buf = ByteArray(64 * 1024)
        var written = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            written += n
            if (written > MAX_ENTRY) throw java.io.IOException("entry too large (actual)")
            output.write(buf, 0, n)
        }
    }
}