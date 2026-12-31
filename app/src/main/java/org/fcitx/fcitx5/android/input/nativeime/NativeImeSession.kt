/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.nativeime

/**
 * 原生输入辅助的会话状态（纯 Kotlin，无 Android 依赖，方便验证）。
 *
 * 职责：
 *  - 记住当前「模式」：拼音 / 笔画 / 拆字 / 符号 / 九键拼音
 *  - 累积一次输入（笔画串、九键数字串、拆字目标字）
 *  - 根据输入返回候选列表 [NativeCandidate]
 *  - 处理退格 / 提交 / 清空
 *
 * 不负责 UI，也不直接上屏（由 [org.fcitx.fcitx5.android.input.candidates.horizontal]
 * 的覆盖态候选栏读取候选，点选后 commit）。
 */
enum class NativeImeMode { None, Stroke, Pinyin, Chaizi, Symbol, T9 }

/** 候选类型，决定展示样式与点选行为。 */
enum class NativeCandidateKind {
    /** 笔画输入候选：显示字 + 拼音注释 */
    Stroke,
    /** 拼音反查候选：显示带调拼音 */
    PinyinLookup,
    /** 拆字候选：显示部件拼音串 */
    Chaizi,
    /** 符号/emoji 候选 */
    Symbol,
    /** 九键/全拼拼音候选：显示字 + 音节 */
    T9,
    /**
     * 九键的「拼音建议」候选：text 是音节（ma / na）。
     * 点它不是上屏，而是锁定到该音节、再列它的字。
     */
    T9Pinyin
}

/**
 * 一个原生候选。
 * - [text] 是上屏内容（字 / emoji）
 * - [comment] 是候选栏里灰色小字（拼音 / 音节 / 部件串）
 * - [kind] 控制展示样式
 */
data class NativeCandidate(
    val text: String,
    val comment: String = "",
    val kind: NativeCandidateKind = NativeCandidateKind.T9
)

/**
 * 原生输入会话。
 *
 * 约定：
 * - 只保存当前这一小段输入（一次「笔」或一串数字），点选候选后提交并清空。
 * - 输入有误（如混用 h 和 2）时，候选为空但不报错。
 */
class NativeImeSession {

    var mode: NativeImeMode = NativeImeMode.None
        private set

    /** 笔画串（1-5 或 hspnz）或九键数字串（2-9）。 */
    private val buffer = StringBuilder()

    /** 拆字/拼音反查的目标字（一次一个字符）。 */
    private var targetChar: String = ""

    /**
     * 九键：音节筛选序号（-1 = 全部音节，不过滤）。
     * 选项取「首音节」：62 → ma/na；连续串 6263 → na/ma/nan/man。
     */
    private var sylIndex: Int = -1
    /** 笔画：部首筛选开关。true = 只列部首候选。 */
    var radicalOnly: Boolean = false
        private set
    /**
     * 部首筛字：点部首候选后进入，值为该部首的康熙部首号（艹=140）。
     * 候选 = 该部首下的字（Unihan kRSUnicode 表，字频降序）；
     * 再打笔画 = 在这些字里按「全笔顺码以部首码+已打笔画开头」继续过滤。
     */
    var pendingRadicalCode: String? = null
        private set
    /** 部首筛字当前锁定的康熙部首号；不在筛字态为 -1。 */
    var pendingRadicalNo: Int = -1
        private set
    /** 九键：可筛选的音节选项。 */
    fun syllableOptions(): List<String> =
        if (mode == NativeImeMode.T9 && buffer.isNotEmpty())
            NativeImeData.t9().firstSyllableOptions(buffer.toString().substringBefore('\''), 8)
        else emptyList()
    /** 九键：当前锁定的音节（空 = 不过滤）。 */
    val chosenSyllable: String
        get() = syllableOptions().getOrNull(sylIndex) ?: ""
    /** 设置（或取消）音节筛选。 */
    fun chooseSyllable(syllable: String) {
        if (mode != NativeImeMode.T9) return
        sylIndex = if (syllable.isEmpty()) -1 else syllableOptions().indexOf(syllable)
    }
    /** 展开页「单字」键：笔画盘 = 部首开关；九键盘 = 音节轮换。 */
    fun toggleFilter() {
        when (mode) {
            NativeImeMode.Stroke -> radicalOnly = !radicalOnly
            NativeImeMode.T9 -> {
                val n = syllableOptions().size
                if (n <= 1) {
                    sylIndex = -1
                } else {
                    val next = sylIndex + 1
                    sylIndex = if (next >= n) -1 else next
                }
            }
            else -> {}
        }
    }

    fun setMode(newMode: NativeImeMode) {
        if (newMode != mode) {
            clear()
            mode = newMode
        }
    }

    /** 退出所有原生模式。 */
    fun exit() {
        clear()
        mode = NativeImeMode.None
    }

    fun clear() {
        buffer.clear()
        targetChar = ""
        sylIndex = -1
        radicalOnly = false
        pendingRadicalCode = null
        pendingRadicalNo = -1
    }

    /** 当前输入串（用于 UI 显示）。 */
    fun bufferText(): String = buffer.toString()

    /**
     * 输入预览显示串：笔画盘显示「一丨丿…」，九键盘显示数字串。
     * 无输入或不在原生模式返回空串。
     */
    fun preeditDisplay(): String = when (mode) {
        NativeImeMode.Stroke -> {
            val p = prettyStroke()
            if (radicalOnly && p.isNotEmpty()) "$p · 部首" else p
        }
        NativeImeMode.T9 -> {
            val b = buffer.toString()
            val syl = chosenSyllable
            if (syl.isNotEmpty()) "$b · $syl" else b
        }
        else -> ""
    }

    /**
     * 是否「正在原生输入中」——笔画/九键模式且输入串非空。
     *
     * 用来判定退格该删原生输入串还是交给引擎删文本：不能用覆盖态当判据，
     * 候选为空时覆盖态已收起，那时按退格会误删输入框已有文字。
     */
    fun isTypingNative(): Boolean =
        (mode == NativeImeMode.Stroke || mode == NativeImeMode.T9) &&
            (buffer.isNotEmpty() || targetChar.isNotEmpty() || pendingRadicalCode != null)

    /**
     * 进入部首筛字：点部首候选时调用（不上屏部首本身）。
     * @return true = 进入成功；false = 查不到部首号，调用方退回直接上屏。
     */
    fun startRadicalFilter(radical: String): Boolean {
        if (mode != NativeImeMode.Stroke) return false
        val no = NativeImeData.radicalChars().noOf(radical)
        if (no <= 0) return false
        pendingRadicalNo = no
        pendingRadicalCode = NativeImeData.stroke().reverseLookupDrawable(radical)
        buffer.clear()
        return true
    }

    /** 部首筛字当前应上屏的字（恰等于前缀的那个字）；没有返回 null。 */
    fun radicalFilterExactChar(): String? {
        val code = pendingRadicalCode ?: return null
        return NativeImeData.stroke().reverseLookupDrawableMatches(code + buffer.toString())
    }

    /** 退出部首筛字：回到普通部首候选列表（部首开关还开着的话继续筛部首）。 */
    fun exitRadicalFilter() {
        pendingRadicalCode = null
        pendingRadicalNo = -1
        buffer.clear()
    }

    /**
     * 部首筛字「拼满」检测：候选里唯一的字恰好等于「部首码+buffer」全笔顺，
     * 且没有更长的同前缀字——满了之后调用方应自动上屏并结束这一段。
     */
    fun radicalFilterComplete(): Boolean {
        if (pendingRadicalNo < 0) return false
        val code = pendingRadicalCode ?: return false
        if (buffer.isEmpty()) return false
        val prefix = code + buffer.toString()
        val stroke = NativeImeData.stroke()
        return stroke.reverseLookupDrawableMatches(prefix) != null && !stroke.hasLongerMatch(prefix)
    }

    // ---------------------------------------------------------------
    // 笔画
    // ---------------------------------------------------------------

    /** 向笔画串追加一个码（1-5 或 hspnz）。非法字符忽略。 */
    fun appendStroke(ch: Char) {
        if (mode != NativeImeMode.Stroke) return
        if (ch in '1'..'5' || ch in "hspnz" || ch == '*' || ch == '?' || ch == '0') {
            if (ch == '*' || ch == '?' || ch == '0') { buffer.append('0'); return }
            // 混用会被 normalize 判 null，这里提前挡掉
            val first = buffer.firstOrNull() ?: ch
            val numType = first in '1'..'5' || first == '0'
            if (numType && ch !in '1'..'5') return
            if (!numType && ch !in "hspnz") return
            buffer.append(ch)
        }
    }

    /** 笔画候选：(字, 拼音注释)，最多 limit 个。 */
    fun strokeCandidates(limit: Int = 200): List<NativeCandidate> {
        if (mode != NativeImeMode.Stroke) return emptyList()
        val stroke = NativeImeData.stroke()
        val pinyin = NativeImeData.pinyin()
        // 部首筛字中：候选 = 该部首下的字（Unihan 部首号表，字频降序）；
        // 若已打了笔画，再按「全笔顺码以部首码+已打笔画开头」过滤收窄。
        if (pendingRadicalNo >= 0) {
            val chars = NativeImeData.radicalChars().charsOf(pendingRadicalNo, limit * 4)
            val prefix = pendingRadicalCode?.let { it + stroke.normalize(buffer.toString()).orEmpty() }
            val filtered = if (prefix.isNullOrEmpty()) chars else chars.filter { ch ->
                stroke.reverseLookupDrawable(ch)?.startsWith(prefix) == true
            }
            val shown = if (filtered.isEmpty()) chars else filtered
            return shown.take(limit).map { ch ->
                NativeCandidate(ch, pinyin.lookupJoined(ch), NativeCandidateKind.Stroke)
            }
        }
        if (buffer.isEmpty()) return emptyList()
        // 不再按 (输入长+4)/5 封顶 3：同码字本来就多（`11` 有 4 个），
        // 封到 3 会把「二」这种常用字挤掉。给足条数，候选栏自己滚/展开。
        // 部首优先：122（横竖竖）先给「艹」，再给同码普通字。
        val list = stroke.lookupWithRadicals(buffer.toString(), limit)
        val filtered = if (radicalOnly) list.filter { (_, ch) -> stroke.isRadical(ch) } else list
        // 该码没有部首时不死锁，回到普通候选
        val shown = if (radicalOnly && filtered.isEmpty()) list else filtered
        return shown.map { (_, ch) ->
            // 部首候选要能一眼看出是「部首」不是普通字（用户反馈：部首和艹字没区分）
            val comment = if (stroke.isRadical(ch)) "\u90e8\u9996" else pinyin.lookupJoined(ch)
            NativeCandidate(ch, comment, NativeCandidateKind.Stroke)
        }
    }

    /** 笔画模式辅助：把当前码转成「横竖撇捺折」显示。 */
    fun prettyStroke(): String {
        // 部首筛字：预览 = 部首码（不可见的部分）+ 已打笔画，让用户知道在拼哪个部首
        val code = (pendingRadicalCode ?: "") +
            (NativeImeData.stroke().normalize(buffer.toString()) ?: "")
        if (code.isEmpty()) return ""
        return buildString {
            for (c in code) {
                append(
                    when (c) {
                        // 「折」是增补平面字符（U+200CD），不能用 Char 字面量
                        '1' -> "一"; '2' -> "丨"; '3' -> "丿"; '4' -> "㇏"; '5' -> "\uD840\uDCCD"
                        '0' -> "*"
                        else -> c.toString()
                    }
                )
            }
        }
    }

    // ---------------------------------------------------------------
    // 拼音反查
    // ---------------------------------------------------------------

    /** 设一个目标字，返回其无调拼音列表（拼音反查）。 */
    fun setPinyinTarget(hanzi: String) {
        clear()
        mode = NativeImeMode.Pinyin
        targetChar = hanzi.take(1)
    }

    fun pinyinCandidates(): List<NativeCandidate> {
        if (targetChar.isEmpty()) return emptyList()
        return NativeImeData.pinyin().lookup(targetChar).map {
            NativeCandidate(it, targetChar, NativeCandidateKind.PinyinLookup)
        }
    }

    // ---------------------------------------------------------------
    // 拆字
    // ---------------------------------------------------------------

    /** 设拆字目标字。 */
    fun setChaiziTarget(hanzi: String) {
        clear()
        mode = NativeImeMode.Chaizi
        targetChar = hanzi.take(1)
    }

    fun chaiziCandidates(): List<NativeCandidate> {
        if (targetChar.isEmpty()) return emptyList()
        return NativeImeData.chaizi().lookup(targetChar).map { parts ->
            // chang'gong → 部件展示时保留 ' 便于分辨
            NativeCandidate(parts, targetChar, NativeCandidateKind.Chaizi)
        }
    }

    // ---------------------------------------------------------------
    // 符号（按候选词后追加 emoji）
    // ---------------------------------------------------------------

    /** 查一个词的 emoji 列表；找不到返回空（不切换模式）。 */
    fun symbolCandidates(word: String): List<NativeCandidate> =
        NativeImeData.symbols().lookupCached(word).map {
            NativeCandidate(it, word, NativeCandidateKind.Symbol)
        }

    /** 进入符号模式（整词输入查找用）。 */
    fun enterSymbolMode() {
        if (mode != NativeImeMode.Symbol) {
            clear()
            mode = NativeImeMode.Symbol
        }
    }

    fun appendSymbolChar(ch: Char) {
        if (mode == NativeImeMode.Symbol) buffer.append(ch)
    }

    fun symbolModeCandidates(limit: Int = 10): List<NativeCandidate> {
        if (buffer.isEmpty()) return emptyList()
        return symbolCandidates(buffer.toString()).take(limit)
    }

    // ---------------------------------------------------------------
    // 九键 / 全拼
    // ---------------------------------------------------------------

    /** 九键：追加一个数字（2-9）。 */
    fun appendDigit(ch: Char) {
        if (mode != NativeImeMode.T9) return
        if (ch in '2'..'9') {
            buffer.append(ch)
            // 数字串变了，之前锁的音节就没意义了 → 回到「全部音节」
            sylIndex = -1
        }
    }

    /**
     * 九键数字串的候选。
     *
     * 单音节给该音节的常用字；多音节（连打）先给 N 组词，再给各音节单字。
     */
    fun t9DigitCandidates(limit: Int = 30): List<NativeCandidate> {
        if (mode != NativeImeMode.T9 || buffer.isEmpty()) return emptyList()
        val t9 = NativeImeData.t9()
        // 有边界（`62'` / `62'63`）：候选只代表首段（62 → 那吗马…），
        // 点选/空格结算时只消费首段，剩余 `63` 保留继续输入（见 retainAfterCommit）。
        // 不做跨段笛卡尔积——`62'63` 拼出「那哦饿」这种组合毫无意义（用户反馈）。
        val raw = buffer.toString()
        val firstSeg = if (raw.indexOf('\'') >= 0)
            raw.split('\'').firstOrNull().orEmpty() else raw
        val digits = firstSeg
        val out = ArrayList<NativeCandidate>(limit)
        val syl = chosenSyllable
        if (syl.isNotEmpty()) {
            // 音节筛选（展开页筛选键切到首音节）：只列首音节是该音节的候选
            for (ch in t9.lookupFirstSyllable(digits, syl, limit)) {
                out.add(NativeCandidate(ch, syl, NativeCandidateKind.T9))
            }
            if (out.isEmpty()) {
                for ((ch, _) in t9.lookupDigits(digits, limit)) {
                    out.add(NativeCandidate(ch, "", NativeCandidateKind.T9))
                }
            }
            return out
        }
        // 不过滤：单字优先（数字串合并全部音节的字，按词频），词组垫底。
        // 用户：6263 出「那哦饿」这种词组串没有意义，要先看到那/吗/马等单字。
        for ((ch, _) in t9.lookupDigits(digits, limit)) {
            out.add(NativeCandidate(ch, "", NativeCandidateKind.T9))
        }
        if (digits.length >= 2) {
            // 真词组：按数字串精确匹配 t9_words.tsv（12 万词组，妈妈/那么…）
            val words = NativeImeData.t9Words().lookup(digits, 8)
            if (words.isNotEmpty()) {
                for ((phrase, _) in words) {
                    out.add(NativeCandidate(phrase, "\u2014", NativeCandidateKind.T9))
                }
            } else {
                // 兜底：无真词组时才用首字拼接
                for ((phrase, _) in t9.lookupDigitsPhrase(digits, 4)) {
                    out.add(NativeCandidate(phrase, "\u2014", NativeCandidateKind.T9))
                }
            }
        }
        return out.take(limit + 8)
    }
    /**
     * 分词键：在九键数字串里打一个音节边界（`'`），让 `6263` 变成 `62'63`。
     * 笔画模式没有分词，忽略。
     */
    fun addBoundary() {
        if (mode != NativeImeMode.T9) return
        if (buffer.isEmpty()) return
        if (buffer.last() == '\'') return
        buffer.append('\'')
    }

    /**
     * 九键分词结算：点候选/空格后，只消费首段（含其边界 `'`），
     * 剩余段（如 `63`）留在 buffer 里继续输入——「62'63」选「那」后
     * buffer 变成 `63`，而不是把 63 整个抛弃。
     *
     * @return 保留的剩余串；无分词（纯数字串）返回 null（调用方整段清空）
     */
    fun retainAfterCommit(): String? {
        val raw = buffer.toString()
        val idx = raw.indexOf('\'')
        if (idx < 0) return null
        val rest = raw.substring(idx + 1)
        buffer.setLength(0)
        buffer.append(rest)
        sylIndex = -1
        return rest
    }

    /**
     * 无边界连打选**单字**后的结算：只消费该字的首音节数字，剩余数字留在 buffer
     * 等待第二个字——`6262` 选「妈」（ma，62）后 buffer 变成 `62`，再选一个字拼成词。
     *
     * 仅对单音节字有效；词组候选/单数字串返回 null（调用方整段清空）。
     *
     * @return 保留的剩余数字串；不需要保留时返回 null
     */
    fun retainFirstSyllableAfterCommit(pickedText: String): String? {
        val raw = buffer.toString()
        if (raw.indexOf('\'') >= 0 || raw.length < 2) return null
        val t9 = NativeImeData.t9()
        // 按**被选中字的真实拼音**定首音节：妈=ma→62。不能用「最优切分」——
        // 6262 的最优切分是 nan|a（难啊），按它消费 3 位会剩下 2(=a) 多出一个啊。
        var len = 0
        val pys = NativeImeData.pinyin().lookup(pickedText)
        if (pys.isNotEmpty()) {
            val firstSyl = pys[0].split(',').first().trim()
            len = t9.digitsOf(firstSyl).length
        }
        if (len <= 0) {
            // 查不到拼音时才回退最优切分
            val best = t9.parseDigits(raw, 1).firstOrNull() ?: return null
            val first = best.second.firstOrNull() ?: return null
            len = t9.digitsOf(first).length
        }
        if (len <= 0 || len >= raw.length) return null
        buffer.delete(0, len)
        sylIndex = -1
        return buffer.toString()
    }
    /**
     * 全拼：追加一个字母。九键模式下字母**立即转成对应数字**（m→6、a→2），
     * buffer 始终是纯数字串——`mama` 进来就是 `6262`，和按数字键完全同一条路，
     * 不会出现「第二个 ma 被拆成 m 和 a」的字母/数字混排问题。
     */
    fun appendLetter(ch: Char) {
        if (mode != NativeImeMode.T9) return
        if (ch !in 'a'..'z') return
        val groups = T9Table.T9_KEY_GROUPS.split('|')
        val idx = groups.indexOfFirst { ch in it }
        if (idx >= 0) buffer.append('2' + idx)
    }

    /** 全拼音节候选（buffer 是一个音节时直接给字）。 */
    fun pinyinSyllableCandidates(limit: Int = 30): List<NativeCandidate> {
        if (mode != NativeImeMode.T9 || buffer.isEmpty()) return emptyList()
        val t9 = NativeImeData.t9()
        val syl = buffer.toString()
        return t9.lookup(syl, limit).map { ch ->
            NativeCandidate(ch, syl, NativeCandidateKind.T9)
        }
    }

    // ---------------------------------------------------------------
    // 通用
    // ---------------------------------------------------------------

    /** 退一格。 */
    fun backspace(): Boolean {
        if (buffer.isEmpty() && targetChar.isEmpty()) return false
        if (buffer.isNotEmpty()) buffer.setLength(buffer.length - 1)
        else targetChar = ""
        return true
    }

    /** 当前模式对应的候选（供覆盖态候选栏一次取全）。 */
    fun currentCandidates(): List<NativeCandidate> = when (mode) {
        NativeImeMode.Stroke -> strokeCandidates()
        NativeImeMode.Pinyin -> pinyinCandidates()
        NativeImeMode.Chaizi -> chaiziCandidates()
        NativeImeMode.Symbol -> symbolModeCandidates()
        NativeImeMode.T9 -> t9DigitCandidates()
        NativeImeMode.None -> emptyList()
    }
}

/** 全局共享实例：按键分发喂入、候选栏读取展示（同计算器 Holder 范式）。 */
object NativeImeSessionHolder {
    val session = NativeImeSession()
}