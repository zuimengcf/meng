/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.fcitx.fcitx5.android.core.data.DataManager
import java.io.File

/**
 * Rime Lua 数据 → 插件词典（dict_*.txt）的一次性搬运通道。
 *
 * 【为什么需要】面板型脚本插件跑在 QuickJS 沙箱里，**没有文件系统 API**，
 * 读不到 Rime 用户目录下的 `lua/data/` 目录里的 txt（Rime 的 Lua 组件数据就放在那）。
 * 于是万象的 751 条车牌提示、1389 条 codex 符号，插件一律看不见。
 *
 * 【为什么转成 dict 而不是回喂原文】
 * 原文（`提示值<Tab>查询键`）进 JS 后还得自己解析、自己建索引，
 * 面板每开一次都要重付费；而宿主侧早有一套现成的词典引擎
 * （[ScriptPlugin.searchDict]）：dict_*.txt → 懒建 SQLite →
 * 精确 / 前缀 / 子串 / 释义反查四级查询 → `ctx.results` 自动注入。
 * **转换一次，之后白嫖现成引擎**，这才是「一次性消耗」的正确形态。
 *
 * 【格式约定】dict_*.txt 是 `词<TAB>释义`，与词典插件完全同构：
 *   车牌：江西南昌 \t 赣B   →   赣B \t 江西南昌
 * 这样 `searchDict("赣")` 走前缀匹配就能列出该省全部号段，
 * `searchDict("赣B")` 走精确匹配拿到城市名，方向倒过来也成立。
 *
 * 【路径白名单】only `lua/` subtree. 只开放 Rime 共享/用户数据目录下的
 * `lua/` 子树 —— LUA_PATH 指向的就是它（见 native-lib.cpp 的 LUA_PATH），
 * 插件需要的数据文件全在里面；其余目录（词库、用户词典、会话状态）不开放。
 */
object RimeLuaDict {

    /** 单次读取上限：tips_show.txt 192KB、codex_sym.txt 19KB，2MB 留足余量 */
    private const val MAX_SOURCE_BYTES = 2L * 1024 * 1024

    /** 输出 dict 文件上限（防插件指定巨大 out 名反复写盘） */
    private const val MAX_OUTPUT_LINES = 20_000

    /**
     * 同步指纹文件名（落在插件自己的目录里）。
     *
     * 记录「每条声明上一次转换时，源文件的长度 / 修改时间 / SHA-256」。
     * 有了它才可能在保持「万象更新自动生效」的同时，不把「App 升级重写同一份
     * 资源」误判成数据变化。
     */
    private const val FINGERPRINT_FILE = "dictsync.json"

    /**
     * 转换器版本：产物格式/生成逻辑变更时递增。
     *
     * 【为什么必须有】指纹记的是「源文件 + 产物还在」，它回答不了
     * 「产物是按哪一版规则生成的」。一旦改了生成逻辑（比如分组索引行从
     * `京` 改成 `京 · 京A`），源文件没动、产物也还在，三级判定全都会说
     * 「不用转」—— 用户装了新版 APK，面板上看到的仍是旧格式的产物。
     * 这种「改了代码却要用户自己清数据才生效」的坑，只能靠版本号堵住：
     * 指纹里带上版本，版本不符即视为「产物已过时」，重转一次。
     *
     * 递增时机：转换产物的**内容格式**变化。
     *   v1 → 初始
     *   v2 → 分组索引行的释义从「组字」改为「组字 · 该组首词」
     */
    private const val CONVERTER_VERSION = 2

    /** 源文件特征：两级判定的依据 */
    private data class SrcStat(
        val len: Long,
        val mtime: Long,
        val sha: String,
        val ver: Int = 0,
    )


    /** 转换结果：要么成功（带落盘行数），要么失败（带可读原因） */
    data class Result(
        val ok: Boolean,
        val outName: String = "",
        val lines: Int = 0,
        val skipped: Int = 0,
        val error: String = "",
    )

    /**
     * 插件在 manifest 里声明的一条「Lua 数据 → 词典」同步规则。
     *
     * 【为什么要声明式，而不是让插件点按钮导入】
     * 铁律是「不复制万象数据、万象更新后必须自动生效」。如果导入靠面板上一个
     * 「导入车牌」按钮，用户不点就永远停在安装那天的数据上——那是快照，不是跟随。
     * 所以规则写进 manifest，宿主每次开面板前先 stat 一次源文件：
     * 源比产物新（或产物不存在）才重转。用户什么都不用做，万象更新即生效。
     *
     * ⚠️ 声明里**没有任何数据**，只有「从哪读、怎么切、写到哪」。
     */
    data class Spec(
        /** lua/ 下的相对路径，如 "data/tips_show.txt" */
        val from: String,
        /** 只取以此开头的行的提示值，如 "车牌："；空则全收 */
        val prefix: String = "",
        /** 输出名，必须 dict*.txt */
        val out: String = "dict_lua.txt",
        val reverse: Boolean = true,
        val merge: Boolean = true,
        val autoOrient: Boolean = false,
        val catalog: String = "",
    )

    /**
     * 按声明同步：只在「源新于产物」时才重转，否则一次 stat 后直接返回。
     *
     * 调用点在 [PluginHost.panelModelOf]（后台线程），所以这里可以放心读文件。
     * 源文件不存在时**不清空已有产物**：万象被临时停用/换方案时，
     * 已有数据继续可用，比「面板突然空了」合理。
     */
    fun syncDeclared(pluginId: String, specs: List<Spec>): Int {
        if (specs.isEmpty()) return 0
        val dir = File(org.fcitx.fcitx5.android.utils.appContext.filesDir, "plugins/$pluginId")
        // 上次同步时记下的特征：out 名 → 源文件特征
        val known = readFingerprint(dir)
        val next = HashMap<String, SrcStat>()
        var converted = 0
        for (sp in specs) {
            val src = resolveUnderLua(sp.from) ?: continue
            val dst = File(dir, sp.out)
            // ── 三级判定，从最便宜的开始 ──
            //
            // 【为什么不能只看 mtime】旧实现就是这一条：
            //     if (dst.isFile && dst.lastModified() >= src.lastModified()) continue
            // 而 App 升级时 DataManager.sync() 会按资源包的 diff 把
            // usr/share/rime-data/lua/** 整个重写一遍——内容一个字节都没变，
            // mtime 却变成「刚才」。于是每一次装新 APK 都会被判成「万象更新了」，
            // 重转四份 dict_*.txt、关掉 dict.db、下次查询再全量重建一遍 SQLite。
            // 用户看到的就是「数据没动，插件的数据库却重做了」。
            //
            // 现在：先比「长度 + mtime」，任一不符再算一次 SHA-256 定论。
            // 长度不同可以直接判「变了」，不必读文件；只有 mtime 变了才付一次
            // 哈希的钱（tips_show.txt 192KB，实测 1ms 量级）。
            val curLen = src.length()
            val curMtime = src.lastModified()
            val prev = known[sp.out]
            val stat: SrcStat
            // 【快路径也必须确认产物还在】
            //
            // 旧实现只比源文件的长度与时间，产物缺了照样跳过——于是出现一个
            // 永久空面板：插件升级时 [MengPackage] 只搬 dict.db / dictsync.json，
            // dict_*.txt 作为「包内内容」被清掉；指纹还在、源文件又没变，
            // 这一级直接 continue，产物永远不会再生成。之后 refreshDictFiles()
            // 拿到空名单 → ensureDictDb() 第一句就 return null → searchDict 返回
            // []，面板永远显示「没有取到数据」，重开面板也无济于事。
            //
            // 产物判据必须与下面第 ② 级一致（那里本来就查了 dst.isFile）。
            // 长度 > 0 一并要求：写一半中断留下的空文件同样是坏产物。
            //
            // 【版本也在这里比】产物「在」不等于「对」：生成规则改过后，
            // 旧产物照样躺在那里。版本不符时必须落到第 ③ 级重转，
            // 否则改了代码却要用户手动清数据才生效。
            val dstOk = dst.isFile && dst.length() > 0
            val verOk = prev != null && prev.ver == CONVERTER_VERSION
            if (prev != null && prev.len == curLen && prev.mtime == curMtime && dstOk && verOk) {
                // ① 长度与时间都没动、产物健在且由当前版本生成：最快路径
                next[sp.out] = prev
                continue
            }
            // ② mtime 变了（或首次）：算内容哈希，只有内容也变了才真去转
            stat = SrcStat(curLen, curMtime, sha256Of(src) ?: "", CONVERTER_VERSION)
            if (prev != null && prev.sha.isNotEmpty() && prev.sha == stat.sha &&
                dstOk && verOk
            ) {
                // 内容一致、产物健在、版本也对 → 只更新指纹里的 mtime，不碰产物
                next[sp.out] = stat
                continue
            }
            // ③ 产物缺失 或 内容真变了 → 转换
            val r = convert(
                pluginId = pluginId,
                from = sp.from,
                prefix = sp.prefix,
                out = sp.out,
                reverse = sp.reverse,
                merge = sp.merge,
                autoOrient = sp.autoOrient,
                catalog = sp.catalog,
            )
            if (r.ok) {
                converted++
                next[sp.out] = stat
            } else {
                // 转换失败：保留旧指纹，下次仍会重试（源确实变了但没转成功）
                prev?.let { next[sp.out] = it }
            }
        }
        writeFingerprint(dir, next)
        // 只有真的写了产物才让 dict.db 失效。这一步是本次修复的另一半：
        // 误判一次 = 几万词条的 SQLite 全量重建，代价远大于那几 KB 的写盘。
        if (converted > 0) invalidateDict(pluginId)
        return converted
    }

    /** 源文件内容的 SHA-256（十六进制小写）；读失败返回 null */
    private fun sha256Of(f: File): String? = runCatching {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /** 读同步指纹；缺文件/坏 JSON 一律当空表（等价于「从没同步过」） */
    private fun readFingerprint(dir: File): Map<String, SrcStat> {
        val f = File(dir, FINGERPRINT_FILE)
        if (!f.isFile) return emptyMap()
        return runCatching {
            val o = org.json.JSONObject(f.readText(Charsets.UTF_8))
            val out = HashMap<String, SrcStat>()
            val it = o.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = o.optJSONObject(k) ?: continue
                out[k] = SrcStat(
                    len = v.optLong("len", -1),
                    mtime = v.optLong("mtime", -1),
                    sha = v.optString("sha", ""),
                    // 旧版指纹里没有这个字段 → 读到 0，与 CONVERTER_VERSION 不等，
                    // 自然走重转。这正是我们要的效果：老用户的旧产物会被自动刷新一次。
                    ver = v.optInt("ver", 0),
                )
            }
            out
        }.getOrDefault(emptyMap())
    }

    /** 写同步指纹；写失败不影响主流程（等价于下次全部重判） */
    private fun writeFingerprint(dir: File, stats: Map<String, SrcStat>) {
        runCatching {
            if (!dir.isDirectory && !dir.mkdirs()) return
            val o = org.json.JSONObject()
            for ((k, v) in stats) {
                o.put(k, org.json.JSONObject()
                    .put("len", v.len)
                    .put("mtime", v.mtime)
                    .put("sha", v.sha)
                    .put("ver", v.ver))
            }
            val f = File(dir, FINGERPRINT_FILE)
            val tmp = File(dir, "$FINGERPRINT_FILE.tmp")
            tmp.writeText(o.toString(), Charsets.UTF_8)
            if (f.exists() && !f.delete()) return
            if (!tmp.renameTo(f)) tmp.delete()
        }
    }

    /**
     * Rime 的两个搜索根，顺序即优先级（用户覆盖共享，与 librime 的查找顺序一致）。
     *
     * - user:  `FCITX_DATA_HOME` = `getExternalFilesDir(null)`，其下 `data/rime`
     *          （native-lib.cpp 用 extData/data 作 FCITX_DATA_HOME，rime 再加 /rime）
     * - shared: `XDG_DATA_DIRS` = `<dataDir>/usr/share`，其下 `rime-data`
     *          （rimeengine.cpp 的 `locate(Data, "rime-data/default.yaml")`）
     */
    private fun luaRoots(): List<File> {
        val u = org.fcitx.fcitx5.android.utils.appContext
        val ext = (u.getExternalFilesDir(null) ?: u.filesDir)
        return listOf(
            File(ext, "data/rime/lua"),
            File(DataManager.dataDir, "usr/share/rime-data/lua"),
        )
    }

    /**
     * 解析相对路径并保证逃不出 `lua/` 子树。
     *
     * 拒绝：绝对路径、`..` 段、空段、Windows 分隔符、符号链接逃逸。
     * 返回 null 表示非法。
     */
    private fun resolveUnderLua(rel: String): File? {
        val clean = rel.trim()
        if (clean.isEmpty()) return null
        // 绝对路径 / 反斜杠 / 冒号（Windows 盘符）一律拒
        if (clean.startsWith("/") || clean.startsWith("\\")) return null
        if (clean.contains('\\') || clean.contains(':')) return null
        // 逐段检查：不允许空段、`.`、`..`
        val segs = clean.split('/')
        if (segs.any { it.isEmpty() || it == "." || it == ".." }) return null
        // 至少两级（data/xxx.txt），避免插件直接读 lua/ 根下的目录
        if (segs.size < 2) return null
        for (root in luaRoots()) {
            if (!root.isDirectory) continue
            val f = File(root, clean)
            if (!f.isFile) continue
            // 符号链接逃逸防护：规范化后必须仍在 root 下
            val canonRoot = runCatching { root.canonicalFile }.getOrNull() ?: continue
            val canonFile = runCatching { f.canonicalFile }.getOrNull() ?: continue
            if (!canonFile.path.startsWith(canonRoot.path + File.separator)) continue
            return canonFile
        }
        return null
    }

    /**
     * 读 lua 下的一个 txt，按 [prefix] 过滤行，转成 `词<TAB>释义` 写进插件目录。
     *
     * @param pluginId 目标插件（决定落盘目录 files/plugins/<id>/）
     * @param from     lua 下的相对路径，如 "data/tips_show.txt"
     * @param prefix   只保留以此开头的行的「提示值」部分，如 "车牌："；空则全收
     * @param out      输出文件名，必须是 dict*.txt（宿主词典引擎只认这个正则）
     * @param split    源文件的分隔符，默认 Tab
     * @param reverse  true = 左值成为「词」、右键成为「释义」（车牌需要）；
     *                 false = 右键成为「词」、左值成为「释义」
     *                 autoOrient=true 时本参数被忽略。
     * @param autoOrient 逐行自动判断哪一侧是「码」，哪一侧是「名」。
     *                 【为什么必须有】万象的 tips_show.txt 方向不统一，实测 751 行里
     *                 386 行是「城市<TAB>码」（车牌：上海崇明区 沪R），
     *                 364 行是「码<TAB>城市」（车牌：陕A/U 陕西西安），
     *                 还有 1 行两边都像码（陕A/U）。固定 reverse 会把近一半写反，
     *                 表现就是「点赣B 上屏的是赣B自己」。
     *                 判断规则：匹配 [汉字][大写字母…] 的那一侧当「码」。
     * @param merge    true = 同一个「词」的多条释义用 " / " 合并成一行
     *                 （解决「江西南昌 → 赣A / 赣M」「广西桂林 → 桂C / 桂H」这类一号多段）
     * @param catalog  目录行前缀（默认空=不生成）。
     *                 【为什么需要】插件面板只能靠 [ScriptPlugin.searchDict] 拿到「一次查询结果」，
     *                 没法遍历词典。要把它画成「先选省、再选号段」两级页，就必须有办法
     *                 列出「有哪些省」。catalog 让本方法在写完词条后，额外追加
     *                 `<catalog><分组字>\t<分组字>` 这样的索引行（按词的**首字符**分组，去重保序）。
     *                 插件点「车牌」时查 `catalog` 本身当查询词，前缀匹配就把全部省份列出来；
     *                 点「粤」再查「粤」，前缀匹配拿到该省号段。
     *                 ⚠️ 索引行只是「有哪些分组」的事实，不含任何城市/号码数据，
     *                 数据仍然全部来自万象源文件，万象更新后自动跟着变。
     */
    fun convert(
        pluginId: String,
        from: String,
        prefix: String = "",
        out: String = "dict_lua.txt",
        split: Char = '\t',
        reverse: Boolean = true,
        merge: Boolean = true,
        autoOrient: Boolean = false,
        catalog: String = "",
    ): Result {
        // ── 输出名白名单：必须是 dict*.txt，且不能带路径 ──
        val outName = out.trim()
        if (!outName.matches(Regex("^dict[^/\\\\.]*\\.txt$"))) {
            return Result(false, error = "bad out name: $outName")
        }
        val src = resolveUnderLua(from)
            ?: return Result(false, error = "not found under lua/: $from")
        if (src.length() > MAX_SOURCE_BYTES) {
            return Result(false, error = "source too large: ${src.length()} > $MAX_SOURCE_BYTES")
        }
        val text = runCatching { src.readText(Charsets.UTF_8) }
            .getOrElse { return Result(false, error = "read failed: ${it.message}") }

        // ── 解析并聚合 ──
        // LinkedHashMap 保序：源文件里先出现的城市排在前面，用户看到的顺序稳定可预期。
        val merged = LinkedHashMap<String, MutableList<String>>()
        var skipped = 0
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty() || line.startsWith("#")) continue
            val tab = line.indexOf(split)
            if (tab <= 0) { skipped++; continue }
            val left = line.substring(0, tab).trim()
            val right = line.substring(tab + 1).trim()
            if (left.isEmpty() || right.isEmpty()) { skipped++; continue }
            if (prefix.isNotEmpty() && !left.startsWith(prefix)) { skipped++; continue }
            // 去掉类型前缀（"车牌："），释义里只留城市名
            val leftVal = if (prefix.isNotEmpty()) left.removePrefix(prefix).trim() else left
            if (leftVal.isEmpty()) { skipped++; continue }
            // 方向判定：哪一侧长得像车牌码（汉字+大写字母），就把那一侧当「词」。
            // autoOrient=false 时退回调用方给的 reverse（保持向后兼容）。
            val (word, defRaw) = when {
                !autoOrient -> if (reverse) right to leftVal else leftVal to right
                looksLikeCode(right) && !looksLikeCode(leftVal) -> right to leftVal
                looksLikeCode(leftVal) && !looksLikeCode(right) -> leftVal to right
                // 两侧都像码（源文件只有一行「陕A/U → 陕西西安」这种），
                // 或两侧都不像：按 reverse 兜底，不丢数据。
                else -> if (reverse) right to leftVal else leftVal to right
            }
            val word2 = word
            val def = defRaw
            if (word2.isEmpty() || def.isEmpty()) { skipped++; continue }
            if (merge) {
                val list = merged.getOrPut(word2) { mutableListOf() }
                // 去重：同一词条重复出现（源文件里罕见的重复行）不叠加
                if (list.none { it == def }) list.add(def)
            } else {
                merged.getOrPut(word2) { mutableListOf() }
                merged[word2]!!.add(def)
            }
        }
        if (merged.isEmpty()) {
            return Result(false, error = "no line matched prefix \"$prefix\"")
        }

        // ── 落盘 ──
        val sb = StringBuilder(merged.size * 16)
        var lines = 0
        // 目录行先写：插件查 catalog 词时，前缀匹配命中这一批，
        // 得到「有哪些分组」的完整清单（顺序 = 源文件出现顺序）。
        if (catalog.isNotEmpty()) {
            // 分组索引行。`词` 是哨兵（__cat_京），`释义` 是插件要显示的标签。
            //
            // 【为什么不能只写组字】旧实现写 `__cat_京 \t 京`，插件照着渲染，
            // 面板上就是一排孤零零的「京」「沪」「冀」——用户看不出这一组是什么。
            //
            // 【为什么不是「组字 · 该组首词」】试过，产出「京 · 京A」，一样没用：
            // 首词只是组里随机一条，本来就在二级页里，提到首屏不增加任何信息。
            // 用户要的是「京是哪儿的」——那正是该组所有条目共享的那个地名前缀。
            //
            // 【前缀从哪来】不内置任何「京→北京」的映射表（那是业务知识，宿主不该有）。
            // 而是取该组全部释义的**最长公共前缀**：车牌的释义是「北京市」「上海崇明区」
            // 「河北石家庄」，公共前缀自然就是「北京」「上海」「河北」。
            // 这是纯粹的字符串事实，换个插件的分组也能算对。
            //
            // 【只在公共前缀够长时才用】人物类的释义是别名（赵胜 / 嬴稷），
            // 公共前缀往往是空的或只有一个字，硬拼会得到「赵-赵胜」这种噪音。
            // 所以前缀不足 2 字就退回只显示组字——宁可少一层信息，不说废话。
            val groupDefs = LinkedHashMap<String, MutableList<String>>()
            for ((word, defs) in merged) {
                val g = word.firstOrNull()?.toString() ?: continue
                val list = groupDefs.getOrPut(g) { mutableListOf() }
                for (d in defs) if (d !in list) list.add(d)
            }
            for ((g, defs) in groupDefs) {
                sb.append(catalog).append(g).append('\t').append(groupLabel(g, defs)).append('\n')
                lines++
            }
        }
        for ((word, defs) in merged) {
            if (lines >= MAX_OUTPUT_LINES) break
            if (defs.isEmpty()) continue
            sb.append(word).append('\t').append(defs.joinToString(" / ")).append('\n')
            lines++
        }
        val dir = File(org.fcitx.fcitx5.android.utils.appContext.filesDir, "plugins/$pluginId")
        if (!dir.isDirectory && !dir.mkdirs()) {
            return Result(false, error = "cannot create plugin dir")
        }
        val dst = File(dir, outName)
        // 先写临时文件再改名：避免写一半被读到半截数据
        val tmp = File(dir, "$outName.tmp")
        if (!runCatching {
                tmp.writeText(sb.toString(), Charsets.UTF_8)
                if (dst.exists() && !dst.delete()) throw java.io.IOException("delete failed")
                if (!tmp.renameTo(dst)) throw java.io.IOException("rename failed")
            }.isSuccess) {
            runCatching { tmp.delete() }
            return Result(false, error = "write failed")
        }
        return Result(true, outName = outName, lines = lines, skipped = skipped)
    }

    /**
     * 转换后清空宿主的词典缓存，让下一次 [ScriptPlugin.searchDict] 重建 dict.db。
     *
     * 【为什么必须显式清】ScriptPlugin 的 ensureDictDb 只在「dict_*.txt 比 dict.db 新」
     * 时才重建；而这里写入用的是 rename，mtime 精度在部分文件系统上可能与旧值同毫秒，
     * 判定不稳。直接关库最可靠：下次查询必定从新的 dict_*.txt 重建。
     */
    fun invalidateDict(pluginId: String) {
        PluginHost.invalidateDictOf(pluginId)
    }

    /**
     * 判断一个字符串是否「像车牌码」：汉字开头 + 若干大写字母/连字符。
     *
     * 用于 [convert] 的 autoOrient：万象 tips 里两种方向混着写，
     * 只能按内容判断哪边是码。样例：赣B ✓，陕A/U ✓，江西南昌 ✗。
     * 纯 ASCII 也算不像（避免把 "AB" 这种误判成码）。
     */
    private fun looksLikeCode(s: String): Boolean {
        if (s.length < 2) return false
        val first = s[0]
        if (first.code !in 0x4E00..0x9FFF) return false
        // 第 2 位起必须是大写字母或连字符
        return s.drop(1).all { it in 'A'..'Z' || it == '-' || it == '/' }
    }

    /**
     * 分组索引行的标签：`京-北京`、`沪-上海`、`冀-河北`。
     *
     * 【用途】它就是二级菜单的**跳转按钮**，不是内容——所以越短越好，
     * 只要能让用户认出「这一组是什么」就够。
     *
     * 【为什么不内置映射表】「京→北京」是业务知识，宿主不该有。
     * 该组释义共享的公共前缀就是现成来源。
     *
     * 【什么时候**不**加前缀】这是本条的关键判据，别想当然：
     * 公共前缀只有在「这组释义确实属于同一个集合」时才有意义——车牌是地名，
     * 京→[北京市] 前缀「北京」成立。而人物的释义是**别名**，
     * 华→[芈戎]、春→[黄歇]、帝→[商纣王]，前缀只有一两个字，
     * 拼出「华-芈戎」「帝-商纣王」——比不写还糟：它看着像信息，其实什么都不是。
     *
     * 所以判据不是「前缀够不够长」，而是「这组够不够格叫一组」：
     *   · 组内至少 2 条不同释义 —— 只有一条时「该组共享的前缀」等于它自己，
     *     没有归纳可言，加了就是把别名重抄一遍；
     *   · 前缀 ≥2 字 —— 一个字的前缀（几乎都是姓氏首字）不承载信息。
     * 两条同时满足才加前缀，否则退回裸组字。宁可少说，不说废话。
     *
     * 【剥行政后缀】京→「北京市」、津→「天津市」，按钮上多这两个字纯占地方，
     * 剥掉即成「北京」「天津」。只剥市/省，不碰「区」——「上海崇明区」
     * 剥成「上海崇明」反倒是错的。
     */
    private fun groupLabel(group: String, defs: List<String>): String {
        // 只有一条释义：没有「共同点」可言，别硬拼
        if (defs.size < 2) return group
        var prefix = defs[0]
        for (d in defs) {
            if (prefix.isEmpty()) break
            var i = 0
            val n = minOf(prefix.length, d.length)
            while (i < n && prefix[i] == d[i]) i++
            prefix = prefix.substring(0, i)
        }
        // 行政后缀：只在前面还剩字时剥，避免前缀被剥成空
        for (suf in listOf("市", "省")) {
            if (prefix.length > suf.length && prefix.endsWith(suf)) {
                prefix = prefix.dropLast(suf.length)
                break
            }
        }
        if (prefix.length < 2) return group
        if (prefix.length > 4) prefix = prefix.take(4)
        // 前缀与组字完全重合 → 不重复写
        if (prefix == group) return group
        return "$group-$prefix"
    }
}
