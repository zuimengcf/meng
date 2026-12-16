/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.dialog.keyboardPositionDialogBuilder
import org.fcitx.fcitx5.android.utils.appContext
import kotlin.coroutines.resume

/**
 * 插件联网权限的**申请**通道。
 *
 * 【为什么需要「申请」，而不只是「开关」】开关是一个被动的、需要用户主动去找到的
 * 界面。但联网这件事的实际触发点在别处——用户粘贴一条短链的那一刻，插件才第一次
 * 需要网络。这时候正确的交互不是「静默失败、什么都不发生」，也不是「自动放行」，
 * 而是**当场说明并当场询问**：这件事要不要允许、允许了什么、代价是什么。
 *
 * 只有开关没有申请，会得到一种很糟的体验：功能看起来坏了，用户不知道是没权限。
 * 只有申请没有开关，用户就失去了「事后收回」的能力。两者必须都在——本文件负责前者，
 * [NetForwarder.setPluginEnabled] 与插件详情页负责后者。
 *
 * 【为什么在协程里挂起等用户】申请发生在粘贴管线中间（展开短链是管线前的一步）。
 * 要么挂起等结果、用户点了「允许」后这一次粘贴就能用上展开后的文本；要么不挂起、
 * 把这次粘贴降级成原文、等下次再生效。后者用户会觉得「我明明点了允许怎么没用」，
 * 所以挂起。代价是用户不理会弹窗时这次粘贴会等着——因此设了超时，见 [TIMEOUT_MS]。
 */
object NetPermissionPrompt {

    /**
     * 等用户回答的最长时间。
     *
     * 【为什么要有超时】粘贴是在输入法进程里跑的协程，用户可能压根没看弹窗、
     * 直接把输入法收起来。没有超时的话这次粘贴永远不落屏，输入框一直空着——
     * 那比不展开短链严重得多。超时后按「未允许」处理，原文照常上屏。
     *
     * 【为什么只给 12 秒】这段等待发生在「粘贴已经按下、文字还没上屏」之间。
     * 超过十几秒，用户很可能已经手动输入了别的内容，此时再把他要粘的东西插进去
     * 就是灾难（[PasteGateway] 只校验焦点和 fieldId 没变，管不了「用户是否又敲了字」）。
     * 与其等一个越久越危险的答案，不如尽快按「不展开」继续，功能下次还能再问。
     */
    private const val TIMEOUT_MS = 12_000L

    private const val PREFS = "input_method_plugins"
    private const val KEY_DONT_ASK = "net_dont_ask_"

    /**
     * 本次进程内已经问过的插件。
     *
     * 【为什么要记】同一个插件在一次使用里可能连续触发多次（连粘几条短链）。
     * 每次都弹一遍就成了骚扰——用户第一次点了「不允许」已经是明确表态，
     * 后面再问只是在磨损他的耐心。进程重启后重置：万一他改主意了，
     * 下次开机还有机会被问一次。
     */
    private val askedThisRun = java.util.Collections.synchronizedSet(HashSet<String>())

    /** 用户勾过「不再询问」——永久不再自动弹，但仍可在插件详情页手动打开。 */
    private fun dontAskAgain(ctx: Context, pluginId: String): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DONT_ASK + pluginId, false)

    private fun setDontAskAgain(ctx: Context, pluginId: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DONT_ASK + pluginId, true).commit()
    }

    /** 用户后来手动允许了，就把「不再询问」清掉——否则他哪天关掉再想开，就再也等不到申请。 */
    fun clearDontAsk(ctx: Context, pluginId: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_DONT_ASK + pluginId).commit()
        askedThisRun.remove(pluginId)
    }

    /**
     * 请求联网许可。
     *
     * @param pluginId 要授权的插件
     * @param reason   这次为什么需要网络（一句话，说明到「发了什么请求、读到了什么」）。
     *                 必须具体到本次动作，不能写「插件需要联网」这种空话——用户无法据此决策。
     * @return true = 现在有权限了（本来就有 / 用户刚点了允许）；false = 没有，调用方应按无权限降级
     */
    suspend fun request(pluginId: String, reason: String): Boolean {
        val ctx = appContext
        // 已授权（全局 + 插件级都对）就不用问
        if (NetForwarder.authorizeHostRequest(ctx, pluginId)) return true
        // 用户说过别再问
        if (dontAskAgain(ctx, pluginId)) return false
        // 同一进程只自动问一次
        if (!askedThisRun.add(pluginId)) return false
        // 没有输入法实例时无处可弹（例如后台跑的面板预热），静默拒绝
        val svc = FcitxInputMethodService.instance ?: return false
        val name = PluginHost.snapshot()
            .firstOrNull { it.manifest.id == pluginId }?.manifest?.name ?: pluginId
        val globalOn = NetForwarder.globalEnabled(ctx)

        return withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { cont ->
                var answered = false
                fun finish(value: Boolean) {
                    if (answered) return
                    answered = true
                    if (cont.isActive) cont.resume(value)
                }
                val dialog = keyboardPositionDialogBuilder(svc)
                    .setTitle(svc.getString(R.string.net_prompt_title, name))
                    .setMessage(
                        buildString {
                            append(reason)
                            append("\n\n")
                            append(svc.getString(R.string.net_prompt_body))
                            if (!globalOn) {
                                append("\n\n")
                                append(svc.getString(R.string.net_prompt_global_off_note))
                            }
                        }
                    )
                    .setPositiveButton(R.string.net_prompt_allow) { _, _ ->
                        // 允许：插件级打开；总闸关着就一起打开（弹窗里已经说明了这一点）。
                        // 用户看到的是「允许这个插件联网」，若还要他再去别处开总闸，
                        // 就会变成「点了允许却什么都没发生」。
                        if (!globalOn) NetForwarder.setGlobalEnabled(ctx, true)
                        NetForwarder.setPluginEnabled(ctx, pluginId, true)
                        clearDontAsk(ctx, pluginId)
                        finish(true)
                    }
                    .setNeutralButton(R.string.net_prompt_never) { _, _ ->
                        setDontAskAgain(ctx, pluginId)
                        finish(false)
                    }
                    .setNegativeButton(R.string.net_prompt_deny) { _, _ ->
                        finish(false)
                    }
                    .setOnCancelListener { finish(false) }
                    .create()
                cont.invokeOnCancellation { runCatching { dialog.dismiss() } }
                svc.showDialog(dialog)
                // 超时兜底：用户不理会弹窗时不能让这次粘贴一直挂着。
                // 用 Handler 而不是 view.postDelayed——IME service 没有自己的 View 树，
                // 弹窗是挂在键盘 decorView 上的，而那只 View 可能已经随键盘收起销毁。
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (!answered) {
                        runCatching { dialog.dismiss() }
                        finish(false)
                    }
                }, TIMEOUT_MS)
            }
        }
    }
}
