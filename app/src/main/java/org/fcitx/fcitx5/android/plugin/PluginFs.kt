/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import android.content.Context
import java.io.File

/**
 * 插件文件系统的**唯一解析入口**。
 *
 * ===== 为什么需要这个 =====
 *
 * 多级目录放开后，「插件目录里的某个文件」不再只是一层名字：可能是
 * `logo.png`，也可能是 `assets/stickers/001.png`。而在本次改造前，宿主里
 * 构造这个路径的写法散在十几处，全是 `File(filesDir, "plugins/$id")` 加
 * `File(dir, name)` 手工拼接——每一处都是一次独立的穿越风险：
 *
 *   - 面板渲染器拼图片路径；
 *   - 面板窗口拼 FILE/IMAGE 提交路径；
 *   - 音效播放器拼音频路径；
 *   - `ctx.images` 扫目录；
 *   - 数据管理页算目录大小。
 *
 * 这些地方过去各自写一遍 `name.contains("..")` 之类的检查。检查本身不算错，
 * 但**漏一处就是洞**，而且漏的那一处通常没人测过（比如只有 .tgs 才走的分支）。
 *
 * 所以这里把「相对路径 → 绝对 File」收成一个函数：越界一律抛
 * [IllegalArgumentException]，调用方用 [resolveOrNull] 拿可空的版本。
 *
 * ===== 相对路径的语义 =====
 *
 * - 传 `""` / `null` → 插件根目录本身；
 * - 传 `logo.png` → 根目录下这个文件（**老契约的裸文件名天然等价**，
 *   所以升级提交协议不需要插件改一行）；
 * - 传 `assets/a/b.png` → 子目录里的文件。
 *
 * 【为什么用 canonicalPath 而不是字符串判 `..`】字符串判断要枚举所有形态
 * （`..`、`../`、`a/../b`、`%2e%2e`、符号链接），漏一个就是洞。canonical 把
 * 这些统一展开成真实路径再比前缀，只有一处判据。
 */
object PluginFs {

    /** 插件根目录：`filesDir/plugins/<id>` */
    fun root(ctx: Context, pluginId: String): File = File(ctx.filesDir, "plugins/$pluginId")

    /**
     * 相对路径 → 绝对 File。越界抛 [IllegalArgumentException]。
     *
     * 【为什么不在这里 mkdirs】解析与创建是两件事：读路径（渲染器、音效播放）
     * 不该顺手建目录，否则一次失败的渲染会在磁盘上留下空目录。写路径由调用方
     * 自己 `parentFile?.mkdirs()`（见 [ensureParent]）。
     */
    fun resolve(ctx: Context, pluginId: String, rel: String?): File =
        resolveUnder(root(ctx, pluginId), rel)
            ?: throw IllegalArgumentException("path escapes plugin dir: $rel")

    /** [resolve] 的可空版本：越界/非法时返回 null，不抛。 */
    fun resolveOrNull(ctx: Context, pluginId: String, rel: String?): File? =
        runCatching { resolve(ctx, pluginId, rel) }.getOrNull()

    /**
     * 以**已解析的根目录**为基准做同样的判定。
     *
     * 【为什么要这个重载】渲染器手里只有 `pluginDir: String?`（一个绝对路径），
     * 没有 Context 也没有插件 id。若只提供 `resolve(ctx, id, rel)`，渲染器就
     * 用不上统一口径——而它恰恰是最需要的一处（每个图片格子都要拼路径）。
     * 让调用方各自拼 `File(dir, name)` 再自己判穿越，就等于把洞留给最热的那条路径。
     *
     * @return 越界/绝对路径时 null
     */
    fun resolveUnder(root: File, rel: String?): File? {
        if (rel.isNullOrEmpty()) return root
        if (rel.startsWith("/") || rel.startsWith("\\")) return null
        return runCatching {
            val f = File(root, rel)
            val basePath = root.canonicalFile.path + File.separator
            require(f.canonicalFile.path.startsWith(basePath))
            f
        }.getOrNull()
    }

    /**
     * 给待写的文件建好父目录。
     *
     * 【为什么要单独一个函数】`File(root, "assets/a/b.png").outputStream()` 在
     * `assets/a/` 不存在时抛 FileNotFoundException。多级目录下这条路径随时会
     * 走到（用户第一次导入子目录素材），而错误信息只有一个文件名，看不出
     * 「父目录没建」才是原因。
     */
    fun ensureParent(f: File): File {
        f.parentFile?.mkdirs()
        return f
    }

    /**
     * 多根解析：先插件自己的目录，再依次查它的外挂数据包。
     *
     * ===== 为什么解析要跨根 =====
     *
     * 数据包落盘在 `files/datapacks/<parent>/<id>/`，**不在**插件目录里
     * （理由见 [MengDataPack] 的类注释：插件升级会整目录替换，放里面必被删）。
     * 但插件读文件时只有一个「相对路径」的概念——它不该关心这个文件属于
     * 本体还是某个数据包。于是路径里带一个 `@<packId>/` 前缀，解析时按前缀
     * 换根，插件侧看到的仍是一个普通相对路径。
     *
     * ===== 为什么前缀不落盘成实际目录 =====
     *
     * 也可以安装时把数据包**硬链/拷贝**进插件目录的 `@<packId>/`，那样解析
     * 完全不用改。但拷贝会让同一份数据在磁盘上存在两遍（数据包常是几十 MB
     * 的词库），而硬链在跨分区/后续升级时又会断。换根只多一次字符串判断。
     *
     * @return 找不到或越界都返回 null（调用方按「文件不存在」处理）
     */
    fun resolveInRoots(ctx: Context, pluginId: String, rel: String?): File? {
        val split = MengDataPack.split(rel)
        if (split == null) return resolveOrNull(ctx, pluginId, rel)
        val (packId, tail) = split
        // 数据包现在可以装在分类目录里（`datapacks/<插件>/<分类>/<包>`），
        // 所以不能再用 `packDir(parent, id)` 直接拼——那只会拼出「无分类」的位置。
        // 必须从已装列表里查它的真实目录。
        val dir = MengDataPack.dirOf(ctx, pluginId, packId) ?: return null
        // 越界判定复用同一个函数：数据包目录同样不允许 `..` 逃出去。
        // 数据包是**外部输入**（可以单独分发），这条边界比自己目录更要紧。
        return resolveUnder(dir, tail)
    }

    /**
     * 某个插件全部可见的根：本体在前，数据包在后（同名时本体优先）。
     *
     * 【这里为什么不去重，而 [scan] 去重】两处口径不同是故意的：
     *
     *   - [scan] 产出的是**给面板列选项的清单**。两个分类下有同名包时列两条
     *     一模一样的选项是纯 bug——用户点哪条都读到同一个文件。
     *   - 这里产出的是**搜索路径列表**。分类使同名包出现时，`@<id>/...`
     *     只能解析到排序第一条（见 [MengDataPack.dirOf]），所以第二个包当前
     *     确实访问不到。但把它的目录留在列表里不是错：将来若支持
     *     `@<分类>/<id>/...` 这种带层级的写法，完整列表正是它需要的。
     *     现在就去重，等于提前把那条路堵死，而且堵得毫无痕迹。
     *
     * 换句话说：**列给用户看的要去重，留给自己用的不去重**。
     */
    fun rootsOf(ctx: Context, pluginId: String): List<File> {
        val own = root(ctx, pluginId)
        val packs = MengDataPack.list(ctx, pluginId).map { it.dir }
        return listOf(own) + packs
    }

    /** 文件类别：让 `ctx.assets` 的条目自带 kind，插件不必自己判扩展名 */
    fun kindOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png", "jpg", "jpeg", "webp", "gif" -> "image"
        "tgs" -> "sticker"
        "mp3", "wav", "ogg", "m4a" -> "audio"
        "txt", "csv", "tsv", "json", "yaml", "yml", "lua", "md" -> "data"
        else -> "other"
    }

    /**
     * 扫插件目录，列出素材 / 数据 / 词典三类相对路径。
     *
     * ===== 为什么一次扫出三类 =====
     *
     * `ctx.assets` / `ctx.files` / `ctx.dictFiles` 三个字段都是「同一棵目录树的
     * 不同视角」。分三次 walk 会让一次面板渲染走三遍磁盘，而目录里几十上百个
     * 贴纸很常见。
     *
     * ===== 为什么限定深度 =====
     *
     * 与 `MengPackage` 的准入规则一致（最多 3 层目录 + 文件名）。包内的文件是
     * 装包时按那个规则放进去的，但**运行期插件自己也能往里写**（LUADICT 通道、
     * 用户导入的素材），所以这里仍按同一深度上限走，避免遍历一棵失控的树。
     *
     * @param maxPerKind 每类最多返回多少条（默认沿用 PLUGIN_IMAGES_MAX 的口径）
     */
    fun scan(ctx: Context, pluginId: String, maxPerKind: Int = 60): Scan {
        val base = root(ctx, pluginId)
        val assets = ArrayList<Entry>()
        val files = ArrayList<Entry>()
        val dicts = ArrayList<String>()
        // gen/ 与 code_* 是宿主的派生缓存，不是插件素材：
        // gen/ 是 AI 生图的落盘处（每调一次多一张），code_* 是码图（样式一变就重画）。
        // 列为素材候选只会把用户真正的头像/贴纸挤出上限。
        val skipDirs = setOf("gen")
        walk(base, base, 0, skipDirs) { rel, f ->
            val kind = kindOf(f.name)
            when {
                // assets/ 下的一切按扩展名归类
                rel.startsWith("assets/") && kind != "other" && kind != "data" ->
                    assets.add(Entry(rel, kind, f.length()))
                // 根目录的平铺素材（老布局）：同样列出，扩展名说了算
                !rel.contains('/') && (kind == "image" || kind == "sticker" || kind == "audio") &&
                    !f.name.startsWith("code_") ->
                    assets.add(Entry(rel, kind, f.length()))
                // data/ 下的可读数据文件
                rel.startsWith("data/") -> files.add(Entry(rel, "data", f.length()))
                // dict/ 与根目录的词典
                rel.startsWith("dict/") && f.name.endsWith(".txt", ignoreCase = true) ->
                    dicts.add(rel)
                !rel.contains('/') && f.name.startsWith("dict") &&
                    f.name.endsWith(".txt", ignoreCase = true) ->
                    dicts.add(rel)
            }
        }
        // ===== 外挂数据包也要列进同一份清单 =====
        //
        // 【为什么必须扫】数据包里的贴纸、词库如果不出现在 ctx.assets /
        // ctx.dictFiles 里，插件就只能靠作者写死文件名去访问——而数据包是
        // 「用户随时会换的增量内容」，写死等于把增量变回静态。列出来之后，
        // 插件里那套「把 ctx.assets 排成可点选项」的现成逻辑对数据包一样成立。
        //
        // 【为什么排在插件本体之后】同名文件本体优先（见 resolveInRoots），
        // 清单顺序与解析优先级保持一致，用户看到的第一个就是真正会被读到的那个。
        //
        // 【按 id 去重，不是按目录】`@<id>/` 这个前缀里没有分类层级（插件不该
        // 关心自己的数据包放在哪个分类下），所以两个分类下同名的包在插件看来
        // 就是同一个 id。列两遍会让面板里出现两条一模一样的选项，而点哪条都
        // 只会读到同一个文件（[MengDataPack.dirOf] 取第一条）。这里同口径去重。
        val seenPackIds = HashSet<String>()
        for (pack in MengDataPack.list(ctx, pluginId)) {
            if (!seenPackIds.add(pack.id)) continue
            val pre = MengDataPack.PREFIX + pack.id + "/"
            walk(pack.dir, pack.dir, 0, emptySet()) { rel, f ->
                val kind = kindOf(f.name)
                when {
                    kind == "image" || kind == "sticker" || kind == "audio" ->
                        assets.add(Entry(pre + rel, kind, f.length()))
                    f.name.endsWith(".txt", ignoreCase = true) &&
                        (rel.startsWith("dict/") || f.name.startsWith("dict")) ->
                        dicts.add(pre + rel)
                    else -> files.add(Entry(pre + rel, "data", f.length()))
                }
            }
        }
        return Scan(
            assets = assets.sortedBy { it.path }.take(maxPerKind),
            files = files.sortedBy { it.path }.take(maxPerKind),
            dictFiles = dicts.sorted().take(maxPerKind),
        )
    }

    private fun walk(
        base: File,
        dir: File,
        depth: Int,
        skipDirs: Set<String>,
        onFile: (rel: String, f: File) -> Unit,
    ) {
        if (depth > MAX_DEPTH) return
        val children = dir.listFiles() ?: return
        for (c in children) {
            val rel = c.relativeTo(base).path.replace('\\', '/')
            if (c.isDirectory) {
                if (c.name in skipDirs) continue
                walk(base, c, depth + 1, skipDirs, onFile)
            } else if (c.isFile && c.canRead()) {
                onFile(rel, c)
            }
        }
    }

    /** 与 MengPackage 的层级上限对齐：3 层目录 + 文件名 */
    private const val MAX_DEPTH = 3

    /** 一条素材/数据文件的描述（作为 ctx 字段的 JSON 元素） */
    data class Entry(val path: String, val kind: String, val size: Long)

    /** 一次扫描的结果 */
    data class Scan(
        val assets: List<Entry>,
        val files: List<Entry>,
        val dictFiles: List<String>,
    )
}