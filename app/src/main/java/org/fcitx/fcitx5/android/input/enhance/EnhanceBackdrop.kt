/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import java.util.Calendar

/**
 * 互动桌宠的**互动背景**（`interact.backgrounds`）：只在键盘会话内临时换的底图。
 *
 * ## 「临时」是硬约束（用户定的口径）
 *
 * 换上的背景**只在输入法弹着这段时间**生效。输入法收起（`onFinishInputView`）
 * 或者这块键盘被卸下（InputView.onDetachedFromWindow）就立刻还原成主题自己的背景
 * （`Theme.backgroundDrawable(keyBorder)`）。
 *
 * 【为什么不写回主题】主题里那张背景是用户自己选的、跨会话长期有效的东西；
 * 互动背景是「好感解锁的玩法」，一弹一收就该消失。要是写回 `backgroundImage`，
 * 就等于 Sneaky 把用户主题改了——而且下次开主题设置页会看到一堆莫名其妙的状态。
 * 所以这里**只记一个「本次会话里临时换的是哪张」的路径**，绝不碰 theme json。
 *
 * ## 解锁规则
 *
 * 与站点版 `pet-lab.html` 的 `BG_RULES` 逐条同义：按 `file + name` 拼成 tag 去匹配，
 * 给出这张背景要多少好感度。没匹配上的按序号均匀摊（0 .. 0.95）。
 * 好感度归 [EnhanceGrowth] 管，这里只读。
 */
object EnhanceBackdrop {

    /** 一张互动背景：包内文件名 + 展示名 + 好感门槛 */
    data class Item(val file: String, val name: String, val need: Float)

    /** 换背景了（InputView 据此重设底图） */
    fun interface OnBackdropChange {
        fun onBackdropChange()
    }

    private val listeners = ArrayList<OnBackdropChange>()

    fun addListener(l: OnBackdropChange) {
        if (l !in listeners) listeners.add(l)
    }

    fun removeListener(l: OnBackdropChange) {
        listeners.remove(l)
    }

    private fun notifyChanged() {
        for (l in ArrayList(listeners)) runCatching { l.onBackdropChange() }
    }

    /** 包给的清单（已解析出绝对路径；找不到文件的条目直接丢掉） */
    private var resolved: List<Pair<Item, String>> = emptyList()
    private var ownerTheme: String = ""

    /** 本次会话里临时换上的那张（绝对路径）；空 = 没换，用主题背景 */
    var tempPath: String = ""
        private set
    var tempLabel: String = ""
        private set

    fun isTemp(): Boolean = tempPath.isNotEmpty()

    /** 有没有可换的背景（主题包带了 backgrounds 且文件都在） */
    fun hasItems(): Boolean = resolved.isNotEmpty()

    /**
     * 主题装上 / 换掉时调（[EnhanceHost] 里跟着桌宠一起装）。
     *
     * @param files 主题落盘后的「文件名 → 绝对路径」表（enhanceFiles）
     */
    fun install(themeName: String, backgrounds: List<org.fcitx.fcitx5.android.data.theme.EnhanceBackground>, files: Map<String, String>) {
        ownerTheme = themeName
        val out = ArrayList<Pair<Item, String>>()
        backgrounds.forEachIndexed { i, bg ->
            val f = bg.file.trim()
            if (f.isEmpty()) return@forEachIndexed
            val path = files[f] ?: return@forEachIndexed
            if (!java.io.File(path).isFile) return@forEachIndexed
            val name = bg.name.ifEmpty { f }
            out.add(Item(f, name, needFor(f, name, i, backgrounds.size)) to path)
        }
        resolved = out
        // 换了主题，原来那张临时背景已经不属于这个包 → 直接清掉
        if (tempPath.isNotEmpty()) {
            tempPath = ""
            tempLabel = ""
        }
        notifyChanged()
    }

    /** 卸载（关掉互动开关 / 换到没有互动包的主题） */
    fun detach() {
        val had = tempPath.isNotEmpty() || resolved.isNotEmpty()
        ownerTheme = ""
        resolved = emptyList()
        tempPath = ""
        tempLabel = ""
        if (had) notifyChanged()
    }

    /** 当前包的全部背景（按解锁门槛升序，与站点下拉一致） */
    fun items(): List<Item> = resolved.map { it.first }.sortedBy { it.need }

    fun needOf(file: String): Float = resolved.firstOrNull { it.first.file == file }?.first?.need ?: 0f

    fun labelOf(file: String): String =
        resolved.firstOrNull { it.first.file == file }?.first?.name ?: file

    fun pathOf(file: String): String? = resolved.firstOrNull { it.first.file == file }?.second

    fun unlockedOf(file: String, affinity: Float): Boolean = affinity >= needOf(file)

    /**
     * 按日期挑一张（同一天稳定同一张，跟换装同一思路）。
     *
     * 挑法：在**已解锁**的里面按「日号 % 可用数」轮。没有随机——
     * 每次弹键盘都换一张的话，看着像背景在抽风。
     */
    fun datePick(affinity: Float, now: Long = System.currentTimeMillis()): String {
        val ok = items().filter { affinity >= it.need }
        if (ok.isEmpty()) return ""
        val c = Calendar.getInstance().apply { timeInMillis = now }
        return ok[c.get(Calendar.DAY_OF_YEAR) % ok.size].file
    }

    /**
     * 临时换一张（`file` 为空 = 不换，用主题背景）。
     *
     * @return true = 状态有变
     */
    fun select(file: String): Boolean {
        val f = file.trim()
        if (f.isEmpty()) {
            if (tempPath.isEmpty()) return false
            tempPath = ""
            tempLabel = ""
            notifyChanged()
            return true
        }
        val path = pathOf(f) ?: return false
        if (path == tempPath) return false
        tempPath = path
        tempLabel = labelOf(f)
        notifyChanged()
        return true
    }

    /**
     * 会话开始：挑一张临时背景（`file` 由调用方给；不给就按日期挑）。
     * 已经换着同一张就不重复通知。
     */
    fun beginSession(affinity: Float, now: Long = System.currentTimeMillis()) {
        if (resolved.isEmpty()) return
        val pick = datePick(affinity, now)
        if (pick.isEmpty()) return
        select(pick)
    }

    /** 会话结束（输入法收起）：还原成主题背景——这就是「临时」的落点 */
    fun endSession() {
        if (tempPath.isEmpty()) return
        tempPath = ""
        tempLabel = ""
        notifyChanged()
    }

    // ── 解锁门槛（照站点版 BG_RULES） ──

    /**
     * 按 `file + name` 匹配门槛。顺序有意义（先命中的先算）：
     * 起始场景 0 → 键盘 0.30 → 卧室 0.45 → 哥特 0.60 → 图书 0.66 → 雨 0.72 →
     * 户外 0.78 → 花园 0.85 → 舞台 0.66 → 星海/极光 0.95。
     *
     * 【为什么哥特那条要排在卧室后面】梦包的 02 号图叫「哥特烛光茶室」，
     * 名字里带「茶」——若「茶会」那条规则先命中就会把它当成 0.00 起始图。
     * 站点版是靠改名避开的，这里用顺序再兜一次底。
     */
    private fun needFor(file: String, name: String, index: Int, total: Int): Float {
        val tag = "$file $name"
        for ((re, need) in BG_RULES) {
            if (re.containsMatchIn(tag)) return need
        }
        if (total <= 1) return 0f
        return Math.round(index.toFloat() / (total - 1) * 0.95f * 100f) / 100f
    }

    private val BG_RULES: List<Pair<Regex, Float>> = listOf(
        Regex("study|light[-_ ]?particles|晨光|书桌|茶会") to 0.00f,
        Regex("keyboard|键盘") to 0.30f,
        Regex("bedroom|卧室") to 0.45f,
        Regex("gothic|candlelit|tea[-_ ]?room|烛光|哥特") to 0.60f,
        Regex("library|图书") to 0.66f,
        Regex("rainy|雨") to 0.72f,
        Regex("outing|street|街|洋装") to 0.78f,
        Regex("garden|花园") to 0.85f,
        Regex("舞台") to 0.66f,
        Regex("starry|cloud|星海|极光") to 0.95f,
    )

    /** 当前主题名（调试/工具用） */
    fun owner(): String = ownerTheme
}