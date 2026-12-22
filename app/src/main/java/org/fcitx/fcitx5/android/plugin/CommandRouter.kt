/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

/**
 * 通用命令入口：`.` `/` `。` 三个前缀，宿主负责剥掉命令，只把干净参数交给插件。
 *
 * ## 为什么必须由宿主剥
 *
 * 插件脚本拿到的是 `query`（输入框全文）。若让每个插件自己切前缀，会立刻出三个问题：
 *
 *   ① **前缀有几套**：`.` `/` `。` 对用户是同一个入口，但插件得各写一遍判断；
 *   ② **没有模块系统**：沙箱里没有 `require`，公共函数无法共享，只能每个插件复制一份；
 *   ③ **中文命令难对齐**：`.天气 北京` 与 `.天气北京` 都要能跑，切分规则一旦各写各的，
 *      同一个输入在不同插件里行为就不一致。
 *
 * 所以剥前缀、切参数、找归属，全在宿主做。插件只声明「我接哪些命令」，
 * 拿到的 `ctx.arg` / `ctx.argv` 已经是干净参数，不需要知道用户敲的是 `.` 还是 `／`。
 *
 * ## 为什么命令名要插件自己声明
 *
 * 宿主不认识 `calc` `weather` `dw` 这些名字——那是插件自己的业务。
 * manifest 里写 `"commands": ["calc", "c"]`，宿主只负责「按声明匹配并路由」。
 *
 * ## 命令名重复 = 双方都不工作
 *
 * 两个插件都声明 `c` 时，宿主**不猜**谁更该赢——不做「最长别名优先」，也不做「先装先得」。
 * 那样用户看到的会是「同一个 `.c` 今天打开计算器、装了个新插件后打开别的」，
 * 而这种漂移没有任何迹象可循。所以：冲突的命令直接作废，两个插件都不响应它，
 * 并由宿主明确告知「`c` 被 A 和 B 同时声明」。
 *
 * 代价是插件作者必须先查一遍再命名；换来的是**任何一次点按的去向都是确定的**。
 * 同一个插件的其它命令不受影响（A 还声明了 `calc`，那条照常可用）。
 */
object CommandRouter {

    /**
     * 命令前缀。
     *
     * `.` 与 `。` 是同一个键在中英标点下的两种形态——用户开着中文标点时敲出来的就是
     * `。`，他心里的意思仍是「点」。把它当成另一个要记的符号是宿主在给用户出难题。
     * `/` 是国际通行写法（Slack/Discord/Telegram 都是它）。
     */
    val PREFIXES = charArrayOf('.', '/', '。')

    /**
     * 一次命令解析的结果。
     *
     * @param prefix 用户实际敲的前缀字符（保留原样，插件若要在提示里复述命令可以带上）
     * @param cmd    命令名，**已转小写**（`Calc` 与 `calc` 同一条）
     * @param rest   命令名之后的原样参数串（已 trim，未切分）——需要保留空格的命令用它
     * @param argv   [rest] 按空白切分的结果——按位置取参的命令用它
     */
    data class Parsed(
        val prefix: Char,
        val cmd: String,
        val rest: String,
        val argv: List<String>,
    )

    /**
     * 一条命令的归属查询结果。
     *
     * 【为什么要用一个类型而不是直接返回 String?】调用方需要区分三种情况，
     * 合并成一件事会让用户永远看不到「为什么我敲了没反应」：
     *   - [Ok]       正常命中，去打开那个插件的面板
     *   - [Unknown]  没插件声明过这个名字 → 弹「更多」，用户的 `.` 可能只是个句号
     *   - [Conflict] 多个插件抢同一个名字 → **不打开任何一个**，并告诉用户撞了谁
     * 只返回 String? 的话，后两种都是 null，宿主就只能沉默。
     */
    sealed class Route {
        /**
         * @param pluginId 命中的插件；@param parsed 本次解析结果（参数已剥净）
         * @param command  命中的那条命令。插件有多条命令时，宿主靠它把「敲的是哪一条」
         *                 （以及那条命令声明的 action）透传给插件，见 [PluginCommand.action]。
         */
        data class Ok(
            val parsed: Parsed,
            val pluginId: String,
            val command: PluginCommand? = null,
        ) : Route()
        /** 没有任何已启用插件声明这个名字 */
        data class Unknown(val parsed: Parsed) : Route()
        /**
         * 多个插件声明了同一个名字，宿主拒绝路由。
         *
         * @param cmd        冲突的命令名（已小写）
         * @param pluginIds  所有声明者，按注册序——报错时两个名字都要能念给用户听
         */
        data class Conflict(val parsed: Parsed, val cmd: String, val pluginIds: List<String>) : Route()
    }

    /**
     * 解析输入框全文。不是命令则返回 null（调用方据此走原路径，不做任何拦截）。
     *
     * 【命令名的字符集】前缀之后、第一个空白之前的那一段就是命令名，允许
     * 字母、数字、`_`、`-`：`calc` `crazy4` `http_cat` `git-pr` 都是实际存在的名字。
     * 但**首字符**必须是字母或 `_`，否则三类正常输入会被误吞：
     *
     *   - `.5` `.25`：小数、版本号、价格
     *   - `...` `。。。`：省略号
     *   - `/` 单独一个：路径分隔符、除法
     *
     * 于是 `.calc` `.天气` 命中，而 `.5` `.` 不命中。这是「宁可漏判、不可误吞」的取舍：
     * 漏判时用户看到的是「没反应」，误吞时他看到的是「打不出我要的字」——后者严重得多。
     *
     * 【为什么首字符之后的数字不算误吞】`.5` 与 `.mp3` 的区别不在有没有数字，而在
     * **首字符是字母**：用户敲 `.mp3` 时心里想的是一个词，敲 `.5` 时想的是一个数。
     * 这条边界恰好落在「首字符是否为字母」上，所以判一次就够。
     */
    fun parse(query: String?): Parsed? {
        val q = query?.trim().orEmpty()
        if (q.length < 2) return null
        val prefix = q[0]
        if (prefix !in PREFIXES) return null
        // 首字符必须能起一个命令名：字母或下划线（`_` 留给内部命令，如 `_debug`）
        if (!q[1].isLetter() && q[1] != '_') return null
        // 之后连续取字母/数字/`_`/`-`，遇到空白或标点即止：`.calc 1+1` → cmd="calc"
        var i = 1
        while (i < q.length && (q[i].isLetterOrDigit() || q[i] == '_' || q[i] == '-')) i++
        val cmd = q.substring(1, i).lowercase()
        val rest = q.substring(i).trim()
        return Parsed(
            prefix = prefix,
            cmd = cmd,
            rest = rest,
            argv = if (rest.isEmpty()) emptyList() else rest.split(WHITESPACE),
        )
    }

    /** 空白切分：`\s+` 会把全角空格也当分隔符，用户从别处粘来的参数不需要手动改 */
    private val WHITESPACE = Regex("\\s+")

    /**
     * 找命令归属。**重复声明 = 全部作废**。
     *
     * 只认三件事：`action == "panel"`（有面板才能渲染）、`state == Enabled`（用户关掉的插件不响应）、
     * `manifest.commands` 里声明过这个名字。其余一概不猜——宿主不认识任何具体命令。
     *
     * 【为什么冲突时不挑一个赢家】挑赢家就得有「凭什么」的规则，而任何规则都会让
     * 用户在装/停/启用插件后遇到「同一个 `.c` 换了个去处」：先装先得看安装顺序，
     * 最长别名优先看插件作者写了几个字。两种都对用户不可见、不可预期、不可复现。
     * 所以冲突就作废，并把人名点出来——用户能自己去关掉一个，那是有解的。
     *
     * @return [Route.Ok] / [Route.Unknown] / [Route.Conflict]
     */
    fun resolve(parsed: Parsed): Route {
        if (parsed.cmd.isEmpty()) return Route.Unknown(parsed)
        val hits = ownersOfDetailed(parsed.cmd)
        // 冲突判定只按「有几个插件声明」——同一插件内的多条命令抢同一个名字
        // 已在 PluginCommands.parse 阶段丢弃，走不到这里。
        return when (hits.size) {
            0 -> Route.Unknown(parsed)
            1 -> Route.Ok(parsed, hits[0].first, hits[0].second)
            else -> Route.Conflict(parsed, parsed.cmd, hits.map { it.first })
        }
    }

    /**
     * 只按「归属者列表」决定路由结果的纯函数。
     *
     * 【为什么单独抽出来】这段 `when` 只有三行，但它决定了每一次点按去哪；
     * 而 [resolve] 要读 [PluginHost] 快照（需要 Android 环境），JVM 单测跑不了。
     * 抽成纯函数后，[CommandRouterConflictTest] 测的是**真代码**，不是我照着抄的一份。
     */
    fun routeOf(owners: List<String>, parsed: Parsed): Route = when (owners.size) {
        0 -> Route.Unknown(parsed)
        1 -> Route.Ok(parsed, owners[0])
        // 两个以上：谁都不给，把名字都报出来
        else -> Route.Conflict(parsed, parsed.cmd, owners)
    }

    /**
     * 现在有**哪些已启用插件**声明了这个命令名（按注册序）。
     *
     * [resolve] 只用它的长度分三种情况，而插件详情页要把它整张念给用户看
     * （「`c` 还被 A 也占着」）——两边共用同一份判定，才不会出现
     * 「详情页说没冲突、真敲下去却说冲突」。
     */
    fun ownersOf(cmd: String): List<String> = ownersOfDetailed(cmd).map { it.first }

    /**
     * 与 [ownersOf] 相同，但把「命中的是哪一条命令」也带出来。
     *
     * 【为什么需要命令而不只是插件 id】一个插件可以挂几十条命令，每条命令指向
     * 面板的不同页（`汇率` → 金融/汇率页，`股价` → 金融/股价页）。只回插件 id
     * 的话，插件打开后只能靠「自己再按名字猜一遍」——那正是命令表独立成文件要
     * 消灭的重复。带上 [PluginCommand] 后，宿主可以把它的 action 直接透传
     * （`ctx.cmdAction`），插件不必再维护一份别名表。
     *
     * @return (插件 id, 命中的命令) 列表，按注册序
     */
    fun ownersOfDetailed(cmd: String): List<Pair<String, PluginCommand?>> {
        if (cmd.isEmpty()) return emptyList()
        val owners = ArrayList<Pair<String, PluginCommand?>>(2)
        for (info in PluginHost.snapshot()) {
            val m = info.manifest
            if (m.action != "panel") continue
            if (info.state != PluginState.Enabled) continue
            if (m.ui == "free") continue // 自由绘制未开放，路由过去也渲染不出来
            // 完全相等即可，不需要前缀匹配：`.calc2` 不该命中 `calc`
            //
            // 【读的是用户覆盖后的生效名，不是 manifest 原名】用户在详情页把
            // `crazy4` 改名成 `c4`、或把不用的命令停用后，路由必须跟着变——
            // 否则「页面上显示的是 c4，敲 .crazy4 才有反应」，两边说的不是
            // 同一批名字。改回原名/恢复启用后自动回到 manifest 声明。
            //
            // 【为什么逐个命令自己比对，而不是查 effectiveCommands 的扁平表】
            // 扁平表只给名字，给不出「这个名字属于哪条命令」。用户改名后旧名字
            // 应当失效，若不落到具体命令上就判不出来。
            val hit = m.commands.firstOrNull { c ->
                if (PluginHost.commandDisabled(m.id, c.name)) return@firstOrNull false
                val alias = PluginHost.commandAlias(m.id, c.name)
                if (alias != null) alias.equals(cmd, ignoreCase = true)
                else c.allNames.any { it.equals(cmd, ignoreCase = true) }
            }
            if (hit != null) owners.add(m.id to hit)
        }
        return owners
    }

    /**
     * 解析 + 定位一步到位。
     *
     * 不是命令（用户只是想打个句号）时返回 null，调用方照常弹「更多」；
     * 是命令但没注册 / 有冲突，也都返回具体结果，由调用方决定怎么告知用户。
     */
    fun route(query: String?): Route? {
        val parsed = parse(query) ?: return null
        return resolve(parsed)
    }
}
