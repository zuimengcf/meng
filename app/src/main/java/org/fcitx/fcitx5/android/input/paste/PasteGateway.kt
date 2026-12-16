/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.paste

import android.view.inputmethod.EditorInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.plugin.PluginPipeline
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.EntryMeta
import org.fcitx.fcitx5.android.plugin.PasteContext
import org.fcitx.fcitx5.android.plugin.PasteSource
import org.fcitx.fcitx5.android.plugin.NetForwarder
import org.fcitx.fcitx5.android.plugin.NetPermissionPrompt
import org.fcitx.fcitx5.android.plugin.ShortLinkResolver
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.input.FcitxInputMethodService

/**
 * 粘贴网关：输入法进程内唯一门控 + 管线调度 + 目标校验 + 上屏。
 *
 * 门控顺序（写死）：管线无可用插件 → entry.sensitive → 密码框 → 超长(>64K)放行 →
 * Default 线程跑管线(≤150ms) → 主线程校验 ic/fieldId 未变 → commitPaste。
 * 任何失败路径都上屏原文。
 */
object PasteGateway {

    private const val MAX_TEXT = 64 * 1024
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun paste(source: PasteSource, text: String, entry: ClipboardEntry?) {
        val service = currentService() ?: return
        // 无可用插件：直接原文上屏（管线根本不启动，零开销）
        if (PluginHost.activePastePlugins().isEmpty()) {
            service.commitPaste(text)
            return
        }
        // 门控：sensitive 条目 / 密码框 / 超长文本 不进管线
        if (entry?.sensitive == true) {
            service.commitPaste(text)
            return
        }
        if (text.length > MAX_TEXT) {
            service.commitPaste(text)
            return
        }
        val ic = service.currentInputConnection ?: run { service.commitPaste(text); return }
        val fieldId = service.currentInputEditorInfo?.fieldId ?: -1
        val flags = service.capabilityFlags()
        if (flags.has(CapabilityFlag.Password)) {
            service.commitPaste(text)
            return
        }
        val targetPackage: String? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            service.currentInputEditorInfo?.packageName
        } else null
        val ctx = PasteContext(
            source = source,
            targetPackage = targetPackage,
            isUrlField = flags.has(CapabilityFlag.Url),
            isEmailField = flags.has(CapabilityFlag.Email),
            entryMeta = entry?.let { EntryMeta(id = it.id, pinned = it.pinned, groupId = it.groupId, type = it.type, timestamp = it.timestamp) },
        )
        scope.launch {
            val plugins = PluginHost.activePastePlugins() // 快照：运行中启停不影响当次
            // 【短链展开：必须在管线之前、且只在有声明者时才问】
            //
            // 位置为什么是「之前」：管线里的净化插件剥参数时会按 URL 结构工作，
            // 短链一旦先被展开成真实地址，剥追踪参数的判断才落在真正的目标域名上
            // （短链域名的 query 往往是空的，先净化等于什么都没做）。
            //
            // 为什么放在协程里而不是 paste() 同步段：这里要发一次 HTTP（最坏 1.4s
            // 总预算）。同步做会把输入法主线程挡住——那是最不可接受的一种卡顿。
            // 协程正是 Dispatchers.Default，天然可以阻塞等待。
            //
            // 为什么先查 owner 而不是无条件调用：绝大多数用户没装带此声明的插件，
            // 那次查找就是一次内存遍历，比每次都跑一遍正则便宜得多。
            val linkOwner = PluginHost.shortLinkOwner()
            // 展开后的文本就是管线的输入。没声明者 / 没 http / 没命中短链时
            // expanded 与 text 是同一个实例，后面照常跑原来的路径。
            var expanded = text
            if (linkOwner != null && text.contains("http")) {
                // 【先申请权限，而且只在真需要时申请】
                //
                // 判断顺序是刻意的：
                //   ① `hasShortLinks` 只看域名白名单，零成本、不发请求。
                //      普通链接（gitee.com/xxx）在这一步就被排除了——不为一件用不上的
                //      事去要联网权限，否则用户会把「弹窗」和「粘贴」条件反射地联系起来，
                //      以后见到就点掉。
                //   ② 确实命中短链、且当前没授权 → 当场问。此刻用户刚按下粘贴、
                //      正等着看结果，是唯一能让他理解「这条链接需要联网才能看清目标」
                //      的时机。装插件时问完全不是这个语境。
                //   ③ 用户允许 → 这一次就能用上展开结果，不必让他再粘一遍。
                //
                // 申请是挂起式的（等一次点击，最多 12 秒），必须在协程里做。
                // 本函数所在的 scope 正是 Dispatchers.Default，符合条件。
                val needNet = PluginHost.settingOf(linkOwner, ShortLinkResolver.SETTING_TOGGLE, "true") != "false" &&
                    ShortLinkResolver.hasShortLinks(text) &&
                    !NetForwarder.authorizeHostRequest(appContext, linkOwner)
                if (needNet) {
                    val hosts = ShortLinkResolver.shortLinkHosts(text)
                    NetPermissionPrompt.request(
                        linkOwner,
                        "这段文字里有 ${hosts.joinToString("、")} 的短链。展开成真实地址需要读一次跳转头" +
                            "——只读它跳到哪，不读网页内容。\n\n不展开也能正常粘贴，只是你看到的是" +
                            "省略形式，看不出它到底指向哪里。",
                    )
                }
                val t0 = System.nanoTime()
                var err: Throwable? = null
                expanded = try {
                    org.fcitx.fcitx5.android.plugin.ShortLinkResolver.expandIn(text, linkOwner)
                } catch (e: Throwable) {
                    err = e
                    text // 任何失败都退回原文：粘贴不能因为可选增强而失败
                } finally {
                    // 记在声明者名下：它虽然没跑脚本，但这次上屏的内容因它而变，
                    // 用户从它的统计里应当能看出「这个插件在起作用」。
                    // 注意失败不累加 consecutiveFailures（recordPanelCall 恒置 0），
                    // 所以一次网络抖动不会把插件熔断掉。
                    PluginPipeline.recordPanelCall(
                        linkOwner, (System.nanoTime() - t0) / 1_000_000, err,
                    )
                }
            }
            val outcome = PluginPipeline.process(plugins, ctx, expanded)
            val finalText = outcome.text
            // 单次生效消费：管线跑完，把所有标记「⚡单次」的设置项写回 false（下次粘贴自动关闭）
            // 宿主通用能力，不写死插件逻辑；标记由状态区快速切换菜单写入。
            plugins.map { it.manifest.id }
                .distinct()
                .forEach { pid -> PluginHost.consumeOnceModes(pid) }
            // 回主线程：校验目标未变再上屏
            mainHandler.post {
                val s = currentService()
                if (s == null || s.currentInputConnection !== ic ||
                    (s.currentInputEditorInfo?.fieldId ?: -1) != fieldId
                ) {
                    return@post // 输入框已切换：放弃（宁可不粘不错屏）
                }
                s.commitPaste(finalText)
            }
        }
    }

    // ---- service 获取桥 ----

    @Volatile private var serviceRef: FcitxInputMethodService? = null

    /** 由 FcitxInputMethodService onCreate/onStartInput 时登记 */
    fun attach(service: FcitxInputMethodService) {
        serviceRef = service
    }

    fun detach(service: FcitxInputMethodService) {
        if (serviceRef === service) serviceRef = null
    }

    private fun currentService(): FcitxInputMethodService? = serviceRef

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
}