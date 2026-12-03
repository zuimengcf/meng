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
import org.fcitx.fcitx5.android.plugin.PluginState
import org.fcitx.fcitx5.android.ui.main.iconRes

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
     *  的四列网格挤到看不见的第二屏。插队最前既显眼，也不打乱既有排序。 */
    fun applyOrder(ctx: Context, entries: Array<StatusAreaEntry>): Array<StatusAreaEntry> {
        val order = savedOrder(ctx)
        if (order.isEmpty()) return entries
        val rank = order.withIndex().associate { it.value to it.index }
        return entries
            .mapIndexed { i, e -> e to (rank[e.label] ?: (-1 - i)) } // 未记录：负数 = 排最前，i 维持相对顺序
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
        StatusAreaEntry.Android(
            ctx.getString(R.string.tts_audio_send),
            R.drawable.ic_baseline_keyboard_voice_24,
            StatusAreaEntry.Android.Type.TtsAudio
        )
    )

    /** 已安装插件条目（active 反映启用状态），顺序=注册序 */
    fun pluginEntries(): Array<StatusAreaEntry> =
        PluginHost.snapshot().map { info ->
            StatusAreaEntry.Android(
                info.manifest.name,
                info.manifest.iconRes(),
                StatusAreaEntry.Android.Type.Plugin,
                info.state == PluginState.Enabled,
                pluginId = info.manifest.id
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
        val engine = fcitxActions.map { StatusAreaEntry.fromAction(it) }.toTypedArray()
        return pluginEntries() + defaultEntries(ctx) + engine
    }

    /** 排序页展示的全量条目——与输入法侧 onStatusAreaUpdate 保持同一份排序状态：
     * 打开时必须先 applyOrder 读出已保存的顺序，否则排序页每次都显示默认顺序，
     * 用户会以为上次拖动没保存上，再次拖动时基线又是错的，越拖越乱。
     */
    fun allEntries(ctx: Context): Array<StatusAreaEntry> =
        applyOrder(ctx, combinedEntries(ctx, fcitxActions()))
}
