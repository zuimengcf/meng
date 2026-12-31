/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import org.json.JSONObject

/**
 * 增强主题的**帧动画**解析与播放（`anim` / `interact` 两件共用这一层）。
 *
 * 【为什么只有一份播放器】
 * 主题包里的帧表格式只有一种：`animations.<名>.frames = [[x,y,w,h,ms], …]` +
 * `actions.<动作> = {anim,dur,pri,inter}`。声效/互动/动画三件里只有后两件要帧，
 * 两件各写一份解析错一处就是「一边能播一边不能」。所以解析与推进都在这里，
 * 谁用谁取。
 *
 * 【为什么时间由调用方推进（tick(dtMs)）】
 * 宿主是输入法：键盘弹起/收起、切到后台时不可能一直有 vsync。动画要按
 * 「用户真的看见了多少毫秒」走，而不是按墙上时钟——调用方传 dt，切后台回来
 * 那一大跳就不会让动画瞬间播完。
 *
 * 字段全部带默认值：主题包缺字段 = 不提供该动画，不崩。
 */
object EnhanceFrames {

    /** 一帧：图集里的矩形 + 持续毫秒 */
    data class Frame(val x: Int, val y: Int, val w: Int, val h: Int, val ms: Float)

    data class Animation(val name: String, val loop: Boolean, val frames: List<Frame>) {
        val totalMs: Float get() = frames.sumOf { it.ms.toDouble() }.toFloat()
    }

    /** 动作表（`actions`）：动画名 + 播放时长 + 优先级 + 能否被打断 */
    data class Action(
        val name: String,
        val anim: String,
        val dur: Int,
        val pri: Int,
        val inter: Boolean,
        val desc: String,
    )

    data class Manifest(
        val name: String,
        val cellW: Int,
        val cellH: Int,
        val imagePath: String,
        val animations: Map<String, Animation>,
        val actions: Map<String, Action>,
    ) {
        /** 默认动作：`pri` 最低的那条（不写死叫 IDLE） */
        val defaultAction: String? by lazy {
            actions.values.minByOrNull { it.pri }?.name
        }
        fun action(name: String): Action? = actions[name]
        fun animation(name: String): Animation? = animations[name]
    }

    /** 解析 manifest。失败返回 null（= 本件不可用，别把整块键盘拖垮）。 */
    fun parseManifest(text: String): Manifest? = runCatching {
        val d = JSONObject(text)
        val anims = LinkedHashMap<String, Animation>()
        val aj = d.optJSONObject("animations")
        if (aj != null) {
            for (key in aj.keys()) {
                val o = aj.optJSONObject(key) ?: continue
                val fa = o.optJSONArray("frames") ?: continue
                val frames = ArrayList<Frame>(fa.length())
                for (i in 0 until fa.length()) {
                    val f = fa.optJSONArray(i) ?: continue
                    if (f.length() < 5) continue
                    frames.add(
                        Frame(
                            f.optDouble(0).toInt(),
                            f.optDouble(1).toInt(),
                            f.optDouble(2).toInt(),
                            f.optDouble(3).toInt(),
                            f.optDouble(4).toFloat(),
                        )
                    )
                }
                if (frames.isNotEmpty()) {
                    anims[key] = Animation(
                        name = key,
                        loop = o.optBoolean("loop", true),
                        frames = frames,
                    )
                }
            }
        }
        val acts = LinkedHashMap<String, Action>()
        val acj = d.optJSONObject("actions")
        if (acj != null) {
            for (key in acj.keys()) {
                val o = acj.optJSONObject(key) ?: continue
                val anim = o.optString("anim", "")
                if (anim.isEmpty()) continue
                acts[key] = Action(
                    name = key,
                    anim = anim,
                    dur = o.optInt("dur", 0),
                    pri = o.optInt("pri", 0),
                    // 缺字段 = 可打断（`inter:false` 才不可打断，与站点实现一致）
                    inter = o.optBoolean("inter", true),
                    desc = o.optString("desc", ""),
                )
            }
        }
        val cell = d.optJSONArray("cell")
        Manifest(
            name = d.optString("name", ""),
            cellW = cell?.optDouble(0)?.toInt() ?: 0,
            cellH = cell?.optDouble(1)?.toInt() ?: 0,
            imagePath = d.optString("imagePath", ""),
            animations = anims,
            actions = acts,
        )
    }.getOrNull()

    /**
     * 播放器：只管「当前播哪个动画、播到第几帧、经过了多少毫秒」。
     *
     * 绘制交给调用方（画布/View 的 draw 各不相同），这里不碰 Canvas——
     * 测试与绘制解耦是上一轮站点版 `frameplayer.js` 就定下的分工，照搬。
     */
    class Player(private val manifest: Manifest) {
        var animName: String = ""
            private set
        private var anim: Animation? = null
        private var index = 0
        private var spent = 0f

        /** 播完（非循环动画跑完了最后一帧） */
        var done: Boolean = true
            private set

        /**
         * 循环开关的**外部覆盖**（null = 听主题包自己的 `animations.<名>.loop`）。
         *
         * 【为什么留这一层覆盖】「循环不循环」现在是**用户设置**（主题设置页的
         * 「增强动画循环播放」，默认关）。主题包里写的 loop 是作者意图，不该由它
         * 决定端上的行为——端上要能一键关掉「一直在动」的东西。
         */
        var loopOverride: Boolean? = null

        /**
         * 首尾过渡时长（毫秒）。
         *
         * 【为什么必须有】循环回第 0 帧时**硬切**在像素风主题上非常显眼：
         * 末帧和首帧通常姿态差一截，直切等于「抖一下」。这里在末帧之上按 alpha
         * 淡入首帧，[loopBlend] 从 0 → 1 走完这一段时间，画的人拿它当混合系数。
         * 0 = 关掉过渡（硬切，旧行为）。
         */
        var loopFadeMs: Float = 0f

        /** 过渡进度：0 = 还全是末帧，1 = 完全是首帧（非过渡期恒为 1） */
        var loopBlend: Float = 1f
            private set
        private var fading = false
        private var fadeElapsed = 0f

        /** 过渡期里垫在下面的那一帧（末帧）；非过渡期返回 null */
        fun fadeOutFrame(): Frame? {
            if (!fading) return null
            val a = anim ?: return null
            return a.frames.lastOrNull()
        }

        /**
         * 一个动作最多循环几遍（0 = 不限制，听 [loopOverride]/主题包）。
         *
         * 【为什么要这一刀】桌宠的动作大多 loop=true，贴在键盘上一动就是几十分钟，
         * 同一段帧反复播眼晕也耗电。这里给个上限：播满 N 遍就停在末帧（done），
         * 换动作 / 再 play 时计数清零。
         */
        var maxLoops: Int = 0

        /** 已经播完的整遍数（play / 换动作时清零） */
        private var loopsDone = 0

        fun play(name: String, restart: Boolean = true) {
            val a = manifest.animation(name) ?: return
            if (!restart && a.name == animName) return
            anim = a
            animName = a.name
            index = 0
            spent = 0f
            done = false
            loopsDone = 0
            fading = false
            fadeElapsed = 0f
            loopBlend = 1f
        }

        /** 推进 dt 毫秒 */
        fun tick(dtMs: Float) {
            val a = anim ?: return
            if (done) return
            val looping = loopOverride ?: a.loop
            spent += dtMs
            // 过渡进度独立推进：它按「真实流逝的毫秒」走，而不是按帧时长走
            // （末帧可能只有 60ms，而过渡要 220ms — 按帧走就永远完不成）。
            if (fading) {
                fadeElapsed += dtMs
                loopBlend = if (loopFadeMs <= 0f) 1f else (fadeElapsed / loopFadeMs).coerceIn(0f, 1f)
                if (loopBlend >= 1f) fading = false
            }
            while (spent >= a.frames[index].ms) {
                spent -= a.frames[index].ms
                if (index < a.frames.size - 1) {
                    index++
                } else if (looping) {
                    // 循环次数上限（maxLoops>0 时）：播满 N 遍就停在末帧
                    if (maxLoops > 0 && ++loopsDone >= maxLoops) {
                        done = true
                        spent = 0f
                        break
                    }
                    index = 0
                    // 循环回第 0 帧：开过渡（loopFadeMs=0 则直接不淡）
                    if (loopFadeMs > 0f) {
                        fading = true
                        fadeElapsed = 0f
                        loopBlend = 0f
                    }
                } else {
                    done = true
                    spent = 0f
                    break
                }
            }
        }

        fun frame(): Frame? {
            val a = anim ?: return null
            return a.frames.getOrNull(index)
        }
    }
}
