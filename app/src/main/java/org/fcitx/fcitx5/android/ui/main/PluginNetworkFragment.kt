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
import org.fcitx.fcitx5.android.plugin.NetProxySettings
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginState
import org.fcitx.fcitx5.android.plugin.ProxyMode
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
    private lateinit var proxySwitch: TextView
    private lateinit var proxyHint: TextView
    private lateinit var proxyContainer: LinearLayout

    /** 整块代理区的容器：默认 GONE，连点标题栏 7 下才展开 */
    private lateinit var proxySection: LinearLayout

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
        // 这一行标题就是代理区的隐藏入口：连点 7 下揭开「HTTP 代理（测试性）」。
        //
        // 【为什么藏在这里，而不是输入法面板顶栏】代理是设置层面的东西，
        // 入口就该在本页；挂在键盘面板顶栏既不相关、又会占掉那一行唯一的控件位置。
        //
        // 【为什么是 7 下】3~4 下会在正常点击里误触；7 下是「刻意连点」与
        // 「手滑」的分界。超过 2.5 秒没点就重新数，避免残留在计数里。
        val globalTitle = sectionTitle(ctx, "全局开关", fg)
        run {
            var taps = 0
            var lastTap = 0L
            globalTitle.setOnClickListener {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastTap > 2500) taps = 0
                lastTap = now
                taps++
                if (taps < 7) return@setOnClickListener
                taps = 0
                val reveal = !NetProxySettings.uiRevealed(ctx)
                NetProxySettings.setUiRevealed(ctx, reveal)
                proxySection.visibility = if (reveal) View.VISIBLE else View.GONE
                if (reveal) refreshProxy()
                android.widget.Toast.makeText(
                    ctx, if (reveal) "已显示 HTTP 代理设置" else "已收起 HTTP 代理设置",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        body.addView(globalTitle)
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
                "下面每个插件还需单独允许，默认关闭——包括「宿主代它发请求」的情况" +
                "（例如短链展开要宿主发一次 HEAD）。", sub))
        // ===== 2. 各插件网络权限 =====
        body.addView(sectionTitle(ctx, "各插件网络权限", fg))
        pluginContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        body.addView(pluginContainer)

        // ===== 2.5 HTTP 代理（测试性，默认收起）=====
        //
        // 【为什么与「全局开关」分开】上面那个开关决定「能不能联网」，
        // 这里决定「联出去时经不经过代理」。两者正交：代理开着不等于允许联网，
        // 联网允许也不等于要走代理。混在一起会让人以为点开代理就放开了权限。
        //
        // 【为什么默认不显示】这是排查用的测试功能。摆在页面上会让普通用户
        // 以为它是必配项，随手填个地址，然后所有联网插件一起连不上，
        // 而插件侧只会报「网络失败」——根源在设置页，线索却在插件。
        // 揭开方式：连点本页标题栏区域 7 下（见 proxyRevealHotspot）。
        proxySection = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        proxySection.addView(sectionTitle(ctx, "HTTP 代理（测试性）", fg))
        proxySwitch = TextView(ctx).apply {
            textSize = 16f
            setTextColor(fg)
            setPadding(0, ctx.dp(12), 0, ctx.dp(4))
            setOnClickListener { showProxyEditor() }
        }
        proxySection.addView(proxySwitch)
        proxyHint = hint(ctx, "", sub)
        proxySection.addView(proxyHint)
        proxyContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        proxySection.addView(proxyContainer)
        proxySection.addView(hint(ctx, "代理只作用于插件发出的网络请求，按插件可单独设为跟随/强制走/强制直连。\n" +
                "不影响剪贴板同步。长按本区标题可收起。", sub))
        proxySection.visibility = if (NetProxySettings.uiRevealed(ctx)) View.VISIBLE else View.GONE
        body.addView(proxySection)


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

        // ===== 代理区刷新 =====
        // 收起状态下不必刷（控件都 GONE，白算一遍每插件三态）；
        // 但收起时也必须保持「累计的每插件行」与设置一致，展开后第一眼才是对的——
        // 因此展开时补一次，收起时跳过。
        if (proxySection.visibility == View.VISIBLE) refreshProxy()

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

    /**
     * 刷新代理区的总开关行与每插件行。
     *
     * 【为什么每插件行靠点击循环三态】三态（跟随/强制开/强制关）用点击切换
     * 比给每个插件塞一个下拉框更省地方——联网插件有十几个，全排成表单就没法看了。
     * 行尾文案直接写清「当前是哪一态」，用户不需要记住循环顺序。
     */
    private fun refreshProxy() {
        val ctx = requireContext()
        val appCtx = ctx.applicationContext
        val fg = themeColor(android.R.attr.textColorPrimary)
        val sub = themeColor(android.R.attr.textColorSecondary)

        val cfg = NetProxySettings.configOf(appCtx)
        val master = NetProxySettings.masterEnabled(appCtx)
        if (!cfg.usable) {
            proxySwitch.text = "未配置代理地址 · 点此设置"
            proxySwitch.setTextColor(sub)
        } else {
            proxySwitch.text = (if (master) "● 代理已开启  " else "○ 代理已关闭  ") + cfg
            proxySwitch.setTextColor(if (master) fg else sub)
        }
        proxyHint.text = if (!cfg.usable) {
            "插件请求当前全部直连。配置一个地址（如 127.0.0.1:7890）后才会生效。"
        } else if (master) {
            "插件请求默认走 $cfg（未单独设置的插件）。点下面某行可单独指定。"
        } else {
            "插件请求默认直连。把某个插件设为「强制走代理」时它仍会走 $cfg。"
        }

        // 每插件三态行：只列声明了 net 的插件（不联网的插件配代理没有意义）
        proxyContainer.removeAllViews()
        val netPlugins = PluginHost.snapshot().filter { it.manifest.netEnabled }
        if (netPlugins.isEmpty()) {
            proxyContainer.addView(hint(ctx, "暂无联网插件", sub))
            return
        }
        netPlugins.forEach { info ->
            val m = info.manifest
            val mode = NetProxySettings.modeOf(appCtx, m.id)
            val effOn = NetProxySettings.effectiveOn(appCtx, m.id)
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, ctx.dp(9), 0, ctx.dp(9))
                setOnClickListener {
                    // 顺序：跟随 → 强制开 → 强制关 → 跟随
                    val next = when (mode) {
                        ProxyMode.FOLLOW -> ProxyMode.ON
                        ProxyMode.ON -> ProxyMode.OFF
                        ProxyMode.OFF -> ProxyMode.FOLLOW
                    }
                    NetProxySettings.setModeOf(appCtx, m.id, next)
                    refreshProxy()
                }
            }
            // 左侧符号表示「该插件此刻实际是否走代理」，而不是它被设成了哪一态 ——
            // 用户关心的是结果，态只是手段；两者不一致时（如强制开但地址没配）能一眼看出。
            row.addView(TextView(ctx).apply {
                text = if (effOn) "↻" else "→"
                textSize = 15f
                setTextColor(if (effOn) fg else sub)
                setPadding(0, 0, ctx.dp(10), 0)
            })
            row.addView(TextView(ctx).apply {
                text = buildString {
                    append(m.name)
                    append("\n")
                    when (mode) {
                        ProxyMode.FOLLOW -> append("跟随总开关")
                        ProxyMode.ON -> append("强制走代理")
                        ProxyMode.OFF -> append("强制直连")
                    }
                    if (mode == ProxyMode.ON && !effOn) append("（地址未配置，实际直连）")
                }
                textSize = 14f
                setTextColor(if (effOn) fg else sub)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            proxyContainer.addView(row)
        }
    }

    /**
     * 地址编辑对话框：一个输入框填 host:port。
     *
     * 【为什么用一个框而不是分 host / port 两个】用户从抓包工具里复制出来的
     * 一般就是一整串 "127.0.0.1:7890"，一个框粘贴最省事；解析交给
     * NetProxySettings.parseAddress，它容忍 http:// 前缀与省略端口。
     *
     * 【为什么保存后自动开启总开关】填地址这个动作本身就表达了「我要用代理」的意图，
     * 再让他多点一次「开启」是多余的。想关可以点「关闭代理」。
     */
    private fun showProxyEditor() {
        val ctx = requireContext()
        val appCtx = ctx.applicationContext
        val cur = NetProxySettings.configOf(appCtx)
        val input = android.widget.EditText(ctx).apply {
            setText(if (cur.usable) cur.toString() else "")
            hint = "127.0.0.1:7890"
            setSingleLine(true)
            setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), ctx.dp(4))
        }
        android.app.AlertDialog.Builder(ctx)
            .setTitle("HTTP 代理地址")
            .setMessage("格式：host:port（省略端口默认 7890）。\n留空并确定 = 清除配置，插件请求全部直连。")
            .setView(input)
            .setNeutralButton("关闭代理") { _, _ ->
                NetProxySettings.setMasterEnabled(appCtx, false)
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("保存") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) {
                    NetProxySettings.setAddress(appCtx, "", 0)
                    NetProxySettings.setMasterEnabled(appCtx, false)
                } else {
                    val parsed = NetProxySettings.parseAddress(raw)
                    if (parsed == null) {
                        android.widget.Toast.makeText(
                            ctx, "地址格式不对，应为 host:port",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        NetProxySettings.setAddress(appCtx, parsed.host, parsed.port)
                        NetProxySettings.setMasterEnabled(appCtx, true)
                    }
                }
                refresh()
            }
            .show()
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