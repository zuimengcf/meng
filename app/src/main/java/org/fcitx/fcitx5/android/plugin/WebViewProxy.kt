/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 *
 * WebView 的 HTTP 代理套用。
 *
 * 【为什么单独一个文件】NetForwarder 的 HttpURLConnection 已经通过
 * NetProxySettings.open() 走代理，但 WebView 是独立网络栈，不读 java.net.Proxy。
 * 插件面板的 webviewUrl 格子和设置页的登录窗口都内嵌 WebView——不套代理的话，
 * 用户配了代理后「插件请求能出去、WebView 打不开登录页」，现象极难理解。
 *
 * 用 androidx.webkit 的 ProxyController（全进程生效）按插件的代理三态设置覆盖。
 * 【为什么是全局覆盖】ProxyController 的设计就是进程级的，没有 per-WebView 的
 * 代理 API。好在宿主同一时刻只在前台显示一个面板/对话框，覆盖前重新按当前
 * 插件算一次即可；无代理时显式 clear，不残留上一个插件的配置。
 */
package org.fcitx.fcitx5.android.plugin

import android.content.Context
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.util.concurrent.Executors

object WebViewProxy {

    private const val TAG = "MengWebViewProxy"
    private val executor = Executors.newSingleThreadExecutor()

    /**
     * 在 loadUrl 之前调用：按 [pluginId] 的代理设置给 WebView 套（或清除）代理。
     *
     * 设备不支持 PROXY_OVERRIDE 时静默跳过——老 WebView 内核没有这个能力，
     * 不能因此让登录页打不开（直连是它本来的行为）。
     */
    fun apply(ctx: Context, pluginId: String?, onReady: (() -> Unit)? = null) {
        // onReady 从 executor 线程回调；loadUrl 等 WebView 调用必须在主线程
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val ready: () -> Unit = { onReady?.let { main.post(it) } }
        runCatching {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                Log.i(TAG, "PROXY_OVERRIDE unsupported, skip")
                ready()
                return
            }
            val cfg = if (pluginId != null) {
                NetProxySettings.proxyFor(ctx, pluginId)
            } else {
                val c = NetProxySettings.configOf(ctx)
                if (NetProxySettings.masterEnabled(ctx) && c.usable) c else null
            }
            val pc = ProxyController.getInstance()
            if (cfg != null) {
                // 不加 addDirect("localhost")：它拼成 direct://localhost 交给 Chromium
                // 会被判「Unsupported URL scheme: localhost」，整个 override 被拒
                // （表现为全部请求直连/超时）。Chromium 本来就隐式绕过 loopback。
                val rules = ProxyConfig.Builder()
                    .addProxyRule("${cfg.host}:${cfg.port}")
                    .build()
                pc.setProxyOverride(rules, executor) {
                    Log.i(TAG, "proxy override set: $cfg plugin=$pluginId")
                    ready()
                }
            } else {
                pc.clearProxyOverride(executor) {
                    Log.i(TAG, "proxy override cleared")
                    ready()
                }
            }
        }.onFailure {
            Log.w(TAG, "apply failed", it)
            ready()
        }
    }
}
