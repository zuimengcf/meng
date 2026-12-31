/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.json.JSONObject
import java.util.Locale

/**
 * **桌宠原生工具集**：把互动桌宠开放给 AI 智能体（内置工具，不走插件命令白名单）。
 *
 * ## 门控（用户 #25 明确）
 *
 * 工具是原生内置的，但**只有「桌宠模式 且 允许 AI 操控桌宠」双开时才可用**。
 * 两个开关都在 `AppPrefs.advanced` 里：
 *
 *  | 桌宠模式 | AI 操控 | 工具 |
 *  |---|---|---|
 *  | 关 | 关/开 | 不可用 |
 *  | 开 | 关 | 不可用 |
 *  | 开 | 开 | 可用（还需当前主题确实带 interact 互动包） |
 *
 * [gateOpen] 就是这三件事的与运算。三处调用点（工具声明 / 系统提示词 / 执行）
 * 都用它，绝不各写一份 —— 否则会出现「提示词里有工具、执行时却拒绝」的撕裂。
 *
 * ## 为什么单独立一张表
 *
 * [org.fcitx.fcitx5.android.plugin.ToolRegistry] 的白名单只收**插件命令**
 * （`<pluginId>_<action>` 形式，走 `call_plugin(tool,args)`）。
 * 桌宠是宿主内置功能，没有插件 id、也没有插件命令，硬塞进白名单会变成
 * 「宿主自带一个假插件」。所以这里另开一张原生工具表，由 AiModel 直接声明成
 * 独立 function、AiAgent 直接分派。
 *
 * ## 参数
 *
 * 工具参数统一从 call.args（JSON 字符串）里读，字段名就是 [Tool.params] 里的名字。
 * 数值一律夹到安全范围（心情 0..1、位移 ±160dp）——模型给的数不可信。
 */
object PetTools {

    /** 一个工具的声明（给 [AiModel] 生成 function schema 用） */
    data class Tool(
        val name: String,
        val desc: String,
        /** 参数名 → (类型, 说明) */
        val params: Map<String, Pair<String, String>>,
        val required: List<String> = emptyList(),
    )

    private const val P_FIELD = "field"

    // ── 工具名单 ──

    val TOOLS: List<Tool> = listOf(
        Tool(
            name = "pet_status",
            desc = "查看桌宠的完整状态：心情/精力/无聊/烦躁（0..1）、饱食度（今日打字的喂养进度）、" +
                "性格、好感度与亲密档位、当前位置、当前动作。不知道该做什么时先调它。",
            params = emptyMap(),
        ),
        Tool(
            name = "pet_move",
            desc = "移动桌宠。给 x/y 是相对空格键中心的偏移（dp），或给 dx/dy 在当前位置上相对移动。" +
                "x 正=向右，y 正=向下（向下可动范围较小）。",
            params = mapOf(
                "x" to ("number" to "水平偏移（dp），负=左，正=右"),
                "y" to ("number" to "垂直偏移（dp），负=上，正=下"),
                "dx" to ("number" to "相对位移（dp），x 轴"),
                "dy" to ("number" to "相对位移（dp），y 轴"),
            ),
        ),
        Tool(
            name = "pet_mood",
            desc = "设置桌宠的心情状态。field 选 mood（心情，默认）/ energy（精力）/ boredom（无聊）/ " +
                "annoyance（烦躁），value 取 0..1。不带 value 时只读回当前值。",
            params = mapOf(
                P_FIELD to ("string" to "mood / energy / boredom / annoyance；留空 = mood"),
                "value" to ("number" to "0..1；不填 = 只读"),
            ),
        ),
        Tool(
            name = "pet_satiety",
            desc = "查看或投喂桌宠的饱食度。不带 action 时只读快照（今日字数、还差多少字填满、冷却与次数、好感度）；" +
                "action=feed 是直接填满一格（吃冷却与每日次数）。",
            params = mapOf(
                "action" to ("string" to "feed = 投喂一格；其余/留空 = 只读"),
            ),
        ),
        Tool(
            name = "pet_persona",
            desc = "查看或设置桌宠的性格与亲密好感度。不带 persona 时只读（性格列表、当前性格、好感度与档位）；" +
                "带 persona 时切换性格（必须在主题包声明的列表里）。",
            params = mapOf(
                "persona" to ("string" to "要切换到的性格名；留空 = 只读"),
            ),
        ),
        Tool(
            name = "pet_touch",
            desc = "用手势逗桌宠（与手指操作同一套增减）：tap=戳一下（无聊↓烦躁↑）、" +
                "pat=摸头（心情↑烦躁↓，最亲昵）、double=双击彩蛋（更开心）、" +
                "space=陪它说话（等同按空格：挑一句日常台词，心情微涨）。",
            params = mapOf(
                "action" to ("string" to "tap / pat / double / space；留空 = tap"),
            ),
        ),
        Tool(
            name = "pet_card",
            desc = "查看桌宠的状态卡（心情/精力/无聊/烦躁四维条 + 好感档位），" +
                "与长按桌宠显示在空格键上的那张卡同一份文本。只读。",
            params = emptyMap(),
        ),
        Tool(
            name = "pet_say",
            desc = "让桌宠说话。给 text 就原样说出来（显示在空格键的台词屏上几秒）；不给 text 时按台词表挑一句：" +
                "file + key 指定类别/场景（如 interaction/tap），都留空则随机挑一句日常台词。",
            params = mapOf(
                "text" to ("string" to "要说的原话；留空 = 走台词表"),
                "file" to ("string" to "台词类别：idle / interaction / state / relationship / routine / daily"),
                "key" to ("string" to "该类别下的场景名，见 pet_persona 返回的台词清单"),
                "keepMs" to ("number" to "气泡停留毫秒，默认 4000"),
            ),
        ),
        Tool(
            name = "pet_outfit",
            desc = "查看或切换桌宠的衣服（换装只是换一套动画，不是换资源）。不带 outfit 时" +
                "列出这个包有哪几套、哪些已按好感解锁；带 outfit 时切到那套（需已解锁）。" +
                "不分套的包（如星奈/像素笑脸）会直接说明没有衣服可换。",
            params = mapOf(
                "outfit" to ("string" to "daily / pajama / gothic / outing；留空 = 只列出"),
            ),
        ),
        Tool(
            name = "pet_action",
            desc = "让桌宠播一个动作（manifest 的 actions 键，如 IDLE / BLINK / HAPPY / PAT / SAD / WALK）。" +
                "受优先级与「不可打断」约束，被挡住时返回原因。",
            params = mapOf(
                "action" to ("string" to "动作名；留空 = 列出可用动作"),
            ),
        ),
    )

    private val BY_NAME = TOOLS.associateBy { it.name }

    fun find(name: String): Tool? = BY_NAME[name]

    fun isPetTool(name: String): Boolean = name in BY_NAME

    // ── 门控 ──

    /**
     * 工具现在可用吗。
     *
     * 【三件事的与】主题页的「桌宠互动」开关 且 AI 操控开关 且 当前主题确实装了桌宠
     * （[EnhancePet.isActive]）。第三个条件是必须的：把「开着开关但当前主题没带互动包」
     * 判成可用，模型就会去调一个注定失败的工具，白烧一轮。
     *
     * 【为什么读 ThemePrefs】互动开关是「主题的内容」的开关，跟 sfx / anim 一并
     * 住在主题设置页（默认关）；AI 操控那半属于权限，仍在「设置 → 高级」。
     */
    fun gateOpen(): Boolean {
        val interactOn = runCatching {
            org.fcitx.fcitx5.android.data.theme.ThemeManager.prefs.enhanceInteract.getValue()
        }.getOrDefault(false)
        if (!interactOn) return false
        val prefs = runCatching { AppPrefs.getInstance().advanced }.getOrNull() ?: return false
        val aiOn = runCatching { prefs.enhancePetAi.getValue() }.getOrDefault(false)
        if (!aiOn) return false
        return EnhancePet.isActive()
    }

    /** 给系统提示词的「桌宠工具」表（门控关时返回空串） */
    fun describeForPrompt(): String {
        if (!gateOpen()) return ""
        val sb = StringBuilder()
        sb.append("【可用工具：桌宠】桌宠是当前主题自带的互动小宠物，你可以直接操控它（这几个是内置工具，不是插件命令）：\n")
        for (t in TOOLS) sb.append("- ").append(t.name).append("：").append(t.desc).append('\n')
        return sb.toString()
    }

    // ── 执行 ──

    private fun num(args: String, key: String): Float? {
        val raw = jsonArg(args, key) ?: return null
        return raw.toFloatOrNull()
    }

    private fun str(args: String, key: String): String = jsonArg(args, key).orEmpty()

    private fun jsonArg(args: String, key: String): String? {
        if (args.isBlank()) return null
        return runCatching {
            val o = JSONObject(args)
            if (!o.has(key) || o.isNull(key)) null else o.optString(key, "").takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun f(v: Float): String = String.format(Locale.US, "%.3f", v)

    /**
     * 执行一个桌宠工具。返回给模型的文本（永不抛异常，失败也回文字）。
     *
     * 门控在**执行处**再查一次：提示词只是「建议」，模型可能凭记忆硬调；
     * 那时必须拒绝并说清原因，而不是改到一个关着开关的桌宠上。
     */
    fun invoke(name: String, args: String): String {
        if (!isPetTool(name)) return "没有这个桌宠工具：$name。"
        if (!gateOpen()) {
            return "桌宠工具当前不可用：需要同时打开「桌宠模式」与「允许 AI 操控桌宠」，" +
                "且当前主题要带互动包。无法用 $name。"
        }
        return when (name) {
            "pet_status" -> status()
            "pet_move" -> move(args)
            "pet_mood" -> mood(args)
            "pet_satiety" -> satiety(args)
            "pet_persona" -> persona(args)
            "pet_outfit" -> outfit(args)
            "pet_say" -> say(args)
            "pet_touch" -> touch(args)
            "pet_card" -> card()
            "pet_action" -> actionOf(args)
            else -> "没有这个桌宠工具：$name。"
        }
    }

    private fun status(): String {
        val cfg = EnhancePet.config() ?: return "桌宠尚未装上（当前主题没有互动包或开关都关着）。"
        val snap = EnhanceGrowth.snapshot(System.currentTimeMillis(), cfg.growth)
        val acts = cfg.manifest.actions.keys.joinToString("/")
        return "桌宠状态：\n" +
            "心情 mood=${f(EnhancePet.mood)} 精力 energy=${f(EnhancePet.energy)} " +
            "无聊 boredom=${f(EnhancePet.boredom)} 烦躁 annoyance=${f(EnhancePet.annoyance)}\n" +
            "可见状态=${EnhancePet.visibleCondition()} 当前动作=${EnhancePet.action}\n" +
            "衣服=${EnhancePet.outfit.ifEmpty { "（不分套）" }}\n" +
            "性格=${EnhancePet.persona}（可选：${cfg.personalities.joinToString("/")}）\n" +
            "好感度=${f(snap.affinity)}（档位：${snap.affinityTier}）\n" +
            "饱食度：${snap.describe()}\n" +
            "位置：x=${f(EnhancePet.offsetXDp)}dp y=${f(EnhancePet.offsetYDp)}dp " +
            "（可动 x ±${EnhancePet.MAX_OFFSET_DP.toInt()}、y -${EnhancePet.MAX_UP_DP.toInt()}..+${EnhancePet.MAX_DOWN_DP.toInt()}）\n" +
            "可用动作：$acts"
    }

    private fun move(args: String): String {
        val dx = num(args, "dx")
        val dy = num(args, "dy")
        val x = num(args, "x")
        val y = num(args, "y")
        if (x == null && y == null && dx == null && dy == null) {
            return "参数错误：pet_move 至少要给 x 或 y（绝对偏移）或 dx / dy（相对移动）。"
        }
        val (nx, ny) = if (x != null || y != null) {
            EnhancePet.moveTo(x ?: EnhancePet.offsetXDp, y ?: EnhancePet.offsetYDp)
        } else {
            EnhancePet.moveBy(dx ?: 0f, dy ?: 0f)
        }
        return "已移动到 x=${f(nx)}dp y=${f(ny)}dp。"
    }

    private fun mood(args: String): String {
        val field = str(args, P_FIELD).ifEmpty { "mood" }
        val v = num(args, "value")
        if (v == null) {
            return when (field) {
                "mood" -> "mood=${f(EnhancePet.mood)}"
                "energy" -> "energy=${f(EnhancePet.energy)}"
                "boredom" -> "boredom=${f(EnhancePet.boredom)}"
                "annoyance" -> "annoyance=${f(EnhancePet.annoyance)}"
                else -> "未知的 field：$field（可用 mood/energy/boredom/annoyance）"
            }
        }
        val out = when (field) {
            "mood" -> f(EnhancePet.setMood(v))
            "energy" -> f(EnhancePet.setEnergy(v))
            "boredom" -> f(EnhancePet.setBoredom(v))
            "annoyance" -> f(EnhancePet.setAnnoyance(v))
            else -> return "未知的 field：$field（可用 mood/energy/boredom/annoyance）"
        }
        return "已设置 $field=$out（可见状态：${EnhancePet.visibleCondition()}）"
    }

    private fun satiety(args: String): String {
        val cfg = EnhancePet.config() ?: return "桌宠尚未装上。"
        val now = System.currentTimeMillis()
        val act = str(args, "action").lowercase()
        if (act == "feed") {
            val ok = EnhancePet.feed(now)
            val snap = EnhanceGrowth.snapshot(now, cfg.growth)
            return (if (ok) "已投喂一格。" else "投喂没生效（可能冷却中或今日次数用完）。") +
                "饱食度：${snap.describe()}"
        }
        return "饱食度：" + EnhanceGrowth.snapshot(now, cfg.growth).describe()
    }

    private fun persona(args: String): String {
        val cfg = EnhancePet.config() ?: return "桌宠尚未装上。"
        val want = str(args, "persona")
        val snap = EnhanceGrowth.snapshot(System.currentTimeMillis(), cfg.growth)
        val list = cfg.personalities.joinToString("/").ifEmpty { "standard" }
        if (want.isEmpty()) {
            return "性格=${EnhancePet.persona}（可选：$list）；好感度=${f(snap.affinity)}（档位：${snap.affinityTier}）"
        }
        if (!EnhancePet.setPersona(want)) {
            return "不能切到性格 $want：主题包只声明了 $list。"
        }
        return "已切换性格=$want。"
    }

    private fun outfit(args: String): String {
        if (EnhancePet.config() == null) return "桌宠尚未装上。"
        val av = EnhancePet.outfitsAvailable()
        if (av.isEmpty()) return "当前这个包不分套（没有按服装分组的动画），没有衣服可换。"
        val aff = EnhancePet.currentAffinity()
        val want = str(args, "outfit").lowercase()
        val list = av.joinToString("；") { o ->
            val ok = EnhanceOutfit.unlockedOf(o.key, aff)
            "${o.key}（${o.label}，好感 ${f(o.need)}${if (ok) "" else "，未解锁"}）"
        }
        if (want.isEmpty()) {
            return "当前衣服=${EnhancePet.outfit.ifEmpty { "未选" }}；可选：$list；好感度=${f(aff)}"
        }
        if (!EnhancePet.setOutfit(want)) {
            return if (av.none { it.key == want }) {
                "没有这套衣服：$want。可选：$list"
            } else {
                "好感度 ${f(aff)} 还不够穿 $want（需要 ${f(EnhanceOutfit.needOf(want))}）。"
            }
        }
        return "已换装到 ${EnhanceOutfit.labelOf(want)}（$want），当前动作=${EnhancePet.action}。"
    }

    private fun touch(args: String): String {
        if (EnhancePet.config() == null) return "桌宠尚未装上。"
        val a = str(args, "action").ifEmpty { "tap" }
        return when (a) {
            "tap" -> {
                EnhancePet.tap()
                "已戳一下。心情=${f(EnhancePet.mood)} 烦躁=${f(EnhancePet.annoyance)} " +
                    "当前动作=${EnhancePet.action}"
            }
            "pat" -> {
                EnhancePet.patHead()
                "已摸头。心情=${f(EnhancePet.mood)} 烦躁=${f(EnhancePet.annoyance)} " +
                    "当前动作=${EnhancePet.action}"
            }
            "double" -> {
                EnhancePet.doubleTap()
                "已双击。心情=${f(EnhancePet.mood)}"
            }
            "space" -> {
                EnhancePet.spaceTalk()
                "已陪它说话。当前台词：${EnhancePet.line ?: "（这次没挑到台词）"}"
            }
            else -> "未知的 action：$a（可用 tap / pat / double / space）"
        }
    }
    private fun card(): String {
        if (EnhancePet.config() == null) return "桌宠尚未装上。"
        return EnhancePet.statusLine()
    }
    private fun say(args: String): String {
        val cfg = EnhancePet.config() ?: return "桌宠尚未装上。"
        val text = str(args, "text")
        if (text.isNotEmpty()) {
            val keep = (num(args, "keepMs") ?: 4000f).toLong().coerceIn(800L, 15000L)
            EnhancePet.speak(text, keep)
            return "桌宠说：「$text」"
        }
        val speech = cfg.speech
        if (speech.isEmpty) return "主题包没有台词表，无法按台词说话；请给 text 让它直接说一句。"
        val file = str(args, "file").ifEmpty { "daily" }
        val key = str(args, "key").ifEmpty { if (file == "daily") "lines" else "idle" }
        val sel = EnhancePet.say(file, key, 3500L)
        if (sel != null) return "桌宠说：「$sel」"
        return "台词表里 $file/$key 没有可用台词。可用：${speech.keysBrief()}"
    }

    private fun actionOf(args: String): String {
        val cfg = EnhancePet.config() ?: return "桌宠尚未装上。"
        val a = str(args, "action")
        if (a.isEmpty()) {
            return "可用动作：" + cfg.manifest.actions.entries.joinToString("；") { (k, v) ->
                "$k(pri=${v.pri}${if (!v.inter) ",不可打断" else ""}${if (v.desc.isNotEmpty()) ",${v.desc}" else ""})"
            }
        }
        val ok = EnhancePet.play(a)
        return if (ok) "已播放动作 $a。" else "动作 $a 没播（当前动作 ${EnhancePet.action} 不可打断，或优先级更高；也可能没有这个动作）"
    }
}