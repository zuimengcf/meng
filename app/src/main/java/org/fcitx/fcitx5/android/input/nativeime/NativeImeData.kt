/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.nativeime

import android.util.LruCache
import org.fcitx.fcitx5.android.utils.appContext

/**
 * 原生（纯 Kotlin）中文输入辅助数据表。
 *
 * 数据来自 fcitx5-chinese-addons 的 pinyinhelper / pinyin 两个 addon，
 * 由 `tools/gen_native_ime_data.py` 一次性转成 TSV 放进 assets/nativeime/。
 * 不再依赖 libpinyinhelper.so / libpinyin.so / libtable.so。
 *
 * 五张表：
 *  - [StrokeTable]    `stroke.tsv`  笔画码(1-5) → 单字，可反向查（字 → 笔画码）
 *  - [PinyinTable]    `pinyin.tsv`  单字 → 无调拼音列表（拼音反查）
 *  - [ChaiziTable]    `chaizi.tsv`  单字 → 部件拼音串（拆字）
 *  - [SymbolTable]    `symbols.tsv` 词 → emoji（符号候选）
 *  - [T9Table]        `t9.tsv`      音节 → 单字（按词频降序，九键/全拼候选）
 *
 * 全部按需加载 + LRU 缓存，加载失败静默降级（返回空，不影响主输入链路）。
 */
object NativeImeData {
    private const val DIR = "nativeime"

    /** 懒加载的资源表，首次访问时读 assets。 */
    private val stroke by lazy { StrokeTable.load("$DIR/stroke.tsv") }
    private val pinyin by lazy { PinyinTable.load("$DIR/pinyin.tsv") }
    private val chaizi by lazy { ChaiziTable.load("$DIR/chaizi.tsv") }
    private val symbols by lazy { SymbolTable.load("$DIR/symbols.tsv") }
    private val t9 by lazy { T9Table.load("$DIR/t9.tsv") }
    private val radicalChars by lazy { RadicalCharsTable.load("$DIR/radical_chars.tsv") }
    private val t9Words by lazy { T9WordsTable.load("$DIR/t9_words.tsv") }

    fun stroke(): StrokeTable = stroke
    fun pinyin(): PinyinTable = pinyin
    fun chaizi(): ChaiziTable = chaizi
    fun symbols(): SymbolTable = symbols
    fun t9(): T9Table = t9
    fun radicalChars(): RadicalCharsTable = radicalChars
    fun t9Words(): T9WordsTable = t9Words

    /** 读 TSV 文本；失败返回 null。 */
    internal fun readAsset(path: String): String? = runCatching {
        appContext.assets.open(path).bufferedReader().use { it.readText() }
    }.getOrNull()
}

/** 逐行解析 TSV：跳过空行，按 '\t' 切。 */
internal inline fun forEachTsvLine(text: String, block: (List<String>) -> Unit) {
    for (line in text.split('\n')) {
        if (line.isEmpty()) continue
        block(line.split('\t'))
    }
}

/**
 * 笔画表。码为 `1..5`（横竖撇捺折），字母 `h s p n z` 由 [normalize] 转数字。
 *
 * 一次性建两个方向：
 *  - `byCode[code] = 字`    正向（笔画码 → 字）
 *  - `byChar[字] = code`    反向（字 → 笔画码）
 */
class StrokeTable private constructor(
    /** 笔画码 → 该码的全部字（按字频降序：常用字在前）。 */
    private val byCode: Map<String, List<String>>,
    private val byChar: Map<String, String>,
    /** 部首集合（康熙部首 214 个 + 常用偏旁）：这些码的候选要「部首优先」。 */
    private val radicals: Set<String>,
    /** 全部「码 → 字」按字频降序排平（前缀补足 / 通配符匹配时按常用度扫）。 */
    private val flat: List<Pair<String, String>>
) {
    /** 是不是通配符（`0` / `*` / `?` 都算，normalize 统一成 `0`）。 */
    private fun isWild(c: Char) = c == '0'
    /** 该码是否含通配符。 */
    fun hasWildcard(input: String): Boolean = normalize(input)?.contains('0') == true
    /** 笔画码的个数（不是字的个数）。 */
    val size: Int get() = byCode.size

    /** 字 → 笔画码（`reverseLookupStroke`）；没收录返回 null。 */
    fun reverseLookupDrawable(hanzi: String): String? = byChar[hanzi]

    /** 恰好等于该笔画码的字（可能多个，取字频最高的）；没有返回 null。 */
    fun reverseLookupDrawableMatches(code: String): String? = byCode[code]?.firstOrNull()

    /** 这个字是不是部首（艹、亻、氵…）。 */
    fun isRadical(hanzi: String): Boolean = radicals.contains(hanzi)

    /**
     * 输入 → 候选「(笔画码, 字)」列表（**含部首建议**）。
     *
     * 正常候选（同码全字、按字频降序）原封不动；部首（艹、氵、亻…）只作额外建议追加在后，
     * 不插队、不占普通候选名额。
     */
    fun lookupWithRadicals(input: String, limit: Int = 60): List<Pair<String, String>> {
        val code = normalize(input) ?: return emptyList()
        if (code.isEmpty() || limit <= 0) return emptyList()
        // 正常候选原封不动（同码全字、按字频降序），排行不受部首影响。
        val base = lookup(input, limit)
        val all = byCode[code] ?: return base
        if (all.isEmpty()) return base
        // 部首只做「额外建议」，排到后面；同码里本来就是部首的（艹）按字频自然就会靠前，
        // 已在 base 里的不重复添加，不占普通候选的名额。
        val seen = base.mapTo(HashSet()) { it.second }
        val extra = all.filter { radicals.contains(it) && it !in seen }
        if (extra.isEmpty()) return base
        return base + extra.map { code to it }
    }

    /**
     * 输入 → 候选「(笔画码, 字)」列表。
     *
     * 行为对齐 stroke.cpp：
     *  - 先判输入是否合法（全数字 1-5，或全字母 hspnz），非法返回空；
     *  - 同码多字全部给出（按字频降序，`11` 不该只给生僻的 𠄠 而丢掉「二」）；
     *  - 精确同码没凑够时，再按前缀（少打了几笔）补，短前缀只补到 limit 为止。
     *
     * @param limit 最多返回多少条
     */
    fun lookup(input: String, limit: Int = 3): List<Pair<String, String>> {
        val code = normalize(input) ?: return emptyList()
        if (code.isEmpty() || limit <= 0) return emptyList()
        val result = ArrayList<Pair<String, String>>(limit)
        val seen = HashSet<String>(limit * 2)
        fun add(c: String, ch: String) {
            if (result.size >= limit) return
            if (!seen.add(ch)) return
            result.add(c to ch)
        }
        if (code.indexOf('0') >= 0) {
            // 通配符码（如 `12*1`）：逐位比对，按字频降序给。
            // 同时允许「码比模式长」（少打了尾笔画）—— `120` 也包含 1200 / 12000… 开头的字，
            // 否则只按等长给，0 通配符只能拿到几个字（用户反馈「只有一个候选」）。
            for ((c, ch) in flat) {
                if (c.length < code.length) continue
                var ok = true
                for (i in code.indices) {
                    if (isWild(code[i])) continue
                    if (c[i] != code[i]) { ok = false; break }
                }
                if (ok) add(c, ch)
                if (result.size >= limit) break
            }
            return result
        }
        // 1) 精确同码：该码的全部字（已按字频排好）
        byCode[code]?.forEach { ch -> add(code, ch) }
        if (result.size >= limit) return result
        // 2) 前缀命中（少打了几笔）：按字频降序补，不会再按 HashMap 的乱序给
        for ((c, ch) in flat) {
            if (c.length <= code.length) continue
            if (!c.startsWith(code)) continue
            add(c, ch)
            if (result.size >= limit) break
        }
        return result
    }

    /**
     * 以 prefix（部首码 + 已打笔画）开头的字（按字频降序）。
     * 「部首筛字」用：点部首后，候选 = 该部首开头（部首码 + 后续笔画）的全部字。
     */
    fun lookupPrefix(prefix: String, limit: Int): List<Pair<String, String>> {
        if (prefix.isEmpty() || limit <= 0) return emptyList()
        val out = ArrayList<Pair<String, String>>(limit)
        val seen = HashSet<String>(limit * 2)
        for ((c, ch) in flat) {
            if (out.size >= limit) break
            if (!c.startsWith(prefix)) continue
            if (seen.add(ch)) out.add(c to ch)
        }
        return out
    }

    /** 是否存在比 prefix 更长的字——有 = 还能继续打笔画延伸，没有 = 该上屏了。 */
    fun hasLongerMatch(prefix: String): Boolean {
        for ((c, _) in flat) {
            if (c.length > prefix.length && c.startsWith(prefix)) return true
        }
        return false
    }

    /** 把 1-5 数字或 hspnz 字母统一成 1-5 数字串；混用返回 null。 */
    fun normalize(input: String): String? {
        if (input.isEmpty()) return null
        val norm = input.replace('*', '0').replace('?', '0').replace('＊', '0')
        val first = norm[0]
        return when {
            first in '1'..'5' || first == '0' -> if (norm.all { it in '1'..'5' || it == '0' }) norm else null
            first in "hspnz" -> buildString {
                for (c in norm) {
                    val d = when (c) {
                        'h' -> '1'; 's' -> '2'; 'p' -> '3'; 'n' -> '4'; 'z' -> '5'
                        else -> return null
                    }
                    append(d)
                }
            }
            else -> null
        }
    }

    companion object {
        fun load(path: String): StrokeTable {
            val text = NativeImeData.readAsset(path) ?: return StrokeTable(emptyMap(), emptyMap(), emptySet(), emptyList())
            val fwd = HashMap<String, MutableList<String>>(8192)
            val rev = HashMap<String, String>(8192)
            forEachTsvLine(text) { p ->
                if (p.size < 2) return@forEachTsvLine
                val code = p[0].trim()
                val ch = p[1].trim()
                if (code.isEmpty() || ch.isEmpty()) return@forEachTsvLine
                // 同一笔画码对应多个字：全部留住（之前只留第一个，导致 `11` 只出
                // 扩展区的 𠄠、「二」被丢掉——候选看起来「不对、少了」就是这个）
                val list = fwd.getOrPut(code) { ArrayList(4) }
                if (!list.contains(ch)) list.add(ch)
                if (!rev.containsKey(ch)) rev[ch] = code
            }
            // 按字频排序（t9.tsv 有字 → 词频，用它定常用度）
            val freq = charFreq()
            val sorted = HashMap<String, List<String>>(fwd.size)
            for ((code, chars) in fwd) {
                sorted[code] = if (chars.size <= 1) chars
                else chars.sortedByDescending { freq[it] ?: 0 }
            }
            // 全部「码 → 字」按字频降序排平：前缀补足 / 通配符按常用度扫
            val flat = ArrayList<Pair<String, String>>(rev.size)
            for ((cc, chars) in sorted) for (ch in chars) flat.add(cc to ch)
            flat.sortByDescending { (_, ch) -> freq[ch] ?: 0 }
            return StrokeTable(sorted, rev, loadRadicals(), flat)
        }

        /** 部首表：`nativeime/radicals.txt` 每行一个部首字。读不到＝空集（不崩）。 */
        private fun loadRadicals(): Set<String> {
            val text = NativeImeData.readAsset("nativeime/radicals.txt") ?: return emptySet()
            val set = HashSet<String>(256)
            for (line in text.split('\n')) {
                val c = line.trim()
                if (c.isNotEmpty()) set.add(c)
            }
            return set
        }

        /** 字 → 词频（读 t9.tsv；读不到返回空 map，此时保持原顺序）。 */
        private fun charFreq(): Map<String, Int> {
            val text = NativeImeData.readAsset("nativeime/t9.tsv") ?: return emptyMap()
            val map = HashMap<String, Int>(16384)
            forEachTsvLine(text) { p ->
                if (p.size < 3) return@forEachTsvLine
                val ch = p[1].trim()
                val w = p[2].trim().toIntOrNull() ?: 0
                if (ch.isEmpty()) return@forEachTsvLine
                val cur = map[ch]
                if (cur == null || w > cur) map[ch] = w
            }
            return map
        }
    }
}

/**
 * 部首号 → 含该部首的字（Unihan kRSUnicode 生成，按字频降序）。
 *
 * 「部首筛字」用：点部首候选后，候选 = 该部首（康熙部首号）下的全部字，
 * 而不是猜「部首码+笔画」——部首在字里的笔画码和独立写法往往不一致，
 * 靠笔画前缀拼不出「花落苦若」（用户反馈：草字头下面还是其他字）。
 */
class RadicalCharsTable private constructor(
    private val byRadical: Map<Int, List<String>>,
    private val radicalNoOf: Map<String, Int>
) {
    /** 部首字（艹/氵/亻…）→ 康熙部首号；未收录返回 null。 */
    fun noOf(radical: String): Int = radicalNoOf[radical] ?: -1
    /** 部首号 → 该部首的字（字频降序，取前 limit 个）。 */
    fun charsOf(radicalNo: Int, limit: Int): List<String> =
        byRadical[radicalNo]?.take(limit) ?: emptyList()

    val size: Int get() = byRadical.size

    companion object {
        fun load(path: String): RadicalCharsTable {
            val text = NativeImeData.readAsset(path) ?: return RadicalCharsTable(emptyMap(), emptyMap())
            val map = HashMap<Int, MutableList<String>>(256)
            forEachTsvLine(text) { p ->
                if (p.size < 2) return@forEachTsvLine
                val no = p[0].trim().toIntOrNull() ?: return@forEachTsvLine
                val ch = p[1].trim()
                if (ch.isEmpty()) return@forEachTsvLine
                map.getOrPut(no) { ArrayList() }.add(ch)
            }
            // 部首字 → 部首号（radical_no.tsv：艹→140、氵→85 …；读不到不崩）
            val nos = HashMap<String, Int>(256)
            NativeImeData.readAsset("nativeime/radical_no.tsv")?.let { nosText ->
                forEachTsvLine(nosText) { p ->
                    if (p.size < 2) return@forEachTsvLine
                    val no = p[1].trim().toIntOrNull() ?: return@forEachTsvLine
                    if (p[0].length == 1) nos[p[0]] = no
                }
            }
            return RadicalCharsTable(map, nos)
        }
    }
}

/**
 * 九键词组表：词 → 词频 → 九键数字串（rime_ice 词库生成，12 万条）。
 *
 * 替代旧的「每音节取首字再拼接」——那种拼法 `6262` 出「那那」「哦啊那」
 * 这种无意义组合（用户反馈：乱拼接）。真词组按数字串精确匹配，
 * `6262` → 妈妈、`6263` → 那么。
 */
class T9WordsTable private constructor(private val byDigits: Map<String, List<Pair<String, Int>>>) {
    /** 数字串 → 候选词组（词频降序，取前 limit 个）。 */
    fun lookup(digits: String, limit: Int): List<Pair<String, Int>> =
        byDigits[digits]?.take(limit) ?: emptyList()

    val size: Int get() = byDigits.size

    companion object {
        fun load(path: String): T9WordsTable {
            val text = NativeImeData.readAsset(path) ?: return T9WordsTable(emptyMap())
            val map = HashMap<String, MutableList<Pair<String, Int>>>(4096)
            forEachTsvLine(text) { p ->
                if (p.size < 3) return@forEachTsvLine
                val word = p[0].trim()
                val w = p[1].trim().toIntOrNull() ?: 0
                val ds = p[2].trim()
                if (word.isEmpty() || ds.isEmpty()) return@forEachTsvLine
                map.getOrPut(ds) { ArrayList(4) }.add(word to w)
            }
            val sorted = HashMap<String, List<Pair<String, Int>>>(map.size)
            for ((k, v) in map) sorted[k] = v.sortedByDescending { it.second }
            return T9WordsTable(sorted)
        }
    }
}

/**
 * 拼音反查表：字 → 无调拼音（可多个，形如 `hang,xing`）。
 * 数据来自 `py_table.mb`（转换时已把声母/韵母/声调合成为无调拼音）。
 */
class PinyinTable private constructor(private val map: Map<String, List<String>>) {
    val size: Int get() = map.size

    /** 字 → 无调拼音列表（`lookup`）。 */
    fun lookup(hanzi: Char): List<String> = lookup(hanzi.toString())

    fun lookup(hanzi: String): List<String> = map[hanzi] ?: emptyList()

    /** 字 → 空格连接的拼音串，用于候选注释（`hang xing`）。 */
    fun lookupJoined(hanzi: String): String = lookup(hanzi).joinToString(" ")

    companion object {
        fun load(path: String): PinyinTable {
            val text = NativeImeData.readAsset(path) ?: return PinyinTable(emptyMap())
            val map = HashMap<String, List<String>>(16384)
            forEachTsvLine(text) { p ->
                if (p.size < 2) return@forEachTsvLine
                val ch = p[0].trim()
                if (ch.isEmpty()) return@forEachTsvLine
                val pys = p[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (pys.isNotEmpty()) map[ch] = pys
            }
            return PinyinTable(map)
        }
    }
}

/**
 * 拆字表：字 → 部件拼音串（`chang'gong` → 部件用 `'` 分隔）。
 * 原生展示时把 `'` 换成空格/直接拼接都行，这里保留原样。
 */
class ChaiziTable private constructor(private val map: Map<String, List<String>>) {
    val size: Int get() = map.size

    fun lookup(hanzi: String): List<String> = map[hanzi] ?: emptyList()

    companion object {
        fun load(path: String): ChaiziTable {
            val text = NativeImeData.readAsset(path) ?: return ChaiziTable(emptyMap())
            val map = HashMap<String, MutableList<String>>(4096)
            forEachTsvLine(text) { p ->
                if (p.size < 2) return@forEachTsvLine
                val ch = p[0].trim()
                val parts = p[1].trim()
                if (ch.isEmpty() || parts.isEmpty()) return@forEachTsvLine
                map.getOrPut(ch) { ArrayList() }.add(parts)
            }
            return ChaiziTable(map)
        }
    }
}

/**
 * 符号表：词 → emoji 列表（`一壶茶` → 🫖）。
 * 用法对齐 pinyin addon：候选字符串命中就追加 emoji 候选。
 */
class SymbolTable private constructor(private val map: Map<String, List<String>>) {
    val size: Int get() = map.size

    fun lookup(word: String): List<String> = map[word] ?: emptyList()

    private val lru = LruCache<String, List<String>>(256)

    /** 带缓存的查找，候选栏高频调用时用。 */
    fun lookupCached(word: String): List<String> {
        lru.get(word)?.let { return it }
        val r = lookup(word)
        lru.put(word, r)
        return r
    }

    companion object {
        fun load(path: String): SymbolTable {
            val text = NativeImeData.readAsset(path) ?: return SymbolTable(emptyMap())
            val map = HashMap<String, MutableList<String>>(4096)
            forEachTsvLine(text) { p ->
                if (p.size < 2) return@forEachTsvLine
                val word = p[0].trim()
                val sym = p[1].trim()
                if (word.isEmpty() || sym.isEmpty()) return@forEachTsvLine
                val list = map.getOrPut(word) { ArrayList() }
                if (!list.contains(sym)) list.add(sym)
            }
            return SymbolTable(map)
        }
    }
}

/**
 * 拼音（九键/全拼）候选表：音节 → 单字（按词频降序）。
 * 来源 rime_ice 单字条目，共 414 个音节 / 8757 个字。
 *
 * 另建九键索引：数字串（`2-9`，T9 键盘布局）→ 音节列表。
 * 键盘布局是经典 T9：`2=abc 3=def 4=ghi 5=jkl 6=mno 7=pqrs 8=tuv 9=wxyz`。
 */
class T9Table private constructor(
    private val bySyllable: Map<String, List<Pair<String, Int>>>,
    private val syllablesByDigits: Map<String, List<String>>
) {
    val size: Int get() = bySyllable.size

    /** 音节 → 候选单字（词频降序）。 */
    fun lookup(syllable: String): List<String> =
        bySyllable[syllable]?.map { it.first } ?: emptyList()

    /** 音节 → 候选单字，取前 n 个。 */
    fun lookup(syllable: String, limit: Int): List<String> =
        bySyllable[syllable]?.asSequence()?.map { it.first }?.take(limit)?.toList() ?: emptyList()

    /** 全部音节（供 UI 提示用）。 */
    fun syllables(): Set<String> = bySyllable.keys

    /**
     * 九键数字串 → 可能音节的拼音建议（按该音节最高字频降序）。
     *
     * 例：`62` → `ma`、`na`；`626` → `man`、`mao`、`nan`、`nao`。
     * 用户点一个音节即锁定到该音节，再给它的字。
     */
    fun syllablesForDigits(digits: String, limit: Int = 8): List<String> {
        val syls = syllablesByDigits[digits] ?: return emptyList()
        if (syls.size <= 1) return syls
        return syls.sortedByDescending { s -> bySyllable[s]?.firstOrNull()?.second ?: 0 }.take(limit)
    }

    /**
     * 九键数字串 → 候选「(单字, 词频)」，多音节合并后按词频降序。
     *
     * @param digits 只含 `2..9` 的数字串
     */
    fun lookupDigits(digits: String, limit: Int = 30): List<Pair<String, Int>> {
        if (digits.isEmpty()) return emptyList()
        val syls = syllablesByDigits[digits] ?: return emptyList()
        val merged = HashMap<String, Int>(64)
        for (s in syls) {
            bySyllable[s]?.forEach { (ch, w) ->
                val cur = merged[ch]
                if (cur == null || w > cur) merged[ch] = w
            }
        }
        return merged.entries
            .sortedByDescending { it.value }
            .asSequence()
            .take(limit)
            .map { it.key to it.value }
            .toList()
    }

    /**
     * 多音节连打：把数字串拆成多个音节，按词频打分拼出整串候选。
     *
     * 用 DP 求「分数最高」的切分（每段取该音节最高频字，分数累加），
     * 回头回溯出音节序列 → 每段取最常用字拼成短语。
     *
     * 例：`64426` → `ni` + `hao` → `你好`
     *
     * @return 候选短语列表（按分数降序，取前 limit 条）；无解返回空
     */
    fun lookupDigitsPhrase(digits: String, limit: Int = 10): List<Pair<String, Int>> =
        parseDigits(digits, limit).map { (score, syls) ->
            syls.joinToString("") { sy -> bySyllable[sy]?.firstOrNull()?.first ?: "" } to score
        }.filter { it.first.length >= 2 }

    /**
     * 把数字串切成多音节的「全部候选切分」（按分数降序）。
     *
     * 每个位置保留多套切分（beam），而不是只留分数最高的一条：
     * `6263` 有 16 种切法（那哦饿 / 吗哦饿 / 那么 / 那呢 …）。
     *
     * @return (分数, 音节列表) 的列表，只含至少两个音节的切分
     */
    fun parseDigits(digits: String, limit: Int = 10): List<Pair<Int, List<String>>> {
        val n = digits.length
        if (n < 2) return emptyList()
        val beam = (limit * 4).coerceAtLeast(24)
        val dp = Array(n + 1) { ArrayList<Pair<Int, List<String>>>(beam) }
        dp[0].add(0 to emptyList())
        for (i in 0 until n) {
            if (dp[i].isEmpty()) continue
            for ((score0, syls0) in dp[i]) {
                for (len in 1..MAX_SYLLABLE_DIGITS) {
                    if (i + len > n) break
                    val seg = digits.substring(i, i + len)
                    val cand = syllablesByDigits[seg] ?: continue
                    for (sy in cand) {
                        val top = bySyllable[sy]?.firstOrNull()?.second ?: 0
                        dp[i + len].add((score0 + top) to (syls0 + sy))
                    }
                }
            }
            for (j in i + 1..minOf(n, i + MAX_SYLLABLE_DIGITS)) {
                if (dp[j].size > beam) {
                    dp[j].sortByDescending { it.first }
                    while (dp[j].size > beam) dp[j].removeAt(dp[j].size - 1)
                }
            }
        }
        if (dp[n].isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<Pair<Int, List<String>>>(limit * 2)
        dp[n].sortedByDescending { it.first }.forEach { (score, syls) ->
            if (syls.size < 2) return@forEach
            val key = syls.joinToString("|")
            if (seen.add(key)) out.add(score to syls)
        }
        return out.take(limit)
    }

    /**
     * 连续数字串的「首音节」选项（如 `6263` → na / ma / nan / man …）。
     * 用于九键音节筛选：数字串不是单音节时也要能筛。
     */
    fun firstSyllableOptions(digits: String, limit: Int = 8): List<String> {
        val out = LinkedHashSet<String>()
        // ① 单音节情形（62 → ma / na）
        for (sy in syllablesForDigits(digits, limit)) out.add(sy)
        // ② 多音节切分的首音节
        for ((_, syls) in parseDigits(digits, 24)) {
            if (syls.isNotEmpty()) out.add(syls[0])
            if (out.size >= limit) break
        }
        return out.take(limit)
    }

    /** 数字串里「第一个音节」是该音节的单字候选（筛选时用）。 */
    fun lookupFirstSyllable(digits: String, syllable: String, limit: Int = 30): List<String> {
        val out = LinkedHashSet<String>()
        for (ch in lookup(syllable, limit)) out.add(ch)
        for ((_, syls) in parseDigits(digits, 24)) {
            if (syls.firstOrNull() != syllable) continue
            val ch = bySyllable[syls[0]]?.firstOrNull()?.first ?: continue
            out.add(ch)
        }
        return out.take(limit)
    }

    /** 一个音节的九键数字串。 */
    fun digitsOf(syllable: String): String = buildString {
        for (c in syllable.lowercase()) {
            val d = T9_DIGIT[c]
            if (d != null) append(d)
        }
    }

    /** 数字串 → 可能音节数（UI 提示：0 表示无解）。 */
    fun syllableCount(digits: String): Int = syllablesByDigits[digits]?.size ?: 0

    companion object {
        /** T9 键盘 2-9 → 字母组。 */
        const val T9_KEY_GROUPS = "abc|def|ghi|jkl|mno|pqrs|tuv|wxyz"

        /** 最长音节（数字长度）：`zhuang` 6 个字母 */
        const val MAX_SYLLABLE_DIGITS = 6

        private val T9_DIGIT: Map<Char, Char> = buildMap {
            T9_KEY_GROUPS.split('|').forEachIndexed { i, group ->
                val digit = ('2' + i)
                group.forEach { put(it, digit) }
            }
        }

        fun load(path: String): T9Table {
            val text = NativeImeData.readAsset(path) ?: return T9Table(emptyMap(), emptyMap())
            val map = HashMap<String, MutableList<Pair<String, Int>>>(512)
            forEachTsvLine(text) { p ->
                if (p.size < 3) return@forEachTsvLine
                val syl = p[0].trim()
                val ch = p[1].trim()
                val w = p[2].trim().toIntOrNull() ?: 0
                if (syl.isEmpty() || ch.isEmpty()) return@forEachTsvLine
                map.getOrPut(syl) { ArrayList() }.add(ch to w)
            }
            val bySyl = HashMap<String, List<Pair<String, Int>>>(map.size)
            val byDigits = HashMap<String, MutableList<String>>(1024)
            for ((syl, items) in map) {
                bySyl[syl] = items.sortedByDescending { it.second }
                val digits = buildString {
                    for (c in syl.lowercase()) {
                        val d = T9_DIGIT[c]
                        if (d == null) return@buildString
                        append(d)
                    }
                }
                if (digits.isNotEmpty() && digits.length == syl.length) {
                    byDigits.getOrPut(digits) { ArrayList() }.add(syl)
                }
            }
            return T9Table(bySyl, byDigits.mapValues { it.value })
        }
    }
}