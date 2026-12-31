/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import java.util.Calendar

/**
 * 互动桌宠的**换装逻辑**（与站点版 `pet-lab.html` §4b 同一套判定）。
 *
 * ## 换装是什么
 *
 * 「换装」不是换资源，是**换一套动画**：主题包把四套衣服的帧图都拼进同一张图集，
 * 动作表里靠**动画名前缀**分套（`daily_*` / `gothic_*` / `pajama_*` / `outing_*`，
 * 以及第二绘图批的 `o134_<套>_*`）。所以「穿上哪套」= 「当前只播哪套动作」，
 * 一字节资源都不用多做——这正是用户定的口径：**只要切换逻辑**。
 *
 * ## 三个约束
 *
 *  1. **按包来**：包里有几套就只认几套（`outfitsIn`）。星奈 / 像素笑脸这种不分套的包
 *     一套也认不出来 → 返回空 → 桌宠侧 `outfit` 保持空，等于不限制、照老样子播。
 *  2. **按好感解锁**：`need` 是这套衣服的好感门槛（daily 0 / pajama 0.45 /
 *     gothic 0.60 / outing 0.78），好感度归 [EnhanceGrowth] 管，这里只读。
 *  3. **一次只穿一套**：切到某套后，`EnhancePet` 的默认动作改成该套里 `pri` 最低那条，
 *     反应类动作（HAPPY / PAT / WALK…）也映射成该套的对应动作（`resolveAction`），
 *     否则会出现「穿着睡衣做哥特钢琴」的串台。
 */
object EnhanceOutfit {

    /** 一套衣服：key 是动画名前缀，need 是好感门槛 */
    data class Outfit(val key: String, val label: String, val need: Float)

    /** 与站点版 `OUTFITS` 同序同门槛（顺序有意义：按好感升序） */
    val ALL: List<Outfit> = listOf(
        Outfit("daily", "日常白纱裙", 0f),
        Outfit("pajama", "小猫睡衣", 0.45f),
        Outfit("gothic", "哥特蕾丝", 0.60f),
        Outfit("outing", "出门洋装", 0.78f),
    )

    private val OUTFIT_KEY = Regex("^(?:o134_)?(daily|gothic|pajama|outing)_")

    fun needOf(key: String): Float = ALL.firstOrNull { it.key == key }?.need ?: 0f

    fun labelOf(key: String): String = ALL.firstOrNull { it.key == key }?.label ?: key

    /**
     * 这个动画属于哪一套（空串 = 分不出来）。
     *
     * 【为什么认前缀而不是查表】主题包的动作表是作者手写的，动作名可以随便叫
     * （`HAPPY_GOTHIC`、`PAT`、`DOZE`…），只有**动画名**的前缀是绘图那侧统一生成的，
     * 拿它当分套依据不会因动作改名而失效。
     */
    fun ofAnim(anim: String): String =
        OUTFIT_KEY.find(anim)?.groupValues?.getOrNull(1).orEmpty()

    /** 这个包里真的有哪几套（按 ALL 的固定顺序） */
    fun outfitsIn(manifest: EnhanceFrames.Manifest): List<Outfit> {
        val seen = HashSet<String>()
        for (a in manifest.actions.values) {
            val k = ofAnim(a.anim)
            if (k.isNotEmpty()) seen.add(k)
        }
        return ALL.filter { it.key in seen }
    }

    fun unlockedOf(key: String, affinity: Float): Boolean = affinity >= needOf(key)

    /**
     * 按日期挑一套（周末洋装、平日按日号轮换 日常/睡衣/哥特；没解锁就往回退）。
     *
     * 照搬站点版 `dateOutfitPick`：**没有随机**，同一天稳定同一套，
     * 否则每次弹键盘衣服都在换，看着像抽风。
     */
    fun datePick(available: List<Outfit>, affinity: Float, now: Long = System.currentTimeMillis()): String {
        if (available.isEmpty()) return ""
        val ok = available.filter { unlockedOf(it.key, affinity) }.map { it.key }.toSet()
        if (ok.isEmpty()) return ""
        val c = Calendar.getInstance().apply { timeInMillis = now }
        val wd = c.get(Calendar.DAY_OF_WEEK)
        val want = if (wd == Calendar.SATURDAY || wd == Calendar.SUNDAY) {
            "outing"
        } else {
            val rot = listOf("daily", "pajama", "gothic")
            rot[c.get(Calendar.DAY_OF_MONTH) % rot.size]
        }
        if (want in ok) return want
        if ("daily" in ok) return "daily"
        return available.firstOrNull { it.key in ok }?.key.orEmpty()
    }

    /** 该套里的默认动作（这套里 `pri` 最低那条）；没有就退回 manifest 默认 */
    fun defaultActionIn(manifest: EnhanceFrames.Manifest, outfit: String): String? {
        if (outfit.isEmpty()) return manifest.defaultAction
        var best: String? = null
        var minPri = Int.MAX_VALUE
        for (a in manifest.actions.values) {
            if (ofAnim(a.anim) != outfit) continue
            if (a.pri < minPri) {
                minPri = a.pri
                best = a.name
            }
        }
        return best ?: manifest.defaultAction
    }

    /**
     * 反应动作名 → 当前这套里的实际动作名。
     *
     * 桌宠的互动代码只会说「播 HAPPY」「播 PAT」「播 WALK」这种**通用**动作名
     * （站点版与宿主共用一套词）；穿着别的衣服时直接播会串台（睡衣做哥特钢琴）。
     * 三步找：
     *  1. 同名动作本身属于这套 → 就用它；
     *  2. `<名>_<套大写>`（如 `HAPPY` → `HAPPY_GOTHIC`）→ 用它；
     *  3. 按动画名尾巴找（`HAPPY` → 该套里 `*_happy`）→ 用它。
     * 三步都不中，退回该套默认动作——**宁可不做，也不穿错衣服**。
     */
    fun resolveAction(manifest: EnhanceFrames.Manifest, outfit: String, name: String): String? {
        if (outfit.isEmpty()) return if (manifest.action(name) != null) name else null
        val direct = manifest.action(name)
        if (direct != null && ofAnim(direct.anim) == outfit) return name
        val alt = name + "_" + outfit.uppercase()
        val altAct = manifest.action(alt)
        if (altAct != null && ofAnim(altAct.anim) == outfit) return alt
        val tails = KIND_TAIL[name] ?: listOf(name.lowercase())
        for (a in manifest.actions.values) {
            if (ofAnim(a.anim) != outfit) continue
            if (tails.any { a.anim.endsWith("_" + it) }) return a.name
        }
        return defaultActionIn(manifest, outfit)
    }

    /** 通用动作名 → 动画名尾巴（站点版 `REACT_PRI` 的那几种反应动作） */
    private val KIND_TAIL: Map<String, List<String>> = mapOf(
        "HAPPY" to listOf("happy"),
        "PAT" to listOf("happy", "hair_brush", "head_pat"),
        "SAD" to listOf("sad", "sleepy"),
        "WALK" to listOf("walk"),
        "BLINK" to listOf("idle_blink"),
        "IDLE" to listOf("idle_blink"),
    )
}
