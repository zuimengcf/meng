/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.pair

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * 成对规则的**取数 + 缓存**层。
 *
 * 【为什么按键时必须能同步拿到规则】
 * 按键路径不能挂起等协程——用户敲一下括号，键盘必须立刻给出结果。
 * 但取规则要跨 QuickJS 沙箱，是 suspend 调用。两者矛盾，解法是把读取挪到
 * 按键**之外**：插件加载完、设置变更、键盘弹起时预热（[preload]），
 * 按键时只读 [cached] 这个内存字段。
 *
 * 【缓存没预热时会怎样】
 * 返回空表，宿主一个字符都不改。也就是「第一次按键不补右，之后都正常」，
 * 比「第一击卡住几百毫秒」或「崩掉」都好得多。实际使用时键盘弹起就会预热，
 * 这个窗口基本不可见。
 *
 * 【为什么宿主只认一个插件 id】
 * 成对输入必须在每次按键上立刻给答案，不可能遍历所有插件挨个问。
 * 所以规则来源固定为 [PLUGIN_ID]，插件没装/关掉时本层直接给空表——
 * 空表意味着宿主一个字符都不改，对没装插件的用户零感知。
 */
object AutoPairConfig {
    /** 提供成对规则的插件 id */
    const val PLUGIN_ID = "auto-pair"
    /** 后台重取规则表用；preload 是 suspend，不能在按键/UI 线程直接调用 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** 缓存的有效规则；null 表示还没预热 */
    @Volatile
    private var cached: List<AutoPairEngine.Rule>? = null
    /** 正在预热中，避免连打多个键时重复发起 */
    @Volatile
    private var loading = false
    /** 失效缓存：下次 [preload] 重新向插件取表 */
    fun invalidate() {
        cached = null
        loading = false
    }
    /**
     * 失效并立即后台重取。
     *
     * 为什么不能只 invalidate：按键路径读 [cached] 是即时的，失效后若不马上重取，
     * 在下一次键盘弹起（onStartInputView 预热）之前缓存一直是空表——快捷面板
     * 浮在键盘上方，切开关后键盘不会重新弹起，用户下一次按键就是空表，表现为
     * 「开关开了/单次打了但一次都不生效」。
     */
    fun invalidateAndReload() {
        invalidate()
        scope.launch { reload() }
    }
    private suspend fun reload() {
        if (cached != null || loading) return
        loading = true
        try {
            val rules = try {
                if (!PluginHost.isEnabled(PLUGIN_ID)) {
                    emptyList()
                } else {
                    val json = PluginHost.pairRulesOf(PLUGIN_ID)
                    if (json == null) emptyList() else parse(json)
                }
            } catch (e: Throwable) {
                Timber.w(e, "auto-pair: rule load failed")
                emptyList()
            }
            cached = rules
        } finally {
            loading = false
        }
    }


    /**
     * 取当前生效规则。按键路径调用，**不阻塞、不挂起**。
     *
     * 返回空表 = 不介入（还没预热 / 插件没装 / 关掉 / 熔断 / 规则为空）。
     */
    fun rules(): List<AutoPairEngine.Rule> = cached ?: emptyList()

    /** 是否已有可用规则（预热是否完成且非空） */
    fun ready(): Boolean = !cached.isNullOrEmpty()

    /**
     * 预热：向插件要一次规则表并缓存。
     *
     * 调用点：键盘弹起、设置变更、插件加载完成。
     * 并发安全：已缓存或正在加载时直接返回。
     */
    suspend fun preload() {
        reload()
    }

    /**
     * 解析插件返回的规则 JSON 数组。
     *
     * 内部可见是为了单测：坏数据不能崩、未知字段要忽略、缺省字段要补。
     */
    internal fun parse(json: String): List<AutoPairEngine.Rule> {
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<AutoPairEngine.Rule>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rule = runCatching { toRule(o) }.getOrNull() ?: continue
            out += rule
        }
        return out
    }

    private fun toRule(o: JSONObject): AutoPairEngine.Rule? {
        val open = o.optString("open", "")
        if (open.isEmpty()) return null
        val close = o.optString("close", open)
        // 缺省 caret = open 长度；插件显式给负数当作缺省
        val caretRaw = if (o.has("caret")) o.optInt("caret", open.length) else open.length
        val noRepeat = ArrayList<String>()
        o.optJSONArray("noRepeatAfter")?.let { a ->
            for (i in 0 until a.length()) {
                val s = a.optString(i, "")
                if (s.isNotEmpty()) noRepeat += s
            }
        }
        return AutoPairEngine.Rule(
            open = open,
            close = close,
            caret = if (caretRaw < 0) open.length else caretRaw,
            wrap = o.optBoolean("wrap", true),
            skip = o.optBoolean("skip", true),
            noRepeatAfter = noRepeat,
        )
    }
}