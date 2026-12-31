/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.Calendar

/**
 * 互动桌宠的**成长**层：饱食度（satiety）与好感度（affinity）。
 *
 * 规则与站点版 `assets/live/px_growth.js` 逐字对应，一个字都不改：
 *  - 每天刷新：跨日把 satiety / fills / charsToday / coolUntil 归零，affinity 保留；
 *  - 一天能填满 fillsPerDay 次饱食度，charsPerFill 字 = 1 格；
 *  - 第一次填满后冷却 cooldownMs，冷却期间打字只记字数、不涨饱食度；
 *  - 好感度跟着字数走：每字 affinityPerChar，不因跨日回退。
 *
 * 【为什么数值全部来自主题包，不写死在代码里】
 * 增长曲线是主题作者的设计（每 1000 字一格、每天两格、冷却 2 小时…），
 * 宿主只提供机制。所以所有参数从 `px_growth.json` 读，缺字段才用这里的默认值。
 *
 * 【为什么要持久化】饱食度按「今天打了多少字」算，跨键盘弹出、跨进程重启都该接着走。
 * 存档在 SharedPreferences（键见 [PREFS]），与主题无关——换主题不清档。
 */
object EnhanceGrowth {

    private const val PREFS = "meng_enhance_growth"
    private const val K_DATE = "date"
    private const val K_SATIETY = "satiety"
    private const val K_FILLS = "fills"
    private const val K_COOL_UNTIL = "coolUntil"
    private const val K_AFFINITY = "affinity"
    private const val K_CHARS_TODAY = "charsToday"
    private const val K_TOTAL_CHARS = "totalChars"

    /** 成长配置（来自主题包的 `growth` 文件） */
    data class Config(
        val charsPerFill: Int = 1000,
        val fillsPerDay: Int = 2,
        val cooldownMs: Long = 2 * 3600 * 1000L,
        val affinityStart: Float = 0.42f,
        val affinityPerChar: Float = 0.00002f,
        val affinityMax: Float = 1f,
    )

    fun parseConfig(text: String?): Config {
        if (text.isNullOrBlank()) return Config()
        return runCatching {
            val d = JSONObject(text)
            val def = Config()
            Config(
                charsPerFill = d.optInt("charsPerFill", def.charsPerFill).coerceAtLeast(1),
                fillsPerDay = d.optInt("fillsPerDay", def.fillsPerDay).coerceAtLeast(0),
                cooldownMs = d.optDouble("cooldownMs", def.cooldownMs.toDouble()).toLong()
                    .coerceAtLeast(0L),
                affinityStart = d.optDouble("affinityStart", def.affinityStart.toDouble())
                    .toFloat().coerceIn(0f, 1f),
                affinityPerChar = d.optDouble("affinityPerChar", def.affinityPerChar.toDouble())
                    .toFloat().coerceAtLeast(0f),
                affinityMax = d.optDouble("affinityMax", def.affinityMax.toDouble())
                    .toFloat().coerceIn(0.01f, 1f),
            )
        }.getOrElse { Config() }
    }

    /** 生长过程中的事件：填满一格 / 进入冷却 / 今天两格都填完 */
    sealed class Event {
        data class Fill(val fills: Int) : Event()
        data class Cool(val until: Long) : Event()
        object Done : Event()
    }

    /** 给 UI 与工具看的一份快照 */
    data class Snapshot(
        val satiety: Float,
        val satietyPct: Int,
        val fills: Int,
        val fillsLeft: Int,
        val coolRemainMs: Long,
        /** "" = 能涨；"cool" = 冷却中；"done" = 今天已满 */
        val blocked: String,
        val affinity: Float,
        val affinityTier: String,
        val charsToday: Int,
        val totalChars: Int,
        val charsToFill: Int,
    ) {
        /** 中性文字描述（给 agent 看） */
        fun describe(): String {
            val tail = when (blocked) {
                "cool" -> "冷却中（还剩 ${coolRemainMs / 60000} 分钟），打字仍记字数但不再涨饱食度"
                "done" -> "今天 $fills 格已填满，明天 0 点刷新"
                else -> "还差 $charsToFill 字填满这一格"
            }
            return "饱食度 $satietyPct%（已填 $fills 格，$tail）；" +
                "好感度 ${"%.3f".format(affinity)}（$affinityTier）；今日 $charsToday 字，累计 $totalChars 字"
        }
    }

    private fun prefs(): SharedPreferences? =
        runCatching {
            org.fcitx.fcitx5.android.utils.appContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }.getOrNull()

    private fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)

    private fun dayStr(now: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = now }
        val m = c.get(Calendar.MONTH) + 1
        val d = c.get(Calendar.DAY_OF_MONTH)
        return "${c.get(Calendar.YEAR)}-${if (m < 10) "0$m" else "$m"}-${if (d < 10) "0$d" else "$d"}"
    }

    // ── 状态（内存镜像，落盘在 prefs） ──
    private var date: String = ""
    private var satiety: Float = 0f
    private var fills: Int = 0
    private var coolUntil: Long = 0L
    private var affinity: Float = -1f
    private var charsToday: Int = 0
    private var totalChars: Int = 0
    private var loaded = false

    private fun load(cfg: Config) {
        if (loaded) return
        loaded = true
        val p = prefs() ?: return
        satiety = clamp01(p.getFloat(K_SATIETY, 0f))
        fills = p.getInt(K_FILLS, 0)
        coolUntil = p.getLong(K_COOL_UNTIL, 0L)
        affinity = clamp01(p.getFloat(K_AFFINITY, cfg.affinityStart))
        charsToday = p.getInt(K_CHARS_TODAY, 0)
        totalChars = p.getInt(K_TOTAL_CHARS, 0)
        date = p.getString(K_DATE, "") ?: ""
    }

    private fun save() {
        val p = prefs() ?: return
        p.edit()
            .putString(K_DATE, date)
            .putFloat(K_SATIETY, satiety)
            .putInt(K_FILLS, fills)
            .putLong(K_COOL_UNTIL, coolUntil)
            .putFloat(K_AFFINITY, affinity)
            .putInt(K_CHARS_TODAY, charsToday)
            .putInt(K_TOTAL_CHARS, totalChars)
            .apply()
    }

    /** 跨日刷新：饱食度/今日字数/次数/冷却归零，好感度不动 */
    private fun roll(now: Long, cfg: Config): Boolean {
        load(cfg)
        val today = dayStr(now)
        if (date == today) return false
        date = today
        satiety = 0f
        fills = 0
        coolUntil = 0L
        charsToday = 0
        return true
    }

    private fun blockedNow(now: Long, cfg: Config): String {
        if (cfg.fillsPerDay > 0 && fills >= cfg.fillsPerDay) return "done"
        if (now < coolUntil) return "cool"
        return ""
    }

    private fun tierOf(a: Float): String =
        if (a >= 0.76f) "close" else if (a >= 0.56f) "familiar" else "new"

    /**
     * 打 n 个字。返回事件列表（与站点版同一语义）。
     *
     * 【为什么冷却中不涨饱食度】饱食度的设计是「喂饱」而不是「计字数」：
     * 一天两格 + 首格后冷却，是它「节奏」的来源。冷却里继续涨就变成了
     * 单纯的计数器，两格立刻被灌满。
     */
    fun addText(n: Int, now: Long, cfg: Config): List<Event> {
        val ev = ArrayList<Event>()
        if (n <= 0) return ev
        roll(now, cfg)
        charsToday += n
        totalChars += n
        if (blockedNow(now, cfg).isNotEmpty()) {
            save()
            return ev
        }
        satiety += n.toFloat() / cfg.charsPerFill
        affinity = clamp01(affinity + n * cfg.affinityPerChar)
        while (satiety >= 1f && fills < cfg.fillsPerDay) {
            satiety -= 1f
            fills++
            ev.add(Event.Fill(fills))
            if (fills < cfg.fillsPerDay) {
                coolUntil = now + cfg.cooldownMs
                ev.add(Event.Cool(coolUntil))
            } else {
                satiety = 0f
                ev.add(Event.Done)
            }
        }
        save()
        return ev
    }

    /** 直接填满一格（对应「投喂」；规则一样，照样吃冷却和次数） */
    fun fillNow(now: Long, cfg: Config): List<Event> {
        val ev = ArrayList<Event>()
        roll(now, cfg)
        if (blockedNow(now, cfg).isNotEmpty()) {
            save()
            return ev
        }
        satiety = 0f
        fills++
        affinity = clamp01(affinity + cfg.affinityPerChar * cfg.charsPerFill)
        ev.add(Event.Fill(fills))
        if (fills < cfg.fillsPerDay) {
            coolUntil = now + cfg.cooldownMs
            ev.add(Event.Cool(coolUntil))
        } else {
            ev.add(Event.Done)
        }
        save()
        return ev
    }

    fun snapshot(now: Long, cfg: Config): Snapshot {
        roll(now, cfg)
        val b = blockedNow(now, cfg)
        return Snapshot(
            satiety = satiety,
            satietyPct = Math.round(satiety * 100),
            fills = fills,
            fillsLeft = (cfg.fillsPerDay - fills).coerceAtLeast(0),
            coolRemainMs = if (coolUntil > now) coolUntil - now else 0L,
            blocked = b,
            affinity = affinity,
            affinityTier = tierOf(affinity),
            charsToday = charsToday,
            totalChars = totalChars,
            charsToFill = Math.round((1f - satiety) * cfg.charsPerFill).coerceAtLeast(0),
        )
    }

    /** agent 直接改好感度（工具用）。返回改后的值。 */
    fun setAffinity(v: Float): Float {
        load(Config())
        affinity = clamp01(v)
        save()
        return affinity
    }

    /** 测试/重置用：清掉存档 */
    fun reset() {
        loaded = false
        date = ""; satiety = 0f; fills = 0; coolUntil = 0L
        affinity = -1f; charsToday = 0; totalChars = 0
        prefs()?.edit()?.clear()?.apply()
    }
}