/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin
import android.content.Context
import org.fcitx.fcitx5.android.plugin.native.NativePanelHook
import org.fcitx.fcitx5.android.plugin.native.NativeProbeHook
import org.fcitx.fcitx5.android.plugin.native.NativePlugins
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipFile
/**
 * 插件加载器：来源注册 → 校验纳管 → 状态机 → 快照分发。
 *
 * 插件全部来自 files/plugins/<id>/（.meng 独立安装包解包目录），不内置任何插件。
 * 校验规则（加载即拒，运行不炸）：id 冲突 / apiVersion 高于宿主 / hooks 声明
 * 与实现接口不符 → Incompatible 展示，不抛异常。
 */
object PluginHost {
    /** 插件目录里被当作「图片素材」的扩展名（logo / 背景图 / 贴纸共用同一套判定） */
    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp")
    /**
     * 素材图落盘后的长边上限。
     *
     * 【为什么是 1600】素材只有两个用途：logo（画成码中心一个方块，最大 200px
     * 量级）和背景图（按模块数取面积平均，模块最多 177，每模块要 3×3 源像素
     * → 531px 就够）。1600 对 531 留了 3 倍余量，缩到 800 的极端情况下每模块
     * 仍有 4×4 以上的真实像素，面积平均不会退化成点取样。
     *
     * 【再小会怎样】若素材长边只比模块数大一点点，每模块只覆盖 1~2 个像素，
     * 面积平均就变成点取样——实测点取样与面积平均的模块亮度差 14 级（全量程
     * 255），照片会明显发噪。
     */
    private val ASSET_MAX_EDGE = 1600
    private val sources = CopyOnWriteArrayList<PluginSource>()
    /** 全部纳管插件（含 Incompatible），顺序=注册序 */
    private val all = CopyOnWriteArrayList<Plugin>()
    /** id → 来源类型 缓存，避免每次 snapshot 全量重扫磁盘（sourceKindOf 用） */
    private val sourceKindCache = HashMap<String, PluginSourceKind>()
    @Volatile private var initialized = false
    /** 已触发过预热的插件 id：同一 id 只起一次线程（升级后 invalidate 清空重来） */
    private val prewarmed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** 首次访问时初始化（PasteGateway 首次使用时惰性初始化） */
    @Synchronized
    fun ensureInitialized() {
        if (initialized) return
        initialized = true
        // 【顺序有意义】内置源先注册：reloadFrom 里「id 已存在就跳过」，
        // 于是同 id 时内置那份胜出。外部目录里即便残留同名目录也不会顶掉内置版。
        registerSource(NativeSource)
        registerSource(ExternalSource)
    }

    /**
     * 【启动期预热】把 [ensureInitialized] 及其派生的全部重活提前到后台线程。
     *
     * 【为什么必须有这个入口】`ensureInitialized()` → `registerSource` → `reloadFrom`
     * 这条链做的是：
     *   ① 遍历 files/plugins/ 下每个插件目录，逐个把 plugin.js / data.json /
     *      rules.json / pinyin.json **读进内存**（贴纸包那种几 MB 的 data.json 也在内）；
     *   ② 对每个面板型插件起预热线程（rimeLua 全表同步 / dict.db 建库 / QuickJS 引擎）；
     *   ③ 建 sourceKindCache。
     * 而原先它**只在 snapshot() 或 panelModelOf() 时才被调用**——这两个恰好是
     * 「用户点开面板」与「打开状态条」的时刻。于是预热被它本该避免的那一次点击触发，
     * 用户看到的就是「第一次打开面板必卡，之后都很快」。
     *
     * 【为什么放在服务启动而不是懒加载】懒加载等于「谁先打开谁付账」，而第一次
     * 打开恰恰是用户对新装插件最没耐心的一次。
     *
     * 【为什么自带线程且低优先级】这里只负责「把活派出去」，绝不能让键盘首帧等它。
     * 用 MIN_PRIORITY 让调度器把 IO 让给正在做入场动画的主线程。
     * 失败一律吞掉：预热只是提速，真正的错误路径仍由各调用点自己报。
     */
    fun prewarmAllAsync(tag: String = "startup") {
        Thread({
            val t0 = android.os.SystemClock.elapsedRealtime()
            runCatching { ensureInitialized() }
                .onFailure { Timber.w("plugin host prewarm($tag) failed: ${it.message}") }
            // 只统计不等待：各插件的预热线程（plugin-prewarm-<id>）是独立守护线程，
            // 这里返回后它们继续跑。面板打开时若还没跑完，走的是原来那条快路径。
            Timber.i(
                "plugin host prewarm($tag): ${all.size} plugin(s) in " +
                    "${android.os.SystemClock.elapsedRealtime() - t0}ms"
            )
        }, "plugin-host-init-$tag").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }
    fun registerSource(source: PluginSource) {
        if (sources.any { it.kind == source.kind }) return
        sources.add(source)
        reloadFrom(source)
    }
    /** 目录变化（安装/卸载插件后）调用来重扫 */
    @Synchronized
    fun invalidate() {
        // 释放旧插件持有的 QuickJS 引擎（大数据常驻需显式回收）
        all.forEach { plugin -> PluginCaps.release(plugin) }
        all.clear()
        sourceKindCache.clear()
        // 升级/重装后 id 不变，不清空就再也不会预热 —— 新版本带的 Lua 数据永远等不到转换
        prewarmed.clear()
        // 插件重扫/卸载后，成对规则缓存里的内容可能已经不存在了（插件被删）
        // 或已经变了（插件升级）。一并失效，下次按键重新取表。
        org.fcitx.fcitx5.android.input.pair.AutoPairConfig.invalidate()
        // 按键发声同理：插件被删/升级后，映射里的文件名可能已不存在
        org.fcitx.fcitx5.android.input.keysound.KeySoundConfig.invalidate()
        sources.forEach { reloadFrom(it) }
    }
    private fun reloadFrom(source: PluginSource) {
        val seen = HashSet<String>()
        for (plugin in source.discover()) {
            val m = plugin.manifest
            if (!seen.add(m.id) || all.any { it.manifest.id == m.id }) continue // id 冲突拒载
            all.add(plugin)
            sourceKindCache[m.id] = source.kind
            // 大数据脚本插件（pinyin/data 数 MB）首次加载耗时可能数秒，
            // 后台预热引擎，避免首次粘贴被管线 100ms 超时打断。
            // 【预热仍是脚本专属】它预热的是 QuickJS 引擎与宿主侧词典库，
            // 原生插件没有这两样可热的东西。判据集中在 PluginCaps，调用点不再写类型。
            if (plugin is ScriptPlugin) {
                if (PluginCaps.isHeavy(plugin)) plugin.warmUp()
                prewarmPanel(plugin)
            }
        }
    }

    /**
     * 面板插件预热：把「开面板那一下才现做」的三件重活提前到后台。
     *
     * 【为什么需要】面板的 UI 模型是**一整棵界面树的一次性返回值**——页签、网格、
     * 每个格子都在 `renderPanel` 返回的那个字符串里。在它返回之前，容器里没有
     * 任何东西可画，用户看到的是空面板（浅色主题下就是「白屏」）。
     * 而首次安装时这一下要同时做三件事，任何一件都能让人干等：
     *
     *  1. `RimeLuaDict.syncDeclared` —— 按 manifest.rimeLua 把万象
     *     `lua/data/tips_show.txt` 全表扫四遍，分别转成 dict_car / dict_chem /
     *     dict_formula / dict_person。车牌那条还要逐行 autoOrient 判方向 + merge 去重。
     *  2. `warmDict` —— 把四份 txt 流式灌进 SQLite（dict.db），首次是建库。
     *  3. `warmUp` —— 建 QuickJS 运行时并 load 脚本。
     *
     * 提前做的收益：安装完（或宿主启动扫描完）这个线程就跑完了，之后每次开面板
     * 三件全部命中快路径（stat 比对 / 库已存在 / 引擎已持有），首次与后续一样快。
     *
     * 【为什么放在安装/扫描之后而不是懒加载】懒加载等于「谁先打开谁付这笔账」，
     * 而第一次打开恰恰是用户对新插件最没耐心的一次。
     *
     * 失败一律吞掉：预热只是提速，真正的错误路径仍由 [panelModelOf] 内的
     * `syncDeclared` / `panelModel` 自己报，不该因为预热失败就影响可用性。
     */
    private fun prewarmPanel(plugin: ScriptPlugin) {
        val m = plugin.manifest
        // 只有面板型脚本插件需要：粘贴变换类走管线，本来就有 warmUp 兜底
        if (m.action != "panel") return
        if (!prewarmed.add(m.id)) return
        Thread({
            try {
                if (m.rimeLua.isNotEmpty()) {
                    runCatching { RimeLuaDict.syncDeclared(m.id, m.rimeLua) }
                }
                runCatching { plugin.warmDict() }
                runCatching { plugin.warmUp() }
            } catch (e: Throwable) {
                Timber.w("prewarm ${m.id} failed: ${e.message}")
            }
        }, "plugin-prewarm-${m.id}").apply {
            isDaemon = true
            start()
        }
    }
    /** 管线执行前快照：运行中启停不影响当次执行 */
    fun snapshot(): List<PluginInfo> {
        ensureInitialized()
        return all.map { plugin ->
            val m = plugin.manifest
            val state = when {
                !compatible(plugin) -> PluginState.Incompatible
                !userEnabled(m) -> PluginState.Disabled
                PluginPipeline.shouldTrip(m.id) -> PluginState.Tripped
                else -> PluginState.Enabled
            }
            PluginInfo(
                manifest = m,
                state = state,
                stats = PluginPipeline.statsOf(m.id),
                source = sourceKindOf(m.id),
            )
        }
    }
    /** 管线取可用插件：Enabled 且声明了 PasteTransform 且实现正确 */
    fun activePastePlugins(): List<Plugin> {
        ensureInitialized()
        return all.filter { p ->
            val m = p.manifest
            compatible(p) && userEnabled(m) && !PluginPipeline.shouldTrip(m.id) &&
                PluginHook.PasteTransform in m.hooks && p is PasteTransformHook
        }.sortedByDescending { it.manifest.priority }
    }
    /**
     * 向指定插件索取它的成对规则表（成对输入用）。
     *
     * 宿主**不解析**这里返回的内容含义，只当作不透明数据交给调用方约束层。
     * 这样宿主永远不需要认识任何具体符号：插件想加 `⟨⟩` 只是改自己的规则表。
     *
     * 只接受同时满足三条的插件：声明了 KeyCommit hook、实现了 KeyCommitHook 接口、
     * 已启用且未熔断。任一条不满足都返回 null（调用方视作「不介入」）。
     */
    suspend fun pairRulesOf(pluginId: String): String? {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId } ?: return null
        val m = plugin.manifest
        if (!compatible(plugin) || !userEnabled(m) || PluginPipeline.shouldTrip(m.id)) return null
        if (PluginHook.KeyCommit !in m.hooks) return null
        if (plugin !is KeyCommitHook) return null
        return runCatching { plugin.pairRules() }.getOrNull()
    }

    /**
     * 按键发声：向插件要「按键 → 音频」映射表。
     *
     * 与 [pairRulesOf] 同一套门禁（兼容性 / 用户开关 / 熔断），
     * 理由一样：插件关掉或熔断时宿主一个音都不该播。
     */
    suspend fun keySoundsOf(pluginId: String): String? {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId } ?: return null
        val m = plugin.manifest
        if (!compatible(plugin) || !userEnabled(m) || PluginPipeline.shouldTrip(m.id)) return null
        if (PluginHook.KeySound !in m.hooks) return null
        if (plugin !is KeySoundHook) return null
        return runCatching { plugin.keySounds() }.getOrNull()
    }

    /**
     * 短链展开：取「第一个声明了 shortLink 且当前可用」的插件 id，用于记账与日志。
     *
     * 【为什么返回 id 而不是布尔】实现完全在宿主（[ShortLinkResolver]），
     * 但「谁声明的这件事」要落到这个插件头上：它的统计里应当能看到这次调用，
     * 用户关掉它之后短链就不再展开。返回 id 而不是 true，是为了让调用点
     * 能在一次粘贴里只问一次、把 id 传下去，同时不把「是否可用」的判定
     * 分散到粘贴路径里。
     *
     * 门禁与 [pairRulesOf] 一致：兼容 / 用户启用 / 未熔断。三者缺一不可——
     * 一个被熔断的插件不该还能改变用户上屏的文字。
     *
     * @return 插件 id；无可用声明者返回 null
     */
    fun shortLinkOwner(): String? {
        ensureInitialized()
        return all.firstOrNull { p ->
            val m = p.manifest
            m.shortLink && compatible(p) && userEnabled(m) && !PluginPipeline.shouldTrip(m.id)
        }?.manifest?.id
    }

    // ===== 语音合成源（第三方 TTS 插件）=====
    //
    // 【这一组方法为什么在宿主而不是插件里】《语音参数》这张设置页是宿主画的，
    // 下拉列表也在宿主的对话框里。插件脚本跑在设置页之外（它是 settings 型，
    // 根本没有面板），没法参与这个对话框——所以「有哪些可选通道」只能由宿主列举。
    // 但**哪些插件算通道**不由宿主规定：插件在 manifest 里写 `tts:true` 自报，
    // 宿主只按这个声明筛选。多一个 TTS 服务 = 装一个插件，宿主不改一行。

    /**
     * 列出所有可作为「合成通道」的插件：`(设置值, 显示名)` 列表。
     *
     * 设置值是 `plugin:<id>`，与内置通道 `system` / `mtts` 在同一个下拉里共存。
     * 带前缀的理由：插件 id 是用户可预见的字符串，万一将来某个内置通道恰好叫
     * 某个插件的 id，裸 id 就会撞车——而撞车的症状是「选了这个却走了那个」，
     * 没有任何报错。前缀让两个命名空间永久分开。
     *
     * 门禁与 [shortLinkOwner] 一致：兼容 / 用户启用 / 未熔断。三缺一都不能出现，
     * 否则用户会看到一个「选了不生效」的选项。
     */
    fun ttsSourceChoices(): List<Pair<String, String>> {
        ensureInitialized()
        return all.filter { p ->
            val m = p.manifest
            m.tts && compatible(p) && userEnabled(m) && !PluginPipeline.shouldTrip(m.id)
        }.map { "${TTS_PLUGIN_PREFIX}${it.manifest.id}" to it.manifest.name }
    }

    /** 设置值的插件前缀，见 [ttsSourceChoices] */
    const val TTS_PLUGIN_PREFIX = "plugin:"

    /**
     * 当前选中的合成通道对应哪个插件；内置通道（system/mtts）或插件不可用 → null。
     *
     * 【为什么这里要按 id 再查一次而不是直接信设置值】设置值是用户上一步存的字符串，
     * 从那之后插件可能已被停用、熔断、卸载。朗读时以**当下**的可用性为准，
     * 不然「插件卸了但下拉还停在它上面」会让朗读一直静默失败。
     */
    fun ttsPluginOf(engineValue: String): String? {
        val id = engineValue.trim().removePrefix(TTS_PLUGIN_PREFIX)
        if (!engineValue.trim().startsWith(TTS_PLUGIN_PREFIX)) return null
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == id } ?: return null
        val m = plugin.manifest
        if (!m.tts || !compatible(plugin) || !userEnabled(m) || PluginPipeline.shouldTrip(m.id)) return null
        return id
    }

    /**
     * 让某个 TTS 插件给出「这段文字的音频地址」。
     *
     * 只解析到「地址 + 可选请求头」这一层就交给调用方，**不在宿主这里下载**：
     * 下载要遵守体积封顶、扩展名识别、代理设置，那些逻辑已经在
     * [org.fcitx.fcitx5.android.input.MttsTtsClient] 里有一份，复制第二份必然分叉。
     *
     * @return 成功给 (url, headers)；插件拒绝/超时/返回 error 给 (null, 原因)
     */
    fun ttsUrlOf(
        pluginId: String,
        text: String,
        speed: Float,
        pitch: Float,
    ): TtsSourceResult {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId }
            ?: return TtsSourceResult.fail("插件不存在或已卸载")
        // 【两处 hook 判定】manifest 声明管「该不该被问」，接口判定管「问得到吗」。
        // 只判一处的话，一个声明了却没实现的插件会让这里 ClassCastException。
        if (PluginHook.Tts !in plugin.manifest.hooks) return TtsSourceResult.fail("插件未声明 TTS 能力")
        val source = PluginCaps.ttsSource(plugin)
            ?: return TtsSourceResult.fail("插件未实现合成源接口")
        val started = System.nanoTime()
        var err: Throwable? = null
        val raw = try {
            source.ttsUrl(text, speed, pitch)
        } catch (e: Throwable) {
            err = e
            null
        } finally {
            // 【这里为什么不套 counted】counted 会把异常原样往外抛，而 TTS 的
            // 语义是「插件挂了也要给调用方一句人话」——上层拿到 null 会静默
            // 退回系统 TTS，比抛一个没人 catch 的异常好。所以记账照抄一份，
            // 但异常不外抛。口径仍是同一套 recordPanelCall：TTS 插件的 calls
            // 才不会是 0，连续失败也才会被熔断拦下（否则坏插件拖死每次朗读）。
            PluginPipeline.recordPanelCall(
                pluginId, (System.nanoTime() - started) / 1_000_000, err,
            )
        } ?: return TtsSourceResult.fail(err?.message ?: "插件未返回结果")
        return parseTtsPayload(raw)
    }

    /**
     * 解析插件返回的载荷：可以是裸 URL，也可以是带 headers/error 的对象。
     *
     * 【为什么要容错三种形状】插件作者最先想到的一定是「直接返回地址」，
     * 那是最自然的写法。要求他必须包一层 `{url:...}` 才能用，只会让人写错。
     * 而真需要额外请求头（有些服务把 key 放头里）时，裸串又表达不了——
     * 所以两种都收，另外把 `{error:...}` 单独认出来：插件明明说了原因，
     * 宿主却只报「格式不对」，用户就再也拿不到那句有用的话了。
     */
    private fun parseTtsPayload(raw: String): TtsSourceResult {
        val t = raw.trim().removeSurrounding("\"")
        if (t.isEmpty() || t == "null") return TtsSourceResult.fail("插件未返回音频地址")
        // 不像对象就按裸 URL 处理（含 :// 才当地址，避免把一句错误文案当地址去请求）
        if (!t.startsWith("{")) {
            return if (t.contains("://")) TtsSourceResult(t, emptyMap())
            else TtsSourceResult.fail(t)
        }
        val o = runCatching { org.json.JSONObject(t) }.getOrNull()
            ?: return TtsSourceResult.fail("插件返回的不是合法对象")
        o.optString("error").takeIf { it.isNotBlank() }?.let { return TtsSourceResult.fail(it) }
        val url = o.optString("url").trim()
        if (url.isEmpty()) return TtsSourceResult.fail("插件返回里没有 url")
        val headers = o.optJSONObject("headers")?.let { h ->
            buildMap {
                val it = h.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = h.optString(k, "")
                    if (v.isNotEmpty()) put(k, v)
                }
            }
        } ?: emptyMap()
        return TtsSourceResult(url, headers)
    }

    /**
     * 插件给出的合成源：地址 + 可选请求头，或一句可展示的失败原因。
     *
     * 【为什么不用 Pair】两个 String/Map 字段一旦调换位置，编译器照样通过，
     * 症状是「把原因当地址去请求」——出错点在运行期最深处，排查极难。
     * 带名字的结果类型让这类错误在装载期就消失。
     */
    data class TtsSourceResult(
        /** 音频地址；null 表示这次合成不了 */
        val url: String? = null,
        /** 随下载一起发送的请求头（如 Authorization），由插件给出 */
        val headers: Map<String, String> = emptyMap(),
        /** url 为 null 时的可读原因，直接展示给用户 */
        val reason: String? = null,
    ) {
        companion object {
            fun fail(reason: String) = TtsSourceResult(url = null, reason = reason)
        }
    }

    /**【.meng 安装】安装成功后重扫 */
    fun installMeng(uri: android.net.Uri): MengPackage.InstallResult {
        ensureInitialized()
        val r = MengPackage.install(uri, appContext)
        if (r.success) invalidate()
        return r
    }

    /**
     * 【zip 容器安装】一个 zip 内可含一个或多个 .meng 插件，逐个按现有流程安装。
     *
     * 兼容策略（按内容判断，不依赖 mime）：
     * - 外层 zip 内含 .meng 条目 → 批量容器，逐个安装，返回每个的独立结果；
     * - 无 .meng 条目（即选中的就是单个 .meng 包本身）→ 按单包安装。
     * 每个子包仍走 MengPackage.installFromFile 校验 + 落盘；任一成功都会触发重扫。
     */
    data class ZipInstallResult(
        val results: List<MengPackage.InstallResult>,
        val okCount: Int = results.count { it.success },
    )

    fun installMengOrZip(uri: android.net.Uri): ZipInstallResult {
        ensureInitialized()
        // 先拷贝到本地缓存文件，避免流式 zip 多次读取同一 uri 的兼容问题
        val tmp = File(appContext.cacheDir, "mengzip_${System.currentTimeMillis()}.zip")
        try {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            } ?: return ZipInstallResult(emptyList())
        } catch (e: Exception) {
            return ZipInstallResult(listOf(MengPackage.InstallResult(false, error = "unreadable: ${e.message}")))
        }
        var changed = false
        val results = runCatching {
            val innerMengs = ZipFile(tmp).use { zip ->
                zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.endsWith(".meng", ignoreCase = true) }
                    .filter { !it.name.contains("..") && !it.name.startsWith("/") } // 防路径穿越
                    .toList()
            }
            if (innerMengs.isEmpty()) {
                // 没有 .meng 条目：选中物本身就是单个 .meng 包，直接按单包安装
                val r = MengPackage.installFromFile(tmp, appContext)
                if (r.success) changed = true
                listOf(r)
            } else {
                ZipFile(tmp).use { zip ->
                    innerMengs.map { entry ->
                        val inner = File(
                            appContext.cacheDir,
                            "inner_${System.currentTimeMillis()}_${entry.name.replace('/', '_')}"
                        )
                        try {
                            zip.getInputStream(entry).use { i -> inner.outputStream().use { o -> i.copyTo(o) } }
                            val r = MengPackage.installFromFile(inner, appContext)
                            if (r.success) changed = true
                            r
                        } catch (e: Exception) {
                            MengPackage.InstallResult(false, error = e.message)
                        } finally {
                            inner.delete()
                        }
                    }
                }
            }
        }.getOrElse { e ->
            listOf(MengPackage.InstallResult(false, error = "invalid zip: ${e.message}"))
        }
        tmp.delete()
        if (changed) invalidate()
        return ZipInstallResult(results)
    }

    /** 兼容别名：批量容器安装 */
    fun installMengZip(uri: android.net.Uri): ZipInstallResult = installMengOrZip(uri)
/**
     * 【.meng 卸载】删除插件目录，恢复未装状态。
     *
     * 【原生插件不能这样卸】它们的实现是编进 dex 的 Kotlin 类，磁盘上没有对应目录。
     * 删掉无从谈起，而且那等于删掉宿主自己的功能——重装应用才会回来。
     * 对内置插件，正确的动作是「停用」。这里直接拒绝，避免一条指令造成不可恢复的状态。
     */
    fun uninstall(pluginId: String): Boolean {
        ensureInitialized()
        if (isNative(pluginId)) return false
        val dir = File(appContext.filesDir, "plugins/$pluginId")
        if (!dir.exists()) return false
        prefEdit().remove(pluginKey(pluginId)).commit()
        PluginPipeline.resetStats(pluginId)
        // 【数据包跟着走】数据包的挂载点是「某个插件」，插件没了它们就没有
        // 读者了。留着不只是占空间：用户在数据页能看到一坨文件，却找不到
        // 任何能用到它的地方——那比文件消失更难理解。
        //
        // 这个删除不可逆，但和插件本体是同一个动作：用户点的是「卸载这个插件」，
        // 他的心智里那一整套（代码 + 词库 + 贴纸）都该消失。
        runCatching { MengDataPack.uninstallAll(appContext, pluginId) }
        return runCatching { dir.deleteRecursively() }.getOrDefault(false).also {
            if (it) invalidate()
        }
    }

    /**
     * 该插件是否由宿主原生实现（随 APK 内置）。
     *
     * 【为什么由 id 判定而不是查内存里的实例】安装流程（[MengPackage]）在落盘之前
     * 就要拒绝「覆盖内置插件」，那时新插件还没进 [all]。用注册表判定与装载状态无关，
     * 两处结论天然一致。
     */
    fun isNative(pluginId: String): Boolean = NativePlugins.isNative(pluginId)

    /**【首次安装默认关闭】新装插件（官方/第三方一视同仁）默认 enabled=false，
     *  用户在插件列表手动开启后才参与粘贴管线/面板。升级（目录已存在）不受影响，
     *  保留用户既有开关状态。由 MengPackage.installFromFile 在落盘成功后调用。 */
    fun markNewInstall(pluginId: String) {
        prefEdit().putBoolean(pluginKey(pluginId), false).commit()
    }
    fun setEnabled(pluginId: String, enabled: Boolean) {
        prefEdit().putBoolean(pluginKey(pluginId), enabled).commit()
        if (enabled) PluginPipeline.resetStats(pluginId) // 重新启用时清熔断
        // 启停直接决定「这个插件还发不发声 / 还补不补右」：
        // 关掉后若不失效，缓存里的映射仍会驱动按键发声，表现为「关了还在响」。
        org.fcitx.fcitx5.android.input.pair.AutoPairConfig.invalidateAndReload()
        org.fcitx.fcitx5.android.input.keysound.KeySoundConfig.invalidateAndReload()
    }
    fun resetBreaker(pluginId: String) {
        PluginPipeline.resetStats(pluginId)
    }
    fun isEnabled(pluginId: String): Boolean {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId } ?: return false
        return userEnabled(plugin.manifest) && !PluginPipeline.shouldTrip(pluginId)
    }

    /**
     * 取面板型脚本插件的自绘 UI 模型（action=panel 且 ui=frame）；无则 null。
     *
     * [onNetStart] 在脚本第一次声明「我需要发网络请求」时被调用（在后台线程上）。
     * 宿主窗口用它把空白的等待期换成真实等待动画——不传就只是没有进度提示，
     * 渲染结果完全一样。
     */
    /**
     * 记一次插件调用（耗时 + 失败数）后返回结果。
     *
     * 【为什么单独抽出来】改造前 `recordPanelCall` 的 try/catch/finally 在
     * 面板、探针、TTS 五处逐字重复。重复本身不难看，问题是**口径**：
     * 将来给统计加一列（比如 P99 耗时、按能力分类计数）要改五处，
     * 漏一处就是某类插件的 calls 恒为 0 —— 而这种错在界面上看不出来，
     * 只会表现为「这个插件的统计一直是 0」。
     *
     * 【为什么异常照样往外抛】记账是旁路，不能改变调用语义。插件抛异常时
     * 上层要能拿到它（[PluginPipeline] 的熔断、面板的失败提示都靠这个）。
     */
    private fun <T> counted(pluginId: String, block: () -> T): T {
        val started = System.nanoTime()
        var err: Throwable? = null
        try {
            return block()
        } catch (e: Throwable) {
            err = e
            throw e
        } finally {
            PluginPipeline.recordPanelCall(
                pluginId, (System.nanoTime() - started) / 1_000_000, err,
            )
        }
    }

    fun panelModelOf(
        pluginId: String,
        query: String? = null,
        ctxJson: String? = null,
        onNetStart: ((hint: String?) -> Unit)? = null,
    ): String? {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId } ?: return null
        val renderer = PluginCaps.panelRenderer(plugin) ?: return null
        // 【不再同步 rimeLua】
        //
        // 原实现在每次渲染面板前无条件 syncDeclared：把万象 tips_show.txt 全表
        // 按四条声明各扫一遍（车牌那条还要逐行判方向 + merge），首次再建 SQLite。
        // 但面板首屏六个页签（常用/历法/工具/数据/统计/设置）**一个字都不查词典**，
        // 却每次开面板都要替「数据」页付这笔钱——这就是「第一次打开很慢」的主因。
        //
        // 现在改成按需触发：ScriptPlugin.searchDict / listDict 真正要用词典时
        // 才调 syncRimeLuaIfNeeded()（空 query 直接跳过）。装完插件的后台预热
        // （[prewarmPanel]）仍会提前把数据备好，所以点「数据」时通常也是快的。
        // 铁律不变：不复制数据、跟随万象更新——只是把「什么时候转」挪到真正需要时。
        //
        // 【记账放在这里而不是各实现里】panel 型插件不走粘贴管线，
        // 旧实现里 calls 恒为 0（AI 助手聊了上百轮统计仍是 0 就是这个原因）。
        // 原生与脚本共用这一处记账，才不会出现「换了实现统计就断」。
        return counted(pluginId) { renderer.render(query, ctxJson, onNetStart) }
    }

    /**
     * TODO 插件的到期提醒 tick（onStartInputView 触发，fcitx 后台线程）。
     *
     * 链路：调插件 renderPanel({action:{cmd:"tick"}})（ctx.store/settings 由
     * panelModel 常规注入）→ 插件命中提醒窗口则返回
     * {type:"label", text, style:"toast"|"dialog", commit:STORE 全量写回（标记 notified）}；
     * 未命中返回 null，宿主完全静默。
     *
     * 为什么不做 AlarmManager：需求语义就是「打开输入法后才提醒」，
     * 键盘不弹不打扰；一次 tick = 一次本地脚本调用，开销毫秒级。
     *
     * 【为什么这里仍按 id 取 ScriptPlugin，不走 PluginCaps】tick 不是一项
     * 「能力」，它要的是**具体那个插件**：ctx.store 注入、store.json 写回、
     * notified 标记，全都依赖脚本插件那套持久化。换个实现这套语义就变了，
     * 所以这里判类型是对的——不是遗漏的统一化。
     */
    fun todoTick() {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == "todo" } as? ScriptPlugin ?: return
        val ctx = org.json.JSONObject()
            .put("action", org.json.JSONObject().put("cmd", "tick"))
            .toString()
        val model = runCatching { plugin.panelModel(null, ctx, null) }.getOrNull() ?: return
        val o = runCatching { org.json.JSONObject(model) }.getOrNull() ?: return
        val text = o.optString("text", "").takeIf { it.isNotEmpty() } ?: return
        // 写回（notified 标记）：直接落 store.json，不经面板窗口——tick 没有面板在前台
        val commit = o.optString("commit", "")
        if (commit.startsWith("\uE008STORE\uE008")) {
            runCatching {
                val params = commit.removePrefix("\uE008STORE\uE008")
                val items = org.json.JSONObject(params).optJSONArray("items") ?: return@runCatching
                val file = java.io.File(
                    java.io.File(org.fcitx.fcitx5.android.utils.appContext.filesDir, "plugins/todo"),
                    "store.json",
                )
                file.parentFile?.mkdirs()
                file.writeText(items.toString(), Charsets.UTF_8)
            }
        }
        val style = o.optString("style", "toast")
        val appCtx = org.fcitx.fcitx5.android.utils.appContext
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                if (style == "dialog") {
                    // 有服务实例时用宿主统一的顶部弹窗；没有（理论上键盘弹出时必有）退回 toast
                    val svc = org.fcitx.fcitx5.android.input.FcitxInputMethodService.instance
                    if (svc != null) {
                        val dialog = org.fcitx.fcitx5.android.input.dialog.keyboardPositionDialogBuilder(svc)
                            .setTitle("⏰ 待办提醒")
                            .setMessage(text)
                            .setPositiveButton(android.R.string.ok, null)
                            .create()
                        svc.showDialog(dialog)
                    } else {
                        android.widget.Toast.makeText(appCtx, text, android.widget.Toast.LENGTH_LONG).show()
                    }
                } else {
                    android.widget.Toast.makeText(appCtx, text, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    /**
     * 连通性测试：调插件自己的 probe，宿主转发其 net 指令并返回报告文本；不支持则 null。
     *
     * 【历史坑·已修】改造前这里只有 `if (plugin is ScriptPlugin)`，原生插件
     * 一律落到 `return null`；而同一份文件里的 [panelModelOf] 却额外判了
     * `is NativePanelHook`——两个相邻方法口径不一致，等于**面板能调原生、
     * 连通性测试不能**。症状是「点了没反应」，而代码看上去完全正常。
     * 现在两侧都从 [PluginCaps] 取能力，这种不一致在结构上不可能再出现。
     *
     * 【返回 null 与返回一句话的区别】null 在 UI 上等于「没反应」。插件不提供
     * 这项能力时返回 null 是对的（宿主据此隐藏入口）；而「提供了但用不了」
     * 应该返回一句说明，让用户知道该去开什么开关。
     */
    fun probeOf(pluginId: String): String? {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId } ?: return null
        // 【脚本版与原生版的语义差】脚本版靠返回 `{type:"net",requests:[...]}`
        // 让宿主转发请求再回喂结果（它没有网络能力）；原生插件**自己能发请求**，
        // 一次调用就是一次完整往返，不需要 net 指令循环。返回的都是最终报告文本。
        //
        // 【原生侧为什么不判 netEnabled】原生插件的请求由宿主 Kotlin 代码直接
        // 发出，不经过 NetForwarder。实现方自己决定「没开联网开关就返回一句说明」——
        // 那句说明比返回 null 有用：null 在 UI 上等于「点了没反应」。
        val runner = PluginCaps.probeRunner(plugin) ?: return null
        return counted(pluginId) { runner.run() }
    }

    /** 宿主侧词典搜索（dict.txt 数据不注入脚本，避免超限）；无词典返回 null */
    fun searchDictOf(pluginId: String, query: String, maxResults: Int = 20): String? {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId } ?: return null
        return PluginCaps.dictSearcher(plugin)?.search(query, maxResults)
    }

    /**
     * 丢弃插件的词典缓存（dict.db），下次查询时从 dict_*.txt 重建。
     *
     * 由 [RimeLuaDict.convert] 写入新 dict_*.txt 后调用：rename 覆盖时 mtime
     * 可能与旧 dict.db 同毫秒，[ScriptPlugin.ensureDictDb] 的 mtime 判定不可靠，
     * 直接关库才能保证读到新数据。
     */
    fun invalidateDictOf(pluginId: String) {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId } ?: return
        PluginCaps.closeDictDb(plugin)
    }

    // ===== 插件菜单数据：自定义规则（插件注册菜单，宿主存储）=====
    private val customRulesCache = HashMap<String, Set<String>>()
    /** 读取插件自定义参数（黑名单追加项），无则空集 */
    @Synchronized
    fun customRules(pluginId: String): Set<String> =
        customRulesCache.getOrPut(pluginId) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getStringSet(customKey(pluginId), emptySet()) ?: emptySet()
        }
    /** 整体替换自定义规则（详情页编辑保存） */
    @Synchronized
    fun setCustomRules(pluginId: String, rules: Set<String>) {
        val cleaned = rules.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        prefEdit().putStringSet(customKey(pluginId), cleaned).commit()
        customRulesCache[pluginId] = cleaned
    }
    /** 追加单条自定义规则 */
    @Synchronized
    fun addCustomRule(pluginId: String, rule: String) {
        val cur = customRules(pluginId).toMutableSet()
        cur.add(rule.trim())
        setCustomRules(pluginId, cur)
    }
    private fun customKey(pluginId: String) = "plugin_${pluginId}_custom_rules"

    // ===== 插件自定义设置：宿主存储，运行时注入（升级不丢配置）=====
    /** 读取插件设置值；无值时返回 manifest 声明的 defaultValue */
    fun settingOf(pluginId: String, key: String, defaultValue: String): String {
        val stored = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(settingKey(pluginId, key), null)
        return stored ?: defaultValue
    }
    /** 写入插件设置值 */
    fun setSetting(pluginId: String, key: String, value: String) {
        prefEdit().putString(settingKey(pluginId, key), value).commit()
        // 成对规则是按设置产出的（开关某个符号分类会改变规则表），
        // 设置一落盘就得让缓存失效，否则用户关掉「成对输入」后仍会被补右。
        org.fcitx.fcitx5.android.input.pair.AutoPairConfig.invalidateAndReload()
        // 发声映射也按设置产出（换音色/音量都会变），一并失效重取
        org.fcitx.fcitx5.android.input.keysound.KeySoundConfig.invalidateAndReload()
    }

    /**
     * 读某个设置项在 manifest 里声明的默认值；插件没加载或没声明该项时返回 [fallback]。
     *
     * 用途是「宿主侧要按插件自己的声明来定默认行为」——例如 shareFallback
     * 有的插件默认开、有的默认关。宿主不能写死一个值，否则插件改默认值时
     * 行为不会跟着变，两边就悄悄不一致了。
     */
    fun settingDefaultOf(pluginId: String, key: String, fallback: String): String {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId } ?: return fallback
        return plugin.manifest.settings.firstOrNull { it.key == key }?.defaultValue ?: fallback
    }

    /**
     * 「点图顺手把说明文字放进剪贴板」这个开关，按**插件自己声明的默认值**裁决。
     *
     * ===== 为什么必须走这里，而不是各处 settingOf(…, "true") =====
     * 同一个语义在宿主里有三处触发点：点图直插（IMAGE/IMAGE_DATA/IMGURL）、
     * 单图分享、多图分享。三处若各自写死一个 "true" 当默认值，插件把
     * manifest 里的默认值改成 false 后，只有**读过 manifest** 的那条路会跟着变，
     * 其余几条依旧默认开——用户看到的就是「设置里明明关了，发图还是往剪贴板塞」。
     * 所以默认值只有一处来源：manifest 的 defaultValue。
     *
     * ===== 为什么默认是「开」 =====
     * 微信/QQ 收图根本不读 EXTRA_TEXT，直插通道也没有文字槽位，剪贴板是唯一
     * 能捎带说明的地方。默认开等于「开箱就能用」；嫌重复的人（Telegram 那类
     * 自带图注的接收端）在插件设置里关一次即可。插件没声明这一项时也按开算，
     * 保持与加开关之前完全一致的行为。
     *
     * @return true 表示允许自动写剪贴板
     */
    fun autoCopyCaptionEnabled(pluginId: String): Boolean {
        val def = settingDefaultOf(pluginId, "autoCopyCaption", "true")
        return settingOf(pluginId, "autoCopyCaption", def) != "false"
    }

    /** 该插件 manifest 声明过的设置键集合（面板写设置通道的 key 白名单）。
     *  插件未加载/无设置项 → 空集，调用方据此拒绝写入。
     *  白名单的意义：面板 commit 里的 key 来自插件脚本，若不校验，脚本可借通用通道
     *  写任意键（污染其他插件的设置命名空间），也能写出设置页看不到的隐形配置。 */
    fun settingKeysOf(pluginId: String): Set<String> {
        ensureInitialized()
        val plugin = all.firstOrNull { it.manifest.id == pluginId } ?: return emptySet()
        return plugin.manifest.settings.map { it.key }.toSet()
    }

    /**
     * 【素材导入】把用户选中的图片落进插件目录，并把文件名写回指定的设置项们。
     *
     * 一次调用同时完成两件事：**存文件** + **改设置**。拆成两步的话，面板那边
     * 得在一次点按里既存图又写设置，而 QuickJS 沙箱拿不到文件句柄——
     * 它根本没法自己把 URI 变成自己目录下的文件。
     *
     * 【为什么是键列表而不是单键】同一次导入可能要写多个设置项：插件有
     * 「存档位」机制时，导入的图必须同时写进直连键和当前槽位键，否则槽位里
     * 存的旧图会继续盖住刚导入的新图（生效值按槽位取）。宿主不解释键的语义，
     * 只负责「一个文件名写进这批键」——槽位逻辑完全留在插件侧。
     *
     * @param pluginId 归属插件（决定落盘目录 files/plugins/&lt;id&gt;/）
     * @param keys     要写回的设置键集合，必须是该插件 manifest 声明过的
     * @param uri      用户选中的图片
     * @param preferredName 希望的落盘文件名（可选）；空则直接用第一个 key 命名
     * @return 写入的设置值（即最终文件名）；失败返回 null
     *
     * 【文件名】落盘名 = 键本身（如 `logo.png` / `bgImage.png`），换图即覆盖旧文件。
     * 原因见下方实现处注释：素材是「当前在用的那一张」，不是历史版本。
     */
    fun importAsset(
        pluginId: String,
        keys: List<String>,
        uri: android.net.Uri,
        preferredName: String = "",
    ): String? {
        ensureInitialized()
        if (keys.isEmpty()) return null
        // 白名单：只允许写本插件自己声明过的设置键
        val allowed = settingKeysOf(pluginId)
        if (keys.any { it !in allowed }) return null
        val ctx = appContext
        val dir = File(ctx.filesDir, "plugins/$pluginId")
        if (!dir.isDirectory) return null

        // 扩展名：优先用原始文件名里的后缀，其次按 MIME 猜，最后兜底 png。
        // 保留真实后缀很重要——宿主读图走 BitmapFactory，认后缀不认内容，
        // 一张 jpg 存成 .png 虽然多数情况下仍能解，但会让后续「按类型分流」的判断失真。
        val mime = runCatching { ctx.contentResolver.getType(uri) }.getOrNull() ?: ""
        val srcName = runCatching {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull()
        val ext = srcName?.substringAfterLast('.', "")?.lowercase()
            ?.takeIf { it in IMAGE_EXTS }
            ?: when {
                mime.contains("jpeg") -> "jpg"
                mime.contains("webp") -> "webp"
                mime.contains("png") -> "png"
                else -> "png"
            }

        // 落盘文件名：语义化 + 固定名，换图即覆盖。
        //
        // 【为什么不用时间戳】素材是「当前在用的那一张」，不是历史版本。用
        // `logo_1723456789.png` 有三个问题：
        //   ① 每换一次图就多一个文件，目录越堆越乱，ctx.images 列表跟着变长，
        //      用户在面板里点选时要在几十个 `logo_xxx.png` 里找自己刚选的那张；
        //   ② 名字里没有语义，分不清哪张是 logo、哪张是背景图；
        //   ③ 设置值随每次换图而变，插件缓存的旧值迟早失效。
        // 用 `logo.png` / `bgImage.png` 这种固定名：换图即覆盖旧文件，
        // 目录永远只有"当前在用的"这几个，设置值也稳定。
        //
        // 原始文件名（IMG_20231205_143022.jpg）同样不采用——它只是相册的流水号，
        // 对用户没有任何识别价值，反而会把"这是 logo"这个信息丢掉。
        val rawName = preferredName.trim()
        val baseName = (if (rawName.isEmpty()) keys.first() else rawName)
            .substringAfterLast('/').substringAfterLast('\\')
        val baseNoExt = baseName.substringBeforeLast('.', baseName)
            .ifEmpty { keys.first() }
            .take(48)   // 防止超长文件名触发 ENAMETOOLONG
        // 调用方显式给了合法图片后缀就尊重它，否则按源文件/MIME 推断
        val declaredExt = baseName.substringAfterLast('.', "").lowercase()
            .takeIf { it in IMAGE_EXTS }
        val finalExt = declaredExt ?: ext
        val fileName = "$baseNoExt.$finalExt"
        if (fileName.contains("..")) return null

        // 换图时扩展名可能变（png → jpg）。不清理就会留下两个文件，
        // 而 ctx.images 会把两个都列出来，用户看到"logo"出现两次。
        IMAGE_EXTS.forEach { e ->
            if (e != finalExt) runCatching { File(dir, "$baseNoExt.$e").delete() }
        }

        val dst = File(dir, fileName)
        val ok = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                // 先原样落盘：输入流只能读一次，先存下来再压。压缩失败时文件
                // 已经是可用的原图，用户不会「点了没反应」。
                dst.outputStream().use { out -> input.copyTo(out) }
            } != null
        }.getOrDefault(false)
        if (!ok) {
            runCatching { dst.delete() }
            return null
        }
        // ── 落盘后就地降采样 ──
        //
        // 【为什么要压】素材只被用在两个地方：logo（画成码中心一个小方块，
        // 最大 200px 量级）和背景图（读进来按模块数取面积平均，模块最多 177，
        // 每模块要 3×3 源像素 → 531px 就够）。手机相机原图 4000px、4~8MB，
        // 这两个用途都用不到，白占空间、白解码、白分配 buffer。
        // 压到长边 1600（对 531 的需求留 3 倍余量），文件通常掉到 200KB 量级。
        //
        // 【为什么不压到更小】背景图取模块均值时，若源图只比模块数大一点点，
        // 每模块只覆盖 1~2 个像素，面积平均就退化成点取样——实测点取样与
        // 面积平均的模块亮度差 14 级（全量程 255），足以让照片发噪。
        // 1600 保证最常见的 33 模块码每模块有 48×48 个源像素。
        //
        // 【保留透明】logo 常用带透明底的头像/表情，压成 JPEG 会把透明区
        // 变成黑块。按落盘扩展名分流：png/webp 保持无损，jpg 走质量 92。
        val before = dst.length()
        runCatching { shrinkImageInPlace(dst, finalExt) }
        Timber.d("importAsset: plugin=$pluginId keys=$keys -> $fileName ($before → ${dst.length()} bytes)")
        keys.forEach { k -> setSetting(pluginId, k, fileName) }
        return fileName
    }

    /**
     * 把一张已经落盘的图片缩到长边不超过 [ASSET_MAX_EDGE]，原地覆盖。
     *
     * 【为什么先读完再写】同目录下写临时文件再 rename，避免「压缩中途失败
     * 留下半张图」；但这里输入就是输出，直接截断会在解码前把源数据毁掉，
     * 所以必须先把原图读进内存。
     *
     * 解码失败（不是图片、或 HEIC 这类 BitmapFactory 不认的格式）直接返回，
     * 文件保持原样——调用方已确保原图可用。
     */
    private fun shrinkImageInPlace(file: File, ext: String) {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        val w0 = bounds.outWidth
        val h0 = bounds.outHeight
        if (w0 <= 0 || h0 <= 0) return
        val longEdge = maxOf(w0, h0)
        // 已经够小就不动：重复压缩会累积损耗，也没必要重写文件
        if (longEdge <= ASSET_MAX_EDGE) return
        // 用 inSampleSize 先粗降一半以上，再用 createScaledBitmap 精修：
        // 直接对 4000px 原图做一次双线性会丢细节，两段式更接近面积平均
        var sample = 1
        while (longEdge / (sample * 2) >= ASSET_MAX_EDGE) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts) ?: return
        val ratio = ASSET_MAX_EDGE.toFloat() / longEdge
        val tw = maxOf(1, (w0 * ratio).toInt())
        val th = maxOf(1, (h0 * ratio).toInt())
        val out = if (raw.width == tw && raw.height == th) raw
        else android.graphics.Bitmap.createScaledBitmap(raw, tw, th, true)
        if (out !== raw) raw.recycle()
        val fmt = when (ext) {
            "png" -> android.graphics.Bitmap.CompressFormat.PNG
            "webp" -> android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
            else -> android.graphics.Bitmap.CompressFormat.JPEG
        }
        // 临时文件 + rename：写一半崩了也不会毁掉素材
        val tmp = File(file.parentFile, file.name + ".tmp")
        val done = runCatching {
            java.io.FileOutputStream(tmp).use { fos ->
                out.compress(fmt, 92, fos)
                fos.fd.sync()
            }
            tmp.renameTo(file)
        }.getOrDefault(false)
        if (!done) runCatching { tmp.delete() }
        out.recycle()
    }

    // ===== 插件自定义链接镜像映射（A→B）：设置页编辑，运行时注入 JS =====
    /** 读取插件自定义镜像映射（源域→目标域）；无则为空 Map */
    @Synchronized
    fun customMirror(pluginId: String): Map<String, String> =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(mirrorKey(pluginId), emptySet())
            ?.mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null
                else (line.substring(0, idx).trim() to line.substring(idx + 1).trim())
            }?.toMap() ?: emptyMap()
    /** 整体替换自定义镜像映射（每行 "源=目标"） */
    @Synchronized
    fun setCustomMirror(pluginId: String, map: Map<String, String>) {
        val cleaned = map.mapNotNull { (from, to) ->
            val f = from.trim(); val t = to.trim()
            if (f.isEmpty() || t.isEmpty()) null else "$f=$t"
        }.toSet()
        prefEdit().putStringSet(mirrorKey(pluginId), cleaned).commit()
    }
    private fun mirrorKey(pluginId: String) = "plugin_${pluginId}_custom_mirror"
    private fun settingKey(pluginId: String, key: String) = "plugin_${pluginId}_setting_${key}"

    // ===== 插件注册菜单的 toggle 开关值（插件 manifest 注册，宿主存储）=====
    /** 读取插件 toggle 菜单当前开关值；无则用 manifest 声明的 defaultValue */
    fun menuSwitchValue(pluginId: String, menu: PluginMenu): Boolean {
        val pref = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = menuKey(pluginId, menu.id)
        return if (pref.contains(key)) pref.getBoolean(key, menu.defaultValue) else menu.defaultValue
    }
    /** 写入插件 toggle 菜单开关值 */
    fun setMenuSwitchValue(pluginId: String, menu: PluginMenu, value: Boolean) {
        prefEdit().putBoolean(menuKey(pluginId, menu.id), value).commit()
    }
    private fun menuKey(pluginId: String, menuId: String) = "plugin_${pluginId}_menu_${menuId}"

    // ===== 快捷命令的用户覆盖（改名/停用）：详情页编辑，CommandRouter 路由时生效 =====
    //
    // 【为什么存覆盖而不是改 manifest】manifest 是插件作者的声明，宿主只读不写；
    // 用户的改动是叠加在其上的「本地偏好」，升级插件后覆盖仍然成立——这与
    // 设置项（plugin_<id>_setting_<key>）的分层完全一致。
    //
    // 【存储格式】plugin_<id>_cmd_<原名> 一个键承载两种状态：
    //   - 值 = "__off__"  → 该命令已停用（不响应、不出现在冲突判定里）
    //   - 值 = 别名       → 用户改名（与原名相同视为没改，读取时清掉）
    //   - 键不存在        → 原名原样生效
    private const val CMD_OFF = "__off__"
    private fun cmdKey(pluginId: String, orig: String) = "plugin_${pluginId}_cmd_${orig}"

    /** 读某条命令的用户别名；未改名返回 null */
    fun commandAlias(pluginId: String, orig: String): String? {
        val v = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(cmdKey(pluginId, orig), null) ?: return null
        if (v == CMD_OFF) return null
        val a = v.trim().lowercase()
        return if (a.isEmpty() || a == orig.lowercase()) null else a
    }

    /** 读某条命令是否被用户停用 */
    fun commandDisabled(pluginId: String, orig: String): Boolean =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(cmdKey(pluginId, orig), null) == CMD_OFF

    /** 设置别名；与原名相同或为空 = 清除覆盖 */
    fun setCommandAlias(pluginId: String, orig: String, alias: String) {
        val a = alias.trim().lowercase()
        val pref = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (a.isEmpty() || a == orig.lowercase()) {
            // 只在当前不是「停用」时才清：停用状态下保存空名不应把停用也一起抹掉
            if (pref.getString(cmdKey(pluginId, orig), null) != CMD_OFF) {
                pref.edit().remove(cmdKey(pluginId, orig)).commit()
            }
        } else {
            pref.edit().putString(cmdKey(pluginId, orig), a).commit()
        }
    }

    /** 停用/恢复某条命令 */
    fun setCommandDisabled(pluginId: String, orig: String, disabled: Boolean) {
        val pref = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = cmdKey(pluginId, orig)
        if (disabled) {
            pref.edit().putString(key, CMD_OFF).commit()
        } else {
            // 恢复时只清「停用」标记；若用户还改过名，名字保留
            if (pref.getString(key, null) == CMD_OFF) pref.edit().remove(key).commit()
        }
    }

    /**
     * 一个插件「实际生效」的命令名列表（原名经用户覆盖后）。
     *
     * 详情页展示与 CommandRouter 路由共用这一份判定，保证「页面上看到的」
     * 与「敲下去命中的」永远是同一批名字。
     *
     * ===== 别名怎么算在这里 =====
     *
     * 一条命令有多个写法（`name` + `aliases`）。用户改名/停用作用在**整条命令**上，
     * 不是某一个写法上——否则会出现「`.rate` 改了名，`.汇率` 还叫原名」这种
     * 半截状态。所以：
     *
     *   - 停用 → 这条命令的**全部**写法一起消失；
     *   - 改名 → 全部写法一起消失，只剩用户给的**这一个**新名字
     *            （用户表达的是「我要用这个名字」，不是「再给它加个别名」）；
     *   - 没覆盖 → 全部写法原样生效。
     *
     * 存储的主键是命令的主名（[PluginCommand.name]），不是每个写法各存一份。
     */
    fun effectiveCommands(m: PluginManifest): List<String> = m.commands.flatMap { c ->
        when {
            commandDisabled(m.id, c.name) -> emptyList()
            else -> commandAlias(m.id, c.name)?.let { listOf(it) } ?: c.allNames
        }
    }

    // ===== 插件设置项「单次生效」标记（宿主通用能力，插件零改动）=====
    // 「单次」是独立于常开开关的一次性授权：开启时记下开关原值并临时置 true，
    // 下一次粘贴管线消费后恢复原值。与「常开」开关互不干扰：
    // 常开开关照常两态切换；单次只在下一次粘贴生效一次，随后开关回到原状态。
    // key 统一为 "plugin_<id>_setting_once_<settingKey>"，
    // 原值备份存 "plugin_<id>_setting_once_prev_<settingKey>"。

    /** 读取插件设置项是否为「单次」待消费状态 */
    fun isOnceMode(pluginId: String, settingKey: String): Boolean =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(onceKey(pluginId, settingKey), false)

    /** 把插件设置项置为「单次」：仅打标记（不改变总开关值）。
     *  总开关（常开）是独立总开关，开着就一直开着；单次是叠加授权——
     *  勾单次只标记「待触发一次」，运行时由 injectSettings 强制生效一次，
     *  用完 consumeOnceModes 清标记，总开关值保持原样（开回开、关回关）。 */
    fun enableOnceMode(pluginId: String, settingKey: String, defaultValue: String = "false") {
        prefEdit()
            .putBoolean(onceKey(pluginId, settingKey), true)
            .commit()
        // 单次标记会被 injectSettings 运行时强制置 true，同样改变规则表产出
        org.fcitx.fcitx5.android.input.pair.AutoPairConfig.invalidateAndReload()
        // 发声映射也按设置产出（换音色/音量都会变），一并失效重取
        org.fcitx.fcitx5.android.input.keysound.KeySoundConfig.invalidateAndReload()
    }

    /** 取消「单次」标记（一次性授权撤销），总开关值不动。
     *  单次是额外赋权，撤销只清标记，不触碰总开关。 */
    fun clearOnceMode(pluginId: String, settingKey: String, defaultValue: String = "false") {
        val pref = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (pref.getBoolean(onceKey(pluginId, settingKey), false)) {
            prefEdit()
                .remove(onceKey(pluginId, settingKey))
                .commit()
            org.fcitx.fcitx5.android.input.pair.AutoPairConfig.invalidateAndReload()
        // 发声映射也按设置产出（换音色/音量都会变），一并失效重取
        org.fcitx.fcitx5.android.input.keysound.KeySoundConfig.invalidateAndReload()
        }
    }

    /** 单个设置项的一次性消费：清单次标记（一次性授权结束）。
     *  总开关值全程不动（单次是额外赋权，不触碰总开关）——用完总开关保持原样，
     *  开回开、关回关。快捷面板回普通「开/关」两态。 */
    fun consumeOnceMode(pluginId: String, settingKey: String, defaultValue: String = "false") {
        val pref = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!pref.getBoolean(onceKey(pluginId, settingKey), false)) return
        prefEdit()
            .remove(onceKey(pluginId, settingKey))
            .commit()
    }

    /** 管线消费：把所有「单次」设置项清标记（一次性授权结束）。
     *  总开关值全程不动（单次是额外赋权，用完总开关保持原样，开回开、关回关）；
     *  下次要用需重新勾选/重新点快捷「⚡单次」。
     *  返回被消费的 key 列表（供 UI 提示）。 */
    @Synchronized
    fun consumeOnceModes(pluginId: String): List<String> {
        val m = all.firstOrNull { it.manifest.id == pluginId }?.manifest ?: return emptyList()
        val consumed = mutableListOf<String>()
        val editor = prefEdit()
        for (ps in m.settings) {
            val k = onceKey(pluginId, ps.key)
            if (appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(k, false)) {
                // 清标记（一次性授权结束）；总开关值不动
                editor.remove(k)
                consumed.add(ps.key)
            }
        }
        if (consumed.isNotEmpty()) {
            editor.commit()
            // 单次标记清掉了，运行时强制置 true 的效果随之消失，规则表要回到常态
            org.fcitx.fcitx5.android.input.pair.AutoPairConfig.invalidateAndReload()
        // 发声映射也按设置产出（换音色/音量都会变），一并失效重取
        org.fcitx.fcitx5.android.input.keysound.KeySoundConfig.invalidateAndReload()
        }
        return consumed
    }

    private fun onceKey(pluginId: String, settingKey: String) = "plugin_${pluginId}_setting_once_${settingKey}"
    private fun oncePrevKey(pluginId: String, settingKey: String) = "plugin_${pluginId}_setting_once_prev_${settingKey}"
    private fun compatible(plugin: Plugin): Boolean {
        val m = plugin.manifest
        if (m.apiVersion > PLUGIN_API_VERSION) return false
        // hooks 声明与实现接口一致性校验：声明了却未实现 → 拒载
        if (PluginHook.PasteTransform in m.hooks && plugin !is PasteTransformHook) return false
        if (PluginHook.CaptureTransform in m.hooks && plugin !is CaptureTransformHook) return false
        if (PluginHook.PanelRender in m.hooks && plugin !is PanelRenderHook) return false
        if (PluginHook.CommitObserve in m.hooks && plugin !is CommitObserveHook) return false
        if (PluginHook.KeySound in m.hooks && plugin !is KeySoundHook) return false
        // 语音合成源：声明了 Tts 却没实现接口 → 拒载。不校验的话，
        // 朗读时会在 ttsUrlOf 里走到「声明了但调不到」的分支静默失败。
        if (PluginHook.Tts in m.hooks && plugin !is TtsSourceHook) return false
        return true
    }
    private fun userEnabled(m: PluginManifest): Boolean =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(pluginKey(m.id), true)
    private fun prefEdit() =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
    private fun pluginKey(pluginId: String) = "plugin_${pluginId}_enabled"
    private fun sourceKindOf(pluginId: String): PluginSourceKind {
        return sourceKindCache[pluginId] ?: PluginSourceKind.External
    }
    private val PREFS_NAME = "input_method_plugins"

    // ---- 一期来源：独立安装包目录 files/plugins/<id>/ ----
    object ExternalSource : PluginSource {
        override val kind = PluginSourceKind.External
        override fun discover(): List<Plugin> {
            val root = File(appContext.filesDir, "plugins")
            if (!root.exists()) return emptyList()
            return root.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
                // script 插件（QuickJS）优先；否则 data 插件（规则净化）
                // 两边的 from() 都会把同目录下的 commands.json 并进 manifest.commands
                ScriptPlugin.from(dir) ?: DataPlugin.from(dir)
            } ?: emptyList()
        }
    }

    /**
     * 内置来源：随 APK 编译进来的原生插件。
     *
     * 【为什么它不读磁盘】这些插件的实现是 Kotlin 类（[NativePlugins]），
     * 代码已经在 dex 里，没有任何目录可读。这里只是把它们实例化出来，
     * 与外部插件放进同一条纳管流程——校验、开关、熔断、面板、设置，全部共用。
     */
    object NativeSource : PluginSource {
        override val kind = PluginSourceKind.Native
        override fun discover(): List<Plugin> = NativePlugins.discover()
    }
}