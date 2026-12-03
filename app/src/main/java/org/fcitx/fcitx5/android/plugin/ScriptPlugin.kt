/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.fcitx.fcitx5.android.script.qjs.QjsEngine
import org.fcitx.fcitx5.android.script.qjs.QjsException
import org.json.JSONObject
import timber.log.Timber
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * JS 脚本插件：从 files/plugins/<id>/plugin.js 加载，用 QuickJS-ng 沙箱执行。
 *
 * 引擎增强（大数据场景）：
 * - **实例缓存**：每个 ScriptPlugin 懒创建并复用 QjsEngine（不再每次新建），
 *   load 一次把「数据全局变量 + 插件脚本」常驻内存，后续 call 复用上下文；
 * - **数据全局注入**：rules.json/pinyin.json/data.json 拼接为 JS 源码前缀
 *   `var __RULES__=...; var __PINYIN__=...; var __DATA__=...;` 随 load 一次解析，
 *   脚本直接从全局变量读取，避免每次 call 传大 JSON（受 input 限制 2MB 且慢）；
 * - **串行化**：QjsEngine 非线程安全，所有 call 经 synchronized 串行；
 * - **关闭**：[closeEngine] 在插件重扫/卸载时释放 native 内存。
 *
 * 脚本约定（引擎层强制，见 meng-qjs README）：
 * - 只标准 ECMAScript，无 std/os/文件/网络/定时器/宿主函数；
 * - 定义全局函数  transform(text: string, ctx: object): string ，必须返回字符串；
 * - 异常统一 QjsException（SCRIPT/TIMEOUT/INTERRUPTED/OOM/BAD_RESULT/...），
 *   任何异常由管线兜底上屏原文。
 *
 * 资源限制（QjsEngine）：128MB 内存、256KB 栈、64MB source、2MB 输入、8MB 输出；
 * 单次求值 [SCRIPT_CALL_TIMEOUT_MS]。连续 3 次 TIMEOUT/OOM 熔断停用，
 * 由 PluginPipeline/Host 统计。
 */
class ScriptPlugin private constructor(
    override val manifest: PluginManifest,
    private val scriptSource: String,
    /** 可选 rules.json 数据（拼接为全局 __RULES__；null 则不含） */
    private val rulesJson: String?,
    /** 可选 pinyin.json 数据（拼接为全局 __PINYIN__；null 则不含） */
    private val pinyinJson: String?,
    /** 可选 data.json 转换数据（拼接为全局 __DATA__；null 则不含） */
    private val dataJson: String?,
    /** 可选词典分类文件（dict.txt / dict_*.txt，宿主侧流式按需查询，不整读进堆；空则无词典） */
    private val dictFiles: List<File>,
) : Plugin, PasteTransformHook, KeyCommitHook {

    /** 懒创建且复用的 QuickJS 引擎：数据随 load 一次常驻 */
    @Volatile
    private var engine: QjsEngine? = null
    @Volatile
    private var disposed = false
    private val engineLock = Any()

    /** 获取（必要时创建）引擎：load 数据全局变量 + 脚本。
     *  插件已销毁（closeEngine 后）不再创建新实例，抛 IllegalStateException 由调用方兜底。 */
    private fun engine(): QjsEngine {
        engine?.let { return it }
        synchronized(engineLock) {
            if (disposed) throw IllegalStateException("plugin ${manifest.id} disposed")
            engine?.let { return it }
            // 面板联网插件的输入上限单独放宽：它要把搜索/AI 响应体整体当 ctx 传进来，
            // 引擎默认 2MB 装不下，一开联网就 TOO_LARGE（表现为「面板渲染失败」）。
            // 非面板插件（粘贴变换）仍用默认值，保持原有的小输入语义不变。
            val inputLimit = if (manifest.action == "panel") PANEL_INPUT_LIMIT_BYTES
                             else QjsEngine.DEFAULT_MAX_INPUT_BYTES
            val qjs = QjsEngine(
                QjsEngine.DEFAULT_MEMORY_LIMIT,
                QjsEngine.DEFAULT_STACK_SIZE,
                maxOf(QjsEngine.DEFAULT_MAX_SOURCE_BYTES, inputLimit),
                inputLimit,
                QjsEngine.DEFAULT_MAX_OUTPUT_BYTES,
            )
            qjs.load(buildSource(), "${manifest.id}/plugin.js", SCRIPT_LOAD_TIMEOUT_MS)
            engine = qjs
            return qjs
        }
    }

    /** 拼接数据头（全局变量）+ 插件脚本，作为一次 load 的完整 source */
    private fun buildSource(): String {
        val sb = StringBuilder(scriptSource.length + (rulesJson?.length ?: 0) +
            (pinyinJson?.length ?: 0) + (dataJson?.length ?: 0) + 256)
        if (rulesJson != null) {
            sb.append("var __RULES__=").append(rulesJson).append(";\n")
        }
        if (pinyinJson != null) {
            sb.append("var __PINYIN__=").append(pinyinJson).append(";\n")
        }
        if (dataJson != null) {
            sb.append("var __DATA__=").append(dataJson).append(";\n")
        }
        sb.append(scriptSource)
        // 面板插件（action=panel）的 renderPanel 返回 JS 对象，而引擎 call 只接受字符串
        // 返回值（native 层 "result is not a string"）。统一包一层自动 JSON.stringify，
        // 宿主 PluginPanelRenderer.render(model: String) 恰好消费 JSON 字符串，插件脚本零改动。
        if (manifest.action == "panel") {
            sb.append(
                "\nif (typeof __meng_panel_wrap__ === 'undefined') {\n" +
                "  var __meng_orig_renderPanel__ = renderPanel;\n" +
                "  renderPanel = function(query, ctx) {\n" +
                "    var r = __meng_orig_renderPanel__(query, ctx);\n" +
                "    if (typeof r === 'string') return r;\n" +
                "    return JSON.stringify(r);\n" +
                "  };\n" +
                "}\n"
            )
        }
        return sb.toString()
    }

    /** 释放引擎与词典 db（插件重扫/卸载时调用）；幂等。
     *  并发安全：与 call 持有的锁（引擎实例）先串行，再在 engineLock 内交换引用。
     *  call 用 synchronized(qjs) 锁引擎实例本身，close 先拿同一把实例锁再关闭，
     *  保证不会在 call 执行中途销毁引擎（QuickJS 非线程安全，否则 use-after-free 崩溃）。 */
    fun closeEngine() {
        val e = synchronized(engineLock) {
            disposed = true
            val cur = engine
            engine = null
            cur
        } ?: run { closeDictDb(); return }
        synchronized(e) {
            runCatching { e.close() }
        }
        closeDictDb()
    }

    /** 是否大数据插件（数据源码合计超 256KB，需首次预热避免管线超时） */
    fun isHeavy(): Boolean {
        val d = dataJson?.length ?: 0
        val p = pinyinJson?.length ?: 0
        val r = rulesJson?.length ?: 0
        val dict = dictFiles.sumOf { it.length() }
        return d + p + r + dict > 256 * 1024
    }

    /**
     * 预热：后台线程加载引擎（大数据 load 可达数秒），避免首次粘贴时
     * 被管线 100ms 超时打断（首次调用回退原文，预热后第二次即正常）。
     * 幂等：引擎已存在则无操作。
     * 注意：dict.txt 不在预热读取——53MB 词典按需流式查询时才会读，
     * 避免启动/扫描期任何大对象入堆。
     */
    fun warmUp() {
        if (engine != null) return
        Thread({
            try {
                if (engine == null) engine()
            } catch (e: Throwable) {
                Timber.w("ScriptPlugin ${manifest.id} warmUp failed: ${e.message}")
            }
        }, "plugin-warmup-${manifest.id}").apply {
            isDaemon = true
            start()
        }
    }

    override suspend fun onPaste(ctx: PasteContext, text: String): PasteResult {
        // ctxJson：只给只读字段 + 插件自身声明设置 + 自定义镜像（小数据），
        // 大数据（rules/pinyin/data）走全局变量，不随 call 传递。
        val ctxJson = buildCtxJson(ctx)
        return try {
            val qjs = engine()
            val out = synchronized(qjs) {
                qjs.call(ENTRY_FUNCTION, text, ctxJson, SCRIPT_CALL_TIMEOUT_MS)
            }
            // 返回字符串 == text 则未改动，走 NotHandled 避免污染
            if (out == text) PasteResult.NotHandled else PasteResult.Text(out)
        } catch (e: QjsException) {
            // 任何脚本异常/超时/过大 → 上屏原文，由管线统计熔断
            Timber.w("ScriptPlugin ${manifest.id} failed: ${e.kind}, ${e.message}")
            PasteResult.NotHandled
        } catch (e: Throwable) {
            Timber.w(e, "ScriptPlugin ${manifest.id} host error")
            PasteResult.NotHandled
        }
    }

    /**
     * 成对输入：向脚本要「成对规则表」。
     *
     * 脚本约定：定义 `function pairRules(ctx)`，返回数组或 JSON 字符串。
     * 每条规则形如 `{open:"（", close:"）"}`，其余字段（caret/wrap/skip/noRepeatAfter）可选。
     *
     * 设计上刻意让脚本返回**静态规则表**而不是逐键回调：
     * 按键路径不能付跨沙箱的开销，规则只在设置变更时重算（宿主侧缓存）。
     *
     * 返回 null 表示不介入：没声明 KeyCommit、脚本没实现 pairRules、或执行出错。
     * 异常一律吞掉——成对输入是可选的锦上添花，绝不能因为它让打字卡住或崩掉。
     */
    override suspend fun pairRules(): String? {
        if (PluginHook.KeyCommit !in manifest.hooks) return null
        return try {
            val qjs = engine()
            val ctx = runCatching {
                val o = JSONObject()
                injectSettings(o)
                o.toString()
            }.getOrDefault("{}")
            val out = synchronized(qjs) {
                qjs.call("pairRules", "", ctx, SCRIPT_CALL_TIMEOUT_MS)
            }
            out.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
        } catch (e: QjsException) {
            Timber.w("ScriptPlugin ${manifest.id} pairRules failed: ${e.kind}, ${e.message}")
            null
        } catch (e: Throwable) {
            Timber.w(e, "ScriptPlugin ${manifest.id} pairRules host error")
            null
        }
    }

    private fun buildCtxJson(ctx: PasteContext): String {
        val o = JSONObject()
        o.put("isUrlField", ctx.isUrlField)
        o.put("isEmailField", ctx.isEmailField)
        o.put("isMultiline", ctx.isMultiline)
        if (ctx.targetPackage != null) o.put("targetPackage", ctx.targetPackage)
        // 注入插件自身声明的设置（宿主存储值；未设置时用 manifest 默认值）
        if (manifest.settings.isNotEmpty()) {
            val s = JSONObject()
            for (ps in manifest.settings) {
                s.put(ps.key, PluginHost.settingOf(manifest.id, ps.key, ps.defaultValue))
            }
            // 单次授权（额外赋权）：标记为 once 的设置项运行时强制置 true，
            // 这一次粘贴生效一次；粘贴后 PasteGateway 的 consumeOnceModes 清标记。
            val once = JSONObject()
            for (ps in manifest.settings) {
                if (PluginHost.isOnceMode(manifest.id, ps.key)) {
                    s.put(ps.key, "true") // 运行时强制开启这一次（额外赋权，不改存储）
                    once.put(ps.key, true)
                }
            }
            if (once.length() > 0) s.put("_once", once)
            o.put("settings", s)
        }
        // 注入用户自定义链接镜像映射（A→B），覆盖/追加内置 mirrorRules
        val customMirror = PluginHost.customMirror(manifest.id)
        if (customMirror.isNotEmpty()) {
            o.put("customMirror", JSONObject(customMirror))
        }
        // 注入插件存储数据（STORE 通道落盘的 store.json，如 AI 历史记录）。
        // 与 settings 同一原则：读不到/损坏一律置空数组，绝不让存储异常拖垮面板。
        o.put("store", readStoreJson())
        return o.toString()
    }

    /** 读插件目录 store.json → JSONArray（缺文件/坏 JSON 返回空数组）。 */
    private fun readStoreJson(): org.json.JSONArray {
        return runCatching {
            val f = java.io.File(
                org.fcitx.fcitx5.android.utils.appContext.filesDir,
                "plugins/${manifest.id}/store.json"
            )
            if (f.isFile) org.json.JSONArray(f.readText(Charsets.UTF_8)) else org.json.JSONArray()
        }.getOrDefault(org.json.JSONArray())
    }

    /**
     * 【连通性测试出口】调用插件脚本的 probe() 并跑完联网循环，返回纯文本报告。
     *
     * 设计原则：检测逻辑**完全由插件自己实现**（要打哪个地址、带什么头、怎么判断成功），
     * 宿主只负责两件事：注入当前设置 + 转发 net 指令。宿主不预设任何 API 形态，
     * 因此同一套能力对所有联网插件都适用，不是 AI 插件专属。
     *
     * 脚本约定（manifest action=panel 且声明 net）：
     *   function probe(ctx) → 返回 {type:"net",requests:[...]} 或直接返回
     *   {type:"grid",cells:[{text}]} / 纯字符串报告。
     * 循环与 panelModel 一致（最多 NET_ROUNDS_MAX 轮），并额外兜底：
     * 脚本没定义 probe() → 返回可读说明，而不是空结果。
     *
     * 安全性：只注入 settings（无剪贴板、无输入框内容），避免把用户文本发到测试请求里。
     */
    fun probe(): String? {
        if (manifest.action != "panel") return null
        return try {
            val qjs = engine()
            val ctx = runCatching {
                val o = org.json.JSONObject()
                injectSettings(o)
                o.toString()
            }.getOrDefault("{}")
            var cur = ctx
            var model: String? = null
            val maxRounds = if (manifest.netEnabled) NET_ROUNDS_MAX else 0
            for (round in 0..maxRounds) {
                val timeoutMs = if (manifest.netEnabled) PANEL_NET_CALL_TIMEOUT_MS else PANEL_CALL_TIMEOUT_MS
                val out = synchronized(qjs) {
                    qjs.call("probe", "", cur, timeoutMs)
                }.takeIf { it.isNotBlank() } ?: return "插件未实现 probe()，或 probe() 返回空。\n（manifest 声明菜单 type=probe 的插件需要定义 probe(ctx)）"
                val directive = if (manifest.netEnabled) NetForwarder.parseDirective(out) else null
                if (directive == null) { model = out; break }
                val netResponses = NetForwarder.execute(
                    org.fcitx.fcitx5.android.utils.appContext, manifest.id, directive,
                    NetForwarder.clampTimeout(manifest.netTimeoutMs),
                )
                cur = runCatching { mergeNetResponses(cur, netResponses) }.getOrDefault(cur)
                // 与 panelModel 同一套容量守卫：连通性测试也会把响应体回喂，
                // 响应一大同样 TOO_LARGE。口径同样必须按字节。
                if (utf8Bytes(cur) > NET_FEEDBACK_BUDGET_BYTES) {
                    cur = shrinkFeedback(cur)
                }
            }
            model
        } catch (e: Exception) {
            Timber.w("ScriptPlugin ${manifest.id} probe failed: ${e.message}")
            "连通性测试执行失败：" + (e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 【面板自绘出口】action=panel 的脚本插件调用宿主通用面板窗口时，产出声明式 UI 树 JSON。
     *
     * 脚本约定：定义全局函数  renderPanel(query: string, ctx: object): object 返回一段用
     * **宿主统一基础组件**（frame 模式）描述的 UI 树；宿主通用渲染器翻译成 View 并上屏。
     * 非 panel 插件返回 null。
     *
     * [query] 可选查询词（由宿主面板打开时注入，如当前输入框全文或词典搜索结果），
     * 脚本可据此生成动态内容。
     * [ctxJson] 附加上下文 JSON（当前仅面板插件自行输出 UI 树时使用，宿主不注入额外键）。
     *
     * 基础组件（v1，宿主通用，不含任何艺术字专用逻辑）：
     *   {type:"label", text, size?}
     *   {type:"grid", cols?, cells:[{text, commit?}]}      // commit 缺省 = text；点按上屏 commit
     *   {type:"tabs", tabs:[{label, body:<node>}]}          // 多分类：上排标签 + 下方 body
     *
     * 完全自由绘制属于预留许可（manifest 声明 ui:"free"），本轮不开放，返回 null。
     */
    fun panelModel(query: String? = null, ctxJson: String? = null): String? {
        if (manifest.action != "panel") return null
        if (manifest.ui == "free") return null // 自由绘制需另行申请许可，见 PluginStatus.kt
        return try {
            val qjs = engine()
            // ctx 构建：每一步独立兜底，**绝不让某个可选字段的异常拖垮 settings**。
            // 历史教训：早先用一个 runCatching 包住全部注入，searchDict 返回 null 导致
            // JSONArray(null) 抛 NPE，整块回退到原始 ctxJson（ACTION 路径下只有
            // {action}），settings 从此丢失 —— 插件读到空配置，把请求发去默认端点。
            val effCtx = runCatching {
                val o = if (ctxJson != null) org.json.JSONObject(ctxJson) else org.json.JSONObject()
                if (!o.has("query")) o.put("query", query ?: "")
                if (!o.has("results")) {
                    // searchDict 对无词典文件的插件返回 null；JSONArray(null) 会抛 NPE
                    o.put("results", org.json.JSONArray(searchDict(query ?: "") ?: "[]"))
                }
                o
            }.getOrElse {
                // 兜底：至少保住调用方传入的 ctx，不让它变成空对象
                runCatching { org.json.JSONObject(ctxJson ?: "{}") }.getOrDefault(org.json.JSONObject())
            }
            // settings 必须单独注入且不受上面失败影响 —— 它是插件运行的前提
            injectSettings(effCtx)
            // 插件存储数据（STORE 通道落盘的 store.json，如 AI 历史记录）：注入 ctx.store
            if (!effCtx.has("store")) {
                effCtx.put("store", readStoreJson())
            }
            if (!effCtx.has("clipboard")) {
                runCatching { recentClipboardForPanel() }.getOrNull()?.let { effCtx.put("clipboard", it) }
            }
            // 实验性：剪贴板图片（data URL，最多两张）。仅在插件设置了 clipboardImage 键时注入——
            // 读图要额外做解码+编码，没这个需求的插件（绝大多数）不该为它付延迟代价。
            if (!effCtx.has("clipboardImages") && PluginHost.settingOf(manifest.id, "clipboardImage", "false") == "true") {
                runCatching { clipboardImagesForPanel() }.getOrNull()?.takeIf { it.isNotEmpty() }
                    ?.let { list ->
                        effCtx.put("clipboardImages", org.json.JSONArray(list))
                        // 单值兼容：老脚本按字符串读 ctx.clipboardImage（取最新一张）
                        effCtx.put("clipboardImage", list[0])
                    }
            }
            var ctx = effCtx.toString()
            var model: String? = null
            // 联网插件（manifest 声明 net）：渲染循环——脚本可返回 {type:"net",requests:[...]}
            // 声明「需要请求」，宿主转发执行后把 netResponses 回喂 ctx 再渲染，
            // 直到产出正常 UI 树或轮次上限。插件全权配置 URL/头/体，宿主只转发。
            val maxNetRounds = if (manifest.netEnabled) NET_ROUNDS_MAX else 0
            var lastError: String? = null
            for (round in 0..maxNetRounds) {
                val timeoutMs = if (manifest.netEnabled) PANEL_NET_CALL_TIMEOUT_MS else PANEL_CALL_TIMEOUT_MS
                val out = runCatching {
                    synchronized(qjs) { qjs.call(PANEL_FUNCTION, query ?: "", ctx, timeoutMs) }
                }.getOrElse { e ->
                    // 单轮失败（脚本异常/超时/超限）不要静默变成「渲染失败」四个字：
                    // 记下原因，用可读错误屏告诉用户停在哪一步。
                    lastError = "第 ${round + 1} 轮渲染出错：" + explainEngineError(e)
                    null
                } ?: return panelError(lastError ?: "脚本返回空")
                if (!manifest.netEnabled) { model = out; break }
                val directive = NetForwarder.parseDirective(out)
                if (directive == null) { model = out; break } // 正常 UI 树，收工
                // net 指令：转发执行 → netResponses 回喂 ctx → 下一轮渲染
                // 取消判定用「线程是否被中断」而不是协程 Job：
                // panelModel 是同步函数，跑在 withContext(Dispatchers.Default) 里，
                // 拿不到调用方的 CoroutineScope。而协程被 cancel 时，withContext
                // 会中断承载它的线程——所以 Thread.interrupted() 就是最贴近的
                // 取消信号，而且是唯一能在纯阻塞代码里观察到的信号。
                // 注意必须用 Thread.interrupted()（消费标志）而不是 isInterrupted：
                // 消费掉可以避免这个中断标志泄漏到后续复用该线程的其他任务上。
                val netResponses = NetForwarder.execute(
                    org.fcitx.fcitx5.android.utils.appContext, manifest.id, directive,
                    NetForwarder.clampTimeout(manifest.netTimeoutMs),
                ) { Thread.interrupted() }
                ctx = runCatching {
                    mergeNetResponses(ctx, netResponses)
                }.getOrElse { e ->
                    lastError = "回喂网络结果失败：" + (e.message ?: e.javaClass.simpleName)
                    return panelError(lastError!!)
                }
                // 【容量守卫】引擎单次调用有输入上限，而每个响应体各自可到 1MB：
                // 三阶链路累积 3 个响应时会超限，qjs.call 直接抛 TOO_LARGE，
                // 外部只看到「面板渲染失败」——这就是「联网一开就撑爆」的真身。
                //
                // ⚠️ 必须按**字节**判断，不能按字符：引擎比的是 UTF-8 字节数，
                // 而中文一个字 3 字节。早先这里用「字符数 1.6M」做预算，
                // 折合 4.8MB，是当时 2MB 上限的 2.3 倍——守卫形同虚设。
                // 再加上 JSON 转义的膨胀（响应体本身是 JSON，嵌入 ctx 时每个
                // 引号都要多一个反斜杠），实际体积还要再翻近一倍。
                if (utf8Bytes(ctx) > NET_FEEDBACK_BUDGET_BYTES) {
                    ctx = shrinkFeedback(ctx)
                }
            }
            // 走完所有轮次仍只要 net：不能再返回 null（UI 只会显示「面板渲染失败」，
            // 用户完全看不出「是轮次用完了」）。给出可读诊断，指明最后一个请求与失败码。
            if (model == null && manifest.netEnabled) {
                model = panelError(
                    "渲染轮次已用完（$maxNetRounds 轮）。插件每一轮都在请求网络，没有来得及产出界面。\n" +
                        "常见原因：某个请求超时/被拒后插件仍继续下一步。",
                    directiveDigest = ctx
                )
            }
            model
        } catch (e: Exception) {
            Timber.w("ScriptPlugin ${manifest.id} renderPanel failed: ${e.message}")
            null
        }
    }

    /**
     * 收缩回喂上下文，直到**字节数**落进引擎可接受范围。
     *
     * 为什么是字节：引擎 `QjsEngine.call` 用 `getBytes(UTF_8).length` 比较
     * `DEFAULT_MAX_INPUT_BYTES`，中文 1 字 3 字节。之前按字符判断，160 万字符
     * 折合 4.8MB，远超上限，守卫从来没真正生效过。
     *
     * 收缩阶梯（一级不够就下一级，任何一级达标即停）：
     *  1. 历史响应体截到 [NET_STALE_BODY_KEEP]——脚本当前只需要末尾那个响应，
     *     早期响应只用于结果页展示「命中几条/失败提示」，截短不影响主流程；
     *  2. 末尾响应体截到 256K（一般足够解析 JSON 前段、错误信息与答案主体）；
     *  3. 末尾响应体截到 64K；
     *  4. 末尾响应体截到 [NET_STALE_BODY_KEEP]——最后兜底，仍能给出错误提示。
     *
     * **绝不整体丢弃响应**：丢掉的话脚本会当成「这一步没做」，重复发请求直到轮次耗尽。
     * 哪怕响应体被截成摘要，`id` 与 `status` 都完整保留，脚本的状态机照样能推进。
     */
    private fun shrinkFeedback(ctxJson: String): String {
        return runCatching {
            val root = org.json.JSONObject(ctxJson)
            val arr = root.optJSONArray("netResponses") ?: return ctxJson
            if (arr.length() == 0) return ctxJson

            // 阶梯 1：所有历史响应（除最后一个）统一截短
            for (i in 0 until arr.length() - 1) {
                clipBody(arr.optJSONObject(i), NET_STALE_BODY_KEEP, "（历史响应已截断）")
            }
            var out = root.toString()
            if (utf8Bytes(out) <= NET_FEEDBACK_BUDGET_BYTES) return out

            // 阶梯 2~4：逐步压缩末尾那个响应
            val last = arr.optJSONObject(arr.length() - 1)
            for (keep in intArrayOf(256 * 1024, 64 * 1024, NET_STALE_BODY_KEEP)) {
                clipBody(last, keep, "（响应过大已截断，正文 $keep 字以内）")
                out = root.toString()
                if (utf8Bytes(out) <= NET_FEEDBACK_BUDGET_BYTES) return out
            }

            // 阶梯 5：极端情况——响应体全空也超限（历史条目太多），
            // 只保留最后一条，并把它的正文留成极短摘要。
            val onlyLast = org.json.JSONObject()
            for (key in root.keys()) {
                if (key != "netResponses") onlyLast.put(key, root.opt(key))
            }
            clipBody(last, 512, "（响应过大已截断）")
            onlyLast.put("netResponses", org.json.JSONArray().put(last))
            onlyLast.toString()
        }.getOrDefault(ctxJson)
    }

    /**
     * 把本轮新拿到的网络响应**追加**到已有 netResponses 后面，而不是覆盖。
     *
     * 【为什么必须累积】插件侧的状态机是按响应 id 回看历史的：
     *   收到 id="search" → 搜索已完成，去发 AI 请求；
     *   收到 id="ai"     → AI 已完成，渲染结果页。
     * 而结果页要同时展示「检索词 / 命中几条 / 来源清单 / 原始检索内容」，
     * 这些全都要回查那个**早已过去**的 search 响应。
     *
     * 早先这里是 `put("netResponses", JSONArray(本轮结果))`——每轮直接覆盖。
     * 于是走到结果页那一轮，ctx 里只剩最后一条 ai 响应，searchResp 恒为 null：
     * 用户看到的是「联网：已开启（本轮无搜索响应）」「没有命中 N 条」
     * 没有来源页、没有检索结果页——但 AI 的回答里明明用上了检索内容
     * （那是在 AI 请求那一轮就拼进 prompt 的）。这就是「有结果却显示无搜索」。
     *
     * 累积本身是设计意图：[shrinkFeedback] 的阶梯 1 就是「所有历史响应
     * （除最后一个）统一截短」，说明作者本来就预期历史存在。
     *
     * 容量问题由调用方的 [shrinkFeedback] 兜住（按字节收缩，绝不再整体丢弃）。
     */
    private fun mergeNetResponses(ctxJson: String, freshJson: String): String {
        val root = org.json.JSONObject(ctxJson)
        val fresh = org.json.JSONArray(freshJson)
        val merged = root.optJSONArray("netResponses")?.let { org.json.JSONArray(it.toString()) }
            ?: org.json.JSONArray()
        for (i in 0 until fresh.length()) {
            fresh.opt(i)?.let { merged.put(it) }
        }
        return root.put("netResponses", merged).toString()
    }

    /** 把响应对象的 body 截到 keep 字符，并标注截断原因（不动 id/status，状态机靠它们推进） */
    private fun clipBody(resp: org.json.JSONObject?, keep: Int, note: String) {
        if (resp == null) return
        val body = resp.optString("body", "")
        if (body.length > keep) {
            resp.put("body", body.take(keep) + "\n…" + note)
        }
    }

    /** UTF-8 字节数：与 QjsEngine 的限额口径一致（中文 3 字节，不是 1 字符） */
    private fun utf8Bytes(s: String): Int {
        // 先用字符数做快速上界判断：ASCII 每字符 1 字节，是字节数的下界
        var bytes = 0
        for (ch in s) {
            val c = ch.code
            bytes += when {
                c < 0x80 -> 1
                c < 0x800 -> 2
                c < 0x10000 -> 3
                else -> 4
            }
        }
        return bytes
    }

    /** 把引擎异常翻译成人能看懂的一句话。
     *  原始消息形如 `TOO_LARGE: input 2451234/8388608`，直接摆给用户毫无意义——
     *  用户需要知道的是「为什么会这样、我该做什么」。 */
    private fun explainEngineError(e: Throwable): String {
        val raw = e.message ?: e.javaClass.simpleName
        if (e is QjsException) {
            return when (e.kind) {
                QjsException.Kind.TOO_LARGE ->
                    "传给脚本的数据太大（$raw）。\n已按字节预算收缩过仍超限，说明单次响应体过长。\n可减少搜索条数，或改用回复更短的模型。"
                QjsException.Kind.TIMEOUT ->
                    "脚本执行超时（$raw）。插件这一轮做的事太多，通常是响应体很大时的 JSON 解析。"
                QjsException.Kind.OOM ->
                    "脚本内存不足（$raw）。响应体过大，无法完整解析。"
                QjsException.Kind.SCRIPT ->
                    "脚本自身抛错（$raw）。"
                QjsException.Kind.BAD_RESULT ->
                    "脚本返回值不是字符串（$raw）。"
                QjsException.Kind.INTERRUPTED ->
                    "脚本被中断（$raw）。"
                QjsException.Kind.CLOSED ->
                    "引擎已关闭（$raw）。重新打开面板再试。"
                else -> raw
            }
        }
        return raw
    }

    /**
     * 渲染失败时的可读错误屏（JSON UI 树），代替原来返回 null 导致的「面板渲染失败」。
     *
     * 为什么要有：渲染循环任何一环失败都只返回 null，宿主面板只能显示「面板渲染失败」
     * 四个字——用户看不出是超时、被拒、轮次不够还是脚本报错，只能靠关掉功能去猜。
     * 把失败原因、已完成的请求摘要一起显示出来，才具备可诊断性。
     */
    private fun panelError(message: String, directiveDigest: String? = null): String {
        val cells = org.json.JSONArray()
        cells.put(org.json.JSONObject().put("text", "⚠️ " + message).put("commit", ""))
        // 已发出的请求摘要：状态码 + 目标，帮助判断卡在哪一步（不含请求体/密钥）
        val digest = directiveDigest?.let { runCatching {
            val arr = org.json.JSONObject(it).optJSONArray("netResponses") ?: return@runCatching emptyList<String>()
            (0 until arr.length()).mapNotNull { i ->
                val r = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = r.optString("id", "?")
                val st = r.optInt("status", -999)
                val err = r.optString("error", "")
                if (st == -999) null else "· $id → " + if (st == 0) "网络失败 " + err else "HTTP $st"
            }
        }.getOrDefault(emptyList()) } ?: emptyList()
        if (digest.isNotEmpty()) {
            cells.put(org.json.JSONObject().put("text", "已完成的请求：").put("commit", ""))
            digest.forEach { line ->
                cells.put(org.json.JSONObject().put("text", "  " + line.take(120)).put("commit", ""))
            }
        }
        cells.put(org.json.JSONObject().put("text", "← 关闭面板重开可返回功能列表").put("commit", ""))
        return org.json.JSONObject()
            .put("type", "grid").put("cols", 1).put("cells", cells)
            .toString()
    }

    /**
     * 最近 10 分钟内的剪贴板文本（面板 ctx.clipboard 用）：**按时间顺序、全部**，不只最新一条。
     * - 时间顺序：从早到晚用 "\n" 连接，让 AI 看到「先复制了什么、后复制了什么」的先后关系；
     * - 全部：只要在 [CLIPBOARD_WINDOW_MS] 窗口内就带上，不按条数截断——
     *   用户连续复制多段内容再让 AI 分析，是这个功能最自然的用法；
     * - 排除：敏感（密码标记）条目、图片条目、空文本一律不注入；
     * - 总量上限 [CLIPBOARD_MAX_CHARS]（超长时保留**最近**的部分，旧的先丢：
     *   越晚复制的内容越可能是当前要处理的对象）；
     * - 历史为空/不可用时，退回系统剪贴板（无时间戳，只能给内容）。
     */
    private fun recentClipboardForPanel(): String? = runCatching {
        val mgr = org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
        val now = System.currentTimeMillis()
        // getAllByTimeDesc() 是「新→旧」；取窗口内全部后 reverse 成「旧→新」
        val items = kotlinx.coroutines.runBlocking { mgr.getAllByTimeDesc() }
            .filter { !it.sensitive && !it.type.startsWith("image/") && it.text.isNotBlank() }
            .filter { (now - it.timestamp) in 0..CLIPBOARD_WINDOW_MS }
            .asReversed()
        if (items.isNotEmpty()) {
            // 从最新往回收，保证超长时丢的是最旧的那条（当前要处理的通常是最后复制的）
            val kept = ArrayList<String>()
            var total = 0
            for (i in items.indices.reversed()) {
                val t = items[i].text
                if (total + t.length > CLIPBOARD_MAX_CHARS && kept.isNotEmpty()) break
                kept.add(if (t.length > CLIPBOARD_MAX_CHARS) t.take(CLIPBOARD_MAX_CHARS) else t)
                total += t.length
            }
            return@runCatching kept.asReversed().joinToString("\n\n").ifBlank { null }
        }
        // 历史为空：读系统剪贴板（无时间戳；密码框无法识别，交由用户注意）
        val cm = org.fcitx.fcitx5.android.utils.appContext
            .getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.primaryClip?.getItemAt(0)?.coerceToText(org.fcitx.fcitx5.android.utils.appContext)?.toString()
            ?.takeIf { it.isNotBlank() }?.take(CLIPBOARD_MAX_CHARS)
    }.getOrNull()

    /**
     * 最近剪贴板图片（面板 ctx.clipboardImage / clipboardImages 用，**实验性**）：
     * 最多取 [CLIPBOARD_IMAGE_MAX_COUNT] 张（识图要多图对比），每张缩到长边
     * [CLIPBOARD_IMAGE_MAX_EDGE]、JPEG 质量 [CLIPBOARD_IMAGE_QUALITY]，输出 data URL。
     *
     * 【为什么是 data URL 而不是路径】插件脚本没有文件系统访问，也没有
     * base64 能力（QuickJS 里没有 btoa/atob，也没有读文件 API）。要在
     * 「vision 模型读图 / 图生图」这类请求体里塞图片，script 侧唯一能拼的
     * 形式就是 data URL 字符串——放进 `image_url.url` 字段即可。
     *
     * 【为什么最多两张】vision 上下文里图片是按张计费的；面板 UI 上两张
     * 缩略图 + 开关也刚好铺得下。更多张的批量识别属于另一个产品形态。
     * base64 体积两 ×（1024px q80 ≈ 150KB → 200KB）仍在引擎输入预算内。
     *
     * 【异常一律吞掉】读图/解码/编码任意一步失败都跳过该张——
     * 图片是增值能力，不能因为剪贴板里躺着半张坏图就让整个面板渲染不出来。
     */
    private fun clipboardImagesForPanel(): List<String> = runCatching {
        val mgr = org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
        val now = System.currentTimeMillis()
        val entries = kotlinx.coroutines.runBlocking { mgr.getAllByTimeDesc() }
            .filter {
                !it.sensitive && it.type.startsWith("image/") &&
                    !it.imagePath.isNullOrBlank() &&
                    (now - it.timestamp) in 0..CLIPBOARD_WINDOW_MS
            }
            .take(CLIPBOARD_IMAGE_MAX_COUNT)
        entries.mapNotNull { e ->
            val f = java.io.File(e.imagePath!!)
            if (f.isFile) bitmapToDataUrl(f) else null
        }
    }.getOrDefault(emptyList())

    /**
     * 图片文件 → 缩放后的 JPEG data URL。
     *
     * 两段式采样：先用 inJustDecodeBounds 只读尺寸算出 inSampleSize（避免把
     * 几千万像素的原图整个解进内存触发 OOM），再按需精确缩放。
     */
    private fun bitmapToDataUrl(file: java.io.File): String? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= CLIPBOARD_IMAGE_MAX_EDGE ||
            bounds.outHeight / (sample * 2) >= CLIPBOARD_IMAGE_MAX_EDGE
        ) {
            sample *= 2
        }
        val decoded = android.graphics.BitmapFactory.decodeFile(
            file.absolutePath,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return@runCatching null
        val maxEdge = maxOf(decoded.width, decoded.height)
        val scaled = if (maxEdge > CLIPBOARD_IMAGE_MAX_EDGE) {
            val ratio = CLIPBOARD_IMAGE_MAX_EDGE.toFloat() / maxEdge
            android.graphics.Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * ratio).toInt().coerceAtLeast(1),
                (decoded.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            decoded
        }
        val out = java.io.ByteArrayOutputStream()
        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, CLIPBOARD_IMAGE_QUALITY, out)
        if (scaled !== decoded) scaled.recycle()
        decoded.recycle()
        val base64 = android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
        "data:image/jpeg;base64,$base64"
    }.getOrNull()

    /** 把插件自身声明的设置注入 ctx JSON（与粘贴通道 buildCtxJson 同源逻辑）。 */
    private fun injectSettings(o: org.json.JSONObject) {
        if (manifest.settings.isEmpty()) return
        val s = org.json.JSONObject()
        for (ps in manifest.settings) {
            s.put(ps.key, PluginHost.settingOf(manifest.id, ps.key, ps.defaultValue))
        }
        // 单次授权：标记为 once 的设置项运行时强制置 true（额外赋权生效这一次，不改存储），
        // 并附上 "_once":true 供 JS 显示「⚡单次」状态。粘贴后 consumeOnceModes 清标记。
        val once = org.json.JSONObject()
        for (ps in manifest.settings) {
            if (PluginHost.isOnceMode(manifest.id, ps.key)) {
                s.put(ps.key, "true") // 运行时强制开启这一次（额外赋权）
                once.put(ps.key, true)
            }
        }
        if (once.length() > 0) s.put("_once", once)
        o.put("settings", s)
    }

    /**
     * 【宿主侧词典搜索】dict.txt 首次查询时懒构建为 SQLite（dict.db）缓存，
     * 之后全部走索引点查/前缀查，毫秒级；不再每次全扫 108 万行。
     *
     * 命中策略（按序，够了就停）：
     *  1. 精确点查：word = ?（主键 B-tree）
     *  2. 前缀匹配：word LIKE 'q%'（走索引，ASCII 大小写不敏感，英文 zz/ZZ 都能中）
     *  3. 子串兜底：word LIKE '%q%'（全扫但 LIMIT 提前停，仅短 query 用）
     *  4. 释义反查（插件 manifest 声明 dict.defSearch=true 时启用）：
     *     def LIKE '%q%' 且释义含中文（输入释义关键词也能找到词条；
     *     纯拼音释义被排除，避免拼音串刷屏）
     * 长文本（>8 字符，如输入框全文）：最大正向匹配——逐位置尝试 1..6 长度点查，
     * 收集输入框里出现的词条（O(文本长×6) 点查，毫秒级）。
     *
     * 返回 JSON 数组 [{word, def}]。query 为空 → 空数组。无 dict.txt → null。
     */
    fun searchDict(query: String, maxResults: Int = 20): String? {
        if (dictFiles.isEmpty()) return null
        if (query.isBlank()) return "[]"
        val db = ensureDictDb() ?: return "[]"
        val q = query.trim()
        return runCatching {
            val out = org.json.JSONArray()
            val seen = java.util.HashSet<String>()
            // 长文本（输入框全文）：最大正向匹配找词条
            if (q.length > 8) {
                scanTextMatches(db, q, out, seen, maxResults)
                return@runCatching out.toString()
            }
            // 短 query：精确 → 前缀 → 子串 → 释义反查
            addExact(db, q, out, seen, maxResults)
            if (out.length() < maxResults) addPrefix(db, q, out, seen, maxResults)
            if (out.length() < maxResults && q.length <= 6) {
                addSubstring(db, q, out, seen, maxResults)
            }
            if (out.length() < maxResults && manifest.dictDefSearch) {
                addDefReverse(db, q, out, seen, maxResults)
            }
            out.toString()
        }.getOrNull() ?: "[]"
    }

    // ===== 词典 SQLite 缓存（懒构建一次，之后直开）=====

    @Volatile
    private var dictDb: SQLiteDatabase? = null
    @Volatile
    private var dictDbBuilding = false
    private val dictDbLock = Any()

    private fun ensureDictDb(): SQLiteDatabase? {
        if (dictFiles.isEmpty()) return null
        dictDb?.let { return it }
        synchronized(dictDbLock) {
            dictDb?.let { return it }
            val dbFile = File(dictFiles[0].parentFile, "dict.db")
            // 缓存失效：任一 dict_*.txt 比 dict.db 新（如插件升级带新词条）→ 删旧重建，
            // 否则用户更新插件后旧缓存仍被直开，新词条查不到。
            if (dbFile.exists() && dictFiles.any { it.lastModified() > dbFile.lastModified() }) {
                runCatching { dictDb?.close() }
                dictDb = null
                dbFile.delete()
            }
            if (dbFile.exists() && dbFile.length() > 0) {
                return runCatching {
                    SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
                        .also { dictDb = it }
                }.getOrNull()
            }
            if (dictDbBuilding) return null // 另一线程构建中，稍后重试
            dictDbBuilding = true
            return try {
                buildDictDb(dictFiles, dbFile)
            } catch (e: Exception) {
                Timber.w("ScriptPlugin ${manifest.id} buildDictDb failed: ${e.message}")
                null
            } finally {
                dictDbBuilding = false
            }
        }
    }

    /** 从全部 dict_*.txt 流式构建 dict.db（TEXT 列 + 主键 B-tree，事务批量插入） */
    private fun buildDictDb(srcs: List<File>, dst: File): SQLiteDatabase? {
        Timber.i("ScriptPlugin ${manifest.id} building dict.db from ${srcs.size} file(s)...")
        val write = SQLiteDatabase.openOrCreateDatabase(dst, null)
        try {
            write.execSQL("CREATE TABLE IF NOT EXISTS dict(word TEXT PRIMARY KEY, def TEXT) WITHOUT ROWID")
            val stmt = write.compileStatement("INSERT OR IGNORE INTO dict VALUES (?,?)")
            var count = 0
            write.beginTransaction()
            try {
                for (src in srcs) {
                    src.bufferedReader(Charsets.UTF_8).use { r ->
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.isEmpty()) continue
                            val tab = line.indexOf('\t')
                            if (tab <= 0) continue
                            stmt.bindString(1, line.substring(0, tab))
                            stmt.bindString(2, line.substring(tab + 1))
                            stmt.executeInsert()
                            count++
                            if (count % 5000 == 0) {
                                write.setTransactionSuccessful()
                                write.endTransaction()
                                write.beginTransaction()
                            }
                        }
                    }
                }
                write.setTransactionSuccessful()
            } finally {
                write.endTransaction()
            }
            stmt.close()
            write.close()
            Timber.i("ScriptPlugin ${manifest.id} dict.db built: $count rows")
        } catch (e: Exception) {
            write.close()
            dst.delete()
            throw e
        }
        dictDb?.let { return it }
        return runCatching {
            SQLiteDatabase.openDatabase(dst.path, null, SQLiteDatabase.OPEN_READONLY)
                .also { dictDb = it }
        }.getOrNull()
    }

    fun closeDictDb() {
        synchronized(dictDbLock) {
            dictDb?.close()
            dictDb = null
        }
    }

    /** 精确点查 */
    private fun addExact(
        db: SQLiteDatabase, q: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
    ) {
        if (out.length() >= max) return
        db.rawQuery("SELECT word, def FROM dict WHERE word = ?", arrayOf(q)).use { c ->
            if (c.moveToFirst() && !seen.contains(c.getString(0))) {
                seen.add(c.getString(0))
                out.put(org.json.JSONObject().put("word", c.getString(0)).put("def", c.getString(1)))
            }
        }
    }

    /** 前缀匹配（LIKE 走索引，ASCII 大小写不敏感） */
    private fun addPrefix(
        db: SQLiteDatabase, q: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
    ) {
        if (out.length() >= max) return
        val pat = escapeLike(q) + "%"
        db.rawQuery("SELECT word, def FROM dict WHERE word LIKE ? ESCAPE '\\' LIMIT ?",
            arrayOf(pat, max.toString())).use { c ->
            while (c.moveToNext() && out.length() < max) {
                val w = c.getString(0)
                if (seen.add(w)) {
                    out.put(org.json.JSONObject().put("word", w).put("def", c.getString(1)))
                }
            }
        }
    }

    /** 子串兜底（仅短 query；全扫但 LIMIT 提前停） */
    private fun addSubstring(
        db: SQLiteDatabase, q: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
    ) {
        if (out.length() >= max) return
        val pat = "%" + escapeLike(q) + "%"
        db.rawQuery("SELECT word, def FROM dict WHERE word LIKE ? ESCAPE '\\' LIMIT ?",
            arrayOf(pat, max.toString())).use { c ->
            while (c.moveToNext() && out.length() < max) {
                val w = c.getString(0)
                if (seen.add(w)) {
                    out.put(org.json.JSONObject().put("word", w).put("def", c.getString(1)))
                }
            }
        }
    }

    /** 释义反查：def LIKE '%q%'，仅收含中文的释义（排除纯拼音），全扫 LIMIT 提前停 */
    private fun addDefReverse(
        db: SQLiteDatabase, q: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
    ) {
        if (out.length() >= max) return
        val pat = "%" + escapeLike(q) + "%"
        // 逐行过滤：跳过纯拼音/纯 ASCII 释义（frost 词库大量词条 def 仅为拼音串），
        // 放宽扫描上限为 max*5 行，凑满 max 条含中文释义即停
        db.rawQuery("SELECT word, def FROM dict WHERE def LIKE ? ESCAPE '\\'", arrayOf(pat)).use { c ->
            var scanned = 0
            while (c.moveToNext() && out.length() < max && scanned < max * 5) {
                scanned++
                val w = c.getString(0)
                val d = c.getString(1) ?: ""
                // 跳过纯拼音/纯 ASCII 释义（frost 词库大量词条 def 仅为拼音串）
                val hasChinese = d.any { it.code >= 0x4E00 && it.code <= 0x9FFF }
                if (!hasChinese) continue
                if (seen.add(w)) {
                    out.put(org.json.JSONObject().put("word", w).put("def", d))
                }
            }
        }
    }

    /** 长文本最大正向匹配：逐位置尝试 1..6 长度点查，收集输入框中出现的词条 */
    private fun scanTextMatches(
        db: SQLiteDatabase, text: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
    ) {
        val n = text.length
        // 限制扫描长度：全文过长只取前 300 字符，避免点查过多
        val limit = minOf(n, 300)
        var i = 0
        while (i < limit && out.length() < max) {
            var matched = false
            val maxLen = minOf(6, limit - i)
            var l = maxLen
            while (l >= 1 && !matched) {
                val sub = text.substring(i, i + l)
                if (!seen.contains(sub)) {
                    db.rawQuery("SELECT word, def FROM dict WHERE word = ?", arrayOf(sub)).use { c ->
                        if (c.moveToFirst()) {
                            val w = c.getString(0)
                            if (seen.add(w)) {
                                out.put(org.json.JSONObject().put("word", w).put("def", c.getString(1)))
                            }
                            matched = true
                        }
                    }
                }
                l--
            }
            i += if (matched) l + 1 else 1
        }
    }

    /** LIKE 模式转义：% _ \ 前缀加反斜杠 */
    private fun escapeLike(s: String): String {
        val sb = StringBuilder(s.length + 4)
        for (ch in s) {
            when (ch) {
                '%', '_', '\\' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    companion object {
        // 数据全局变量随源码一次 load：687KB pinyin + 1.19MB data 解析耗时较长，
        // 首次加载放宽到 8s（仅一次，后续 call 复用引擎不再 load）。
        private const val SCRIPT_LOAD_TIMEOUT_MS = 8000
        private const val SCRIPT_CALL_TIMEOUT_MS = 50
        private const val PANEL_CALL_TIMEOUT_MS = 50
        /** 面板插件单次调用的**输入**上限（UTF-8 字节）。
         *  引擎默认 2MB 是按「粘贴一段剪贴板」估的；面板联网插件不同——
         *  它要把搜索响应体、AI 响应体一起当 ctx 传进去，单个响应体本身就能
         *  到几 MB。默认 2MB 一开联网就必然 TOO_LARGE。
         *  放宽到 8MB：足够容纳「一个完整 AI 回答 + 若干搜索摘要」，
         *  同时有 [NET_FEEDBACK_BUDGET_BYTES] 的 80% 水位在下面兜着，
         *  不会真的让脚本吃满。 */
        private const val PANEL_INPUT_LIMIT_BYTES = 8 * 1024 * 1024
        /** 联网插件 net 指令→回喂→再渲染的最大轮次（防 net→net 死循环）。
         *  必须容纳插件的最长链路 + 余量：AI 助手是「改写→搜索→问答→渲染」4 轮，
         *  原来给 3（for 0..3 也是 4 轮）零余量——任何一步多耗一轮就撑爆，
         *  表现为「面板渲染失败」。给到 5 留出 2 轮余量；循环本身仍受
         *  请求数限额/超时约束，不会变成无限循环。 */
        private const val NET_ROUNDS_MAX = 5
        /** 联网插件面板求值超时。
         *  原来 2s 是按「解析单个 1MB 响应」估的；现在回喂里可能带多个响应体，
         *  且插件要做 JSON 解析 + 拼接提示词，2s 在低端机上会擦边超时，
         *  超时同样表现为「面板渲染失败」。放宽到 4s（仍远小于单请求 15s 超时）。 */
        private const val PANEL_NET_CALL_TIMEOUT_MS = 4000
        /** 回喂上下文（ctx JSON）的**字节**预算。
         *  口径必须与引擎一致：`QjsEngine.call` 用 `getBytes(UTF_8).length` 比
         *  `DEFAULT_MAX_INPUT_BYTES`。早先这里写成「1_600_000 字符」，
         *  中文折合 4.8MB，是当时 2MB 上限的 2.3 倍——守卫形同虚设，
         *  这就是「搜索内容一大就渲染失败」的真正原因。
         *  现在取引擎上限的 80%（[ScriptPlugin.PANEL_INPUT_LIMIT_BYTES] 的 0.8），
         *  留 20% 给 JSON 转义膨胀（响应体本身是 JSON，嵌进 ctx 时每个引号
         *  都要多一个反斜杠）与 ctx 其余字段。 */
        private val NET_FEEDBACK_BUDGET_BYTES =
            (PANEL_INPUT_LIMIT_BYTES * 0.8).toInt()
        /** 非当前步骤的响应体截断长度（超过即截成摘要） */
        private const val NET_STALE_BODY_KEEP = 2000
        /** 面板剪贴板注入：只收 10 分钟内复制的文本（更新的才可能是当前处理对象） */
        private const val CLIPBOARD_WINDOW_MS = 10L * 60 * 1000
        /** 面板剪贴板注入：10 分钟内全部文本的**总量**上限。
         *  原来 4K 是按「只取最新一条」设的，现在要带多段上下文，4K 太紧；
         *  放到 32K（AI 请求体上限 2MB，32K 字符约 96KB UTF-8，安全）。
         *  超限时丢最旧的条目，保留最近的。 */
        private const val CLIPBOARD_MAX_CHARS = 32 * 1024

        /**
         * 实验性读图通道：注入 ctx.clipboardImage 时，图片长边缩到多少像素。
         *
         * 1024 是多数 vision 模型的实用上限附近：再大对识别没有实质帮助，
         * 却按平方级增加 base64 体积（1024² JPEG q80 约 100~200KB → base64 后 130~270KB），
         * 而这个字符串要经 QuickJS 输入预算（8MB）、再拼进请求体（上限 2MB）。
         */
        private const val CLIPBOARD_IMAGE_MAX_EDGE = 1024

        /** 实验性读图通道：一次最多注入几张剪贴板图片（识图要两张对比；更多张留给未来） */
        private const val CLIPBOARD_IMAGE_MAX_COUNT = 2

        /** JPEG 编码质量：80 是视觉无损与体积的常用折中。 */
        private const val CLIPBOARD_IMAGE_QUALITY = 80
        /** 脚本出口函数名（固定约定，见 meng-qjs README） */
        const val ENTRY_FUNCTION = "transform"
        /** 面板自绘出口函数名（action=panel 时宿主调用） */
        const val PANEL_FUNCTION = "renderPanel"

        /** 从目录加载脚本插件；缺 manifest.json 或 plugin.js、type!=script 返回 null */
        fun from(dir: File): ScriptPlugin? {
            if (!dir.isDirectory) return null
            val mf = File(dir, "manifest.json")
            if (!mf.exists()) return null
            val manifest = MengPackage.parseManifest(mf.readText()) ?: return null
            if (manifest.type != "script") return null
            val script = File(dir, "plugin.js")
            if (!script.exists() || script.length() == 0L) return null
            val rulesFile = File(dir, "rules.json")
            val rulesText = if (rulesFile.exists()) rulesFile.readText() else null
            val pinyinFile = File(dir, "pinyin.json")
            val pinyinText = if (pinyinFile.exists()) pinyinFile.readText() else null
            val dataFile = File(dir, "data.json")
            val dataText = if (dataFile.exists()) dataFile.readText() else null
            // 词典分类文件不整读：ScriptPlugin 只持 File 引用，宿主侧按需查询。
            // 支持 dict.txt + dict_*.txt 多分类文件（用户「分类储存，不单文件」需求），
            // 排序保证构建顺序稳定（dict.txt 优先，其余按名序）。
            val dictFiles = dir.listFiles { f -> f.isFile && f.name.matches(Regex("^dict[^/]*\\.txt$")) }
                ?.sortedBy { it.name } ?: emptyList()
            return ScriptPlugin(
                manifest = manifest,
                scriptSource = script.readText(),
                rulesJson = rulesText,
                pinyinJson = pinyinText,
                dataJson = dataText,
                dictFiles = dictFiles,
            )
        }
    }
}