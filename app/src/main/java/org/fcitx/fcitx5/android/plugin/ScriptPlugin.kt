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
    /** 可选词典分类文件（dict.txt / dict_*.txt，宿主侧流式按需查询，不整读进堆；空则无词典）
     *
     * 【为什么是 var 且带目录】词典文件可能在插件加载**之后**才出现：
     * LUADICT 通道会在运行时把 Rime lua 数据转成 dict_*.txt 落进插件目录
     * （如万象车牌 → dict_car.txt）。若把加载时的 listFiles 结果存成 val 快照，
     * 之后新写的文件永远查不到——车牌导入成功但搜不出东西，就是这个原因。
     * 这里保留目录 + 加载时快照，查询前用 [refreshDictFiles] 现扫一次。 */
    private var dictFiles: List<File>,
    /** 词典所在目录（插件自己的目录）；运行时重扫文件用 */
    private val dictDir: File?,
) : Plugin, PasteTransformHook, KeyCommitHook, KeySoundHook, TtsSourceHook {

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
            // 【装载期入口校验】旧入口已删除，插件必须导出 `meng.invoke`。
            //
            // 为什么校验放在这里而不是安装时：安装只解 zip，不跑脚本；脚本能不能
            // 跑起来只有 load 完才知道。放在 engine() 里，代价是每次建引擎多一次
            // 极短的 call（__meng_probe__ 只做一个 typeof），换来的是「不合格插件
            // 在第一次真正使用时就报出人话的错误」，而不是面板白屏 + 一句
            // 「result is not a string」。
            //
            // probe 返回 '1'/'0'，不是布尔——引擎要求结果必须是字符串。
            val hasInvoke = runCatching {
                qjs.call(PROBE_INVOKE_SCRIPT, "", "{}", INVOKE_PROBE_TIMEOUT_MS)
            }.getOrNull()?.trim() == "1"
            if (!hasInvoke) {
                runCatching { qjs.close() }
                throw IllegalStateException(
                    "插件 ${manifest.id} 未导出统一入口 meng.invoke(payload)，" +
                        "不符合插件接口 v$PLUGIN_API_VERSION 要求。请更新插件包。"
                )
            }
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
        // 公共库分两段拼接，理由见 PluginRuntimeLib.MOUNT 的注释：
// SOURCE 在源码前只算出 lib（插件顶层就能用 meng.ui.*）；
// MOUNT 在源码后才挂到全局 meng（否则会覆盖插件的 function meng 声明）。
        sb.append(PluginRuntimeLib.SOURCE).append("\n")
        sb.append(scriptSource)
        // 返回值序列化包装：引擎 call 只接受字符串结果（native 层
        // "result is not a string"），而 panel/probe/tts 三种 action 的返回值
        // 天然是 JS 对象。统一包一层自动 JSON.stringify，宿主侧直接消费 JSON 字符串。
        //
        // 【为什么作用域是 panel 型或 Tts 型】面板插件的返回是 UI 树对象；
        // TTS 插件的返回是 {url,headers} 对象。两者之外（粘贴变换等）返回
        // 纯文本，wrap 内部按 payload.action 判断后原样透传，不受影响。
        if (manifest.action == "panel" || PluginHook.Tts in manifest.hooks) {
            sb.append(
                "\n// 【为什么先写 var 声明】宿主 load 带 JS_EVAL_FLAG_STRICT，strict mode\n" +
                "// 下给未声明变量赋值会抛 ReferenceError（同 PluginRuntimeLib 里 meng 那处）。\n" +
                "// 这里少一行 var，load 就整体失败，症状是所有面板插件一起「面板渲染失败」。\n" +
                "var __meng_panel_wrap__;\n" +
                "if (typeof __meng_panel_wrap__ === 'undefined') {\n" +
                "  __meng_panel_wrap__ = 1;\n" +
                "  // 插件定义 meng.invoke(payload)。action=panel/probe 时要自动序列化。\n" +
                "  // 【为什么包在这里而不是 dispatch 里】dispatch 是所有 action 共用的，\n" +
                "  // 只有 panel/probe 需要 stringify（transform 必须返回纯文本，多引号就废了）。\n" +
                "  // 包在 meng.invoke 上，dispatch 自然拿到已序列化的结果。\n" +
                "  // 【为什么不检查 typeof === 'function'】旧入口已删除，没导出 meng.invoke\n" +
                "  // 的插件在装载期就被判不合格（见 [PluginStatus.PLUGIN_API_VERSION]），\n" +
                "  // 能跑到这里的插件必然有它。留着判断只会掩盖「这插件其实不该被加载」。\n" +
                "  if (meng && typeof meng.invoke === 'function') {\n" +
                "    var __meng_orig_invoke__ = meng.invoke;\n" +
                "    meng.invoke = function(payload) {\n" +
                "      var r = __meng_orig_invoke__(payload);\n" +
                "      // tts：返回值可能是 {url,headers} 对象，引擎同样只收字符串——一并序列化。\n" +
                "      if (payload && (payload.action === 'panel' || payload.action === 'probe' || payload.action === 'tts') &&\n" +
                "          r !== null &&\n" +
                "          typeof r === 'object') return JSON.stringify(r);\n" +
                "      return r;\n" +
                "    };\n" +
                "  }\n" +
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
     * 按 manifest.rimeLua 把万象 lua 数据同步成 dict_*.txt —— **按需触发**。
     *
     * 【为什么不再放在 panelModelOf 里无条件执行】那里是「每次渲染面板」的必经之路，
     * 而它扫的是万象 tips_show.txt 全表，按四条声明各扫一遍（车牌那条还要逐行
     * 判方向 + merge 去重），首次还要建 SQLite 库。首屏六页完全不查词典，
     * 却被迫等这笔账付完——这就是白屏/慢的直接来源。
     *
     * 挪到这里之后的行为：
     *   - 首屏：不触发，面板秒开；
     *   - 点「数据」类目：第一次触发，生成四份 txt + 建库，之后永远命中快路径；
     *   - 装完插件的后台预热（[PluginHost.prewarmPanel]）已经把这一步跑掉，
     *     所以真到点「数据」时通常也是快的。
     *
     * 【为什么每次查询都调也不怕】syncDeclared 对每份产物先 stat 比对，
     * 源不比产物新就直接 continue，N 次 stat 而已。
     */
    private fun syncRimeLuaIfNeeded() {
        val specs = manifest.rimeLua
        if (specs.isEmpty()) return
        runCatching { RimeLuaDict.syncDeclared(manifest.id, specs) }
            .onFailure { Timber.w("sync rimeLua ${manifest.id}: ${it.message}") }
    }

    /**
     * 预热词典库：把 dict_*.txt 灌进 dict.db（首次是建库）。
     *
     * 【为什么单独于 [warmUp]】两者建的是完全不同的东西：warmUp 建的是
     * QuickJS 运行时（执行插件脚本），本方法建的是 SQLite 缓存（查询词条）。
     * 面板一打开就要查词典（数据页首屏、分组下钻），而建库是「读全部 txt +
     * 事务批量插入 + 建索引」，四份数据加起来是秒级——懒到第一次查询才做，
     * 用户点「车牌」后要盯着空面板等。
     *
     * 【为什么可以在后台随便建】[ensureDictDb] 内部有 [dictDbLock] 与
     * [dictDbBuilding] 双重保护：这里正在建时，并发的查询会拿到 null 走
     * 「稍后重试」分支，不会读到半成品，也不会重复建库。
     *
     * 失败吞掉：建库失败时 ensureDictDb 下次仍会重试，且查询会退化成空数组，
     * 与不预热时的行为一致，不应因此影响插件可用性。
     */
    fun warmDict() {
        if (dictDir == null) return
        refreshDictFiles()
        if (dictFiles.isEmpty()) return
        runCatching { ensureDictDb() }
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
            val out = callEntry(qjs, ACTION_TRANSFORM, text, ctxJson, SCRIPT_CALL_TIMEOUT_MS)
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
            val out = callEntry(qjs, ACTION_PAIR_RULES, "", ctx, SCRIPT_CALL_TIMEOUT_MS)
            out.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
        } catch (e: QjsException) {
            Timber.w("ScriptPlugin ${manifest.id} pairRules failed: ${e.kind}, ${e.message}")
            null
        } catch (e: Throwable) {
            Timber.w(e, "ScriptPlugin ${manifest.id} pairRules host error")
            null
        }
    }

    /**
     * 按键发声：向脚本要「按键 → 音频」映射表。
     *
     * 脚本约定：定义 `function keySounds(ctx)`，返回对象或 JSON 字符串。
     * 形状 `{"map":{"q":{"file":"piano_C3.mp3","rate":1.0,"volume":0.7}}}`。
     *
     * 与 [pairRules] 一样刻意让脚本返回**静态表**而不是逐键回调：
     * 按键路径付不起跨沙箱开销，表只在设置变更时重算（宿主侧缓存）。
     *
     * 返回 null 表示不发声：没声明 KeySound、脚本没实现 keySounds、或执行出错。
     * 异常一律吞掉——发声是附加效果，绝不能因为它让打字卡住或崩掉。
     */
    override suspend fun keySounds(): String? {
        if (PluginHook.KeySound !in manifest.hooks) return null
        return try {
            val qjs = engine()
            val ctx = runCatching {
                val o = JSONObject()
                injectSettings(o)
                o.toString()
            }.getOrDefault("{}")
            val out = callEntry(qjs, ACTION_KEY_SOUNDS, "", ctx, SCRIPT_CALL_TIMEOUT_MS)
            out.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
        } catch (e: QjsException) {
            Timber.w("ScriptPlugin ${manifest.id} keySounds failed: ${e.kind}, ${e.message}")
            null
        } catch (e: Throwable) {
            Timber.w(e, "ScriptPlugin ${manifest.id} keySounds host error")
            null
        }
    }
    /**
     * 语音合成源：向脚本要「这段文字对应的音频地址」。
     *
     * 脚本约定：在 `meng.invoke` 里处理 `payload.action === 'tts'`，返回
     *   - 一段纯 URL 字符串；
     *   - 或 `{url:"...", headers:{...}}`（需要额外请求头时）；
     *   - 或 `{error:"..."}` 表示合成不了（宿主原样展示）。
     *
     * 参数从 ctx 里读（与其它 action 一样走 ctxJson），而不是塞进 firstArg：
     * firstArg 只有一个字符串位置，而这里要传「文字 + 语速 + 音调」三个入参。
     * 文字走 ctx.ttsText，语速/音调走 ctx.ttsSpeed / ctx.ttsPitch，
     * 都与面板的 query 分开命名，插件不会把两者搞混。
     *
     * 返回 null 表示不介入：没声明 Tts hook、脚本没处理该 action、或执行出错。
     * 异常一律吞掉——朗读失败不该让整个输入法崩掉，调用方会退回「合成失败」提示。
     */
    override fun ttsUrl(text: String, speed: Float, pitch: Float): String? {
        if (PluginHook.Tts !in manifest.hooks) return null
        return try {
            val qjs = engine()
            val ctx = runCatching {
                val o = JSONObject()
                injectSettings(o)
                o.put("ttsText", text)
                o.put("ttsSpeed", speed.toDouble())
                o.put("ttsPitch", pitch.toDouble())
                o.toString()
            }.getOrDefault("{}")
            // firstArg 留空：文字已经在 ctx.ttsText 里，不重复传一份
            val out = callEntry(qjs, ACTION_TTS, "", ctx, TTS_CALL_TIMEOUT_MS)
            out.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
        } catch (e: QjsException) {
            Timber.w("ScriptPlugin ${manifest.id} tts failed: ${e.kind}, ${e.message}")
            null
        } catch (e: Throwable) {
            Timber.w(e, "ScriptPlugin ${manifest.id} tts host error")
            null
        }
    }

    /**
     * 统一入口：所有插件调用都走 `meng.invoke(payload)`。
     *
     * ===== 为什么要有 =====
     *
     * 改造前宿主按**硬编码函数名**调用插件，六处分散在不同方法里：
     *
     *   renderPanel(query, ctx)   transform(text, ctx)   probe("", ctx)
     *   pairRules("", ctx)        keySounds("", ctx)
     *
     * 后三个的第一个参数是占位空串，只为凑签名。插件作者写 `pairRules` 时必须
     * 知道「第一个参数会被传空串」——这个约定没有任何地方声明，只能翻宿主源码。
     * 而「函数名 ↔ manifest.action」的对应关系也散在 Kotlin 的 if-else 里。
     *
     * 统一入口后，插件只导出 `meng.invoke = function (payload) {}`，
     * payload.action 说明这次是哪种调用，第一个参数叫 query 还是 text 由插件自己认。
     *
     * ===== 旧入口已删除 =====
     *
     * 上一版留着「探测不到 meng.invoke 就回退 renderPanel/transform/...」的双轨，
     * 那是为了让存量插件不换包也能装上新宿主。本版把它拆了，两个理由：
     *
     *   1. **双轨是永久的维护成本**：每条新增能力都要想「旧路径怎么办」，
     *      而旧路径永远有人用，于是永远删不掉。
     *   2. **它让错误静默**：插件写错 `meng.invoke`（比如拼成 meng.invoke2）时，
     *      宿主会悄悄退回旧函数名，如果它恰好还有个同名的旧函数就「看起来能用」，
     *      但行为完全是另一套。这种半死状态比直接报错难查得多。
     *
     * 现在插件包与宿主一起换大版本（apiVersion 提到 [PLUGIN_API_VERSION]），
     * 装载期就校验：拿不到 meng.invoke 的插件直接判不合格，不进管线。
     * 报错点前移到安装/扫描，而不是等用户点开面板才白屏。
     */
    private fun callEntry(
        qjs: org.fcitx.fcitx5.android.script.qjs.QjsEngine,
        action: String,
        firstArg: String,
        ctxJson: String,
        timeoutMs: Int,
    ): String = synchronized(qjs) {
        // action 通过 ctxJson 里的 __action__ 字段传给 dispatch。
        // 【为什么不单独传】引擎 call 签名固定为 (text, ctxJson)，没有第三个位置。
        // 而 ctxJson 本来就是字符串，往里加一个字段零成本，也不用多跑一次 call。
        qjs.call(
            INVOKE_FUNCTION,
            firstArg,
            withActionMarker(action, ctxJson),
            timeoutMs,
        )
    }

    /**
     * 往 ctxJson 里加一个 `__action__` 字段，供 dispatch 读出本次调用类型。
     *
     * 不改原对象的其它内容：解析失败时退回最小合法 JSON，绝不因为
     * 「ctx 格式不对」让整次调用失败——ctx 是宿主自己产出的，出错说明宿主有 bug，
     * 而插件不该为宿主的 bug 连累到完全不执行。
     */
    private fun withActionMarker(action: String, ctxJson: String): String = runCatching {
        JSONObject(ctxJson).put("__action__", action).toString()
    }.getOrElse { JSONObject().put("__action__", action).toString() }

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
        // 与面板路径同一套分层：粘贴变换插件也能读到 ctx.input / ctx.env 等。
        // 【为什么两条路径都要分】插件作者不会记得「transform 那条路的 ctx 是平的，
        // renderPanel 那条路是分层的」——那种不对称迟早变成「我这里能用你那里不能用」。
        return CtxLayout.nest(o).toString()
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
                // 走统一入口：插件若导出 meng.invoke，这里发的就是 action='probe'；
                // 否则回退到旧的全局函数 probe()。两个分支结果形状一致（都是字符串）。
                val out = callEntry(qjs, ACTION_PROBE, "", cur, timeoutMs)
                    .takeIf { it.isNotBlank() } ?: return "插件未实现 probe()，或 probe() 返回空。\n（manifest 声明菜单 type=probe 的插件需要定义 probe(ctx)）"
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
    fun panelModel(
        query: String? = null,
        ctxJson: String? = null,
        onNetStart: ((hint: String?) -> Unit)? = null,
    ): String? {
        if (manifest.action != "panel") return null
        if (manifest.ui == "free") return null // 自由绘制需另行申请许可，见 PluginStatus.kt
        // 【分段计时】面板首屏卡顿曾因「ctx 注入里混进一次跨线程同步」而无法定位：
        // release 包日志里既没有插件侧耗时，也没有 fcitx 排队告警，只能靠读代码猜。
        // 这里按阶段打一条 INFO（ConciseTree 放行 INFO，且带线程名），
        // 下次再从日志就能直接看出钱花在「加载引擎 / 攒 ctx / 跑脚本」哪一段。
        val tStart = android.os.SystemClock.elapsedRealtime()
        // engine 阶段耗时：必须在 try 外声明，finally 里才读得到
        var tEngine = tStart
        return try {
            val qjs = engine()
            tEngine = android.os.SystemClock.elapsedRealtime()
            // ctx 构建：每一步独立兜底，**绝不让某个可选字段的异常拖垮 settings**。
            // 历史教训：早先用一个 runCatching 包住全部注入，searchDict 返回 null 导致
            // JSONArray(null) 抛 NPE，整块回退到原始 ctxJson（ACTION 路径下只有
            // {action}），settings 从此丢失 —— 插件读到空配置，把请求发去默认端点。
            val effCtx = runCatching {
                val o = if (ctxJson != null) org.json.JSONObject(ctxJson) else org.json.JSONObject()
                if (!o.has("query")) o.put("query", query ?: "")
                // 通用命令参数（ctx.cmd / ctx.arg / ctx.argv）：命令由宿主剥离，插件只拿干净参数。
                //
                // 【为什么这里还要再解析一遍，而不是只靠面板窗口传】面板窗口只在
                // 「用户敲了命令并从『更多』进来」这一条路上带着解析结果。插件还能从别的
                // 入口被打开（详情页的菜单项、状态区的插件条目），那些路径没有窗口侧解析。
                // 在这一层兜一次，插件读 ctx.arg 时就不必关心自己是被哪条路径打开的。
                //
                // 【为什么这里比对的是自己的 manifest，而不是调 CommandRouter.resolve】
                // 宿主此刻就站在某个插件内部，「这条命令是不是我的」直接查自己的
                // `manifest.commands` 即可。走 resolve 会做一次全插件快照
                // （[PluginHost.snapshot] 要读全部插件的运行统计），
                // 而面板每点一下都会重渲染一次，这笔钱完全白花。
                //
                // 【冲突时这里仍会注入，这是有意为之】命令名冲突时宿主拒绝路由
                // （谁都不打开），所以正常路径下走不到这里；能走到这里说明用户是
                // 从这个插件自己的入口（详情页菜单、状态区条目）打开的，那时输入框里
                // 恰好写着 `.c 1+1` —— 他确实是想拿这句话喂给当前这个插件，注入是对的。
                if (!o.has("arg")) {
                    runCatching {
                        val parsed = CommandRouter.parse(query)
                        // 命中自己的哪一条命令？按「全部写法 + 用户改名」归一，
                        // 与 CommandRouter.ownersOfDetailed 同一套判定。
                        val hit = parsed?.let { p ->
                            manifest.commands.firstOrNull { c ->
                                if (PluginHost.commandDisabled(manifest.id, c.name))
                                    return@firstOrNull false
                                val alias = PluginHost.commandAlias(manifest.id, c.name)
                                if (alias != null) alias.equals(p.cmd, ignoreCase = true)
                                else c.allNames.any { it.equals(p.cmd, ignoreCase = true) }
                            }
                        }
                        if (parsed != null && hit != null) {
                            // ctx.cmd 给**主名**而不是用户敲的那个写法。
                            //
                            // 【为什么】`汇率` 和 `rate` 是同一条命令，插件若按
                            // ctx.cmd 做 if-else，两种写法就会走进两个分支——而这正是
                            // 别名机制要消灭的分叉。给主名后插件只需认一个名字。
                            //
                            // 想复述用户原话（"你敲的是 .汇率"）用 ctx.cmdTyped。
                            o.put("cmd", hit.name)
                            // ctx.cmdAction：命令表里声明的动作，宿主原样透传。
                            // 插件靠它直接跳到对应页，不必再维护一份「名字→动作」表。
                            if (hit.action.isNotEmpty()) o.put("cmdAction", hit.action)
                            o.put("cmdTyped", parsed.cmd)
                            o.put("arg", parsed.rest)
                            o.put("argv", org.json.JSONArray(parsed.argv))
                            o.put("cmdPrefix", parsed.prefix.toString())
                        }
                    }
                }
                if (!o.has("results")) {
                    // ACTION 点按参数里的 q 优先于输入框全文。
                    //
                    // 【为什么必须分两个来源】二级页下钻（点「赣」→ 列出该省号段）
                    // 靠的是点击参数，而不是输入框：用户点面板时输入框往往是空的，
                    // 用 query 去查只会返回空数组，二级页永远一片空白。
                    // 反过来首屏（AI 助手那类）要的是输入框全文，没有 action 时仍走 query。
                    val actionQ = runCatching {
                        o.optJSONObject("action")?.optString("q", "") ?: ""
                    }.getOrDefault("")
                    // action.all = true：不要查询结果，要「整个词表」。
                    //
                    // 【为什么单开一条】有些类目无法分组（化学元素 118 条，元素名首字
                    // 两两不同），只能一次列全；而按 q 查询必须有查询词，面板里没有输入时
                    // 拿不到任何东西。这里直接扫表，是通用能力，宿主不判断业务。
                    val wantAll = runCatching {
                        o.optJSONObject("action")?.optBoolean("all", false) ?: false
                    }.getOrDefault(false)
                    // action.src：只列来自该词典文件的条目（如 "dict_chem.txt"）。
                    // 四类数据共用一张 dict 表，不限来源会把车牌/人物一起倒出来。
                    val allSrc = runCatching {
                        o.optJSONObject("action")?.optString("src", "") ?: ""
                    }.getOrDefault("")
                    val searchQ = if (actionQ.isNotEmpty()) actionQ else (query ?: "")
                    // searchDict 对无词典文件的插件返回 null；JSONArray(null) 会抛 NPE
                    //
                    // 上限放宽到 60：默认 20 条是按「输入法候选」估的，
                    // 而面板是要把一批数据**摊开成按钮列表**——
                    // 车牌有 31 个省级分组（首屏目录）、单个省最多 24 个号段，
                    // 用 20 会把省份列表砍掉 11 个（用户看到「怎么少了几个省」），
                    // 把「粤」的 24 个号段砍掉 4 个。
                    // 60 覆盖「一个分组的全部号段」且不会把面板撑爆。
                    o.put(
                        "results",
                        org.json.JSONArray(
                            (if (wantAll) listDict(panelDictMax, allSrc) else searchDict(searchQ, panelDictMax, allSrc)) ?: "[]"
                        ),
                    )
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
            // 引擎状态条 action（万象 switches 等）：注入 ctx.actions
            //
            // 【为什么不给插件自己读】插件沙箱没有 fcitx 连接，也拿不到 Action 结构。
            // 而宿主侧早已把万象 schema 的 switches 注册成 fcitx5 Action
            // （updateActionsForSchema → fcitx-rime-<schema>-<option>），
            // 插件要做「一键切注释/繁简/字符集」，唯一需要的就是这张表 + 一个能激活它的通道。
            // 这里只搬运，不做任何业务判断：开关是开是关、有几个子项（注释三态），
            // 全由 fcitx 现算，万象改了 switches 插件自动跟着变。
            if (!effCtx.has("actions")) {
                runCatching { statusAreaActionsForPanel() }.getOrNull()?.let { effCtx.put("actions", it) }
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
            // 码制清单（ctx.formats）：插件「生成/识别」页的码制选项来自这里，
            // 插件不硬编码任何码制名——宿主升级 ZXing 后新增的码制自动出现。
            // 体积很小（十几个对象），无条件注入。
            if (!effCtx.has("formats")) {
                runCatching {
                    val arr = org.json.JSONArray()
                    for (f in org.fcitx.fcitx5.android.plugin.CodeMaker.FORMATS) {
                        arr.put(org.json.JSONObject()
                            .put("id", f.id)
                            .put("label", f.label)
                            .put("encode", f.canEncode)
                            .put("decode", f.canDecode))
                    }
                    effCtx.put("formats", arr)
                }
            }
            // ===== 插件目录里的文件清单（ctx.images / assets / files / dictFiles）=====
            //
            // 【为什么需要】像中心 logo 这类参数，值是「插件目录里的一个文件名」——
            // 用户看不到目录里有什么，只能去设置里手打，打错一个字母就静默不加 logo。
            // 把清单交给插件，它就能把这些文件排成可点的选项。
            //
            // 【为什么一次扫出四个字段】它们都是「同一棵目录树的不同视角」。
            // 分四次 walk 会让每次面板渲染走四遍磁盘，而贴纸包目录里几十上百个
            // 文件很常见 —— 那是打开面板时肉眼可见的卡顿。PluginFs.scan 一次遍历
            // 分好桶，这里只负责挑要填哪些字段。
            //
            // 【老字段 ctx.images 保留，语义不变：仍是「文件名」数组】17 个存量插件
            // 都按裸文件名用它（拿去和设置项的值比较、拼 File(dir, name)）。
            // 若这里改成相对路径，`assets/x.png` 与设置里存的 `x.png` 就对不上，
            // 表现为「素材明明在，设置页却显示未选」——一次静默回归。
            // 想看相对路径请用 ctx.assets。
            if (!effCtx.has("images") || !effCtx.has("assets") ||
                !effCtx.has("files") || !effCtx.has("dictFiles")
            ) {
                runCatching {
                    val scan = PluginFs.scan(
                        org.fcitx.fcitx5.android.utils.appContext,
                        manifest.id,
                        PLUGIN_IMAGES_MAX,
                    )
                    // ctx.assets：[{path, kind, size}]，path 是**相对路径**。
                    // 与 ctx.images 的差别就在这里：images 只给根目录的裸名（老契约），
                    // assets 给全树相对路径 + 类别，插件不必自己判扩展名。
                    if (!effCtx.has("assets")) {
                        val arr = org.json.JSONArray()
                        scan.assets.forEach { a ->
                            arr.put(
                                org.json.JSONObject()
                                    .put("path", a.path)
                                    .put("kind", a.kind)
                                    .put("size", a.size)
                            )
                        }
                        effCtx.put("assets", arr)
                    }
                    // ctx.files：data/ 下插件自带的数据文件（同结构，kind 恒为 data）
                    if (!effCtx.has("files")) {
                        val arr = org.json.JSONArray()
                        scan.files.forEach { f ->
                            arr.put(
                                org.json.JSONObject()
                                    .put("path", f.path)
                                    .put("size", f.size)
                            )
                        }
                        effCtx.put("files", arr)
                    }
                    // ctx.dictFiles：词典相对路径列表。smart-dict 这类插件要自己
                    // 展示/管理词库时用得上；宿主自己的建库链路走 scanDictFiles，
                    // 两边看同一份事实（都含 dict/ 子目录）。
                    if (!effCtx.has("dictFiles")) {
                        val arr = org.json.JSONArray()
                        scan.dictFiles.forEach { arr.put(it) }
                        effCtx.put("dictFiles", arr)
                    }
                    // 老字段 images：只取**根目录**的图片裸名，与改造前逐字等价。
                    // 排除 code_*.png（码图）与 gen/（生图缓存）——它们不是用户素材，
                    // 列进去只会把真正的头像/贴纸挤出上限。
                    if (!effCtx.has("images")) {
                        val arr = org.json.JSONArray()
                        scan.assets
                            .filter { it.kind == "image" && !it.path.contains('/') }
                            .forEach { arr.put(it.path) }
                        effCtx.put("images", arr)
                    }
                }
            }
            // 当前前台应用包名（ctx.pkg）：onBindInput → pkgNameCache.forUid 的快照。
            // 「在哪个 App 里打开面板就绑哪个 App」类自动打卡的数据源，零用户操作。
            if (!effCtx.has("pkg")) {
                runCatching {
                    org.fcitx.fcitx5.android.input.FcitxInputMethodService.currentPkg
                }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { effCtx.put("pkg", it) }
            }
// ctx 分层：在全部注入完成之后一次性归类。
            // 【为什么放最后】分层是遍历「实际存在的键」做的，早于任何一次注入
            // 都会漏掉后注入的字段（比如 clipboard / actions / images）。
            // 这一步只加不改：顶层旧名全保留，只是额外挂上 input/env/cache/config。
            var ctx = CtxLayout.nest(effCtx).toString()
            var model: String? = null
            // 联网插件（manifest 声明 net）：渲染循环——脚本可返回 {type:"net",requests:[...]}
            // 声明「需要请求」，宿主转发执行后把 netResponses 回喂 ctx 再渲染，
            // 直到产出正常 UI 树或轮次上限。插件全权配置 URL/头/体，宿主只转发。
            val maxNetRounds = if (manifest.netEnabled) NET_ROUNDS_MAX else 0
            var lastError: String? = null
            for (round in 0..maxNetRounds) {
                val timeoutMs = if (manifest.netEnabled) PANEL_NET_CALL_TIMEOUT_MS else PANEL_CALL_TIMEOUT_MS
                val out = runCatching {
                    callEntry(qjs, ACTION_PANEL, query ?: "", ctx, timeoutMs)
                }.getOrElse { e ->
                    // 单轮失败（脚本异常/超时/超限）不要静默变成「渲染失败」四个字：
                    // 记下原因，用可读错误屏告诉用户停在哪一步。
                    lastError = "第 ${round + 1} 轮渲染出错：" + explainEngineError(e)
                    null
                } ?: return panelError(lastError ?: "脚本返回空")
                if (!manifest.netEnabled) { model = out; break }
                val directive = NetForwarder.parseDirective(out)
                if (directive == null) { model = out; break } // 正常 UI 树，收工
                // 【告诉调用方「现在真的在等网络了」】
                //
                // 这一步之前只有插件知道，宿主完全看不见：它只知道「panelModel 还没返回」。
                // 于是宿主只能用一句猜出来的话（「首次打开要同步插件数据」）去填那段空白，
                // 而实测的慢几乎全是这一行之后的事——改写→检索→问答，十几秒、多次请求。
                //
                // 文案由插件在这次 net 指令里自己声明（`"waiting":"…"`），宿主不猜业务。
                // 插件没写就传 null，宿主退回中性提示。
                // 回调允许为空：probe() 与其他同步调用点不关心 UI 时序。
                runCatching { onNetStart?.invoke(NetForwarder.parseWaitingHint(out)) }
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
                    // 这里不再写 lastError!!：上一行刚赋了非空字符串，
                    // 编译器已把它收窄成 String，再断言一次是空操作，
                    // 只会留下「Unnecessary non-null assertion」的噪声。
                    val msg = "回喂网络结果失败：" + (e.message ?: e.javaClass.simpleName)
                    lastError = msg
                    return panelError(msg)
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
        } finally {
            // 一行看到全景：engine=建/取引擎耗时，ctx=攒上下文（含词典查询、剪贴板、
            // 状态条），total=整次渲染。卡在哪一段一眼可判，不必再读代码猜。
            // 只在面板路径打（粘贴管线高频，不适合每次留痕）。
            val now = android.os.SystemClock.elapsedRealtime()
            Timber.i(
                "panel ${manifest.id}: engine=${tEngine - tStart}ms " +
                    "ctx=${now - tEngine}ms total=${now - tStart}ms"
            )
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
            // 同步分层视图。注意 onlyLast 是通过遍历 root.keys() 拷出来的，
            // 已经把旧的 cache 一起带过来了——不同步的话，插件读
            // ctx.cache.netResponses 会拿到截断前的完整历史，
            // 而这正是本轮要削掉的东西（体积守卫等于白做）。
            onlyLast.optJSONObject("cache")
                ?.put("netResponses", org.json.JSONArray().put(org.json.JSONObject(last.toString())))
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
        root.put("netResponses", merged)
        // 同步刷新分层视图：ctx 已经带上 cache.netResponses 快照，
        // 如果只改顶层而不管 cache，插件读 ctx.cache.netResponses 会看到
        // **上一轮**的响应——表现为「联网结果永远慢一拍」，第二轮又对、第三轮又慢。
        // 这种错位极难从现象反推，所以在这里一次改两处。
        root.optJSONObject("cache")?.put("netResponses", org.json.JSONArray(merged.toString()))
        return root.toString()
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
                val hint = r.optString("hint", "")
                if (st == -999) null
                else "· $id → " + if (st == 0) {
                    // 【不再显示「HTTP 0」】0 不是状态码，是「网络层失败」的内部标记。
                    // 直接写出来对用户毫无信息量：他看到的只是一个根本不该存在的码，
                    // 无法判断是没给联网权限、没连网、还是对端在拒绝。
                    // 宿主现在会带 hint（一句能照着做的话），优先用它；
                    // 老版本宿主没有该字段时退回原始错误串，至少不是假的 HTTP 码。
                    val why = hint.ifBlank { err }.ifBlank { "网络层失败" }
                    "✕ " + why.take(120)
                } else {
                    "HTTP $st"
                }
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
     * 引擎状态条 action 表（面板 ctx.actions 用）：把 fcitx 现算的 action 转成 JSON。
     *
     * 【用途】万象把 schema 的 switches（表情 / 简繁 / 注释三态 / 字符集 / 提示 / 简码……）
     * 交给 fcitx 注册成 Action（见 rimeengine.cpp updateActionsForSchema）。
     * 插件要「一键切」只需要这张表和一个激活通道，不需要任何内置数据：
     * 开关叫什么、有几档、当前是哪一档，全部由 fcitx 现算，万象更新后自动跟随。
     *
     * 输出结构（与服务端 Action 一一对应，插件侧只读这几个字段就够画 UI）：
     *   [{ id, name, shortText, isChecked, menu?: [{ id, shortText, isChecked }] }]
     *   - name：注册名 fcitx-rime-<schema>-<option>，**稳定**，适合做去重/筛选键；
     *   - shortText：显示文本，会随状态翻转（"表情关 → 表情开"），只用来给用户看；
     *   - menu：三态/多态开关的子项（注释 = 注释关/有声调/无声调），点击用子项 id。
     *
     * 【降级】无 fcitx 连接（引擎未起/主应用侧冷启）时返回 null，
     * 插件读到 ctx.actions 缺失就不显示开关页——不做假数据兜底。
     */
    private fun statusAreaActionsForPanel(): org.json.JSONArray? {
        // 【必须读缓存字段，不能调 statusArea()】
        //
        // runImmediately 的实现是 runBlocking(lifeCycleScope.coroutineContext)：它会把
        // 当前线程原地挂住，直到 fcitx 引擎线程把活干完。接口注释写得很清楚——
        // 「Use this function only for non-blocking operations like accessing eventFlow」。
        //
        // 而 statusArea() 内部是 withFcitxContext { getFcitxStatusAreaActions() }，
        // 即 withContext(dispatcher) 切到 fcitx-main（引擎事件循环的单线程）再回来。
        // 面板首屏跑在 Dispatchers.Default 上，于是「每打开一次面板」都要跨线程排一次
        // 引擎队列 —— 引擎正在处理输入/候选时这笔等待会放大到肉眼可见，
        // 表现为所有面板型插件首屏都卡在「正在准备面板…」。这是本注入引入的回归。
        //
        // 状态条内容是引擎主动推的：FcitxEvent.StatusAreaEvent 到达时
        // statusAreaActionsCached 已更新，与 statusArea() 现算的同源。
        // 直接读缓存，不跨线程、不排队（候选栏 InputView 也是这么取的）。
        val actions = runCatching {
            org.fcitx.fcitx5.android.daemon.FcitxDaemon.cachedStatusAreaActionsOrNull()
        }.getOrNull() ?: return null
        if (actions.isEmpty()) return null
        val arr = org.json.JSONArray()
        actions.forEach { arr.put(actionToJson(it)) }
        return arr
    }

    /** 单个 Action → JSON（递归带菜单）；跳过分隔符——插件不需要画子菜单分割线 */
    private fun actionToJson(a: org.fcitx.fcitx5.android.core.Action): org.json.JSONObject {
        val o = org.json.JSONObject()
            .put("id", a.id)
            .put("name", a.name)
            .put("shortText", a.shortText)
            .put("isChecked", a.isChecked)
        val menu = a.menu
        if (!menu.isNullOrEmpty()) {
            val sub = org.json.JSONArray()
            menu.forEach { m -> if (!m.isSeparator) sub.put(actionToJson(m)) }
            if (sub.length() > 0) o.put("menu", sub)
        }
        return o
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
        // 【窗口条件下推到 SQL】原来取 getAllByTimeDesc() 全表再在内存里筛窗口，
        // 面板每次渲染都要把整张剪贴板表读一遍——历史越多越慢，而窗口外的行一条都用不上。
        // CLIPBOARD_ENTRY_SCAN_LIMIT 只兜极端情况（10 分钟内真刷了上千条），
        // 正常使用时这一步是「索引上取十几行」。
        // 返回已是「新→旧」，下面 reverse 成「旧→新」。
        val items = kotlinx.coroutines.runBlocking {
            mgr.getRecentTextSince(now - CLIPBOARD_WINDOW_MS, now, CLIPBOARD_ENTRY_SCAN_LIMIT)
        }
            .filter { !it.sensitive && it.text.isNotBlank() }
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
        // 同 recentClipboardForPanel：窗口 + 类型条件下推到 SQL，LIMIT 直接作用在图片集合上。
        // 否则文本条目一多，就会把真正的图片挤出 LIMIT 范围（刚复制的图反而不进面板）。
        val entries = kotlinx.coroutines.runBlocking {
            mgr.getRecentImagesSince(now - CLIPBOARD_WINDOW_MS, now, CLIPBOARD_IMAGE_MAX_COUNT)
        }
            .filter { !it.sensitive && !it.imagePath.isNullOrBlank() }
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
    fun searchDict(query: String, maxResults: Int = 20, srcFilter: String = ""): String? {
        // 【空查询直接返回，且**不同步数据**】
        //
        // 面板首屏（常用/历法/工具/统计/设置/说明）的 ctx.results 就是拿空 query
        // 查出来的，宿主每次渲染都会走这个方法。若在这里同步 rimeLua，等于
        // 「只点开面板看一眼」就要把万象 tips_show.txt 扫四遍 + 建 dict.db——
        // 而首屏一个字都不需要词典。这正是「第一次打开很慢」的主因：
        // 用户想快速点个日期，却先替「数据」页付了全量建库的钱。
        if (query.isBlank()) {
            refreshDictFiles()
            return if (dictFiles.isEmpty()) null else "[]"
        }
        // 真要用词典了（数据页首屏点类目、二级下钻、输入框全文匹配）才同步。
        // syncDeclared 内部对每份产物只做一次 stat，已是最新就直接跳过。
        syncRimeLuaIfNeeded()
        // 现扫一次：上面可能刚写出新的 dict_*.txt（如 dict_car.txt）
        refreshDictFiles()
        if (dictFiles.isEmpty()) return null
        val db = ensureDictDb() ?: return "[]"
        val q = query.trim()
        return runCatching {
            val out = org.json.JSONArray()
            val seen = java.util.HashSet<String>()
            // 长文本（输入框全文）：最大正向匹配找词条
            if (q.length > 8) {
                scanTextMatches(db, q, out, seen, maxResults, srcFilter)
                return@runCatching out.toString()
            }
            // 短 query：精确 → 前缀 → 子串 → 释义反查
            addExact(db, q, out, seen, maxResults, srcFilter)
            if (out.length() < maxResults) addPrefix(db, q, out, seen, maxResults, srcFilter)
            if (out.length() < maxResults && q.length <= 6) {
                addSubstring(db, q, out, seen, maxResults, srcFilter)
            }
            if (out.length() < maxResults && manifest.dictDefSearch) {
                addDefReverse(db, q, out, seen, maxResults, srcFilter)
            }
            out.toString()
        }.getOrNull() ?: "[]"
    }

    /**
     * 列出词典里的全部条目（最多 [maxResults] 条，按 word 排序）。
     *
     * 【为什么需要】有些数据类目天生无法分组：万象的化学元素 118 条，
     * 元素名首字两两不同（氢/氦/锂/铍…），按首字分出来的组每组只有 1 条，
     * 画成「先选分组再选条目」两级页反而多一次点击、还看不出顺序。
     * 这类数据只能一次性列全。
     *
     * 【和 searchDict 的分工】searchDict 是「查一个词得一批结果」；
     * 本方法是「把词表摊开」。前者靠 q 驱动（q 为空宿主就不查），
     * 面板里没有任何输入时拿不到东西——这正是分组首屏的困境。
     * 这里直接扫表，不依赖查询词，是宿主提供的通用能力（不判断业务）。
     *
     * @param srcFilter 只列来自指定词典文件（如 "dict_chem.txt"）的条目；空则全表。
     *                  【为什么要按来源过滤】四类数据共用一张 dict 表，一次列全
     *                  若不限定来源，会把车牌、人物、化学式一起倒出来——
     *                  用户点「化学元素」却看到粤B。src 是文件事实，不含业务语义。
     *
     * 【排序为什么分两种】指定 src 时按 seq（源文件顺序）：
     * 化学元素在 tips_show.txt 里就是按原子序数排的（氢氦锂铍硼碳氮氧…），
     * 而 ORDER BY word 会排成「氖 氙 氟 氡 氢 氦 氧」，用户按周期表找元素根本对不上。
     * 未指定 src（全表列全）时按 word：跨文件没有统一的时间顺序，字典序更好找。
     *
     * 返回格式与 [searchDict] 一致（JSON 数组，元素为 {word,def}），
     * 插件侧不需要写两套解析。
     */
    fun listDict(maxResults: Int = 200, srcFilter: String = ""): String? {
        // 列全表是「数据」页的特征用法（化学元素/化学式一次列全），必然需要词典
        syncRimeLuaIfNeeded()
        refreshDictFiles()
        if (dictFiles.isEmpty()) return null
        val db = ensureDictDb() ?: return "[]"
        val max = maxResults.coerceIn(1, 2000)
        return runCatching {
            val out = org.json.JSONArray()
            val (sql, args) = if (srcFilter.isNotEmpty()) {
                // 按类目列全：保留源文件顺序（元素周期表序、号段自然序）
                "SELECT word, def, src FROM dict WHERE src = ? ORDER BY seq LIMIT ?" to
                    arrayOf(srcFilter, max.toString())
            } else {
                "SELECT word, def, src FROM dict ORDER BY word LIMIT ?" to arrayOf(max.toString())
            }
            db.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) {
                    out.put(
                        org.json.JSONObject()
                            .put("word", c.getString(0))
                            .put("def", c.getString(1))
                            .put("src", c.getString(2) ?: "")
                    )
                }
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
            // dict.db 固定落在**插件根目录**，不跟着 dictFiles[0] 的父目录走。
            //
            // 【为什么必须钉死】多级目录放开后，第一份词典可能位于 dict/ 下。
            // 若还按 `dictFiles[0].parentFile` 取位置，dict.db 就会被建到
            // dict/dict.db —— 而 MengPackage 的升级保值清单列的是根目录的
            // dict.db 与 data/dict.db，两份都对不上，升级后这份缓存被整体
            // 删掉（不致命，会重建），真正的麻烦是「建库成本」：几万词条要跑
            // 十几秒，每次升级都白付一次，用户感知是「打开面板卡住」。
            // 钉在根目录后，保值清单里的 "dict.db" 一项就永远命中。
            val dbRoot = dictDir ?: dictFiles[0].parentFile
            val dbFile = File(dbRoot, "dict.db")
            // 缓存失效有两条独立理由，缺一不可：
            //
            // 1) 词库变了：任一 dict_*.txt 比 dict.db 新（插件升级带新词条）→ 重建。
            // 2) **表结构变了**（本项是补的）。早先只判条件 1，于是把主键从
            //    `word` 改成 `(word, src)` 之后，用户机上那份按旧结构建的 dict.db
            //    既没被删、词库文件又比它旧，条件 1 不成立，它就被原样直开——
            //    里面本来就只有一条「静夜思」（当年被 INSERT OR IGNORE 吃掉的），
            //    所以无论怎么改查询逻辑，用户看到的仍然是一条。
            //    代码跑的是新的，数据还是旧的，这是最难查的一类故障：
            //    逻辑全对、单测全过、装到机器上没反应。
            //
            // 用 PRAGMA user_version 记结构版本（SQLite 自带字段，无需额外表）：
            // 建库时写入 [DICT_SCHEMA_VERSION]，打开前比对，不等就删库重建。
            // 以后每次改表结构只需 +1，不再依赖任何人记得去删 dict.db。
            if (dbFile.exists()) {
                var stale = dictFiles.any { it.lastModified() > dbFile.lastModified() }
                if (!stale) {
                    // 只读打开读一次版本号；打不开（损坏/截断）也当失效处理
                    val ver = runCatching {
                        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
                            .use { it.version }
                    }.getOrDefault(-1)
                    if (ver != DICT_SCHEMA_VERSION) {
                        Timber.i("dict.db schema ${ver} != ${DICT_SCHEMA_VERSION}, rebuilding")
                        stale = true
                    }
                }
                if (stale) {
                    runCatching { dictDb?.close() }
                    dictDb = null
                    dbFile.delete()
                }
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

    /**
     * 从全部 dict_*.txt 流式构建 dict.db（TEXT 列 + 主键 B-tree，事务批量插入）。
     *
     * 【为什么多一列 src】四类数据（车牌 / 化学 / 化学式 / 人物）各写一个 dict_*.txt，
     * 全部汇进同一张表。而面板有「把某一类一次列全」的需求（化学元素 119 条无法分组），
     * 只看 word 分不出这条属于哪一类。src 记来源文件名（dict_car.txt 等），
     * 是**事实而非业务判断**：宿主不知道「化学」是什么，只知道它来自哪个文件。
     *
     * 【为什么多一列 seq】ORDER BY word 是按 Unicode 码位排的，化学元素会被排成
     * 「氖 氙 氟 氡 氢 氦 氧」——完全不是周期表顺序（氢氦锂铍硼碳氮氧…），
     * 而成表顺序是源文件顺序，恰好就是万象给的顺序（元素按原子序数）。
     * seq 记插入序号，[listDict] 按类目列全时用它还原源顺序。
     * 这不是业务判断，只是「别把作者排好的顺序打乱」。
     *
     * 【主键仍是 word】已核对四类的 word 两两不重叠（化学/化学式/人物 0 交集），
     * 同名在词典语义上本就该合并，所以不加复合主键、不破坏现有点查索引。
     */
    private fun buildDictDb(srcs: List<File>, dst: File): SQLiteDatabase? {
        Timber.i("ScriptPlugin ${manifest.id} building dict.db from ${srcs.size} file(s)...")
        val write = SQLiteDatabase.openOrCreateDatabase(dst, null)
        try {
            // 先删后建：本方法只在「删库重建」路径被调用（ensureDictDb 已 delete 过
            // dbFile），此处理论上永远没有旧表。但 CREATE TABLE IF NOT EXISTS 对
            // 「表已存在、列不同」是静默跳过——一旦目录里残留旧结构的 dict.db
            // （如手工拷贝、异常中断后留的半成品），ORDER BY seq 会抛 no such column，
            // 被 runCatching 吞成空数组，表现为「面板某页永远空白」且没有任何报错。
            // 一行 DROP 换掉这类看不见的故障。
            write.execSQL("DROP TABLE IF EXISTS dict")
            // 【主键必须是 (word, src)，不能只是 word】
            //
            // 早先这里是 `word TEXT PRIMARY KEY` + `INSERT OR IGNORE`。看起来合理
            // （同名条目在词典语义上本该合并），实际把古文整批吃掉了：
            // srcs 按**文件名**排序，dict_cn.txt 排在 dict_tang.txt 前面，
            // 于是「静夜思」先被现代词典收下，轮到全唐诗时 `OR IGNORE` 静默丢行——
            // 用户搜《静夜思》只看到一行释义「诗篇名。唐代李白作…」，看不到全诗；
            // 搜「床前明月光」也搜不到（正文那行压根没入库）。
            // 全库统计：**1848 条**古文标题被同名现代词条挤掉。
            //
            // 复合主键让两份都进库。同名多行不会让面板刷屏，因为查询侧
            // （addExact/addPrefix/addSubstring）按 word 去重、只保留一份，
            // 到底保留哪一份由 [dictOrderClause] 的 preferred_src 决定，
            // 而那只是「优先读哪个文件」，不是业务黑名单。
            //
            // 【为什么加 word_key】WITHOUT ROWID 表的排序键 = 主键，改成复合主键后
            // `WHERE word = ?` 的等值查会退化成全表扫（主键首列虽匹配，但 B-tree
            // 只能走 (word, src) 联合前缀，实际仍可走索引；真正的麻烦是
            // `ORDER BY word` 无法用主键索引）。保持一个显式 idx_dict_word，
            // 让精确查/前缀查/字典序都继续走索引，不因这次改动变慢。
            write.execSQL(
                "CREATE TABLE IF NOT EXISTS dict(" +
                    "word TEXT, def TEXT, src TEXT, seq INTEGER, " +
                    "PRIMARY KEY(word, src, def)) WITHOUT ROWID"
            )
            write.execSQL("CREATE INDEX IF NOT EXISTS idx_dict_word ON dict(word)")
            write.execSQL("CREATE INDEX IF NOT EXISTS idx_dict_src ON dict(src, seq)")
            // 结构版本：ensureDictDb 打开前比对，不等就重建（见那里的注释）
            write.version = DICT_SCHEMA_VERSION
            val stmt = write.compileStatement("INSERT OR IGNORE INTO dict VALUES (?,?,?,?)")
            var count = 0
            write.beginTransaction()
            try {
                for (src in srcs) {
                    val srcName = src.name
                    src.bufferedReader(Charsets.UTF_8).use { r ->
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.isEmpty()) continue
                            val tab = line.indexOf('\t')
                            if (tab <= 0) continue
                            stmt.bindString(1, line.substring(0, tab))
                            stmt.bindString(2, line.substring(tab + 1))
                            stmt.bindString(3, srcName)
                            stmt.bindLong(4, count.toLong())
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

    /** 运行时重扫词典文件：插件加载后可能新增 dict_*.txt（LUADICT 通道搬运 Lua 数据）。 */
    private fun refreshDictFiles() {
        val dir = dictDir ?: return
        // 走同一个 [scanDictFiles]：加载期与运行期若用两套扫描规则，
        // 「先装包再导入数据」和「装包时数据已在」会得到不同的文件名单，
        // 差异只在特定安装顺序下才出现 —— 那是极难复现的一类 bug。
        val now = runCatching { scanDictFiles(dir) }.getOrDefault(emptyList())
        // 比相对路径而不是裸文件名：dict/ 下的 dict.txt 与根下的 dict.txt
        // 是不同的文件，只比名字会把「新增一份同名词典」判成「名单没变」，
        // 于是新文件永远进不了库。
        val nowKeys = now.map { it.relativeTo(dir).path }
        val oldKeys = dictFiles.map { it.relativeTo(dir).path }
        if (nowKeys == oldKeys) return
        dictFiles = now
    }

    fun closeDictDb() {
        synchronized(dictDbLock) {
            dictDb?.close()
            dictDb = null
            // 关库同时重扫文件：调用方（LUADICT 通道）刚写完新的 dict_*.txt，
            // 这里顺手把 dictFiles 快照刷新，否则下一条查询仍按旧名单走，
            // 新文件查不到（表现为「导入成功但搜不出内容」）。
            refreshDictFiles()
        }
    }

    /**
     * 同名条目跨文件重复时，「优先保留哪一份」的排序片段。
     *
     * 【为什么需要】改成 (word, src) 复合主键后，一个词可能有多行
     * （如「静夜思」既有现代词典释义，也有全唐诗全文）。查询侧按 word 去重，
     * 只留一份——但留哪一份不能靠插入顺序碰运气。
     *
     * 【判据：看结构，不看长度】
     * 早先这里写的是 LENGTH(def) DESC（「内容更长者优先」），实测直接翻了车：
     * 《静夜思》全诗只 34 字，而 dict_cn 的释义「诗篇名。唐代李白作。全文为
     * 床前明月光…写客居思乡之情…」有 65 字。按长度排，用户搜静夜思拿到的
     * 永远是那句诗评，不是诗。五言绝句这种体裁天然短，长度与完整性无关。
     *
     * 真正的结构差异在这里：古文词库（dict_tang/songci/shijing/chuci/…）的 def
     * 首行是「作者 〔出处〕」，正文另起一行；而词库按「一条一行」存储，
     * 换行只能写成反斜杠加 n 两个字符的字面量。现代词典释义是纯散文，从不含这两个字符。
     * 于是「def 里有没有这个字面量」就是一个干净的结构判据，不含业务语义：
     * 命中的是「分行的条目」而不是「不分行的条目」。
     *
     * 平手时按 LENGTH(def) DESC（长的那份信息更多），最后按 src 保证顺序稳定
     * 可复现——否则 SQLite 返回顺序随索引状态浮动，用户会觉得面板在乱跳。
     */
    /** dict.db 的表结构版本。
     *
     *  【改表结构时必须 +1】它是「旧库要不要删」的唯一判据之一。
     *  历史：
     *   1 —— `word TEXT PRIMARY KEY`（初版，同名词条被 INSERT OR IGNORE 吞掉）
     *   2 —— `PRIMARY KEY(word, src)`，同名词条按来源各留一条
     *   3 —— `PRIMARY KEY(word, src, def)`，同词牌下的不同作品各留一条
     *        （宋词「水调歌头（苏轼）」5 首、全库 29168 条真实作品曾被吞）
     */
    private val DICT_SCHEMA_VERSION = 3

    private val dictOrderClause =
        // char(92) 是反斜杠，与 'n' 拼成两字符字面量（不是真换行符）
        //
        // 【第三级 tiebreak：篇名释义略优先】
        // 走到这一级说明前两级都平手了（同样分行、同样长度级别）。
        // 此时库里可能同时有「词篇名。南宋李清照作…」和「词牌名。原为唐代教坊曲名…」
        // 两种释义：前者讲的是**具体作品**（谁写的哪一首、写了什么），
        // 后者只讲词牌规则。用户打一个词牌名时，前者的信息量更大。
        // 判据是词典自己的书写惯例——「X篇名」是词典对具体作品的定义格式，
        // 不含任何语义猜测，且只影响平手时的先后，不会把诗全文挤到后面
        // （全文条目走第一级「分行优先」，本来就排在最前）。
        "CASE WHEN instr(def, char(92) || 'n') > 0 THEN 0 ELSE 1 END, " +
            "CASE WHEN def LIKE '词篇名%' OR def LIKE '诗篇名%' OR def LIKE '曲篇名%' " +
            "THEN 0 ELSE 1 END, " +
            "LENGTH(def) DESC, src ASC"

    /**
     * 查一行结果并放进 out。带上 src，供插件面板做分类标注。
     *
     * 【为什么要把 src 交给插件】面板要标「这是全唐诗 / 这是宋词 / 这是现代词典」。
     * 早先宿主只返回 {word, def}，插件拿不到来源，只能从 def 首行格式猜
     * （靠〔〕括号判断是不是古文）——格式一改就瞎。src 是落盘事实
     * （文件名叫 dict_tang.txt），比猜格式可靠，且宿主不需要理解业务。
     */
    private fun putHit(
        c: android.database.Cursor,
        out: org.json.JSONArray,
        seen: java.util.HashSet<String>,
    ) {
        val w = c.getString(0)
        val src = c.getString(2) ?: ""
        // 【去重键是 word + src + def，缺一不可】
        //
        // 早先这里只按 word 去重，加上 addExact 的 LIMIT 1，结果是「静夜思」
        // 只返回一条——现代词典那句「诗篇名。唐代李白作…」，全唐诗全文、
        // 蒙学的通行本全被挡在外面。用户要的是「同一首诗有几个来源就列几条」，
        // 不是「一个词只给一句话」。
        //
        // 后来改成 word + src，静夜思对了，宋词仍然不对：
        // 「水调歌头（苏轼）」在 dict_songci.txt 里有 5 首不同的词
        // （落日绣帘卷 / 安石在东海 / 明月几时有 / 昵昵儿女语 …），
        // 词条名相同、来源相同，但正文完全不同。按 word+src 去重仍是 1 条，
        // 而且活下来的那条取决于文件顺序（用户搜「水调歌头」拿到的是
        // 「落日绣帘卷」，不是「明月几时有」）。全库 29168 条真实作品这样被吞。
        //
        // 词库的「词条名」对古诗文只是标题（词牌名），不是唯一标识；
        // 真正区分作品的是正文。所以去重键必须含 def。
        //
        // 同源、同名词、同正文那才是真重复（数据脏），仍然要挡。
        if (!seen.add(w + "\u0000" + src + "\u0000" + (c.getString(1) ?: ""))) return
        out.put(
            org.json.JSONObject()
                .put("word", w)
                .put("def", c.getString(1))
                .put("src", src)
        )
    }

    /**
     * 来源过滤条件拼装：srcFilter 非空时追加 `AND src = ?`。
     *
     * 【为什么每个查询函数都要带】四类数据共用一张 dict 表。分组下钻（点「粤」）
     * 若不限定来源，子串匹配 + 释义反查会把其它类目的同字条目一起捞出来，
     * 用户点车牌却看到化学元素。src 是词典文件名，是落盘事实，不含业务语义。
     */
    private fun srcClause(srcFilter: String): Pair<String, Array<String>> =
        if (srcFilter.isEmpty()) "" to emptyArray() else " AND src = ?" to arrayOf(srcFilter)

    /** 精确点查 */
    private fun addExact(
        db: SQLiteDatabase, q: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
        srcFilter: String = "",
    ) {
        if (out.length() >= max) return
        val (extra, extraArgs) = srcClause(srcFilter)
        // 【不限一条】精确命中时要列出该词的全部来源。
        //
        // 早先这里写了 LIMIT 1 并配「取第一行即可」的注释，以为同名条目应当合并；
        // 实际效果是用户搜《静夜思》只看到 1 条——而这个词在词库里本有 2~3 条
        // （现代词典释义 / 全唐诗 / 蒙学通行本），指向的是不同的东西：
        // 一条讲「这首诗是什么」，一条给「原诗全文」，一条是「通行本原文」。
        // 合并成一条等于把用户最想要的那份（全文）吞掉。
        //
        // 排序仍由 [dictOrderClause] 决定，所以分行的古文条目排在最前面，
        // 用户第一眼看到诗，往下滑才是释义——顺序有意义，但不再丢掉任何一份。
        db.rawQuery(
            "SELECT word, def, src FROM dict WHERE word = ?$extra ORDER BY $dictOrderClause",
            arrayOf(q) + extraArgs).use { c ->
            while (c.moveToNext() && out.length() < max) putHit(c, out, seen)
        }
    }

    /** 前缀匹配（LIKE 走索引，ASCII 大小写不敏感） */
    private fun addPrefix(
        db: SQLiteDatabase, q: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
        srcFilter: String = "",
    ) {
        if (out.length() >= max) return
        val pat = escapeLike(q) + "%"
        val (extra, extraArgs) = srcClause(srcFilter)
        // 【排序分两种，按查的是不是分组索引行决定】
        //   · 普通条目（车牌号段 粤A..粤Z、人物名…）→ ORDER BY word：
        //     字典序出结果，粤A 粤B 粤C 依次排；早先没有 ORDER BY，
        //     SQLite 按插入顺序返回 = 万象 tips_show.txt 的原表顺序，看着就是乱的。
        //   · 分组索引行（q 以 __cat 开头，命中 __cat_京/__cat_粤…）→ ORDER BY seq：
        //     这里的顺序是**万象源文件里的行政区划顺序**（京津冀晋蒙…），
        //     按 Unicode 排会把省份打乱成「京冀沪…」，比原顺序更难找。
        val orderBy = if (q.startsWith("__cat")) "seq" else "word"
        db.rawQuery(
            "SELECT word, def, src FROM dict WHERE word LIKE ? ESCAPE '\\'$extra " +
                "ORDER BY $orderBy, $dictOrderClause LIMIT ?",
            arrayOf(pat) + extraArgs + max.toString()).use { c ->
            while (c.moveToNext() && out.length() < max) putHit(c, out, seen)
        }
    }

    /** 子串兜底（仅短 query；全扫但 LIMIT 提前停） */
    private fun addSubstring(
        db: SQLiteDatabase, q: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
        srcFilter: String = "",
    ) {
        if (out.length() >= max) return
        val pat = "%" + escapeLike(q) + "%"
        val (extra, extraArgs) = srcClause(srcFilter)
        // 与前缀匹配同口径：普通条目按字典序（粤A 粤B…），分组索引行按源顺序（行政区划）
        val orderBy = if (q.startsWith("__cat")) "seq" else "word"
        db.rawQuery(
            "SELECT word, def, src FROM dict WHERE word LIKE ? ESCAPE '\\'$extra " +
                "ORDER BY $orderBy, $dictOrderClause LIMIT ?",
            arrayOf(pat) + extraArgs + max.toString()).use { c ->
            while (c.moveToNext() && out.length() < max) putHit(c, out, seen)
        }
    }

    /**
     * 释义/正文反查：def LIKE '%q%'，仅收含中文的释义（排除纯拼音），全扫 LIMIT 提前停。
     *
     * 【为什么这里一并解决「输入诗句反查诗题」】
     * 用户记得「床前明月光」，但未必记得诗题是《静夜思》；uld 版这里只扫 def，
     * 理论上能中就中，实际却常常查不到，原因有二，都已在本方法修掉：
     *  1. 建库时同名词条被 INSERT OR IGNORE 吞掉（见 [buildDictDb] 的 word_key），
     *     古文那一份根本没入库，正文自然搜不到；
     *  2. 命中结果不排序：SQLite 按插入顺序返回，一条刚入库的冷僻词条
     *     会排在《静夜思》前面把上限名额吃掉。这里改成「正文含 query 的优先，
     *     词条短的在前」，用户输入一句诗时，诗题总在第一条。
     */
    private fun addDefReverse(
        db: SQLiteDatabase, q: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
        srcFilter: String = "",
    ) {
        if (out.length() >= max) return
        val pat = "%" + escapeLike(q) + "%"
        val (extra, extraArgs) = srcClause(srcFilter)
        // 逐行过滤：跳过纯拼音/纯 ASCII 释义（frost 词库大量词条 def 仅为拼音串），
        // 放宽扫描上限为 max*5 行，凑满 max 条含中文释义即停
        // 分两轮扫：先扫「篇幅短」的命中（诗、谚语、成语这类本身就该短），
        // 再扫长的（散文、长释义）。
        //
        // 【为什么要分轮，不能一条 SQL 排完】def LIKE '%q%' 走不了索引，
        // 只能全表扫；若让 SQLite 排序，它必须把**全部命中行**读进临时 B-tree
        // 再吐前 N 条。常用字能命中上千行，等于把整库搬进内存排一次，
        // 比不排序还慢一个量级。这里反过来：先按 LIMIT 边扫边收（便宜），
        // 收满就停；第一轮用 LENGTH(def) < 200 这个廉价过滤把长文挡在外面，
        // 第二轮才放开。用户体验是「短诗先出来、长文垫后」，成本仍是两遍顺序扫。
        val thresholds = arrayOf("AND LENGTH(def) < 200", "")
        for (round in thresholds.indices) {
            if (out.length() >= max) break
            db.rawQuery(
                "SELECT word, def, src FROM dict WHERE def LIKE ? ESCAPE '\\'$extra " +
                    thresholds[round] + " ORDER BY LENGTH(def) ASC",
                arrayOf(pat) + extraArgs).use { c ->
                var scanned = 0
                while (c.moveToNext() && out.length() < max && scanned < max * 5) {
                    scanned++
                    val d = c.getString(1) ?: ""
                    // 跳过纯拼音/纯 ASCII 释义（frost 词库大量词条 def 仅为拼音串）
                    val hasChinese = d.any { it.code in 0x4E00..0x9FFF }
                    if (!hasChinese) continue
                    putHit(c, out, seen)
                }
            }
        }
    }

    /** 长文本最大正向匹配：逐位置尝试 1..6 长度点查，收集输入框中出现的词条 */
    private fun scanTextMatches(
        db: SQLiteDatabase, text: String,
        out: org.json.JSONArray, seen: java.util.HashSet<String>, max: Int,
        srcFilter: String = "",
    ) {
        val n = text.length
        // 限制扫描长度：全文过长只取前 300 字符，避免点查过多
        val limit = minOf(n, 300)
        val (extra, extraArgs) = srcClause(srcFilter)
        val sql = "SELECT word, def, src FROM dict WHERE word = ?$extra ORDER BY $dictOrderClause"
        var i = 0
        while (i < limit && out.length() < max) {
            var matched = false
            val maxLen = minOf(6, limit - i)
            var l = maxLen
            while (l >= 1 && !matched) {
                val sub = text.substring(i, i + l)
                if (!seen.contains(sub)) {
                    db.rawQuery(sql, arrayOf(sub) + extraArgs).use { c ->
                        if (c.moveToFirst()) {
                            putHit(c, out, seen)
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

    /**
     * 面板查询实际使用的条数上限（插件可在 manifest 里用 `dict:{"panelMax":N}` 覆盖）。
     *
     * 默认 [PANEL_DICT_MAX] 的 60 是按车牌的规模估的（31 个省级分组、单省最多 24 个号段）。
     * 但化学元素有 119 条，且元素名首字两两不同——没法像车牌那样按首字分组下钻，
     * 只能一次列全，60 会把 59 个元素直接砍掉，而且不报错，用户只看到「怎么少了一半」。
     *
     * 这是通用能力：宿主不判断业务，只把插件声明的值夹在 1..500 之间，
     * 防止某个插件把几万行数据一次塞进 ctx 把面板撑爆。
     */
    private val panelDictMax: Int
        get() = manifest.dictPanelMax.coerceIn(1, 500)

    /**
     * 剪贴板自动解析（后台）专用调用：与 panelModel 同一调用通路
     * （callEntry → __meng_dispatch__ → meng.invoke），action=probe。
     *
     * 与 panelModel 的区别：
     * - 不带 onNetStart 回调（后台任务没有 UI 要提示）；
     * - 不进 PluginPipeline 记账（后台静默任务不该影响熔断统计，
     *   也不该被面板的连续失败连坐停用）；
     * - net 轮次由调用方（ClipboardAutoParse）自行驱动：插件返回 net 指令时
     *   调用方转发并回喂 netResponses（ctx.cache 层），再调本方法继续。
     *
     * @return 插件返回的 JSON 字符串；引擎创建/调用失败时 null（后台路径静默）。
     */
    fun autoParseInvoke(firstArg: String, ctxJson: String): String? {
        if (manifest.action != "panel") return null
        return try {
            val qjs = engine()
            val timeoutMs = if (manifest.netEnabled) PANEL_NET_CALL_TIMEOUT_MS else PANEL_CALL_TIMEOUT_MS
            // 与面板路径同样的 ctx 组装：注入 settings + store（绝不注入剪贴板原文——
            // 后台自动解析的入参只有 firstArg 里的 "站点:作品号"）
            val effCtx = runCatching {
                val o = if (ctxJson.isNotEmpty()) org.json.JSONObject(ctxJson) else org.json.JSONObject()
                injectSettings(o)
                if (!o.has("store")) o.put("store", readStoreJson())
                o
            }.getOrElse { org.json.JSONObject() }
            callEntry(qjs, ACTION_PROBE, firstArg, effCtx.toString(), timeoutMs)
        } catch (e: Exception) {
            Timber.w("autoParse invoke failed: ${e.message}")
            null
        }
    }

    companion object {
        // 数据全局变量随源码一次 load：687KB pinyin + 1.19MB data 解析耗时较长，
        // 首次加载放宽到 8s（仅一次，后续 call 复用引擎不再 load）。
        private const val SCRIPT_LOAD_TIMEOUT_MS = 8000
        private const val SCRIPT_CALL_TIMEOUT_MS = 50
        private const val PANEL_CALL_TIMEOUT_MS = 50
        /** 面板注入 ctx.results 时的词典命中上限。
         *  20 是「输入法候选栏」的尺度；面板要把结果摊成按钮列表，尺度不同：
         *  车牌 31 个省级分组、单省最多 24 个号段，20 会砍掉 11 个省。
         *  60 够覆盖最大分组，又不至于把 ctx 撑大（60 条 JSON 约 4KB）。 */
        private const val PANEL_DICT_MAX = 60
/** 面板插件单次调用的**输入**上限（UTF-8 字节）。
          *  引擎默认 2MB 是按「粘贴一段剪贴板」估的；面板联网插件不同——
          *  它要把搜索响应体、AI 响应体一起当 ctx 传进去，单个响应体本身就能
          *  到几 MB。默认 2MB 一开联网就必然 TOO_LARGE。
          *  8MB → 64MB：图站插件取回的原图要以 base64 塞进 ctx 回喂
          *  （二进制响应经 NetForwarder 转成 data URI），单张 32MB 的原图
          *  base64 后约 43MB，8MB 预算连一张都装不下，表现就是「图下载成功
          *  但面板永远渲染不出来」。64MB 让 43MB 的图有余量，
          *  同时 [NET_FEEDBACK_BUDGET_BYTES] 的 80% 水位仍在下面兜着。 */
         private const val PANEL_INPUT_LIMIT_BYTES = 64 * 1024 * 1024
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

        /**
         * 面板注入剪贴板时，最多从库里取多少行（窗口内）。
         *
         * 【为什么需要】查询已经把窗口条件下推到 SQL，但「10 分钟内刷了几千条」
         * 仍然可能发生（批量复制/脚本灌数据）。没有上限时这一下会把整段都读进内存
         * 再逐条拼字符串，面板首屏被拖住。
         *
         * 取 200：正常用户 10 分钟内不会复制这么多条；真到了这个量级，
         * 较旧的那些也早就被 [CLIPBOARD_MAX_CHARS] 的总量上限丢掉了，
         * 多读只是白费。它只是**扫描上限**，不代表注入条数。
         */
        private const val CLIPBOARD_ENTRY_SCAN_LIMIT = 200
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

        /**
         * ctx.images 最多列多少个图片文件名。
         *
         * 只影响「把插件目录里的素材排成选项」这类展示用途，不是文件系统能力；
         * 30 足够覆盖用户放几张头像/贴纸当 logo 的场景，再多面板也摆不下。
         */
        private const val PLUGIN_IMAGES_MAX = 30
        /**
         * 统一入口函数名：插件可选导出 `function meng(payload)`。
         *
         * 导出它能省掉「我该写 renderPanel 还是 transform」这类问题——
         * payload.action 会告诉插件这次是哪种调用。
         * 不导出也完全没问题：宿主回退到上面的旧函数名。
         */
        const val INVOKE_FUNCTION = "__meng_dispatch__"

        /** action 取值：与 manifest.action 同名，两边不用记两套词 */
        const val ACTION_PANEL = "panel"
        const val ACTION_TRANSFORM = "transform"
        const val ACTION_PROBE = "probe"
        const val ACTION_PAIR_RULES = "pairRules"
        const val ACTION_KEY_SOUNDS = "keySounds"
        const val ACTION_ANNOTATE = "annotate"

        /** 语音合成源：返回音频地址（见 [TtsSourceHook]） */
        const val ACTION_TTS = "tts"

        /**
         * TTS 调用的超时。
         *
         * 【为什么比粘贴路径宽得多】粘贴路径 100ms 级就会拖慢打字，而朗读是
         * 用户主动点的一次性操作，等一两秒完全可接受；插件那边可能要拼 query、
         * 做本地映射、甚至查一次网络才给出地址。给到 3 秒，仍留了熔断保护
         * （连续超时会被 PluginPipeline 停用）。
         */
        private const val TTS_CALL_TIMEOUT_MS = 3_000

        /**
         * 入口探测函数名：由公共库注入，返回 "1"/"0"。
         *
         * 【为什么必须是一个具名全局函数】引擎的 call(name) 只做
         * JS_GetPropertyStr(global, name)——它不解析点路径、也不求值表达式。
         * 想探测 `typeof meng.invoke`，只能事先在库里定义好这个壳函数。
         *
         * 【为什么返回字符串而不是布尔】引擎收结果时要求 JS_IsString，
         * 返回 true/false 会让 call 抛 BAD_RESULT。
         */
        private const val PROBE_INVOKE_SCRIPT = "__meng_probe__"

        /** 探测调用的超时：只做一次 typeof，20ms 已经很宽松 */
        private const val INVOKE_PROBE_TIMEOUT_MS = 20

        /** 词典分类文件名白名单：dict.txt / dict_cn.txt / dict_car.txt ……
         *  与 MengPackage.DICT_ENTRY 同口径（那边管解压白名单，这里管运行时重扫）。 */
        private val DICT_FILE_NAME = Regex("^dict[^/]*\\.txt$")

        /** 多级目录布局下词典所在的子目录名（与 MengPackage.NESTED_TOP 的 "dict" 一致） */
        private const val DICT_SUBDIR = "dict"

        /**
         * 扫插件目录里所有词典文件，**根目录与 dict/ 子目录都算**。
         *
         * 【为什么两处都扫而不是只扫一处】老插件把 dict_*.txt 写在根（存量 17 个
         * 包全是这样），新插件可以放进 dict/ 分类存放。只认一处就会有一半插件
         * 「词典装了但面板空白」——而这在装包阶段完全不报错（准入判定两处都放行）。
         *
         * 【为什么排序键改成相对路径】`dict/` 下的和根下的可能重名
         * （`dict.txt` 与 `dict/dict.txt`）。按裸文件名排序 + 按裸名去重会把其中
         * 一份静默吞掉；按相对路径排序时两者是不同条目，都进库，查询侧按 word
         * 去重才是「同一词不同来源」的正常语义。
         *
         * @return 按相对路径排序的 File 列表（File 对象本身指向真实位置）
         */
        private fun scanDictFiles(dir: File): List<File> {
            val root = dir.listFiles { f -> f.isFile && DICT_FILE_NAME.matches(f.name) }
                ?.toList() ?: emptyList()
            // dict/ 下不限 dict_*.txt 前缀：进这个目录就已经表达了「这是词典」，
            // 再要求文件名带 dict 前缀是多余约束（作者写 dict/poetry.txt 更自然）。
            val sub = File(dir, DICT_SUBDIR)
                .listFiles { f -> f.isFile && f.name.endsWith(".txt", ignoreCase = true) }
                ?.toList() ?: emptyList()
            // 排序键用「相对插件目录的路径」，保证根目录条目永远排在 dict/ 之前，
            // 同一位置内再按名序 —— 构建顺序稳定，排查时 SQLite 里的 seq 可复现。
            return (root + sub).sortedBy { it.relativeTo(dir).path }
        }

        /** 从目录加载脚本插件；缺 manifest.json 或 plugin.js、type!=script 返回 null */
        fun from(dir: File): ScriptPlugin? {
            if (!dir.isDirectory) return null
            val mf = File(dir, "manifest.json")
            if (!mf.exists()) return null
            // 命令表与 manifest 同级、独立成文件。读不到就是没声明命令（不是错误）。
            // 坏文件也不阻断加载：命令只是附加入口，面板/粘贴变换该照常能用。
            val base = MengPackage.parseManifest(mf.readText()) ?: return null
            val manifest = base.copy(
                commands = PluginCommands.parse(File(dir, PluginCommands.FILE)).commands
            )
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
            // 根目录 + dict/ 子目录一起扫（见 [scanDictFiles] 的注释）
            val dictFiles = scanDictFiles(dir)
            return ScriptPlugin(
                manifest = manifest,
                scriptSource = script.readText(),
                rulesJson = rulesText,
                pinyinJson = pinyinText,
                dataJson = dataText,
                dictFiles = dictFiles,
                dictDir = dir,
            )
        }
    }
}