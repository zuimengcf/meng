/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.fcitx.fcitx5.android.plugin.native.NativePlugin
import org.fcitx.fcitx5.android.plugin.native.NativePlugins
import org.fcitx.fcitx5.android.plugin.native.NativeProbeHook
import org.fcitx.fcitx5.android.plugin.native.NativeProgressHook
/**
 * AI 助手（原生插件，id = `ai-assistant`，v3.0）。
 *
 * ## 它从哪儿来
 *
 * 原来是一个纯脚本插件（plugin.js 4652 行 + manifest.json 634 行），靠宿主代发
 * 网络请求（每轮返回 `{type:"net",...}`），轮次硬上限 5。现在整个翻译成 Kotlin，
 * 跑在宿主进程里：
 *   - 自己发 HTTP（走 [org.fcitx.fcitx5.android.plugin.NetForwarder]，三层开关与配额原样继承）；
 *   - 自己管智能体循环（最多 [AiConst.AGENT_MAX_ROUNDS] 轮，模型自主调 web_search / read_page，轮次上限可在设置「⑨ 智能体」里调）；
 *   - 自己直接写历史记录（同一份 store.json）。
 *
 * ## 为什么沿用同一个 id
 *
 * 宿主设置项按 `plugin_<id>_<key>` 存。id 不变，用户升级前存的 48 项配置一个字都不迁移，
 * 打开面板就是原来的设置。磁盘上的旧外部插件目录（files/plugins/ai-assistant）会被
 * 宿主自动忽略——[NativePlugins] 在 ensureInitialized() 里先于 ExternalSource 注册，
 * reloadFrom 又按 `all.any { it.manifest.id == m.id }` 拒重复。
 *
 * ## 为什么实现 NativeProgressHook
 *
 * 智能体要跑十几二十秒，期间面板得挂带秒表的「在搜什么/在抓哪个站」文案
 * （脚本版是 onNetStart 通道）。[NativeProgressHook] 就是把这条通道给原生插件。
 */
class AiAssistantPlugin(override val manifest: PluginManifest) :
    NativePlugin, NativeProgressHook, NativeProbeHook {
    override fun panelModel(query: String?, ctxJson: String?, onProgress: ((String?) -> Unit)?): String? {
        // 面板路径的任何异常都不能把整个窗口弄崩：宿主拿到 null 会显示「面板渲染失败」，
        // 但至少窗口还在，用户可以关掉重开。这里把异常转成一条可读的错误屏。
        return runCatching { AiPanel.panelModel(query, ctxJson, onProgress) }
            .getOrElse { e ->
                AiUi.err("内部错误：${e.message ?: e.javaClass.simpleName}").toString()
            }
    }
    /**
     * 连通性测试（菜单里的 probe）：真实发一次最小请求。
     *
     * 返回人类可读文本，宿主原样展示（见 [NativeProbeHook] 的契约说明）。
     */
    override fun probe(): String? {
        return runCatching {
            val cfg = AiSettings.load().withActiveProfile()
            val url = cfg.aiEndpoint()
            if (url.isBlank()) {
                return@runCatching "❌ 接口地址为空。\n「自定义」「Ollama」需先在插件设置里填地址。"
            }
            val body = org.json.JSONObject()
                .put("model", cfg.model())
                .put("messages", org.json.JSONArray()
                    .put(org.json.JSONObject().put("role", "user").put("content", "ping")))
                .put("max_tokens", 1)
            val r = AiNet.request("probe", "POST", url, AiModel.authHeaders(cfg), body.toString())
            buildString {
                append("测试地址：").append(url).append('\n')
                append("模型：").append(cfg.model()).append('\n')
                when {
                    r.status == 200 -> {
                        val reply = AiModel.parseReply(r.body)
                        if (reply.error != null) append("⚠️ 接口通，但回包里带错：").append(reply.error)
                        else append("✅ 连通：HTTP 200，服务端正常应答")
                    }
                    r.status == 0 -> append("❌ 请求未发出/未完成\n").append(AiNet.describe(r))
                    else -> append("❌ HTTP ").append(r.status)
                        .append('\n').append("　服务端：").append(r.body.take(200))
                }
            }
        }.getOrNull()
    }
    companion object {
        /** manifest 原文（与外部 .meng 包里那份格式完全一致，type 写 "code"） */
        internal val MANIFEST_JSON: String = AiManifestJson
    }
}
/** 注册表条目：manifest 文本 + 实例化方式（见 [NativePlugins] 的三步接入模板） */
internal val AiAssistantDef: NativePlugins.Definition =
    NativePlugins.Definition(AiAssistantPlugin.MANIFEST_JSON) { m -> AiAssistantPlugin(m) }
