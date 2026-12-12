/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.status

import android.content.Context
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.Action
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.fcitx.fcitx5.android.plugin.PluginState
import org.fcitx.fcitx5.android.ui.main.iconRes
import org.fcitx.fcitx5.android.utils.appContext

/**
 * 「更多」面板手动排序：共享顺序存储 + 默认条目构建。
 *
 * 输入法侧（StatusAreaWindow）与主应用排序页（StatusAreaOrderFragment）
 * 读写同一份顺序（SharedPreferences），排序结果影响整个「更多」面板：
 * 静态功能条目 + 插件条目 + fcitx 引擎条目统一按保存顺序排列。
 * 排序键用条目 label；未记录顺序的新条目按默认顺序追加在已排序条目之后。
 */
object StatusAreaOrder {
    private const val PREFS = "status_area_order"
    private const val KEY = "order"
    private const val SEP = "\u0001"

    fun savedOrder(ctx: Context): List<String> =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)?.split(SEP)?.filter { it.isNotEmpty() } ?: emptyList()

    fun save(ctx: Context, labels: List<String>) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, labels.joinToString(SEP)).apply()
    }

    fun reset(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }

    /** 按保存的顺序排序条目；未记录的**新**条目排在最前面。
     *  为什么：新装插件是用户当下的注意力焦点，追加到末尾会被「更多」面板
     *  的四列网格挤到看不见的第二屏。插队最前既显眼，也不打乱既有排序。
     *
     *  【排序键必须稳定】用 [StatusAreaEntry.orderKey] 而不是 label：
     *  引擎开关的 label 是「表情开 → 表情关」这种随状态翻转的文本，
     *  拿它当键 → 点一次开关键就变了 → 查不到旧位置 → 被当成新条目插到最前。
     *  用户看到的就是「点一下按钮，它自己跑到第一个」。
     */
    fun applyOrder(ctx: Context, entries: Array<StatusAreaEntry>): Array<StatusAreaEntry> {
        val order = savedOrder(ctx)
        if (order.isEmpty()) return entries
        val rank = order.withIndex().associate { it.value to it.index }
        // 兼容旧存档：老版本存的是 label（含 R.string 文案与翻转中的短文本）。
        // 按键查不到时，再用 label 兜一次——用户已有的顺序不至于一夜清空。
        return entries
            .mapIndexed { i, e ->
                val r = rank[e.orderKey] ?: rank[e.label]
                e to (r ?: (-1 - i)) // 未记录：负数 = 排最前，i 维持相对顺序
            }
            .sortedBy { it.second }
            .map { it.first }
            .toTypedArray()
    }

    /** 「更多」面板的宿主静态条目（默认顺序） */
    fun defaultEntries(ctx: Context): Array<StatusAreaEntry> = arrayOf(
        StatusAreaEntry.Android(
            ctx.getString(R.string.keyboard_layout_position),
            R.drawable.ic_baseline_drag_handle_24,
            StatusAreaEntry.Android.Type.KeyboardPosition
        ),
        StatusAreaEntry.Android(
            ctx.getString(R.string.theme),
            R.drawable.ic_baseline_palette_24,
            StatusAreaEntry.Android.Type.ThemeList
        ),
        StatusAreaEntry.Android(
            ctx.getString(R.string.input_method_options),
            R.drawable.ic_baseline_language_24,
            StatusAreaEntry.Android.Type.InputMethod
        ),
        StatusAreaEntry.Android(
            ctx.getString(R.string.reload_config),
            R.drawable.ic_baseline_sync_24,
            StatusAreaEntry.Android.Type.ReloadConfig
        ),
        StatusAreaEntry.Android(
            ctx.getString(R.string.virtual_keyboard),
            R.drawable.ic_baseline_keyboard_24,
            StatusAreaEntry.Android.Type.Keyboard
        ),
        StatusAreaEntry.Android(
            ctx.getString(R.string.message_phrase_cipher),
            R.drawable.ic_baseline_code_24,
            StatusAreaEntry.Android.Type.MessagePhraseCipher
        ),
        // 【常亮】转语音是内置能力，不是可开关的插件：它永远可用，所以恒 active。
        //
        // 这一格以前不传 active（默认 false），于是图标一直是 keyTextColor 那个
        // 暗色，和旁边「未启用的插件」看起来一模一样。用户会以为它没生效、
        // 或者以为点了才会亮。但它是常驻功能，没有「关」这个状态。
        // 插件格子的 active 反映「是否启用」，内置功能格子的 active 应当反映
        // 「是否可用」——内置功能恒可用，那就恒亮。
        StatusAreaEntry.Android(
            ctx.getString(R.string.tts_audio_send),
            R.drawable.ic_baseline_keyboard_voice_24,
            StatusAreaEntry.Android.Type.TtsAudio,
            active = true
        )
    )

    /** 已安装插件条目（active 反映启用状态），顺序=注册序 */
    fun pluginEntries(): Array<StatusAreaEntry> =
        PluginHost.snapshot().map { info ->
            StatusAreaEntry.forPlugin(
                appContext,
                info.manifest.id,
                info.manifest.name,
                info.manifest.icon,
                info.state == PluginState.Enabled
            )
        }.toTypedArray()

    /** fcitx 引擎状态条目的原始 actions（主应用侧读取；无连接/异常时为空，不影响排序其余条目） */
    fun fcitxActions(): Array<Action> {
        val conn = FcitxDaemon.getFirstConnectionOrNull() ?: return emptyArray()
        return runCatching {
            conn.runImmediately { statusArea() }
        }.getOrDefault(emptyArray())
    }

    /** 兼容旧调用：引擎条目（已排序页由 combinedEntries 统一组装） */
    fun fcitxEntries(): Array<StatusAreaEntry> =
        fcitxActions().map { StatusAreaEntry.fromAction(it) }.toTypedArray()

    // ===== 「更多」面板条目组装（输入法侧与排序页共用同一规则）=====
    /**
     * 插件优先：插件是用户主动安装的功能扩展，入口应该最显眼；
     * 宿主静态功能次之；fcitx 引擎状态最后（用得最少）。
     * 两处消费方（StatusAreaWindow.onStatusAreaUpdate / 排序页 allEntries）
     * 必须用同一个函数组装——分头拼会导致默认顺序不一致，排序键对不上。
     */
    fun combinedEntries(ctx: Context, fcitxActions: Array<org.fcitx.fcitx5.android.core.Action> = emptyArray()): Array<StatusAreaEntry> {
        // 先把被插件接管的引擎条目剔掉，再转成条目：滤在源头，
        // 排序页与输入法面板拿到的是同一份数据集，不会一边有、一边没有。
        val hidden = hiddenPatterns()
        val engine = fcitxActions
            .filter { !isHiddenAction(it.name, hidden) }
            .map { StatusAreaEntry.fromAction(it) }
            .toTypedArray()
        return pluginEntries() + defaultEntries(ctx) + engine
    }

    // ===== 插件接管的引擎条目：「更多」面板里隐去 =====

    /** 所有**启用中**插件声明接管的条目名（展平去重）。
     *
     *  只在 Enabled 时生效是有意的：插件被停用、不兼容或被熔断时，
     *  它面板里的「方案开关」页也就点不进去了；此时若仍隐藏引擎条目，
     *  用户会发现开关两处都找不到——那是比重复更糟的状态。
     */
    private fun hiddenPatterns(): List<String> = PluginHost.snapshot()
        .filter { it.state == PluginState.Enabled }
        .flatMap { it.manifest.statusAreaHide }
        .distinct()

    /**
     * 这个 action 是否已被某插件接管。规则见 [PluginManifest.statusAreaHide]：
     * 含 `*` 走通配；不含 `*` 走全等或 `-<pattern>` 后缀（可只写 option 名）。
     *
     * 【为什么允许写后缀】注册名是 `fcitx-rime-<schema>-<option>`，
     * 同一批开关换方案（wanxiang / wanxiang_xxx）前缀就变了。插件若写全名，
     * 换方案那天开关就会重新冒出来——写 option 名才跟着走。
     */
    private fun isHiddenAction(name: String, patterns: List<String>): Boolean {
        // 匿名注册的 action 名字为空（orderKey 用 $id 兜底）。空名不参与隐藏：
        // 通配 "*" 会把它一并吞掉，那是误伤。
        if (name.isEmpty() || patterns.isEmpty()) return false
        val n = name.lowercase()
        return patterns.any { raw ->
            val pat = raw.lowercase()
            when {
                pat.contains('*') -> glob(pat, n)
                n == pat -> true
                n.endsWith("-" + pat) -> true
                else -> false
            }
        }
    }

    /** 极简通配：只认 `*`（匹配任意长度），其余字面量。 */
    private fun glob(pattern: String, text: String): Boolean = Regex(
        "^" + pattern.split('*').joinToString(".*") { Regex.escape(it) } + "$"
    ).matches(text)

    /** 排序页展示的全量条目——与输入法侧 onStatusAreaUpdate 保持同一份排序状态：
     * 打开时必须先 applyOrder 读出已保存的顺序，否则排序页每次都显示默认顺序，
     * 用户会以为上次拖动没保存上，再次拖动时基线又是错的，越拖越乱。
     */
    fun allEntries(ctx: Context): Array<StatusAreaEntry> =
        applyOrder(ctx, combinedEntries(ctx, fcitxActions()))
}
