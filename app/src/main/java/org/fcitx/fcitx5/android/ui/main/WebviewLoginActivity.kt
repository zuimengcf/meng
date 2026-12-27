/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.fcitx.fcitx5.android.plugin.WebViewProxy

/**
 * 插件登录窗口（设置页 webviewLogin 动作）：独立 Activity 内嵌 WebView 打开登录页。
 *
 * 【为什么是独立 Activity 而不是 AlertDialog】原来用 AlertDialog 装 WebView，
 * 在 WebView 的输入框上点一下，系统直接打印
 *   Ignoring showSoftInput() as view=android.webkit.WebView{...} is not served
 * 并把键盘请求丢掉——Dialog 窗口没有可用的输入连线，网页里的账号密码框根本
 * 打不出字。本工程凡是要敲字的窗口（剪贴板搜索、主题试打、待办表单）都是
 * 独立 Activity + windowSoftInputMode=stateAlwaysVisible|adjustPan，这里沿用
 * 同一形态。
 *
 * 【Cookie 去向】与插件面板 webviewUrl 格子同一份存储：每次 onPageFinished 把
 * CookieManager 里该 host 的 Cookie 写进 files/plugins/<pluginId>/cookies.json，
 * 之后插件经 NetForwarder 的同 host 请求自动附带登录态。登录完成后点「完成」即可，
 * 无需任何回喂协议。
 */
class WebviewLoginActivity : Activity() {

    private var wv: WebView? = null
    private lateinit var pluginId: String
    private lateinit var url: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()
        url = intent.getStringExtra(EXTRA_URL).orEmpty()
            .ifEmpty { DEFAULT_URL }

        // 顶部条：标题 + 完成（用 View 搭，不引入额外布局资源）
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val title = TextView(this).apply {
            text = "登录（完成后点「完成」）"
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val done = Button(this).apply {
            text = "完成"
            setOnClickListener { finish() }
        }
        bar.addView(title)
        bar.addView(done)
        root.addView(bar)

        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, u: String) {
                    super.onPageFinished(view, u)
                    saveCookies(u)
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(web)
        wv = web
        setContentView(root)

        // 近全屏：登录页需要可视面积
        val dm = resources.displayMetrics
        window.attributes.gravity = Gravity.TOP
        window.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (dm.heightPixels * 0.92f).toInt()
        )

        // WebView 不认 java.net.Proxy：按插件代理设置套代理；
        // onReady 回调才 loadUrl——代理覆盖异步生效，先发请求等于直连。
        WebViewProxy.apply(this, pluginId) { web.loadUrl(url) }
    }

    /** 把该 host 的 Cookie 收进插件的 cookies.json（与面板 webviewUrl 格子同一份） */
    private fun saveCookies(u: String) {
        val ck = runCatching { CookieManager.getInstance().getCookie(u) }.getOrNull().orEmpty()
        if (ck.isEmpty()) return
        runCatching {
            val f = java.io.File(java.io.File(filesDir, "plugins/$pluginId"), "cookies.json")
            val map = runCatching {
                org.json.JSONObject(f.readText(Charsets.UTF_8))
            }.getOrDefault(org.json.JSONObject())
            java.net.URI(u).host?.let { map.put(it, ck) }
            f.parentFile?.mkdirs()
            f.writeText(map.toString(), Charsets.UTF_8)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        wv?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        wv = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PLUGIN_ID = "plugin_id"
        const val EXTRA_URL = "url"
        const val DEFAULT_URL = "https://www.pixiv.net/login.php"
    }
}
