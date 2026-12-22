/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 插件命令表：`commands.json` 的解析器。
 *
 * ===== 为什么命令要独立成文件 =====
 *
 * 以前命令只是 manifest 里的一行字符串数组（`"commands": ["calc","c"]`）。这条
 * 路子在命令变多之后暴露出三个问题：
 *
 *   ① **表达不了「别名」**。`汇率` 和 `rate` 是同一条命令，数组里只能写成两行，
 *      而这两行的差别在 manifest 里看不出来——它们看起来像两条独立命令。于是
 *      「用户改了 `rate` 的名字，`汇率` 还叫原名」这种半截状态就出现了。
 *   ② **表达不了「打到哪一页」**。`汇率` 要直接落到金融面板的汇率页，而宿主
 *      完全不知道这件事——这份映射写在 plugin.js 的别名表里，宿主读不到，
 *      两边只能靠人工对齐（改一边忘一边就是「敲了命令却停在首页」）。
 *   ③ **表达不了「这是什么」**。详情页只能列一串裸名字，用户看到 `.b64e`
 *      不知道它做什么。
 *
 * 独立成文件后，一个对象就是一条命令，别名是它自己的字段，动作也写在里面。
 *
 * ===== 别名不占额外文件 =====
 *
 * 一个对象 = 一条命令。`name` + `aliases` 的全部写法指向**同一条命令**：
 * 路由上等价（谁命中都落到同一个 action），详情页合并成一行（改名/停用一次
 * 作用于全部写法），文件里也只有这一个对象。用户说的「不能算是两个目录，
 * 他们是同一个」，落在结构上就是这个意思。
 *
 * ===== 文件格式 =====
 *
 * ```json
 * {
 *   "commands": [
 *     { "name": "算", "aliases": ["c", "calc"], "action": "calc",
 *       "label": "计算器", "hint": "支持 + - * / 与括号" }
 *   ]
 * }
 * ```
 *
 * 也接受顶层直接是数组的写法（`[ {...}, {...} ]`）——少一层嵌套就少一处写错
 * 的机会，两种都认，代价只有一次 `instanceof` 判断。
 */
object PluginCommands {

    /** 插件目录下的命令表文件名（与 manifest.json / plugin.js 同级，不建子目录） */
    const val FILE = "commands.json"

    /** 单个插件最多登记多少条命令。挡住手滑写出的上千条，也挡住恶意包 */
    private const val MAX_COMMANDS = 200

    /** 单条命令最多挂多少个别名 */
    private const val MAX_ALIASES = 32

    /**
     * 命令名的合法形状。
     *
     * 与 [CommandRouter.parse] 的取词规则严格对齐：长度至少 1，首字符字母或 `_`
     * （数字开头会被当成 `.5` 这种小数误吞，见那里的注释），其余字母/数字/`_`/`-`。
     *
     * 【为什么要在这里也校验一遍】路由侧那套规则只决定「能不能识别」，不保证
     * 「能不能被识别得到」。名字里带空格、带点、以数字开头，写进 commands.json
     * 后用户永远敲不中——而宿主不会报错，插件作者只会觉得「我的命令没生效」。
     * 在解析处直接丢掉非法名字并记账，比让它静默失效好。
     */
    private fun normalize(raw: String?): String? {
        val c = raw?.trim()?.removePrefix(".")?.removePrefix("/")?.removePrefix("。") ?: return null
        if (c.isEmpty()) return null
        if (c.any { it.isWhitespace() }) return null
        val first = c[0]
        if (!first.isLetter() && first != '_') return null
        if (c.any { !it.isLetterOrDigit() && it != '_' && it != '-' }) return null
        return c
    }

    /**
     * 解析命令表。读不到文件返回空表；坏 JSON 返回空表并带上 [ParseResult.error]。
     *
     * 【为什么坏 JSON 不抛异常】命令表是**附加能力**，不是插件能不能用的前提。
     * 一个插件的 commands.json 写坏了，它的面板、设置项、粘贴变换全都还该照常
     * 工作——只是敲命令进不去而已。抛出异常会让整个插件从列表里消失，代价远大于
     * 收益。所以降级为空表，把原因记在 [ParseResult.error] 里供详情页展示。
     */
    fun parse(file: File): ParseResult {
        if (!file.isFile) return ParseResult(emptyList())
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            ?: return ParseResult(emptyList(), "commands.json 读取失败")
        return parseText(text)
    }

    /** 解析 JSON 文本（单测与 [parse] 共用同一份实现） */
    fun parseText(text: String): ParseResult = runCatching {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return@runCatching ParseResult(emptyList())

        // 两种写法都认：顶层数组，或 {"commands":[...]}
        val arr: JSONArray = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            else -> JSONObject(trimmed).optJSONArray("commands") ?: JSONArray()
        }

        val out = ArrayList<PluginCommand>()
        // 跨命令的去重表：同一个写法不能挂在两条命令上，否则用户敲它时宿主
        // 无法决定落到哪一条。（同一对象内的 name/aliases 重复不算冲突，会被折叠）
        val seenNames = HashSet<String>()
        val dropped = ArrayList<String>()

        for (i in 0 until minOf(arr.length(), MAX_COMMANDS)) {
            val o = arr.optJSONObject(i) ?: continue
            val name = normalize(o.optString("name", ""))
            if (name == null) {
                dropped.add("第 ${i + 1} 条缺 name 或名字非法")
                continue
            }
            // 主名若已被前一条命令占用，整条丢弃：宁可少一条命令，也不要两条
            // 命令抢同一个名字（那会让路由进入「冲突 → 谁都不响应」的死状态）。
            if (name.lowercase() in seenNames) {
                dropped.add("$name 重复")
                continue
            }

            val aliases = ArrayList<String>()
            o.optJSONArray("aliases")?.let { a ->
                for (j in 0 until minOf(a.length(), MAX_ALIASES)) {
                    val raw = a.opt(j) as? String ?: continue
                    val al = normalize(raw) ?: run { dropped.add("$name 的别名 $raw 非法"); null } ?: continue
                    if (al.lowercase() == name.lowercase()) continue
                    if (al.lowercase() in seenNames) {
                        dropped.add("$name 的别名 $al 已被别的命令占用")
                        continue
                    }
                    if (aliases.none { it.equals(al, ignoreCase = true) }) aliases.add(al)
                }
            }

            seenNames.add(name.lowercase())
            aliases.forEach { seenNames.add(it.lowercase()) }

            out.add(
                PluginCommand(
                    name = name,
                    aliases = aliases,
                    // action 空着是允许的：表示「插件自己按名字判断」，兼容还没
                    // 把动作表拆出来的插件。宿主透传空串，插件侧当作没给。
                    action = o.optString("action", "").trim(),
                    label = o.optString("label", "").trim(),
                    hint = o.optString("hint", "").trim(),
                )
            )
        }
        ParseResult(
            commands = out,
            error = if (dropped.isEmpty()) null else "已忽略：" + dropped.joinToString("；"),
        )
    }.getOrElse { e ->
        ParseResult(emptyList(), "commands.json 不是合法 JSON：${e.message ?: e.javaClass.simpleName}")
    }

    /**
     * 解析结果。
     *
     * @param commands 可用的命令（已过滤非法项、已跨命令去重）
     * @param error    有问题时的可读说明，供详情页展示；正常时为 null
     */
    data class ParseResult(
        val commands: List<PluginCommand>,
        val error: String? = null,
    )
}
