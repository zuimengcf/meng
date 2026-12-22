/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.json.JSONObject

/**
 * ctx 分层：把平铺的 ctx 字段同时暴露成有语义的命名空间。
 *
 * ===== 为什么需要 =====
 *
 * 改造前 ctx 上有 27 个平铺字段，实测使用频次从 44 次（settings）到 1 次（rules）。
 * 它们混了三种**生命周期完全不同**的东西：
 *
 *   - 入参：`query` `cmd` `arg` `argv` —— 每次调用都变；
 *   - 环境事实：`pkg` `isUrlField` `isMultiline` —— 随前台应用变；
 *   - 缓存数据：`netResponses` `clipboardImages` `actions` —— 宿主按需填，
 *     没填就是 undefined。
 *
 * 平铺在同一个对象上，插件作者无法从名字判断「这个字段什么时候一定有」。
 * 于是到处写 `ctx.netResponses || []`、`ctx.images || []` 这类保险，
 * 而那些保险本身就是「我不知道它会不会有」的证据。
 *
 * 更糟的是名字相近的陷阱：`ctx.clipboard` / `ctx.clipboardImage` /
 * `ctx.clipboardImages` 是三个不同东西（历史列表 / 最新一张 / 最多两张），
 * 而 `ctx.results`（词典命中）与 `ctx.rules`（规则表）毫无关系。
 *
 * ===== 怎么做的 =====
 *
 * **纯增量**：顶层旧名一个不动，额外挂上 `input` / `env` / `cache` / `config`
 * 四个分组对象。17 个存量插件读 `ctx.settings` 照样工作，零改动。
 *
 * **动态归类**：不枚举「应该有哪些字段」，而是遍历 effCtx 里**实际存在**的键，
 * 查表决定归属。这样上游无论注入什么（面板窗口塞的 `formItem`、引擎塞的
 * `cookie`），都能自动归到对的位置；将来加字段只需在下面几张表里加一行。
 *
 * **空组不建**：某组一个字段都没有时，不创建那个空对象。否则插件会看到
 * `ctx.cache` 存在就以为「缓存一定填好了」，而里面其实是 `{}` ——
 * 那比 undefined 更容易骗人。
 */
internal object CtxLayout {

    /**
     * 布局版本：插件可读 `ctx.layoutVersion` 判断宿主是否已分层。
     * 不存在的含义是「老宿主，只有平铺字段」。
     */
    const val VERSION = 1

    /** 本次调用的入参：每次渲染都可能变 */
    private val INPUT = setOf(
        "query", "text", "cmd", "arg", "argv", "cmdPrefix", "formItem",
        // cmdAction：命令表（commands.json）里声明的动作，宿主透传。
        // cmdTyped：用户实际敲的那个写法（别名时与 cmd 的主名不同）。
        // 两者都是「本次入参」，每次调用都变，所以归 input 而不是 config。
        "cmdAction", "cmdTyped",
        // ttsText/ttsSpeed/ttsPitch：宿主朗读时问插件要音频地址的那一次调用，
        // 三个字段都是「本次入参」——换一句话、换一个语速就全变。
        "ttsText", "ttsSpeed", "ttsPitch",
        // action：点按回喂。宿主把上一格 commit 里的 JSON 放在这里交给插件，
        // 让面板能「点一下 → 用新参数重渲染」。它是**本次入参**：同一个面板
        // 每点一格就换一份，与 config 的「跨调用不变」正相反。
        // 【为什么以前漏了】这张表是照着「插件读得多不多」列的，action 在那份
        // 频次统计里被算成了「点按通道」而不是读取字段，于是没进任何一组、
        // 一直留在顶层。插件侧拿不到 ctx.input.action 就只能读顶层——
        // 分层的意义也就剩一半。补在这里，顶层旧名照旧保留。
        "action",
        // autoParse：剪贴板后台自动解析的目标（{"site":"x|pixiv","id":"…"}）。
        // 宿主严格白名单匹配**之后**才注入，只有站点与作品号，绝无剪贴板原文；
        // 不在本次调用语义里时整个字段不存在（插件判 undefined）。
        "autoParse",
    )

    /** 环境事实：随前台应用/输入框状态变，宿主主动告诉插件的 */
    private val ENV = setOf(
        "pkg", "isUrlField", "isEmailField", "isMultiline", "targetPackage",
    )

    /** 宿主替插件查好/拉好的数据：按需填充，没有就是没有 */
    private val CACHE = setOf(
        // 网络
        "netResponses", "cookie",
        // 剪贴板
        "clipboard", "clipboardImage", "clipboardImages",
        // 素材与目录（assets/files/dictFiles 为多级目录改造预留）
        "images", "assets", "files", "dictFiles",
        // 状态与词表
        "actions", "formats", "results",
    )

    /** 持久化配置：跨调用保持不变 */
    private val CONFIG = setOf(
        "settings", "store", "rules", "customMirror",
    )

    /** 四个分组名：既是 ctx 上的键，也是归类时跳过自身的判据 */
    private val GROUPS = listOf("input", "env", "cache", "config")

    /**
     * 就地补上四个分组对象。已存在同名分组时不覆盖 ——
     * 万一是插件自己往 ctx 里塞的 `env`，尊重它的。
     *
     * @return 传入的同一个对象（便于链式调用）
     */
    fun nest(o: JSONObject): JSONObject {
        val buckets = LinkedHashMap<String, JSONObject>()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            // 分组对象本身不参与归类（避免套娃）
            if (k in GROUPS || k == "layoutVersion") continue
            val group = when (k) {
                in INPUT -> "input"
                in ENV -> "env"
                in CACHE -> "cache"
                in CONFIG -> "config"
                // 认不出的键留在顶层：新字段还没来得及归类时不至于凭空消失
                else -> null
            } ?: continue
            buckets.getOrPut(group) { JSONObject() }.put(k, o.opt(k))
        }
        for ((group, content) in buckets) {
            // 空组不建：见类注释里「空组比 undefined 更骗人」
            if (content.length() == 0) continue
            if (!o.has(group)) o.put(group, content)
        }
        o.put("layoutVersion", VERSION)
        return o
    }

    /**
     * 归类表快照，供文档与校验使用。
     * 用途：让「某字段属于哪一组」只有一个来源，不在文档里另抄一份。
     */
    fun table(): Map<String, List<String>> = linkedMapOf(
        "input" to INPUT.sorted(),
        "env" to ENV.sorted(),
        "cache" to CACHE.sorted(),
        "config" to CONFIG.sorted(),
    )
}