/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 *
 * HTTP 代理设置（测试性功能）。
 *
 * 【这个类是干什么的】给 NetForwarder 的插件网络请求指定一个 HTTP/HTTPS 代理
 * （如本地抓包工具 Charles / mitmproxy / Clash 的 7890 端口），用于排查插件
 * 联网问题、验证请求时机与内容，或在不支持直连的网络环境下走隧道。
 *
 * 【为什么不影响别的链路】宿主里还有两条自己的网络栈——剪贴板局域同步
 * （ClipboardSyncServer/Client，UDP 发现 + TCP 直连）与短链解析
 * （ShortLinkResolver）。这两条一旦也跟着代理走，用户配错一个地址就会
 * 「同步坏了」「短链不跳了」「插件也连不上」三件事一起发生，排查时根本
 * 分不清是谁坏了。所以代理只挂在 NetForwarder.attemptOnce 的出口上，
 * 那是插件请求的唯一落点。
 *
 * 【为什么按插件细分】代理是排障工具，不是全局偏好。真实场景里最常见的是
 * 「我只要抓 ai-assistant 的模型请求」，其余插件（贴纸包拉图、词典同步）
 * 走直连又快又省钱。全局一刀切会让每次抓包都把几百兆贴纸图也拖进代理。
 * 因此结构是：
 *   master（总开关）+ 地址 + 每插件开关（默认「跟随总开关」）
 * 三态设计：pluginMode = follow / on / off，只有 on/off 才覆盖总开关。
 */
package org.fcitx.fcitx5.android.plugin

import android.content.Context
import org.json.JSONObject

/**
 * 代理配置快照。不可变，供转发线程安全读取。
 */
data class ProxyConfig(
    /** 主机名或 IP，如 127.0.0.1 */
    val host: String,
    /** 端口，如 7890 */
    val port: Int,
) {
    /** 拼成 "host:port"，用于展示与日志 */
    override fun toString(): String = "$host:$port"

    /** 能否真正当代理用：host 非空、端口 1..65535 */
    val usable: Boolean
        get() = host.isNotBlank() && port in 1..65535
}

/**
 * 单插件对代理的三种态度。
 *
 * 【为什么要三态，而不是一个布尔】布尔无法表达「这个插件我没管过」。
 * 若默认 false，用户开了总开关后还得逐个把想抓的插件打开——而"想抓的"
 * 往往就是当下正在排查的那一个，其余保持直连才是默认期待。
 * follow 表示"听总开关的"，是绝大多数插件的状态。
 */
enum class ProxyMode {
    /** 跟随总开关（默认） */
    FOLLOW,
    /** 强制走代理（即使总开关关着） */
    ON,
    /** 强制直连（即使总开关开着） */
    OFF;

    val key: String
        get() = when (this) {
            FOLLOW -> "follow"
            ON -> "on"
            OFF -> "off"
        }

    companion object {
        fun of(key: String?): ProxyMode =
            entries.firstOrNull { it.key == key } ?: FOLLOW
    }
}

object NetProxySettings {

    /** 与 NetForwarder / PluginHost 同一个 SharedPreferences 文件 */
    private const val PREFS = "input_method_plugins"

    // 键名沿用宿主既有命名风格：全局能力用裸名，插件相关加 plugin_ 前缀
    private const val KEY_ENABLED = "net_proxy_enabled"
    private const val KEY_HOST = "net_proxy_host"
    private const val KEY_PORT = "net_proxy_port"

    /** 「插件联网」页面里代理区是否已展开（连点 7 次揭开，揭开后记住） */
    private const val KEY_UI_REVEALED = "net_proxy_ui_revealed"

    /** 默认地址：本地抓包工具最常见的 7890（Clash）/ 8888（Charles）。
     *  默认留空主机名——空 = 没配 = 不可用，避免「以为开了其实连了个不存在的代理」。 */
    private const val DEFAULT_HOST = ""
    private const val DEFAULT_PORT = 7890

    private fun pluginModeKey(pluginId: String) = "plugin_${pluginId}_proxy_mode"

    // ===== 读取 =====

    /**
     * 当前配置（不管开关状态）。地址可能不合法，用 [ProxyConfig.usable] 判断。
     */
    fun configOf(ctx: Context): ProxyConfig {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ProxyConfig(
            host = sp.getString(KEY_HOST, DEFAULT_HOST).orEmpty().trim(),
            port = sp.getInt(KEY_PORT, DEFAULT_PORT),
        )
    }

    /** 总开关是否开着（未校验地址合法性） */
    fun masterEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    /** 某插件对代理的态度（默认 follow） */
    fun modeOf(ctx: Context, pluginId: String): ProxyMode {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ProxyMode.of(sp.getString(pluginModeKey(pluginId), null))
    }

    /**
     * 【转发器唯一入口】该插件这次请求该不该走代理；要走就返回配置，否则 null。
     *
     * 判定顺序（短路）：
     *   1. 插件显式 OFF  → 直连（用户明确要求这个插件别走代理，优先级最高）
     *   2. 插件显式 ON   → 看地址是否合法，合法就走（不受总开关限制——
     *                      "只让这一个走"是完全合理的用法）
     *   3. FOLLOW        → 总开关 + 地址合法
     * 地址不合法一律直连：宁可没代理，也不要让所有插件请求当场失败。
     */
    fun proxyFor(ctx: Context, pluginId: String): ProxyConfig? {
        val cfg = configOf(ctx)
        if (!cfg.usable) return null
        return when (modeOf(ctx, pluginId)) {
            ProxyMode.OFF -> null
            ProxyMode.ON -> cfg
            ProxyMode.FOLLOW -> if (masterEnabled(ctx)) cfg else null
        }
    }

    /**
     * 真实生效状态（给 UI / 日志用）：这个插件此刻是否走代理。
     */
    fun effectiveOn(ctx: Context, pluginId: String): Boolean = proxyFor(ctx, pluginId) != null

    // ===== 统一连接工厂 =====
    //
    // 【为什么要有这个函数】宿主里「因插件而产生」的外网请求不止一处：
    // NetForwarder（sandbox net 指令）、PluginPanelRenderer（贴纸/缩略图）、
    // PluginOptionFetcher（设置项联网拉候选）、ShortLinkResolver（短链展开）、
    // PluginPanelWindow（图片格子）……每一处都自己 `URL(x).openConnection()`。
    // 如果代理只在 NetForwarder 里判一次，其余几处就永远直连——在「必须经代理
    // 才能出网」的环境里，表现是「AI 能聊，但贴纸空白、短链不展开」，
    // 而且这些静默失败不会报错，排查起来毫无线索。
    //
    // 所以把「要不要套代理」收敛到这一个函数，各处只调用它。
    // 新增联网出口时用这里开连接，代理自动生效，不需要再去各处补判定。

    /**
     * 按插件身份打开一个 HttpURLConnection，必要时套上代理。
     *
     * @param pluginId 发起这次请求的插件 id。传 null = 宿主自身功能（插件市场、
     *                 TTS、词库下载等），此时按**总开关**判定，不走每插件的三态。
     */
    fun open(ctx: Context, pluginId: String?, url: java.net.URL): java.net.HttpURLConnection {
        val cfg = if (pluginId != null) {
            // 插件请求：完整三态判定（强制直连 / 强制代理 / 跟随总开关）
            proxyFor(ctx, pluginId)
        } else {
            // 宿主自身功能：只听总开关，且地址必须合法
            val c = configOf(ctx)
            if (masterEnabled(ctx) && c.usable) c else null
        }
        return if (cfg != null) {
            val p = java.net.Proxy(
                java.net.Proxy.Type.HTTP,
                java.net.InetSocketAddress(cfg.host, cfg.port)
            )
            url.openConnection(p) as java.net.HttpURLConnection
        } else {
            url.openConnection() as java.net.HttpURLConnection
        }
    }

    /** 同上，接受字符串 URL（各调用点多数手上是 String） */
    fun open(ctx: Context, pluginId: String?, url: String): java.net.HttpURLConnection =
        open(ctx, pluginId, java.net.URL(url))

    // ===== 写入 =====

    fun setMasterEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    /** 设置地址；返回是否被接受（端口非法时拒收，避免存进去一个用不了的配置） */
    fun setAddress(ctx: Context, host: String, port: Int): Boolean {
        if (port !in 1..65535) return false
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HOST, host.trim())
            .putInt(KEY_PORT, port)
            .commit()
        return true
    }

    fun setModeOf(ctx: Context, pluginId: String, mode: ProxyMode) {
        val e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (mode == ProxyMode.FOLLOW) {
            // follow 是默认值，删键而不是存 "follow"——
            // 这样配置文件里只留「用户真正表过态」的插件，一眼能看出谁被单独设过。
            e.remove(pluginModeKey(pluginId))
        } else {
            e.putString(pluginModeKey(pluginId), mode.key)
        }
        e.commit()
    }

    /** 列出所有被单独设过代理态的插件（pluginId → mode）。UI 展示用。 */
    fun overridesOf(ctx: Context): Map<String, ProxyMode> {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val out = LinkedHashMap<String, ProxyMode>()
        for ((k, v) in sp.all) {
            if (!k.startsWith("plugin_") || !k.endsWith("_proxy_mode")) continue
            val id = k.removePrefix("plugin_").removeSuffix("_proxy_mode")
            if (id.isEmpty()) continue
            val m = ProxyMode.of(v as? String)
            if (m != ProxyMode.FOLLOW) out[id] = m
        }
        return out
    }

    /**
     * 解析用户输入的 "host:port" 或 "host"（无端口时用默认 7890）。
     * 返回 null = 格式不认。
     */
    fun parseAddress(raw: String): ProxyConfig? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        // 允许用户粘贴 "http://127.0.0.1:7890" ——把协议前缀剥掉
        val noScheme = s.removePrefix("http://").removePrefix("https://").trimEnd('/')
        val idx = noScheme.lastIndexOf(':')
        return if (idx > 0 && idx < noScheme.length - 1) {
            val port = noScheme.substring(idx + 1).toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            ProxyConfig(noScheme.substring(0, idx), port)
        } else {
            ProxyConfig(noScheme, DEFAULT_PORT)
        }
    }

    // ===== 隐藏入口的展开状态 =====

    /**
     * 代理区是否已经在「插件联网」页面里展开。
     *
     * 【为什么要藏】这是排查用的测试功能，不是常规设置。摆在页面上会有两个后果：
     *   - 普通用户看到「HTTP 代理」会以为是必须配的东西，随手填个地址，
     *     然后所有联网插件一起连不上，而报错信息只会说「网络失败」；
     *   - 页面本来就长（全局开关 + 每插件权限 + 请求日志），多一块测试区
     *     把真正的常用项挤得更远。
     *
     * 展开状态落盘：展开过一次就一直是展开的——愿意连点 7 下的人不需要每次重来。
     */
    fun uiRevealed(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_UI_REVEALED, false)

    fun setUiRevealed(ctx: Context, revealed: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_UI_REVEALED, revealed).apply()
    }

    /** 供 UI 展示的一句话概要 */
    fun summaryOf(ctx: Context, pluginId: String? = null): String {
        val cfg = configOf(ctx)
        if (!cfg.usable) return "未配置代理地址"
        val master = masterEnabled(ctx)
        return if (pluginId == null) {
            if (master) "总开关开 · $cfg" else "总开关关 · $cfg"
        } else {
            when (modeOf(ctx, pluginId)) {
                ProxyMode.OFF -> "本插件直连（已忽略总开关）"
                ProxyMode.ON -> "本插件走代理 · $cfg"
                ProxyMode.FOLLOW -> if (master) "跟随总开关：走代理 · $cfg" else "跟随总开关：直连"
            }
        }
    }

    /** 调试用：当前配置转 JSON */
    fun toJson(ctx: Context): JSONObject = JSONObject()
        .put("enabled", masterEnabled(ctx))
        .put("host", configOf(ctx).host)
        .put("port", configOf(ctx).port)
        .put("overrides", JSONObject(overridesOf(ctx).mapValues { it.value.key }))
}
