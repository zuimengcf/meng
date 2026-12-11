/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.plugin.NetForwarder
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginState
import splitties.dimensions.dp

/**
 * 「插件联网」页面：联网能力的总控与审计台。
 *
 * 三块内容（自上而下）：
 * 1. 全局开关：一键允许/禁止所有插件联网（关闭后转发器一律拒绝）；
 * 2. 各插件网络权限：逐个开关 + 累计请求/失败/流量；
 * 3. 请求日志：所有插件最近的请求记录（时间/方法/目标/状态/流量/耗时），
 *    只含元数据，不含请求体、响应体与密钥——隐私零泄露。
 *
 * 数据源：NetForwarder（内存环形日志 + 落盘 JSONL + SharedPreferences 累计统计）。
 * 日志与统计都持久化：进程重启/输入法重开后仍能查到历史请求。
 */
class PluginNetworkFragment : Fragment() {

    private lateinit var globalSwitch: TextView
    private lateinit var pluginContainer: LinearLayout
    private lateinit var logContainer: LinearLayout
    private lateinit var logTitle: TextView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val fg = themeColor(android.R.attr.textColorPrimary)
        val sub = themeColor(android.R.attr.textColorSecondary)

        val root = ScrollView(ctx)
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(24))
        }
        root.addView(body)

        // ===== 1. 全局开关 =====
        body.addView(sectionTitle(ctx, "全局开关", fg))
        globalSwitch = TextView(ctx).apply {
            textSize = 16f
            setTextColor(fg)
            setPadding(0, ctx.dp(12), 0, ctx.dp(12))
            setOnClickListener {
                val cur = NetForwarder.globalEnabled(ctx.applicationContext)
                NetForwarder.setGlobalEnabled(ctx.applicationContext, !cur)
                refresh()
            }
        }
        body.addView(globalSwitch)
        body.addView(hint(ctx, "关闭后所有联网插件的请求都会被宿主直接拒绝（插件侧会收到错误）。\n" +
                "每个插件还需在其详情页单独开启「允许联网」，默认关闭。", sub))

        // ===== 2. 各插件网络权限 =====
        body.addView(sectionTitle(ctx, "各插件网络权限", fg))
        pluginContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        body.addView(pluginContainer)

        // ===== 3. 请求日志 =====
        logTitle = sectionTitle(ctx, "请求日志", fg)
        // 日志落盘后需要手动清理入口：否则用户只能等它自然滚动淘汰
        logTitle.setOnClickListener {
            android.app.AlertDialog.Builder(ctx)
                .setTitle("清空请求日志？")
                .setMessage("只删除本机记录的请求元数据，不影响插件设置与各商统计。")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("清空") { _, _ ->
                    NetForwarder.clearLog()
                    refresh()
                }
                .show()
        }
        logTitle.setCompoundDrawablesWithIntrinsicBounds(0, 0, android.R.drawable.ic_menu_delete, 0)
        body.addView(logTitle)
        logContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        body.addView(logContainer)
        body.addView(hint(ctx, "只记录元数据（时间/方法/目标地址/状态码/流量/耗时），\n" +
                "不记录请求体、响应体与密钥。日志持久保存最近 1000 条，重启后仍可查看。", sub))

        refresh()
        return root
    }

    private fun refresh() {
        val ctx = requireContext()
        val appCtx = ctx.applicationContext
        val fg = themeColor(android.R.attr.textColorPrimary)
        val sub = themeColor(android.R.attr.textColorSecondary)

        // 全局开关状态
        val on = NetForwarder.globalEnabled(appCtx)
        globalSwitch.text = (if (on) "● 已允许插件联网" else "○ 已禁止所有插件联网")
        globalSwitch.setTextColor(if (on) fg else sub)

        // 插件列表（仅 netEnabled 的插件）
        pluginContainer.removeAllViews()
        val netPlugins = PluginHost.snapshot().filter { it.manifest.netEnabled }
        if (netPlugins.isEmpty()) {
            pluginContainer.addView(hint(ctx, "暂无联网插件（插件 manifest 声明 net 后在此出现）", sub))
        } else {
            netPlugins.forEach { info ->
                val m = info.manifest
                val allowed = NetForwarder.pluginEnabled(appCtx, m.id)
                val st = NetForwarder.statsOf(appCtx, m.id)
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, ctx.dp(10), 0, ctx.dp(10))
                    setOnClickListener {
                        NetForwarder.setPluginEnabled(appCtx, m.id, !allowed)
                        refresh()
                    }
                }
                val mark = TextView(ctx).apply {
                    text = if (allowed) "●" else "○"
                    textSize = 18f
                    setTextColor(if (allowed) fg else sub)
                    setPadding(0, 0, ctx.dp(12), 0)
                }
                val label = TextView(ctx).apply {
                    text = buildString {
                        append(m.name).append("  v").append(m.versionText.ifBlank { m.version.toString() })
                        append("\n请求 ").append(st.totalRequests)
                        append("  失败 ").append(st.totalFailures)
                        append("  流量 ").append(fmtBytes(st.totalBytesDown))
                        if (info.state != PluginState.Enabled) append("  [插件未启用]")
                    }
                    textSize = 15f
                    setTextColor(fg)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                row.addView(mark)
                row.addView(label)
                pluginContainer.addView(row)
            }
        }

        // 请求日志
        logContainer.removeAllViews()
        lifecycleScope.launch {
            val logs = withContext(Dispatchers.IO) { NetForwarder.logSnapshot(50) }
            if (logs.isEmpty()) {
                logContainer.addView(hint(ctx, "暂无请求记录", sub))
            } else {
                val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                val sb = StringBuilder()
                logs.forEach { e ->
                    sb.append(fmt.format(java.util.Date(e.time)))
                        .append("  ").append(e.pluginId).append('\n')
                    sb.append("  ").append(e.method).append(' ').append(e.target).append('\n')
                    sb.append("  ")
                    if (e.error != null) {
                        // 网络层失败时 status 是 0 或 -1，都不是真实状态码，不显示成「✓ 0」
                        if (e.status == 0 || e.status == -1) {
                            // error 里存的是 `code: 原始异常`，先按 code 取出人话，
                            // 再把原始异常附在后面（排查细节保留，但不再占第一眼）
                            val code = e.error.substringBefore(':').trim()
                            val raw = e.error.substringAfter(':', "").trim()
                            val why = NetForwarder.hintOf(code)
                            sb.append("✕ ").append(why)
                            if (raw.isNotEmpty()) sb.append("\n  ").append(raw.take(120))
                        } else {
                            sb.append("✕ ").append(e.error)
                        }
                    } else sb.append("✓ ").append(e.status)
                    sb.append("    ↓").append(fmtBytes(e.respBytes))
                        .append("    ").append(e.elapsedMs).append("ms")
                        .append("\n\n")
                }
                logContainer.addView(TextView(ctx).apply {
                    text = sb.toString().trimEnd()
                    textSize = 12.5f
                    setTextColor(sub)
                    typeface = android.graphics.Typeface.MONOSPACE
                })
            }
        }
    }

    private fun fmtBytes(b: Long): String = when {
        b <= 0 -> "0"
        b < 1024 -> "${b}B"
        b < 1024 * 1024 -> "%.1fKB".format(b / 1024.0)
        else -> "%.0fMB".format(b / 1024.0 / 1024.0)
    }

    private fun sectionTitle(ctx: android.content.Context, text: String, color: Int): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = 14f
            setTextColor(color)
            alpha = 0.7f
            setPadding(0, ctx.dp(20), 0, ctx.dp(4))
        }

    private fun hint(ctx: android.content.Context, text: String, color: Int): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = 12f
            setTextColor(color)
            alpha = 0.75f
            setPadding(0, ctx.dp(2), 0, ctx.dp(6))
        }

    private fun themeColor(attr: Int): Int {
        val a = requireContext().obtainStyledAttributes(intArrayOf(attr))
        val c = a.getColor(0, 0xFF333333.toInt())
        a.recycle()
        return c
    }
}