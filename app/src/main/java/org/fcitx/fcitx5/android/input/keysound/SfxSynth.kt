/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keysound

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.data.theme.SfxSynthSpec
import timber.log.Timber
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 键盘音效合成引擎（包驱动，纯合成）。
 *
 * 【架构约定】App 只内置「发声机制 × 混音编排」的执行逻辑；
 * 具体配方（机制表 [SfxSynthSpec.sources]、材质/速度/轮廓/动作谱）
 * 全部由主题包携带（`enhance.sfx.synth`）。
 * 本文件里没有任何一种具体配方的数据，也不读任何 wav 采样。
 */
object SfxSynth {

    private const val SR = 44100
    private const val OUT = 48000
    private val TAU = (PI * 2).toFloat()

    /** 四动作渲染结果（PCM16 / 48kHz / mono） */
    class Rendered(val pcm: ShortArray)

    /** 一套主题的四动作 */
    class Set(val click: Rendered, val hold: Rendered, val delete: Rendered, val send: Rendered)

    /** 后台渲染整套四动作；任何一步失败都返回 null（调用方回退采样/默认通路） */
    suspend fun renderSet(
        spec: SfxSynthSpec,
    ): Set? = withContext(Dispatchers.Default) {
        runCatching {
            val out = listOf("click", "hold", "delete", "send").map { a ->
                Rendered(renderOne(spec, a) ?: throw IllegalStateException("render $a failed"))
            }
            Set(out[0], out[1], out[2], out[3])
        }.onFailure {
            Timber.w(it, "sfx-synth: renderSet failed")
        }.getOrNull()
    }

    // ---------- 母版（纯合成，不读任何采样） ----------

    /**
     * 该动作的「母版」：材质名本身若在机制表里，直接合成一段当母版；
     * 否则取该动作分谱里第一个能合成的源名。两者都没有 → null（只走分谱）。
     */
    private fun masterOf(spec: SfxSynthSpec, action: String): FloatArray? {
        val direct = spec.material
            .takeIf { it.isNotEmpty() && spec.sources.containsKey(it) }
        if (direct != null) return atom(spec, direct, 1f, MASTER_SEED)
        val name = tokenize(spec.actions[action].orEmpty())
            .firstOrNull { it.isNotEmpty() && it != "~" && it != "-" && it != "/" }
            ?.split("+")?.firstOrNull()
            ?.substringBefore(':')
            ?.takeIf { spec.sources.containsKey(it) }
        return name?.let { atom(spec, it, 1f, MASTER_SEED) }
    }

    private const val MASTER_SEED = 7

    /** 线性插值重采样：s = 源率/目标率（>1 缩短） */
    private fun resample(x: FloatArray, s: Float): FloatArray {
        if (abs(s - 1f) < 1e-4f) return x
        val n = ((x.size - 0.01f) / s).toInt().coerceAtLeast(1)
        val out = FloatArray(n)
        var src = 0f
        for (i in 0 until n) {
            val i0 = src.toInt()
            val frac = src - i0
            val a = x[i0.coerceIn(0, x.size - 1)]
            val b2 = x[(i0 + 1).coerceIn(0, x.size - 1)]
            out[i] = a + (b2 - a) * frac
            src += s
        }
        return out
    }

    // ---------- 发声机制（九类原子，逐式执行；参数随包） ----------

    private fun band(hz: Float) = 1f - exp(-TAU * min(16000f, max(30f, hz)) / SR)

    private val modals = mapOf(
        "ice" to floatArrayOf(1f, 1.86f, 2.84f), "ceramic" to floatArrayOf(1f, 1.59f, 2.18f),
        "cup" to floatArrayOf(1f, 1.51f, 2.62f), "crystal" to floatArrayOf(1f, 1.37f, 2.15f),
        "saucer" to floatArrayOf(1f, 1.79f, 2.76f), "clang" to floatArrayOf(1f, 1.32f, 2.8f),
        "star" to floatArrayOf(1f, 1.58f, 2.73f), "steel" to floatArrayOf(1f, 1.44f, 2.55f),
        "ring" to floatArrayOf(1f, 1.19f, 2.37f), "coin" to floatArrayOf(1f, 2.03f, 3.18f),
    )
    private val hardGrains = setOf("crack", "spark", "trap", "snip", "wax", "rattle")

    /** 单个源的原子波形（已归一化到 [-1,1]） */
    private fun atom(spec: SfxSynthSpec, name: String, ratio: Float, seed: Int): FloatArray {
        val src = spec.sources[name] ?: return FloatArray(8)
        val mode = src.mode
        val f = src.hz * ratio
        val b = src.b
        val n = max(8, (src.tail * SR).toInt())
        val data = FloatArray(n)
        var u = 0f; var v = 0f; var ph = 0f; var secondary = 0f
        val slow = band(f * 0.58f)
        val fast = band(f * 1.8f)
        val r = kotlin.random.Random(seed)

        var gPos = FloatArray(0); var gLen = FloatArray(0); var gAmp = FloatArray(0); var gMult = FloatArray(0)
        if (mode == "g") {
            val hard = name in hardGrains
            val jmax = max(2, b)
            gPos = FloatArray(jmax); gLen = FloatArray(jmax); gAmp = FloatArray(jmax); gMult = FloatArray(jmax)
            for (j in 0 until jmax) {
                gPos[j] = (j + (if (hard && j == 0) 0.08f else r.nextFloat() * 0.74f)) / jmax * 0.77f
                gLen[j] = (0.019f + r.nextFloat() * 0.064f) * (if (hard) 1f else 1.8f)
                gAmp[j] = 0.45f + r.nextFloat() * 0.55f
                gMult[j] = 0.66f + r.nextFloat() * 1.06f
            }
        }
        var delay = FloatArray(0); var idx = 0
        if (mode == "k") {
            val period = max(8, (SR / f).toInt())
            delay = FloatArray(period) { r.nextFloat() * 2f - 1f }
        }
        val m = modals[name] ?: floatArrayOf(1f, 1.73f, 2.41f)
        val m1 = m[0]; val m2 = m[1]; val m3 = m[2]

        for (i in 0 until n) {
            val t = i / SR.toFloat()
            val z = i.toFloat() / n
            val w = r.nextFloat() * 2f - 1f
            u += slow * (w - u); v += fast * (w - v)
            val bp = v - u; val hf = w - v
            val x: Float = when (mode) {
                "n" -> when (b) {
                    1 -> 2.8f * bp * sin((PI * z).toFloat()).pow(0.75f)
                    2 -> 2.25f * bp * (1f - exp(-z * 20f)) * (0.42f + 0.58f * min(1f, z * 2f)) *
                        exp(-z * 2.5f) + 0.3f * u * exp(-z * 3f)
                    else -> (3.1f * bp + 1.2f * u) * (0.72f + 0.28f * sin(t * 118f)) * exp(-z * 2.7f)
                }
                "m" -> (0.49f * sin(TAU * f * t) + 0.29f * sin(TAU * f * (1.71f + b * 0.34f) * t) *
                    exp(-z * 4f)) * exp(-z * (4f + b * 0.8f)) + (hf * 0.33f + bp * 0.42f) * exp(-z * 17f)
                "b" -> {
                    val slope = when (b) { -2 -> -0.70f; -1 -> -0.40f; 0 -> 0.09f; 1 -> 1.7f; else -> 0.4f }
                    ph += TAU * f * (1f + slope * z) / SR
                    (0.76f * sin(ph) + 0.16f * sin(2f * ph) * exp(-z * 4f)) *
                        (1f - exp(-z * (if (b < 0) 27f else 12f))) *
                        exp(-z * (if (b < 0) 5f else 2.9f)) + 0.52f * bp * exp(-z * 11f)
                }
                "g" -> {
                    var acc = 0f
                    for (gi in gPos.indices) {
                        val a = (z - gPos[gi]) / gLen[gi]
                        if (a > 0f && a < 5f) {
                            acc += gAmp[gi] * min(1f, a * 5f) * exp(-a) *
                                (0.49f * hf + 0.91f * bp +
                                    0.22f * sin(TAU * f * gMult[gi] * (t - gPos[gi] * src.tail)))
                        }
                    }
                    acc * exp(-z * 1.9f)
                }
                "i" -> (0.57f * sin(TAU * f * m1 * t) * exp(-z * 3.2f) +
                    0.29f * sin(TAU * f * m2 * t) * exp(-z * (5f + b)) +
                    0.15f * sin(TAU * f * m3 * t) * exp(-z * 10f) +
                    0.18f * hf * exp(-z * 35f))
                "j" -> {
                    var shape = sin((PI * min(1f, z * 1.08f)).toFloat()).pow(if (b == 1) 1.1f else 0.48f)
                    if (b < 0) shape = exp(-z * 4f) * (1f - exp(-z * 14f))
                    if (b == 2) shape = exp(-z * 3.8f) * (1f - exp(-z * 35f))
                    if (b == 3) shape *= 0.55f + 0.45f * sin(z * 25f).pow(2f)
                    shape * (2.65f * bp + 0.22f * hf + (if (f < 1000f) 1.1f * u else 0f))
                }
                "e" -> {
                    val bend = when (b) {
                        -2 -> 1.65f - 1.2f * z; 0 -> 1f; 1 -> 0.58f + 1.13f * z
                        2 -> 0.84f + 0.18f * (z * 4f).toInt(); 3 -> 1f + 0.19f * sin(z * 21f); else -> 1f
                    }
                    ph += TAU * f * bend / SR
                    val edge = 0.60f * sin(ph) + 0.18f * sin(3f * ph)
                    val gate = if (b == -2 || b == 0 || b == 1) 1f
                    else if ((z * (if (b == 2) 7 else 11)).toInt() % 2 == 0) 0.32f + 0.68f else 0f
                    gate * (edge + (if (name == "zap" || name == "arc") 0.56f else 0.10f) * hf) *
                        exp(-z * (if (b != 1) 4f else 2.1f))
                }
                "v" -> {
                    val bend = if (b != 0) 1f + 0.22f * sin(z * (4f + b)) else 1f
                    ph += TAU * f * bend / SR
                    (0.62f * sin(ph + 0.63f * sin(ph * (1.32f + b * 0.11f))) +
                        0.2f * sin(ph * 2.07f) + 0.11f * bp) *
                        (1f - exp(-z * 9f)) * exp(-z * 2.8f)
                }
                "a" -> {
                    ph += TAU * f * (1f - 0.29f * z + 0.10f * sin(z * 12f)) / SR
                    val tract = 0.65f + 0.11f * b
                    secondary += TAU * f * (2.7f + b * 0.49f + 0.8f * z) / SR
                    val glottal = 0.64f * sin(ph) + 0.28f * sin(2f * ph) + 0.13f * sin(3f * ph)
                    val puff = (1f - exp(-z * 17f)) * exp(-z * (if (b < 2) 2.1f else 3.8f))
                    puff * (glottal * tract + 0.36f * sin(secondary) * (0.5f + 0.5f * sin(ph)) +
                        (if (b == 2) 1.45f else 0.54f) * bp)
                }
                else -> { // "k"：Karplus-Strong
                    val y = delay[idx]
                    delay[idx] = (0.5f * y + 0.5f * delay[(idx + 1) % delay.size]) *
                        (if (b == 3) 0.954f else 0.988f)
                    idx = (idx + 1) % delay.size
                    0.78f * y * exp(-z * 2.5f) + 0.29f * hf * exp(-z * 55f)
                }
            }
            // 起音 1.1ms / 收尾 12ms 去咔哒
            data[i] = x * min(1f, min(i / (SR * 0.0011f), (n - 1 - i) / (SR * 0.012f)))
        }
        var peak = 1e-9f
        for (d in data) peak = max(peak, abs(d))
        for (i in data.indices) data[i] /= peak
        return data
    }

    // ---------- 单动作渲染 ----------

    private fun renderOne(
        spec: SfxSynthSpec,
        action: String,
    ): ShortArray? {
        val j = when (action) {
            "click" -> 0; "hold" -> 1; "delete" -> 2; "send" -> 3; else -> return null
        }
        val master = masterOf(spec, action) ?: return null
        val speed = spec.speed.coerceAtLeast(1) / 100f
        val aux = spec.aux
        val score = spec.actions[action].orEmpty().ifEmpty { return null }

        // 轮廓处理：母版变速后按命名轮廓改形（"原版"直接用母版）
        val x = if (spec.gesture.isEmpty() || spec.gesture == "原版") master
        else applyGesture(resample(master, speed), spec.gesture)
        val n = x.size
        val y = FloatArray(n + (OUT * 0.32f).toInt())
        val front = spec.gesture in frontGestures

        fun add(v: FloatArray, at0: Int, g: Float) {
            val at = at0.coerceIn(0, max(0, y.size - 2))
            val m = min(v.size, y.size - at)
            if (m < 2) return
            val fadeN = min(360, (m * 0.22f).toInt())
            for (i in 0 until m) {
                val fade = if (fadeN <= 0) 1f else min(1f, (m - 1 - i).toFloat() / fadeN)
                y[at + i] += v[i] * g * fade
            }
        }
        val delay = (OUT * (if (front && j != 3) 0.034f else 0.001f)).toInt()
        add(x, delay, if (aux.isNotEmpty()) 0.66f else 0.79f)
        if (aux.isNotEmpty()) {
            val u = aux[0]
            // 辅助材质：同样纯合成（机制表里有就合成；没有就用该动作分谱里的源）
            val keepAction = (j == 1 || j == 3) && u !in auxKeepActions
            val v0 = masterOf(spec.copy(material = u), if (keepAction) action else "click")
                ?: masterOf(spec, if (keepAction) action else "click")
                ?: return null
            val v = resample(v0, 1f / speed.pow(0.58f))
            var pos = if (front) 0 else (min(n * 0.28f, OUT * auxPos[j])).toInt()
            if (j == 3) pos = min(pos, 450)
            add(v.copyOf((n * 0.91f).toInt()), pos, if (front) 0.75f else 0.5f)
        }
        // 谱分音：`~`/`-`/`/` 步进，`+` 同拍叠加
        val tokens = tokenize(score)
        var at = 0
        var q = 0
        val stepSec = floatArrayOf(0.039f, 0.105f, 0.22f)
        val stepGain = floatArrayOf(1f, 1.34f, 0.86f, 0.51f)
        val rateJ = floatArrayOf(1f, 1.65f, 0.98f, 1.18f)
        for ((idx, tok) in tokens.withIndex()) {
            if (idx % 2 == 1) {
                at += (stepSec[stepIndex(tok)] * min(n, (OUT * 0.85f).toInt()) * stepGain[j]).toInt()
                continue
            }
            for ((l, src) in tok.split("+").withIndex()) {
                val name = src.substringBefore(':')
                val ratio = src.substringAfter(':', "1").toFloatOrNull() ?: 1f
                var v = atom(spec, name, ratio, seedOf(spec, j, q, l))
                v = resample(v, SR / OUT.toFloat() / rateJ[j])
                add(v, at, 0.62f * 0.67.pow(l).toFloat() * (if (j == 3) 0.8.pow(q / 2.0).toFloat() else 1f))
            }
            q++
        }
        // 回声/余韵类轮廓的附加拍
        if (spec.gesture in echoGestures && j <= 1) {
            add(resample(x.copyOf((n * 0.35f).toInt()), 1f / 1.22f), (n * 0.39f).toInt(), 0.38f)
        }
        // 裁到非零尾 + 700 样本淡出
        var last = y.size - 1
        while (last > 0 && abs(y[last]) <= 1e-5f) last--
        val len = last + 1
        val out = FloatArray(len)
        for (i in 0 until len) out[i] = y[i] * min(1f, (len - 1 - i) / 700f)
        // 归一化 + RMS 定量
        var peak = 1e-9f
        for (d in out) peak = max(peak, abs(d))
        var sum = 0.0
        for (d in out) { val s = d / peak; sum += s.toDouble() * s }
        val rms = sqrt(sum / len).toFloat()
        val cap = floatArrayOf(0.82f, 0.62f, 0.76f, 0.66f)[j]
        val rmsCap = floatArrayOf(0.119f, 0.094f, 0.104f, 0.098f)[j]
        val gain = min(cap, if (rms < 1e-6f) 0f else rmsCap / rms)
        val pcm = ShortArray(len)
        for (i in 0 until len) {
            pcm[i] = (out[i] / peak * gain * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
        return pcm
    }

    private fun seedOf(spec: SfxSynthSpec, j: Int, q: Int, l: Int): Int {
        var h = 17
        h = h * 31 + spec.material.hashCode()
        h = h * 31 + spec.gesture.hashCode()
        h = h * 31 + spec.speed
        return h * 111 + j * 13 + q * 7 + l
    }

    /** `~`/`-`/`/` 三种步进分隔 */
    private fun tokenize(score: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (c in score) {
            if (c == '~' || c == '-' || c == '/') {
                out.add(sb.toString()); sb.clear(); out.add(c.toString())
            } else sb.append(c)
        }
        out.add(sb.toString())
        return out
    }

    private fun stepIndex(s: String) = when (s) {
        "~" -> 1; "/" -> 2; else -> 0
    }

    private val auxKeepActions = setOf("pen", "wood", "page", "saucer")
    private val auxPos = floatArrayOf(0.055f, 0.28f, 0.042f, 0.018f)

    // ---------- 命名轮廓（配方里写名字，引擎认名字执行） ----------

    private val frontGestures = setOf("前置", "铃刃", "刻痕", "符纸")
    private val echoGestures = setOf("回声", "余韵", "回弹", "轻跳", "轻跳2", "双跳", "分叉", "三跳", "双星", "棱镜")

    /** 命名轮廓 → 波形改形 */
    private fun applyGesture(x: FloatArray, gesture: String): FloatArray {
        val n = x.size
        val out = FloatArray(n)
        when (gesture) {
            "闷扣", "压实", "折痕" -> {
                for (i in 0 until n) {
                    val t = i.toFloat() / n
                    out[i] = x[i] * ((0.82f - t) * 9f).coerceIn(0f, 1f) * exp(-1.6f * t)
                }
            }
            "包覆", "涌动", "深涌", "轻拂" -> {
                for (i in 0 until n) {
                    val t = i.toFloat() / n
                    out[i] = x[i] * (0.47f + 0.53f * min(1f, t * 5f))
                }
            }
            "胸震", "闷响", "沉击" -> lowpass(x, out, 1300f)
            "双跳", "分叉", "三跳", "轻跳", "双星", "棱镜" -> cosWindow(x, out, 3f)
            "回弹", "轻跳2" -> cosWindow(x, out, 2f)
            else -> System.arraycopy(x, 0, out, 0, n) // 未知轮廓名：原样
        }
        return out
    }

    private fun cosWindow(x: FloatArray, out: FloatArray, c: Float) {
        val n = x.size
        for (i in 0 until n) {
            val t = i.toFloat() / n
            out[i] = x[i] * (0.45f + 0.55f * cos((PI * t * c).toFloat()).pow(2f))
        }
    }

    /** 一阶低通（近似原版 1300Hz 拐点） */
    private fun lowpass(x: FloatArray, out: FloatArray, hz: Float) {
        val a = (1f / OUT) / (1f / (TAU * hz) + 1f / OUT)
        var acc = x[0]
        for (i in x.indices) {
            acc += a * (x[i] - acc)
            out[i] = acc
        }
    }
}