/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import android.os.SystemClock
import kotlin.random.Random

/**
 * 互动桌宠的**状态中枢**：心情 / 饱食度 / 性格 / 好感度 / 位置 / 当前动作 / 正在说的话。
 *
 * ## 为什么它是个单例而不是放在 View 里
 *
 * 同一个状态有两拨读者：
 *  - 渲染层（[EnhancePetView]）：每隔十几毫秒来取一帧、取位置、取气泡文字；
 *  - agent 工具（`pet_move` / `pet_say` / `pet_status` …）：随时来改心情、挪位置、让它说话。
 *
 * 若状态挂在 View 上，工具就得先找到那个 View 才能动手（键盘没弹起时根本没有 View）；
 * 而「桌宠在那但键盘还没弹起」是正常状态。所以模型放这里，View 只是它的一个观察者。
 *
 * ## 数值规则从站点版 `px-lab.html` 的 `st` / `decay` 逐条照搬
 *
 * mood / energy / boredom / annoyance 四元组，加减幅度一字不改——用户已经在那上面
 * 调过手感（摸头 +0.035、投喂 +0.06、戳 +0.012 之类）。
 * 好感度不在这里：它归 [EnhanceGrowth]（锚定在打字字数上，跨日保留），
 * 这里只通过对它的引用读，绝不另存一份。
 *
 * ## 线程
 * 只在主线程读写（输入法的主线程；键盘 View 的刷新、工具调用也都回到主线程）。
 */
object EnhancePet {

    /** 观察者：状态变了（换动作 / 换台词 / 换位置）就调用 */
    fun interface OnChangeListener {
        fun onPetChange()
    }

    /** 挂载时的静态配置（主题包给的） */
    data class Config(
        val manifest: EnhanceFrames.Manifest,
        val speech: EnhanceSpeech,
        val growth: EnhanceGrowth.Config,
        val personalities: List<String> = emptyList(),
        val anchor: String = "space",
        val scale: Float = 1f,
        /** 图集缩放插值：nearest（像素风）开平滑还是关平滑 */
        val interpolate: String = "nearest",
    )

    private var cfg: Config? = null

    // ── 四元组（0..1，与站点版同一套初值） ──
    var mood: Float = 0.62f; private set
    var energy: Float = 0.78f; private set
    var boredom: Float = 0.28f; private set
    var annoyance: Float = 0.04f; private set

    var pats: Int = 0; private set
    var pokes: Int = 0; private set
    var feeds: Int = 0; private set

    /** 当前性格（standard / sharp / gentle / community 等，来自主题包） */
    var persona: String = "standard"; private set

    /** 桌宠中心相对锚点（空格键中心）的偏移，单位 dp。0,0 = 正上方 */
    var offsetXDp: Float = 0f; private set
    var offsetYDp: Float = 0f; private set

    /** 当前在播的动作名（manifest 的 actions 键） */
    var action: String = ""; private set

    /**
     * 当前穿的那套衣服（`daily` / `pajama` / `gothic` / `outing`；空 = 不分套或还没选）。
     *
     * 【为什么挂在状态里而不是 View 里】换装影响的是「播哪个动作」，
     * 而动作是 [EnhancePet] 的状态（工具也能读、也能改）；放 View 里工具就看不到。
     * 半套的包（星奈/像素笑脸）这里永远空 → `resolveAction` 原样返回，行为一点不变。
     */
    var outfit: String = ""; private set

    /** 现在正在说的话（null/空 = 不说话） */
    var line: String? = null; private set
    var lineUntil: Long = 0L; private set

    /** 最近是否在走路（渲染层可据此翻转朝向） */
    var facingLeft: Boolean = false; private set

    private val listeners = ArrayList<OnChangeListener>()

    fun addListener(l: OnChangeListener) {
        if (l !in listeners) listeners.add(l)
    }

    fun removeListener(l: OnChangeListener) {
        listeners.remove(l)
    }

    private fun notifyChanged() {
        for (l in ArrayList(listeners)) runCatching { l.onPetChange() }
    }

    fun config(): Config? = cfg

    fun isActive(): Boolean = cfg != null

    /** 挂载（主题带 interact 增强时调用）。重复调用安全。 */
    fun attach(c: Config) {
        cfg = c
        if (c.personalities.isNotEmpty() && persona !in c.personalities) {
            persona = c.personalities.first()
        }
        if (action.isEmpty() || c.manifest.action(action) == null) {
            action = c.manifest.defaultAction ?: ""
        }
        // 换装：装上时按「日期 + 好感解锁」定一套（包不分套就保持空）
        pickOutfitForDate()
        // 装上就开始自主发言（这条节奏不依赖 agent 调用）
        setAutoSay(true)
        notifyChanged()
    }

    // ── 换装（只要切换逻辑：按动画名前缀分套 + 好感解锁） ──

    /** 这个包支持哪几套衣服（空 = 不分套的包，换装整块不参与） */
    fun outfitsAvailable(): List<EnhanceOutfit.Outfit> =
        cfg?.let { EnhanceOutfit.outfitsIn(it.manifest) } ?: emptyList()

    /** 当前好感（换装/换背景的解锁门槛都用它） */
    fun currentAffinity(now: Long = System.currentTimeMillis()): Float =
        EnhanceGrowth.snapshot(now, cfg?.growth ?: EnhanceGrowth.Config()).affinity

    /** 当前这套里「待机」该播哪个动作（换装后默认动作随之变） */
    fun defaultAction(): String? {
        val m = manifest() ?: return null
        return EnhanceOutfit.defaultActionIn(m, outfit)
    }

    /**
     * 按日期定一套（装上时 / 跨日时调）。
     * 今天已经手动选过且仍解锁就沿用（同一天不自己变卦）。
     */
    private fun pickOutfitForDate(now: Long = System.currentTimeMillis()) {
        val av = outfitsAvailable()
        if (av.isEmpty()) {
            outfit = ""
            return
        }
        val aff = currentAffinity(now)
        if (outfit.isNotEmpty() && EnhanceOutfit.unlockedOf(outfit, aff)) return
        val pick = EnhanceOutfit.datePick(av, aff, now)
        if (pick.isNotEmpty()) applyOutfit(pick)
    }

    /**
     * 换装（切到 `key` 那套）。
     *
     * @return true = 换了；false = 包不分套 / 没这套 / 好感不够
     */
    fun setOutfit(key: String, now: Long = System.currentTimeMillis()): Boolean {
        val av = outfitsAvailable()
        if (av.isEmpty()) return false
        if (av.none { it.key == key }) return false
        if (!EnhanceOutfit.unlockedOf(key, currentAffinity(now))) return false
        if (key == outfit) return false
        applyOutfit(key)
        // 换装要留台词：台词表 outfit/switch（站点版同一场景）
        say("outfit", "switch", 2600L)
        return true
    }

    /** 实际切套：改默认动作 + 立刻播该套待机 */
    private fun applyOutfit(key: String) {
        outfit = key
        val d = defaultAction()
        if (d != null) {
            action = d
            fallbackToken++
        }
        notifyChanged()
    }

    /** 通用动作名 → 当前这套里的动作名（不分套时原样） */
    private fun outfitAction(name: String): String? {
        val m = manifest() ?: return null
        return EnhanceOutfit.resolveAction(m, outfit, name)
    }

    /** 卸下（换主题 / 关掉桌宠模式） */
    fun detach() {
        setAutoSay(false)
        cfg = null
        action = ""
        outfit = ""
        line = null
        lineUntil = 0L
        notifyChanged()
    }

    private fun clamp01(v: Float) = v.coerceIn(0f, 1f)

    private fun manifest(): EnhanceFrames.Manifest? = cfg?.manifest

    // ── 状态描述 ──

    /** 可见状态，按站点版同一判定顺序（顺序有意义：tired 压 annoyed 压 restless…） */
    fun visibleCondition(): String {
        val aff = affinity()
        return when {
            energy < 0.30f -> "tired"
            annoyance >= 0.34f -> "annoyed"
            boredom >= 0.70f -> "restless"
            mood >= 0.78f && aff >= 0.58f -> "cheerful"
            aff >= 0.76f -> "affectionate"
            else -> "steady"
        }
    }

    private fun affinity(): Float =
        EnhanceGrowth.snapshot(System.currentTimeMillis(), cfg?.growth ?: EnhanceGrowth.Config()).affinity

    fun affinityTier(): String = when {
        affinity() >= 0.76f -> "close"
        affinity() >= 0.56f -> "familiar"
        else -> "new"
    }

    // ── 动作 ──

    /** 能不能起这个动作：受 pri / inter 约束（与站点 `canStart` 同一套） */
    private fun canStart(name: String): Boolean {
        val m = manifest() ?: return false
        val nan = m.action(name) ?: return false
        if (name == action) return false
        val cur = m.action(action) ?: return true
        if (!cur.inter) return false
        return nan.pri >= cur.pri
    }

    /**
     * 播一个动作。
     *
     * 【换装怎么进来】调用方给的是**通用**动作名（HAPPY / PAT / WALK…），
     * 这里先经 [EnhanceOutfit.resolveAction] 换成「当前这套衣服」里的实际动作
     * （`HAPPY` → 哥特套的 `HAPPY_GOTHIC`）。不分套的包原样返回，
     * 所以星奈 / 像素笑脸的行为一字不变。
     *
     * @return true = 播了（或被同动作忽略）；false = 被当前动作挡住（不可打断 / 优先级不够）
     */
    fun play(name: String): Boolean {
        val m = manifest() ?: return false
        val real = outfitAction(name) ?: return false
        val a = m.action(real) ?: return false
        if (!canStart(real)) return false
        action = real
        // 一次性动作（dur > 0）到点自己回默认动作
        if (a.dur > 0) scheduleFallback(real, a.dur.toLong())
        notifyChanged()
        return true
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var fallbackToken = 0

    private fun scheduleFallback(name: String, delayMs: Long) {
        val token = ++fallbackToken
        handler.postDelayed({
            if (token == fallbackToken && action == name) {
                // 回「当前这套衣服」的待机（换装后不能回落到别套的默认动作）
                val d = defaultAction()
                if (d != null) {
                    action = d
                    notifyChanged()
                }
            }
        }, delayMs)
    }

    // ── 台词 ──

    /** 按台词表说一句（`文件/场景`）。返回挑中的句子（null = 表里没有）。 */
    fun say(file: String, key: String, keepMs: Long = 2200L): String? {
        val s = cfg?.speech ?: return null
        val sel = s.pick(file, key, persona) ?: return null
        line = sel
        lineUntil = SystemClock.uptimeMillis() + keepMs
        notifyChanged()
        return sel
    }

    /** 让 agent 直接说指定的话（不走台词表） */
    fun speak(text: String, keepMs: Long = 4000L) {
        line = text
        lineUntil = SystemClock.uptimeMillis() + keepMs
        notifyChanged()
    }

    /** 清掉过期气泡（渲染层每帧调用） */
    fun expireLine() {
        if (line != null && SystemClock.uptimeMillis() > lineUntil) {
            line = null
            notifyChanged()
        }
    }

    // ── 互动 ──
    /** 点一下：戳 = 无聊降、烦躁升，动作 HAPPY、台词 interaction/tap */
    fun tap() {
        boredom = clamp01(boredom - 0.018f)
        annoyance = clamp01(annoyance + 0.012f)
        mood = clamp01(mood + 0.005f)
        pokes++
        play("HAPPY")
        say("interaction", "tap")
    }
    /** 双击彩蛋（网页版 dblclick 同款）：更开心一点，台词表有 interaction/double 就说 */
    fun doubleTap() {
        mood = clamp01(mood + 0.02f)
        boredom = clamp01(boredom - 0.01f)
        pokes++
        play("HAPPY")
        if (say("interaction", "double") == null) say("interaction", "tap")
    }
    /** 状态卡文本（长按气泡用，网页版 hover tooltip 的等价物）：四维条 + 好感档 */
    fun statusLine(): String {
        fun bar(v: Float, n: Int = 6): String {
            val f = (v * n).toInt().coerceIn(0, n)
            return "█".repeat(f) + "░".repeat(n - f)
        }
        return "心情 " + bar(mood) + "\n" +
            "精力 " + bar(energy) + "\n" +
            "无聊 " + bar(boredom) + "\n" +
            "烦躁 " + bar(annoyance) + "\n" +
            "好感 " + affinityTier()
    }

    /**
     * 按空格键 = 陪它说话（站点版 `spaceTalk` 逐条照搬）。
     *
     * 台词优先次序：daily/lines → idle/idle → state/<当前状态>；
     * 1.2s 内连按不刷屏（站点版同一节流），说成了心情 +0.002。
     */
    private var spaceTalkAt = 0L
    fun spaceTalk() {
        if (cfg == null) return
        val now = SystemClock.uptimeMillis()
        if (now - spaceTalkAt < 1200L) return
        spaceTalkAt = now
        val said = say("daily", "lines", 4200L)
            ?: say("idle", "idle", 4200L)
            ?: say("state", visibleCondition(), 4200L)
        if (said != null) {
            mood = clamp01(mood + 0.002f)
            notifyChanged()
        }
    }
    /** 摸头：HAPPY 之外还走 PAT（不可打断） */
    fun patHead() {
        mood = clamp01(mood + 0.035f)
        annoyance = clamp01(annoyance - 0.025f)
        pats++
        play("PAT")
        say("interaction", "head", 3200L)
    }

    /** 投喂：饱食度由成长层管，这里只管心情与动作 */
    fun feed(now: Long = System.currentTimeMillis()): Boolean {
        val c = cfg ?: return false
        val ev = EnhanceGrowth.fillNow(now, c.growth)
        if (ev.isEmpty()) {
            say("state", if (EnhanceGrowth.snapshot(now, c.growth).blocked == "cool") "restless" else "annoyed", 3200L)
            return false
        }
        energy = clamp01(energy + 0.12f)
        mood = clamp01(mood + 0.06f)
        boredom = clamp01(boredom - 0.08f)
        feeds++
        play("HAPPY")
        say("interaction", "food")
        return true
    }

    /** 打字推进：调成长层，按事件说话/换动作 */
    fun onTyped(chars: Int) {
        val c = cfg ?: return
        if (chars <= 0) return
        val ev = EnhanceGrowth.addText(chars, System.currentTimeMillis(), c.growth)
        if (ev.isEmpty()) return
        for (e in ev) {
            when (e) {
                is EnhanceGrowth.Event.Fill -> {
                    say("daily", "lines", 3200L)
                    play("HAPPY")
                }
                is EnhanceGrowth.Event.Cool -> say("state", "restless", 3200L)
                EnhanceGrowth.Event.Done -> {
                    say("state", "cheerful", 3200L)
                    play("PAT")
                }
            }
        }
    }

    /** 时间流逝（按站点版 decay 同一套系数）。dtSec = 经过的秒数 */
    fun decay(dtSec: Float) {
        if (dtSec <= 0f) return
        val h = dtSec / 3600f
        energy = clamp01(energy - h * 0.025f)
        val def = defaultAction()
        boredom = clamp01(boredom + h * (if (action == def) 0.10f else 0.02f))
        annoyance = clamp01(annoyance - h * 0.035f)
        mood = clamp01(mood + (affinity() - 0.5f) * h * 0.01f)
    }

    // ── agent 专用操作 ──

    /** 直接设定心情（agent 工具用）。返回新值（0..1） */
    fun setMood(v: Float): Float {
        mood = clamp01(v)
        notifyChanged()
        return mood
    }

    /** 直接设定精力 / 无聊 / 烦躁（agent 工具用，参数名见 pet_mood） */
    fun setEnergy(v: Float): Float {
        energy = clamp01(v); notifyChanged(); return energy
    }

    fun setBoredom(v: Float): Float {
        boredom = clamp01(v); notifyChanged(); return boredom
    }

    fun setAnnoyance(v: Float): Float {
        annoyance = clamp01(v); notifyChanged(); return annoyance
    }

    /** 设定性格（必须在主题包声明的 personalities 里） */
    fun setPersona(p: String): Boolean {
        val c = cfg ?: return false
        if (c.personalities.isNotEmpty() && p !in c.personalities) return false
        persona = p
        notifyChanged()
        return true
    }

    /** 挪到相对锚点的某处（单位 dp）。agent 的「移动」走这条 */
    fun moveTo(dx: Float, dy: Float): Pair<Float, Float> {
        val ndx = dx.coerceIn(-MAX_OFFSET_DP, MAX_OFFSET_DP)
        val ndy = dy.coerceIn(-MAX_UP_DP, MAX_DOWN_DP)
        facingLeft = ndx < offsetXDp
        offsetXDp = ndx
        offsetYDp = ndy
        // 移动时播走路（若 manifest 有 WALK 这个动作）
        if (manifest()?.action("WALK") != null) play("WALK")
        notifyChanged()
        return offsetXDp to offsetYDp
    }

    /** 相对挪动 */
    fun moveBy(dx: Float, dy: Float): Pair<Float, Float> = moveTo(offsetXDp + dx, offsetYDp + dy)

    const val MAX_OFFSET_DP = 160f
    const val MAX_UP_DP = 240f
    const val MAX_DOWN_DP = 60f

    // ── 自主发言（不依赖 agent 调用） ──

    /**
     * 自主发言的节奏：桌宠自己在空闲时说一句话 / 随机换个小动作。
     *
     * 【为什么必须有一条不依赖 agent 的路径】用户要求「它也能自主发言」。
     * 如果只说「agent 调 pet_say 就能说」，那桌宠在不跟 AI 聊天时就是完全沉默的，
     * 那不是「自主」，是被遥控。所以这里给一条自走节奏：由 View 的帧循环驱动，
     * 每 [AUTO_SAY_MIN_MS]–[AUTO_SAY_MAX_MS] 之间随机到点，就在空闲态下说一句
     * 或做个小动作（与站点版 `tick()` 的 auto 轮播同构）。
     *
     * 【为什么只在空闲态说】正在播 HAPPY/PAT 之类一次性动作时再插一句会打断节奏；
     * 而且那种时候本来就该有台词（动作自带的），无需再叠。
     */
    const val AUTO_SAY_MIN_MS = 14000L
    const val AUTO_SAY_MAX_MS = 26000L

    private var nextAutoSayAt = 0L
    private var autoSayOn = false

    /** 开启/关闭自主发言（桌宠装上就开；detach 时关） */
    fun setAutoSay(on: Boolean) {
        autoSayOn = on
        nextAutoSayAt = if (on) SystemClock.uptimeMillis() + randomAutoDelay() else 0L
    }

    private fun randomAutoDelay(): Long =
        AUTO_SAY_MIN_MS + (kotlin.math.abs(Random.nextLong()) %
            (AUTO_SAY_MAX_MS - AUTO_SAY_MIN_MS + 1))

    /**
     * 帧循环里调用（每帧一次，内部只在到点时才做事）。
     *
     * 到点后：若当前是空闲态（action == 默认动作）就按台词表说一句
     * （idle/idle 或 daily/lines 交替），偶尔换个小动作；否则顺延一小段。
     */
    fun autoSayTick() {
        if (!autoSayOn) return
        val cfg = cfg ?: return
        val now = SystemClock.uptimeMillis()
        if (now < nextAutoSayAt) return
        nextAutoSayAt = now + randomAutoDelay()
        val def = defaultAction()
        if (action != def) return   // 正在播一次性动作，这轮跳过
        // 一半走 idle/idle，一半走 daily/lines（与站点版的「空闲说一句 / 日常一句」一致）
        val said = if (Random.nextBoolean()) say("idle", "idle", 2600L) else say("daily", "lines", 2600L)
        if (said == null) {
            // 没有台词表就什么也不说（不编造）
            return
        }
    }

    /** 彻底复位（换主题/重载/测试） */
    fun reset() {
        mood = 0.62f
        energy = 0.78f
        boredom = 0.28f
        annoyance = 0.04f
        pats = 0; pokes = 0; feeds = 0
        offsetXDp = 0f; offsetYDp = 0f
        facingLeft = false
        action = ""
        outfit = ""
        line = null
        lineUntil = 0L
        persona = "standard"
        fallbackToken++
        notifyChanged()
    }
}