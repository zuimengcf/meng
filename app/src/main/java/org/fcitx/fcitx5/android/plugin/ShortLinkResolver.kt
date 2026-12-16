/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL

/**
 * 短链展开：把 `t.cn/xxx` 这类短链换成它**一跳之后**的目标地址。
 *
 * ===== 为什么必须有「不自作主张」三条底线 =====
 *
 * 【① 只跟一跳】短链服务的正常语义就是「302 到真实地址」，看第一个 Location 就够。
 * 若继续跟第二跳，就等于用用户的 IP 替未知站点跑完整跳转链——那是爬虫与广告回流的
 * 特征行为；而跳链本身常被用来做点击计费、埋追踪点。这里拿到第一个 Location 就停：
 * `instanceFollowRedirects = false`，不递归、不对 Location 再发第二次请求。
 *
 * 【② 只替换文本，绝不访问目标】解析出的地址一律**只作为文本**写回待上屏内容。
 * 宿主不去请求它——用户点不点、在哪打开，是用户自己的决定。这样即使短链指向
 * 钓鱼站，凭据也不落在我们的连接里，我们没替用户「预先访问」过任何东西。
 *
 * 【③ 域名白名单】不是所有「看起来短的链接」都是短链。野域名不做解析，
 * 避免把 `example.com/a` 这种正常短路径当成短链去打网络。
 *
 * ===== 为什么放在管线之前，而不是放进插件 =====
 *
 * 插件是 QuickJS 沙箱，脚本层**没有**网络能力：联网只能靠返回 net 指令，
 * 而 net 指令只有面板渲染 / probe 两条路径会处理。粘贴管线是一条同步链
 * （单插件 100ms、整链 150ms），塞不进一次 HTTP 往返。
 *
 * 所以由宿主在管线之前做完，插件只负责在 manifest 里声明「我要这个能力」
 * （[PluginManifest.shortLink]）。宿主不认识任何具体插件 id。
 *
 * ===== 开销 =====
 *
 * 绝大多数粘贴里连一个 `http` 都没有：前置判断是纯字符串 contains，纳秒级。
 * 只有命中白名单短链才发请求，且整次展开有总预算 [TOTAL_BUDGET_MS]；
 * 超时静默放弃——粘贴照常上屏原文，不报错、不卡住、不重试。
 */
object ShortLinkResolver {

    /**
     * 已知短链服务域名（小写，匹配前统一剥掉 `www.` 前缀）。
     *
     * 【为什么要白名单而不是「路径短就是短链」】后者会把 `example.com/a/b`、
     * `api.site.com/v1` 这类正常地址误判成短链，凭空多打一次网络。宁可少识别，
     * 不可乱请求。
     */
    private val KNOWN_HOSTS = setOf(
        // 微博 / 新浪系
        "t.cn", "sina.lt", "dwz.cn", "url.cn", "w.url.cn",
        // 通用 / 国内
        "suo.im", "sourl.cn", "sourl.co", "mrw.so", "mtw.so", "6url.cn", "5url.cn",
        // 电商
        "m.tb.cn", "e.tb.cn", "u.jd.com", "3.cn",
        // 小红书
        "xhslink.com", "xhslink.net",
        // B 站
        "b23.tv", "bili2233.cn",
        // 海外
        "bit.ly", "tinyurl.com", "tiny.cc", "goo.gl", "t.co", "ow.ly", "is.gd",
        "buff.ly", "rebrand.ly", "cutt.ly", "shorturl.at", "rb.gy", "t.ly", "v.gd",
        "amzn.to", "youtu.be", "spoti.fi", "apple.co", "fb.me", "wp.me",
    )

    /** 单次请求超时（连接与读头各算一次） */
    // 【为什么是 2500 而不是 700】实测 Cloudflare 后面的短链服务（TinyURL 等）
    // HEAD 首包要 2~4.4s（边缘节点握手 + 源站校验），700ms 必超时——表现为
    // 「✓ 0 ↓0 2301ms」后跟「✕ 网络请求失败」，t.cn 这类直连服务反而 200ms 就通。
    // 放宽的是「等多久」，不是「发几跳」：仍只有一跳、只读头不读正文、只认白名单。
    private const val TIMEOUT_MS = 2500

    /**
     * 一次粘贴最多展开几条。
     *
     * 一条消息里塞十个短链是刷屏行为，全解析既慢也没必要；2 条覆盖真实使用。
     */
    private const val MAX_EXPAND = 2

    /** 整次展开的总预算（含 DNS、连接、读头）：超了立刻停手，剩下的保持原样 */
    // 总预算同步放宽：两条短链各 2.5s 超时窗口，预算得容得下两连发
    private const val TOTAL_BUDGET_MS = 6000L

    /** 超过这个长度直接放弃：正常短链消息不会这么长，避免在长文里跑正则 + 网络 */
    private const val MAX_INPUT = 4096

    /** 缓存上限：满了直接清空（比 LRU 简单，且这里的命中率本来就不重要） */
    private const val CACHE_MAX = 64

    /**
     * 功能开关的设置键。插件在 manifest 里声明 `shortLink: true` 即拥有此能力，
     * 用户在插件设置页把这一项关掉就不再展开——**不必停用整个插件**。
     *
     * 【为什么键名由宿主定，而不是插件自己取名】这个开关的语义是宿主定义的
     * （它管的是宿主的那段展开逻辑），插件只是加一行 `settings` 声明让它在
     * 设置页出现。约定一个固定键名，宿主才能读到；否则每个插件各取一名，
     * 宿主无从得知该读哪个。默认 true——声明了能力就是要用。
     */
    const val SETTING_TOGGLE = "expandShortLink"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"

    /**
     * 链接尾部常粘连标点：`看这个 https://t.cn/A6x。` 里的句号不属于 URL。
     * 正则很难穷举，所以匹配完统一从尾部剥。
     */
    private const val TRAILING = ".,;:!?)]}'\">》」』，。、；：！？）】"

    /** url → 目标地址；空串表示「试过了，没解析出跳转」，避免反复打网络 */
    private val cache = HashMap<String, String>()

    /**
     * URL 匹配：**只吃 ASCII 的 URL 安全字符**。
     *
     * 原来的写法是「排除空白与一批标点」，于是 `转发：https://t.cn/A6xyz哈哈哈`
     * 会把紧邻的中文一起吃进匹配结果。这不是理论问题：一旦那条链接恰好解析成功，
     * `out.replace(hit.url, target)` 换掉的就是「链接 + 后面那串正文」，用户粘贴的
     * 文字会凭空少一段。中文不能出现在短链路径里（短链服务用 base62 短码），
     * 所以直接把匹配面收窄到 ASCII URL 字符，让正文天然成为边界。
     *
     * 顺带的好处：`%` 留在字符集里，百分号编码的参数照常匹配。
     */
    private val URL_RE = Regex("""https?://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+""")

    /** 一条命中的短链：原地址 + 主机名（后者只为日志与白名单判定留证） */
    internal data class Hit(val url: String, val host: String)

    /**
     * 找出文本里命中白名单的短链（去重，保持出现顺序）。
     *
     * 【为什么是 internal 而不是 private】这是本类唯一「可以完全离线验证」的
     * 纯逻辑层：正则、尾部标点剥离、域名白名单、去重顺序。真正发请求的部分
     * 依赖网络，单元测试里只能验「失败后退回原文」，覆盖不到匹配正确性。
     * 把匹配层开放给同模块测试，才能把最容易出错的部分钉住。
     */
    internal fun findShortLinks(text: String): List<Hit> {
        val out = LinkedHashMap<String, Hit>()
        for (m in URL_RE.findAll(text)) {
            var url = m.value
            while (url.isNotEmpty() && TRAILING.indexOf(url.last()) >= 0) {
                url = url.dropLast(1)
            }
            val host = hostOf(url) ?: continue
            if (host !in KNOWN_HOSTS) continue
            // 【光有域名不算短链】`https://t.cn` 或 `https://t.cn/` 展开不出任何东西，
            // 打过去只是白费一次网络。要求主机名之后至少还有一个短码字符。
            //
            // 这里原来写的是 `url.length < 12`，而 `https://t.cn` 恰好 12 个字符，
            // 阈值刚好放它过去——那种「看起来在防、其实没防住」的边界最麻烦。
            // 改成按结构判断：看主机名之后有没有东西，与域名长度无关。
            val afterHost = url.substringAfter("://").substringAfter('/', "")
                .substringBefore('?').substringBefore('#')
            if (afterHost.isEmpty()) continue
            out[url] = Hit(url, host)
        }
        return out.values.toList()
    }

    /**
     * 展开 `text` 里的短链，返回替换后的文本。
     *
     * 任何异常、超时、解析失败都返回原文（或部分替换后的文本）——粘贴是本应用的
     * 核心动作，不能因为一个可选增强而失败。
     *
     * @param pluginId 声明了该能力的插件 id，只用于日志归属，不参与业务判断
     */
    fun expandIn(text: String, pluginId: String): String {
        if (text.isEmpty() || text.length > MAX_INPUT) return text
        // 便宜的前置判断：一个 http 都没有就不必往下走（绝大多数粘贴停在这里）
        if (!text.contains("http://") && !text.contains("https://")) return text
        val hits = findShortLinks(text)
        if (hits.isEmpty()) return text
        // 【功能开关】插件可以在设置里单独关掉短链展开，而不必停用整个插件。
        //
        // 为什么需要这一层：短链展开与「%XX 还原」「剥追踪参数」是同一个插件的
        // 三件互不相关的事。如果只能靠「停用插件」来关短链，用户想保留前两件
        // 就做不到；而短链展开是三者里唯一会往外发请求的，最该能单独关掉。
        //
        // 默认 true：声明了 `shortLink: true` 的插件，语义上就是「我要这个能力」。
        if (PluginHost.settingOf(pluginId, SETTING_TOGGLE, "true") == "false") return text
        // 【联网权限】宿主代发请求必须经过插件联网的两道开关（全局 + 插件级）。
        //
        // 这里是第二个便宜判断，放在发请求之前：没授权就一个字节都不出去。
        // 曾经没有这道检查——`shortLink: true` 一句声明就能让宿主用 INTERNET
        // 权限往外连，用户关掉「插件联网」也拦不住。详见 NetForwarder.authorizeHostRequest。
        //
        // 【为什么拒绝时还要落日志】用户关掉开关后如果什么都没发生，他无从判断
        // 「是功能坏了还是我关了它」。落一条 status=-1 的记录，日志页会写明
        // 「未授权」，与自己主动关掉开关的预期一致。
        val ctx = org.fcitx.fcitx5.android.utils.appContext
        if (!NetForwarder.authorizeHostRequest(ctx, pluginId)) {
            // 没权限就一个字节都不出去，退回原文并落一条拒绝日志。
            //
            // 【为什么这里不弹窗问】本函数是同步的（粘贴管线要在一次调用里跑完），
            // 而「问用户」是异步的（要等一次点击）。在一个同步函数里阻塞等 UI 回复
            // 会占死调用线程，且让本函数无法被单测。申请动作放在调用方——那里本来
            // 就在协程里，见 [PasteGateway] 与 [NetPermissionPrompt.request]。
            for (hit in hits.take(MAX_EXPAND)) {
                NetForwarder.recordHostRequestRejected(pluginId, hit.url, "net disabled for plugin")
            }
            return text
        }
        val deadline = System.currentTimeMillis() + TOTAL_BUDGET_MS
        var out = text
        var used = 0
        for (hit in hits) {
            if (used >= MAX_EXPAND) break
            if (System.currentTimeMillis() >= deadline) break
            val target = resolve(pluginId, hit.url) ?: continue
            if (target.isEmpty() || target == hit.url) continue
            // 前面的替换可能已经把它改掉了，改过就不重复动
            if (!out.contains(hit.url)) continue
            out = out.replace(hit.url, target)
            used++
        }
        return out
    }

    /**
     * 这段文本里是否有本解析器认得的短链（纯字符串判断，**不发任何请求**）。
     *
     * 【为什么要单独暴露这个】申请联网权限必须在「确实需要网络」时开口。
     * 粘贴一条普通链接（gitee.com/xxx）也去要权限，就是在拿无关的事情骚扰用户；
     * 而判断「是不是短链」只看域名白名单，零成本，正好放在申请之前。
     */
    fun hasShortLinks(text: String): Boolean {
        if (text.isEmpty() || text.length > MAX_INPUT) return false
        if (!text.contains("http://") && !text.contains("https://")) return false
        return findShortLinks(text).isNotEmpty()
    }

    /**
     * 命中的短链主机名（去重，最多两个），给申请弹窗用。
     *
     * 【为什么不返回整条 URL】弹窗里塞一条 `https://t.cn/A6xyz…` 会让用户以为
     * 要判断这条链是否安全——而他要判断的其实是**要不要给这个插件网络**。
     * 说清楚「是 t.cn 的短链」就够了，多一个字都是干扰。
     */
    fun shortLinkHosts(text: String): List<String> {
        if (text.isEmpty() || text.length > MAX_INPUT) return emptyList()
        return findShortLinks(text).map { it.host }.distinct().take(2)
    }

    /** 取主机名：去协议、去端口、去 `www.`、转小写 */
    private fun hostOf(url: String): String? {
        val i = url.indexOf("://")
        if (i < 0) return null
        val rest = url.substring(i + 3)
        val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val hostPort = (if (end < 0) rest else rest.substring(0, end)).lowercase()
        if (hostPort.isEmpty()) return null
        val host = hostPort.substringBefore(':').removePrefix("www.")
        return host.ifEmpty { null }
    }

    private fun resolve(pluginId: String, url: String): String? {
        synchronized(cache) {
            cache[url]?.let { return it.ifEmpty { null } }
        }
        val started = System.nanoTime()
        // 一次探针的结果：状态码要进审计日志，跳转目标要写回文本。
        // 用一个元组一起拿回来，避免为了「顺便拿到状态码」再引入可变的共享字段
        // （那在并发解析多条短链时会串味）。
        val probe = runCatching { probeOneHop(url, pluginId) }.getOrElse { e ->
            // 网络层异常：status 记 0（与沙箱插件 executeOne 的失败口径一致）
            NetForwarder.recordHostRequest(
                pluginId = pluginId, url = url, method = "HEAD",
                status = 0, reqBytes = 0, respBytes = 0,
                startedNanos = started, error = e.message?.take(120),
            )
            Probe(status = 0, target = null)
        }
        // 失败也记下来：同一条短链在回复里出现两次时不必再打一次网络
        synchronized(cache) {
            if (cache.size >= CACHE_MAX) cache.clear()
            cache[url] = probe.target ?: ""
        }
        NetForwarder.recordHostRequest(
            pluginId = pluginId, url = url, method = probe.method,
            status = probe.status, reqBytes = 0, respBytes = 0,
            startedNanos = started, error = probe.error,
        )
        Timber.d("shortlink[$pluginId] $url -> ${probe.target ?: "(no redirect)"}")
        return probe.target
    }

    /** 一次探针的结果：实际用了哪个方法、对端回了什么码、跳到了哪 */
    private data class Probe(
        val status: Int,
        val target: String?,
        val method: String = "HEAD",
        val error: String? = null,
    )

    /**
     * 发一次 HEAD，只读状态码与 Location。
     *
     * 返回：
     *  - 3xx + Location → 解析成绝对地址返回（这是唯一会改写的分支）；
     *  - 2xx           → null（这链接本来就不是跳转，不该改写）；
     *  - 405/403/501   → 服务不支持 HEAD，退化成「只取第一字节的 GET」再试一次。
     */
    private fun probeOneHop(url: String, pluginId: String): Probe {
        val conn = openConnection(url, "HEAD", pluginId)
        return try {
            val code = conn.responseCode
            when {
                code in 300..399 -> Probe(
                    status = code,
                    target = absolute(url, conn.getHeaderField("Location")),
                )
                // 有些服务端不实现 HEAD（405/403/501）：退化成一字节 GET。
                // 这是第二次真实请求，方法名要如实记进审计日志，不能还写 HEAD。
                code == 405 || code == 403 || code == 501 -> {
                    conn.disconnect()
                    probeGetFirstByte(url, headStatus = code, pluginId = pluginId)
                }
                else -> Probe(status = code, target = null)
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * HEAD 被拒时的退路：GET 但只请求 1 个字节（`Range: bytes=0-0`）。
     *
     * 【为什么不直接 GET 全文】目标可能是几十 MB 的直链文件。我们要的只是 302 的
     * Location，一个字节都用不上；带 Range 让对端只回 1 字节，对端不支持 Range 时
     * 也立刻断开、根本不读 body。这一步同样只有一跳。
     */
    private fun probeGetFirstByte(url: String, headStatus: Int, pluginId: String): Probe {
        val conn = openConnection(url, "GET", pluginId)
        return try {
            conn.setRequestProperty("Range", "bytes=0-0")
            val code = conn.responseCode
            Probe(
                status = code,
                target = if (code in 300..399) absolute(url, conn.getHeaderField("Location")) else null,
                method = "GET",
                // 把 HEAD 被拒这件事留在日志里：排查时能看出为什么用了 GET
                error = "HEAD $headStatus, fell back to GET",
            )
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun openConnection(url: String, method: String, pluginId: String): HttpURLConnection {
        // 【代理】短链展开是「因插件声明而产生」的外网请求，必须跟插件一致地套代理。
        //
        // 曾经这里只走直连，理由是「排查时可以靠它区分是代理坏了还是插件坏了」。
        // 那个理由站不住：在必须经代理出网的环境里（公司内网、某些地区的家宽），
        // 直连等于必然失败，而短链展开失败是**静默**的——粘贴照常上屏原文，
        // 用户只会觉得「短链没被展开」，不会想到是代理没套上。
        // 现在统一走 NetProxySettings.open：该插件被设为强制直连时才真直连。
        val c = NetProxySettings.open(
            org.fcitx.fcitx5.android.utils.appContext, pluginId, url
        ) as HttpURLConnection
        // 底线①：JDK 不许自己跟跳转，Location 由我们自己读、自己判
        c.instanceFollowRedirects = false
        c.requestMethod = method
        c.connectTimeout = TIMEOUT_MS
        c.readTimeout = TIMEOUT_MS
        c.useCaches = false
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept", "*/*")
        // 别让对端发压缩体过来：我们根本不读 body
        c.setRequestProperty("Accept-Encoding", "identity")
        return c
    }

    /** Location 可能是相对路径，按 RFC 3986 相对 base 解析；只接受 http(s) */
    private fun absolute(base: String, loc: String?): String? {
        if (loc.isNullOrBlank()) return null
        val abs = runCatching { URL(URL(base), loc).toString() }.getOrNull() ?: return null
        if (!abs.startsWith("http://") && !abs.startsWith("https://")) return null
        // 自指（Location 指回自己）当没跳转，避免把等价文本替换一遍
        if (abs == base) return null
        return abs
    }
}
