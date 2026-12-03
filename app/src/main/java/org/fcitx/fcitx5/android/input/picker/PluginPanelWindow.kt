/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.picker

import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.transition.Transition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.KeyActionListener
import org.fcitx.fcitx5.android.input.pair.CARET_MARK
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginPanelRenderer
import org.mechdancer.dependency.manager.must

/**
 * 宿主通用面板窗口：为 action=panel 的脚本插件打开一个面板。
 *
 * 「宿主只开通道、UI 由插件自绘」的窗口侧：
 * - 面板的 UI 树由插件脚本 renderPanel() 产出（ScriptPlugin.panelModel），
 *   宿主**不内置任何艺术字/特殊符号逻辑**；
 * - 本窗口用 [PluginPanelRenderer] 把 UI 树翻译成 View，
 *   点按格子经 [CommonKeyActionListener] 以 CommitAction 上屏；
 * - 词典类插件（dict.txt 高达 53MB）搜索在后台线程执行，避免主线程卡顿/OOM，
 *   先显示「搜索中…」，完成后主线程替换内容。
 * - 非 essential 窗口，可随时 attachWindow(实例) 打开。
 *
 * [pluginId] 用于定位插件目录与面板模型；[windowManager.attachWindow(this)]
 * 由调用方（更多面板的插件入口）触发。
 */
class PluginPanelWindow(
    private val pluginId: String,
) : InputWindow.ExtendedInputWindow<PluginPanelWindow>() {

    private val theme by manager.theme()
    private val commonKeyActionListener: CommonKeyActionListener by manager.must()
    /** 窗口切换：按键注入后要切回键盘（否则用户看不到候选栏），见 commit 的 KEY 分支 */
    private val windowManager: org.fcitx.fcitx5.android.input.wm.InputWindowManager by manager.must()
    /** 点按注入后是否自动回键盘：宿主设置「插件面板点按后返回键盘」，默认开 */
    private val pluginReturnAfterKey by org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance()
        .symbols.pluginReturnAfterKey

    /**
     * 本次点按是否回键盘 = 宿主全局开关 **且** 插件自报的 returnAfter 没关。
     *
     * 【为什么两处都要】两者语义不同：
     *  - 宿主开关是「我这台设备上，插件面板点完要不要回键盘」的用户习惯；
     *  - 插件设置是「这个插件点完该不该回」的插件固有语义
     *    （万象助手必须回，否则看不到候选；纯展示类插件点完就该留在面板）。
     * 插件没声明 returnAfter 时视为 true（保持与宿主开关一致的老行为）。
     */
    private val returnAfterKeyTap: Boolean
        get() = pluginReturnAfterKey &&
            PluginHost.settingOf(pluginId, "returnAfter", "true") != "false"
    private val scope = CoroutineScope(Dispatchers.Main.immediate)

    /**
     * 正在进行的渲染任务。
     *
     * 【为什么必须串行】面板里每个格子点按都会走 handleAction → 一条完整的
     * net 渲染链（改写→搜索→问答）。用户连点两下「润色」，就会并行起两条链，
     * 各自发出真实请求：
     *   - 对端看是两个独立会话，计费翻倍；
     *   - 本地 HttpURLConnection 连接池被两条链同时占用，弱网下更易握手超时，
     *     表现就是日志里那对「起点重合、双双 ↓0」的失败记录；
     *   - 后完成的那条会覆盖容器内容，用户看到的结果和他最后点的可能不是同一个。
     * 所以：新动作开始前先取消上一条；上一条被取消后不再渲染（见下方 isActive 检查）。
     */
    private var renderJob: kotlinx.coroutines.Job? = null

    override val showTitle = false
    override val title: String = ""
    override fun enterAnimation(lastWindow: InputWindow): Transition? = null
    override fun exitAnimation(nextWindow: InputWindow): Transition? = null

    override fun onCreateView(): android.view.View {
        // 先渲染「搜索中…」占位，词典搜索/脚本渲染在后台线程完成
        val container = FrameLayout(context)
        container.addView(TextView(context).apply {
            text = "加载中…"
            setTextColor(theme.keyTextColor)
            gravity = android.view.Gravity.CENTER
        })
        loadPanelAsync(container)
        return container
    }

    private fun loadPanelAsync(container: FrameLayout) {
        // 词典类面板：用当前输入框全文作为查询词（主线程只读一次输入框，很快）
        val query = FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
        scope.launch {
            // 后台线程：宿主侧词典搜索 + 脚本 renderPanel（53MB dict 流式扫描，不碰主线程）
            val model = withContext(Dispatchers.Default) {
                PluginHost.panelModelOf(pluginId, query)
            }
            renderModelInto(container, model)
        }
    }

    /**
     * ACTION 重渲染通道：点按带 ACTION_PREFIX 前缀的格子，把 JSON 参数回喂插件
     * 重新渲染（panelModel(ctxJson=…) 显式传入，绕过自动注入）。
     * AI 类插件用它实现「点按功能 → 发 net 请求（搜索→AI）→ 渲染结果」：
     * 参数完全由插件脚本生成，宿主只透传不解析业务字段。
     */
    private fun handleAction(container: FrameLayout, jsonParams: String) {
        container.removeAllViews()
        // 等待态必须说明「在等什么、大概多久」：
        // 推理型模型（如 intern-latest）单次问答就要 15~20 秒，且这个时间与
        // max_tokens 无关、也无法用参数关闭思维链（thinking:disabled 实测无效）。
        // 只写「请求中…」会让用户以为卡死而反复点按/关面板，反而更慢。
        // 带秒表让「仍在进行」可见——这是不换模型的前提下唯一能改善体验的手段。
        val waiting = TextView(context).apply {
            setTextColor(theme.keyTextColor)
            gravity = android.view.Gravity.CENTER
        }
        val startedAt = System.currentTimeMillis()
        val ticker = object : Runnable {
            override fun run() {
                // 面板已被替换（container 不再持有该 View）→ 结束计时，避免泄漏
                if (waiting.parent !== container) return
                val sec = (System.currentTimeMillis() - startedAt) / 1000
                waiting.text = buildString {
                    append("AI 思考中…  ").append(sec).append(" 秒\n\n")
                    // 分档提示：推理模型耗时波动很大（搜索上下文会显著拉长 prefill），
                    // 只写死「15~20 秒」的话，到 40 秒时用户会以为卡死而关面板——
                    // 而超时上限已经放宽到分钟级，关掉反而白等一场。
                    when {
                        sec < 25 -> append("推理型模型通常需要 15~20 秒\n（联网搜索会再多一次检索）")
                        sec < 70 -> append("仍在生成，推理模型带搜索上下文会慢一些\n最长可等 120 秒")
                        else -> append("已经比较久了，但仍可能是在生成长回答\n最长可等 120 秒，可继续等或关面板")
                    }
                }
                waiting.postDelayed(this, 1000)
            }
        }
        waiting.text = buildString {
            append("AI 思考中…\n\n")
            append("推理型模型通常需要 15~20 秒\n")
            append("（联网搜索会再多一次检索）")
        }
        container.addView(waiting)
        waiting.postDelayed(ticker, 1000)
        val query = FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
        // 新动作开始：取消上一条还在跑的渲染链（它可能正卡在网络请求上）。
        // 不取消的话，两条链会同时占用连接池并各自计费，见 renderJob 的注释。
        renderJob?.cancel()
        renderJob = scope.launch {
            // 显式 ctxJson：保持 query/设置注入语义由插件自己决定；这里透传动作参数
            val ctxJson = org.json.JSONObject()
                .put("action", org.json.JSONObject(jsonParams))
                .toString()
            val model = withContext(Dispatchers.Default) {
                PluginHost.panelModelOf(pluginId, query, ctxJson)
            }
            // 被取消（用户又点了别的）→ 丢弃这次结果：
            // 否则后到的旧结果会覆盖用户最新一次点按的内容。
            if (!isActive) return@launch
            renderModelInto(container, model)
        }
    }

    /** 把面板模型渲染进容器（加载态替换为真实内容/错误提示） */
    private fun renderModelInto(container: FrameLayout, model: String?) {
        // 自动留存：插件在结果页模型里带 autoStore 指令（如 AI 历史记录），
        // 宿主在渲染前执行一次（不重渲染当前结果页，避免死循环）。
        if (model != null && model.isNotBlank()) {
            runCatching {
                val root = org.json.JSONObject(model)
                val auto = root.optJSONObject("autoStore")
                if (auto != null) {
                    root.remove("autoStore")
                    applyStore(auto.toString(), container, reRender = false)
                }
            }
        }
        scope.launch {
            val rendered: android.view.View = if (model == null || model.isBlank()) {
                // 面板模型缺失：给出可读提示而非静默空面板（脚本 renderPanel 失败/超时/未定义）
                TextView(context).apply {
                    text = "面板渲染失败"
                    setTextColor(theme.keyTextColor)
                    gravity = android.view.Gravity.CENTER
                }
            } else {
                // 插件安装目录：贴纸包等图片格子在此目录下找图（渲染器拼接绝对路径）
                val pluginDir = java.io.File(
                    context.filesDir, "plugins/$pluginId"
                ).takeIf { it.isDirectory }?.absolutePath
                val renderer = PluginPanelRenderer(context, theme,
                    commit = { raw ->
                        // KEY 通道：把内容逐字符当作物理按键注入 fcitx5 编码流
                        // （区别于 CommitAction 的直接 commitText 上屏——后者绕过引擎，
                        //  无法触发 Rime 的 Lua translator，如万象 /rq /sj 触发码）。
                        if (raw.startsWith(KEY_PREFIX)) {
                            val seq = PluginPanelEvaluator.evaluate(raw.removePrefix(KEY_PREFIX))
                            for (ch in seq) {
                                commonKeyActionListener.listener.onKeyAction(
                                    // 与键盘字母键同构：FcitxKeyAction 自动经 ScancodeMapping 取键码，
                                    // 走 CommonKeyActionListener 的 FcitxKeyAction 分支 → Fcitx.sendKey
                                    KeyAction.FcitxKeyAction(ch.toString()),
                                    KeyActionListener.Source.Keyboard
                                )
                            }
                            // 注入完必须切回键盘窗口：面板占着整块区域，候选栏被它盖住了，
                            // 用户看不到 Rime 现算出的候选，只能手动退回键盘才能选词上屏——
                            // 而「注入触发码」本身不求上屏任何文字，唯一目的就是让用户看到候选。
                            // 所以这里无条件返回键盘（可用宿主设置关掉）。
                            if (returnAfterKeyTap) {
                                windowManager.attachWindow(
                                    org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
                                )
                            }
                            return@PluginPanelRenderer
                        }
                        // ACTION 通道：JSON 参数回喂插件重渲染（AI 功能点按入口）
                        if (raw.startsWith(ACTION_PREFIX)) {
                            val params = raw.removePrefix(ACTION_PREFIX)
                            handleAction(container, params)
                            return@PluginPanelRenderer
                        }
                        // 通用导出通道：EXPORT 前缀 + JSON 参数（任意插件可用，非 text-to-file 专属）
                        if (raw.startsWith(EXPORT_PREFIX)) {
                            exportVia(raw.removePrefix(EXPORT_PREFIX))
                            return@PluginPanelRenderer
                        }
                        // 通用写设置通道：SETTINGS 前缀 + JSON {"set":[{key,value}]}
                        // 落盘后以「无 action」重渲染 → 首屏读到的是新设置值。
                        if (raw.startsWith(SETTINGS_PREFIX)) {
                            applySettings(raw.removePrefix(SETTINGS_PREFIX), container)
                            return@PluginPanelRenderer
                        }
                        // 通用插件存储通道：STORE 前缀 + JSON。插件经此持久化运行时数据
                        // （AI 历史记录等），宿主只按「插件目录一个 JSON 文件」存储，不解释语义。
                        // 写入后以「无 action」重渲染，让插件能立刻读到最新数据。
                        if (raw.startsWith(STORE_PREFIX)) {
                            applyStore(raw.removePrefix(STORE_PREFIX), container)
                            return@PluginPanelRenderer
                        }
                        // 图片导入通道（实验性）：拉起系统选择器，选中后存进剪贴板库
                        if (raw.startsWith(IMPORT_PREFIX)) {
                            launchImageImport(container)
                            return@PluginPanelRenderer
                        }
                        // 文件格子：FILE 前缀 → 拼插件目录绝对路径 → 按文件提交（分享/文件附件）
                        // 与 IMAGE 通道分工：IMAGE 是「把图作为图片内容插进输入框」，
                        // FILE 是「把这个文件交出去」（tgs 贴纸、任意附件）。
                        if (raw.startsWith(PluginPanelRenderer.FILE_COMMIT_PREFIX)) {
                            val payload = raw.removePrefix(PluginPanelRenderer.FILE_COMMIT_PREFIX)
                            val fileName = runCatching {
                                org.json.JSONObject(payload).optString("name", "")
                            }.getOrDefault("")
                            if (fileName.isEmpty()) return@PluginPanelRenderer
                            // 路径穿越防护：文件名不允许带路径分隔符
                            if (fileName.contains('/') || fileName.contains('\\') ||
                                fileName.contains("..")) {
                                return@PluginPanelRenderer
                            }
                            val absPath = java.io.File(
                                java.io.File(context.filesDir, "plugins/$pluginId"), fileName
                            )
                            if (!absPath.isFile) {
                                Toast.makeText(
                                    context, R.string.plugin_file_missing, Toast.LENGTH_SHORT
                                ).show()
                                return@PluginPanelRenderer
                            }
                            shareFileOut(absPath)
                            return@PluginPanelRenderer
                        }
                        // 内联图片数据格子（实验性，AI 生图）：base64 → 落盘到插件目录 → 复用图片直插链路
                        if (raw.startsWith(PluginPanelRenderer.IMAGE_DATA_COMMIT_PREFIX)) {
                            val json = raw.removePrefix(PluginPanelRenderer.IMAGE_DATA_COMMIT_PREFIX)
                            val saved = runCatching {
                                val o = org.json.JSONObject(json)
                                val data = o.optString("data", "")
                                val ext = o.optString("ext", "png").lowercase()
                                    .takeIf { it == "png" || it == "jpg" || it == "jpeg" || it == "webp" } ?: "png"
                                if (data.isEmpty()) return@runCatching null
                                val bytes = android.util.Base64.decode(data, android.util.Base64.DEFAULT)
                                if (bytes.isEmpty() || bytes.size > PluginPanelRenderer.IMAGE_DATA_MAX_BYTES) {
                                    return@runCatching null
                                }
                                // 只收图片字节：文件头不对就拒，别让插件借这个通道写任意文件
                                if (!looksLikeImage(bytes)) return@runCatching null
                                val dir = java.io.File(context.filesDir, "plugins/$pluginId/gen")
                                if (!dir.isDirectory && !dir.mkdirs()) return@runCatching null
                                // 文件名由宿主生成，插件给不了路径（无穿越面）；按内容哈希去重，
                                // 同一张图重复点按不会堆出一串副本。
                                val name = "gen_" + Integer.toHexString(
                                    java.util.Arrays.hashCode(bytes)
                                ) + "_" + bytes.size + "." + ext
                                val f = java.io.File(dir, name)
                                if (!f.isFile || f.length() != bytes.size.toLong()) {
                                    f.writeBytes(bytes)
                                }
                                f
                            }.getOrNull()
                            if (saved == null) {
                                android.widget.Toast.makeText(
                                    context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT
                                ).show()
                                return@PluginPanelRenderer
                            }
                            val okImage = FcitxInputMethodService.instance?.commitImage(
                                saved.absolutePath, ""
                            ) == true
                            if (!okImage) {
                                // 直插失败：与贴纸包同一套兜底（按 shareFallback 决定是否弹分享面板）
                                shareGeneratedImage(context, pluginId, saved)
                            }
                            return@PluginPanelRenderer
                        }
                        // 图片格子：IMAGE 前缀 → 拼插件目录绝对路径 → commitImage 图片直插
                        if (raw.startsWith(PluginPanelRenderer.IMAGE_COMMIT_PREFIX)) {
                            val imageName = raw.removePrefix(PluginPanelRenderer.IMAGE_COMMIT_PREFIX)
                            // 路径穿越防护：文件名不允许带路径分隔符
                            if (imageName.contains('/') || imageName.contains('\\') ||
                                imageName.contains("..")) {
                                return@PluginPanelRenderer
                            }
                            val absPath = java.io.File(
                                java.io.File(context.filesDir, "plugins/$pluginId"), imageName
                            )
                            val ok = FcitxInputMethodService.instance?.commitImage(
                                absPath.absolutePath, ""
                            ) == true
                            if (!ok) {
                                // 图片直插失败（目标不支持）：按插件设置决定是否弹系统分享面板
                                val shareFallback =
                                    PluginHost.settingOf(pluginId, "shareFallback", "true") == "true"
                                if (!shareFallback) {
                                    android.widget.Toast.makeText(
                                        context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    try {
                                        val uri = androidx.core.content.FileProvider.getUriForFile(
                                            context, "${context.packageName}.fileprovider", absPath
                                        )
                                        // 按扩展名给精确 MIME：接收方识别为原格式，避免泛型 image/* 触发转码
                                        val realMime = when (absPath.extension.lowercase()) {
                                            "png" -> "image/png"
                                            "gif" -> "image/gif"
                                            "webp" -> "image/webp"
                                            "jpg", "jpeg" -> "image/jpeg"
                                            // Telegram 动画贴纸：官方 MIME，系统分享面板/接收方可直接识别
                                            "tgs" -> "application/x-tgsticker"
                                            else -> "image/*"
                                        }
                                        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                            type = realMime
                                            putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(
                                            android.content.Intent.createChooser(intent, absPath.name)
                                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    } catch (e: Exception) {
                                        android.widget.Toast.makeText(
                                            context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }
                        } else {
                            // 通用点按求值：先解析宿主占位符（{count}/{time}/{editor}/{rand}/{tokens}...）
                            // 再经通用按键监听上屏，与符号/emoji 面板同一提交通道。
                            val text = PluginPanelEvaluator.evaluate(raw)
                            if (text.startsWith(REPLACE_PREFIX)) {
                                // 完整替换输入框全文（词典点按场景：避免"插入"导致词条重复）
                                val replacement = text.removePrefix(REPLACE_PREFIX)
                                val ok = FcitxInputMethodService.instance?.replaceCurrentEditorTextForPlugin(replacement) == true
                                if (!ok) {
                                    // 替换失败（无全文/敏感框）：降级为普通插入
                                    commonKeyActionListener.listener.onKeyAction(
                                        KeyAction.CommitAction(replacement), KeyActionListener.Source.Keyboard
                                    )
                                }
                            } else {
                                // 含 {caret} 的提交（成对输入"（）"等）：由 service 摆光标到中间。
                                // 无标记时与普通 CommitAction 完全等价，老插件不受影响。
                                if (text.indexOf(CARET_MARK) >= 0) {
                                    FcitxInputMethodService.instance?.commitHonoringCaretMark(text)
                                        ?: commonKeyActionListener.listener.onKeyAction(
                                            KeyAction.CommitAction(
                                                text.replace(CARET_MARK.toString(), "")
                                            ),
                                            KeyActionListener.Source.Keyboard
                                        )
                                } else {
                                    commonKeyActionListener.listener.onKeyAction(
                                        KeyAction.CommitAction(text), KeyActionListener.Source.Keyboard
                                    )
                                }
                            }
                        }
                    },
                    preview = { raw ->
                        // 展示预求值：格子里直接显示真实短语（如 {count}→12），
                        // 仅用于显示，点按仍提交原始 commit 模板
                        PluginPanelEvaluator.evaluate(raw)
                    },
                    pluginDir = pluginDir,
                )
                renderer.render(model)
                    ?: TextView(context).apply {
                        text = "面板内容无效"
                        setTextColor(theme.keyTextColor)
                        gravity = android.view.Gravity.CENTER
                    }
            }
            container.removeAllViews()
            container.addView(rendered)
        }
    }

    override fun onAttached() {
    }

    override fun onDetached() {
    }

    /**
     * 把插件目录里的一个文件「交出去」。
     *
     * 两级策略（先直插、后分享）：
     *  ① commitFileContent：目标输入框若声明支持该 MIME，作为文件内容直接提交
     *    （Telegram 这类会当成附件贴纸收下，不弹分享面板，一步到位）；
     *  ② 分享兜底：目标不声明支持（绝大多数 App 不声明 application/x-tgsticker），
     *    走系统分享面板交出文件。用户在面板里选目标 App 即可发送。
     *
     * 【为什么不复用 commitImage】commitImage 的语义是「作为图片内容插入」，
     * 会对 MIME 做图片大类的匹配放宽；tgs 不在这个家族里，套进去必然失败。
     * 文件通道按真实 MIME 精确匹配，不猜、不放宽。
     */
    private fun shareFileOut(file: java.io.File) {
        val mime = mimeOfFile(file)
        // ① 优先作为内容提交（目标明确支持时）
        val committed = FcitxInputMethodService.instance
            ?.commitFileContent(file.absolutePath, mime) == true
        if (committed) return
        // ② 分享兜底
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mime
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(
                android.content.Intent.createChooser(intent, file.name)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(context, R.string.plugin_file_share_failed, Toast.LENGTH_SHORT).show()
        }
    }
    /** 按扩展名给 MIME；未知扩展名退回 application/octet-stream（接收方至少能存文件） */
    private fun mimeOfFile(file: java.io.File): String = when (file.extension.lowercase()) {
        "tgs" -> "application/x-tgsticker"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        "webm" -> "video/webm"
        "mp4" -> "video/mp4"
        "wav" -> "audio/wav"
        "mp3" -> "audio/mpeg"
        "ogg" -> "audio/ogg"
        "txt" -> "text/plain"
        "json" -> "application/json"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

    /**
     * 粗略判断一段字节是不是图片：只看文件头魔数。
     *
     * 生图通道收的是插件给的 base64，宿主不解析图片内容，但必须确认
     * 「这确实是张图」才肯写盘——否则这个通道就成了插件往应用私有目录
     * 写任意文件的口子（扩展名白名单只约束后缀，不约束内容）。
     * 这里不做完整解码：解码由 BitmapFactory 在提交时做，失败自然降级。
     */
    private fun looksLikeImage(b: ByteArray): Boolean {
        if (b.size < 12) return false
        fun at(i: Int) = b[i].toInt() and 0xFF
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47) return true
        // JPEG: FF D8 FF
        if (at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF) return true
        // WebP: "RIFF"...."WEBP"
        if (at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
            at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50
        ) return true
        // GIF: "GIF8"
        if (at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x38) return true
        return false
    }

    /**
     * 生图直插失败时的兜底：按插件设置 shareFallback 决定弹系统分享还是只提示。
     *
     * 与贴纸包的兜底保持同一语义（同一份设置键），用户不用为两种图片
     * 分别学一遍行为差异。
     */
    private fun shareGeneratedImage(context: android.content.Context, pluginId: String, file: java.io.File) {
        val shareFallback =
            org.fcitx.fcitx5.android.plugin.PluginHost.settingOf(pluginId, "shareFallback", "true") == "true"
        if (!shareFallback) {
            Toast.makeText(context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = when (file.extension.lowercase()) {
                    "png" -> "image/png"
                    "gif" -> "image/gif"
                    "webp" -> "image/webp"
                    "jpg", "jpeg" -> "image/jpeg"
                    else -> "image/*"
                }
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(
                android.content.Intent.createChooser(intent, file.name)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT).show()
        }
    }
    /** 通用写设置通道：任意插件经 SETTINGS_PREFIX + JSON 调用。
     *  JSON 参数：{"set":[{"key":"useSearch","value":"true"}, ...]}
     *
     *  安全边界：只允许写**本插件 manifest 声明过的设置项**——key 白名单来自
     *  PluginHost.settingKeysOf(pluginId)，插件不能借通道篡改别的键或别的插件。
     *  value 一律按字符串存（与设置页同一份存储，switch 存 "true"/"false"）。
     *  写完以「无 action」重渲染首屏，让用户立刻看到生效后的状态。 */
    private fun applySettings(jsonParams: String, container: FrameLayout) {
        val pairs = runCatching {
            val o = org.json.JSONObject(jsonParams)
            val arr = o.optJSONArray("set") ?: return@runCatching emptyList<Pair<String, String>>()
            (0 until arr.length()).mapNotNull { i ->
                val it = arr.optJSONObject(i) ?: return@mapNotNull null
                val k = it.optString("key", "")
                if (k.isEmpty()) null else k to it.optString("value", "")
            }
        }.getOrDefault(emptyList())
        if (pairs.isEmpty()) return
        // key 白名单：只接受该插件 manifest 声明过的设置项
        val allowed = PluginHost.settingKeysOf(pluginId)
        var wrote = 0
        for ((k, v) in pairs) {
            if (k !in allowed) continue
            PluginHost.setSetting(pluginId, k, v)
            wrote++
        }
        if (wrote == 0) {
            Toast.makeText(context, R.string.plugin_setting_rejected, Toast.LENGTH_SHORT).show()
            return
        }
        // 重渲染首屏：无 action 路径 = 功能入口屏，此时读到的 settings 已是新值
        container.removeAllViews()
        container.addView(TextView(context).apply {
            text = "加载中…"
            setTextColor(theme.keyTextColor)
            gravity = android.view.Gravity.CENTER
        })
        loadPanelAsync(container)
    }

    /**
     * 通用插件存储通道：任意插件经 STORE_PREFIX + JSON 调用。
     *
     * JSON 参数：{"op":"push"|"clear", "item"?:{...}, "limit"?:N}
     *  - op=push：把 item 追加进插件目录 store.json（JSON 数组，旧→新）。
     *    limit（可选，默认 200）封顶条目数：超出丢最旧，保证文件有界。
     *  - op=clear：清空 store.json。
     *
     * 设计原则：宿主只存一个 JSON 数组，**不解释 item 内部结构**——
     * 与 SETTINGS 通道「只校验 key、不解释 value」同级的通用通道。
     * 文件位于 files/plugins/<pluginId>/store.json，随插件升级由
     * MengPackage.runtimeArtifacts 白名单保值搬迁（与 dict.db 同一机制）。
     */
    private fun applyStore(jsonParams: String, container: FrameLayout, reRender: Boolean = true) {
        val op = runCatching {
            org.json.JSONObject(jsonParams).optString("op", "")
        }.getOrDefault("")
        val file = java.io.File(java.io.File(context.filesDir, "plugins/$pluginId"), "store.json")
        when (op) {
            "clear" -> {
                runCatching { file.delete() }
            }
            "push" -> {
                val parsed = runCatching {
                    val o = org.json.JSONObject(jsonParams)
                    val item = o.optJSONObject("item")
                    val limit = o.optInt("limit", 200).coerceIn(1, 2000)
                    if (item == null) return@runCatching null
                    item to limit
                }.getOrNull()
                if (parsed != null) {
                    val (item, limit) = parsed
                    // 读现有数组（缺文件/坏 JSON → 从空开始，绝不因数据损坏丢功能）
                    val arr = runCatching {
                        if (file.isFile) {
                            val existing = org.json.JSONArray(file.readText(Charsets.UTF_8))
                            existing
                        } else {
                            org.json.JSONArray()
                        }
                    }.getOrDefault(org.json.JSONArray())
                    arr.put(item)
                    while (arr.length() > limit) arr.remove(0)
                    runCatching {
                        file.parentFile?.mkdirs()
                        file.writeText(arr.toString(), Charsets.UTF_8)
                    }
                }
            }
            else -> return
        }
        // 重渲染：无 action 路径，让插件读到最新 store 状态。
        // reRender=false（autoStore 自动留存）时当前结果页继续渲染，不重开面板。
        if (reRender) {
            container.removeAllViews()
            container.addView(TextView(context).apply {
                text = "加载中…"
                setTextColor(theme.keyTextColor)
                gravity = android.view.Gravity.CENTER
            })
            loadPanelAsync(container)
        }
    }

    /** 通用文本导出通道：任意插件经 EXPORT_PREFIX + JSON 调用。
     *  JSON 参数：{"format":"txt|md|html", "name?": "可选文件名（不含扩展名）"}
     *  读输入框全文（空则系统剪贴板最新文本），写 files/documents/ 并弹系统分享。 */
    private fun exportVia(jsonParams: String) {
        // 解析 JSON 参数：{"format":"txt|md|html", "name?":"可选文件名"}
        val parsed = runCatching {
            val o = org.json.JSONObject(jsonParams)
            o.optString("format", "txt").lowercase() to o.optString("name", "")
        }.getOrDefault("txt" to "")
        val format = parsed.first
        val name = parsed.second.takeIf { it.isNotBlank() }
        // 输入框优先；空则读系统剪贴板最新文本（复制内容常为待导出源）
        val source = FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
            ?.takeIf { it.isNotBlank() }
            ?: runCatching {
                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
            }.getOrNull()
            ?: run {
                Toast.makeText(context, R.string.plugin_text_to_file_empty, Toast.LENGTH_SHORT).show()
                return
            }
        // 扩展名 + MIME + 文件名前缀
        val (ext, mime, defPrefix) = when (format) {
            "md" -> Triple("md", "text/markdown", "笔记")
            "html" -> Triple("html", "text/html", "页面")
            else -> Triple("txt", "text/plain", "文本")
        }
        val dir = java.io.File(context.filesDir, "documents").apply { mkdirs() }
        val base = (name?.takeIf { it.isNotBlank() } ?: defPrefix)
            .replace(Regex("[\\\\/:*?\"<>|]"), "_") // 文件名非法字符清洗
            .take(60)
        val file = java.io.File(dir, "${base}_${System.currentTimeMillis()}.$ext")
        // 内容按格式包装（html 套最小文档骨架，md/txt 原文）
        val content = when (format) {
            "html" -> "<!DOCTYPE html>\n<html>\n<head><meta charset=\"utf-8\"></head>\n<body>\n${source}\n</body>\n</html>\n"
            else -> source
        }
        runCatching { file.writeText(content, Charsets.UTF_8) }
            .onFailure {
                Toast.makeText(context, R.string.plugin_text_to_file_failed, Toast.LENGTH_SHORT).show()
                return
            }
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mime
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(
                android.content.Intent.createChooser(intent, file.name)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            file.delete()
            Toast.makeText(context, R.string.plugin_text_to_file_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 【实验性】图片导入：经由 MainActivity 拉起系统选择器选图 → 存入剪贴板库。
     *
     * IME Service 没有 ActivityResult，选择结果必须由一个 Activity 代收。
     * MainActivity 常驻（singleTask），注册了自己的图片选择 launcher：
     * 面板用「PICK_IMAGE」动作把它拉到前台 → 它弹相册/文件选择器 →
     * 用户选图 → URI 由它交给 [ClipboardManager.importImageFromUri] 入库 →
     * moveTaskToBack 回到原应用。之后用户重开/继续使用识图面板时，
     * ctx.clipboardImages 就能读到（剪贴板库通道，见 ScriptPlugin）。
     *
     * 【为什么图片进剪贴板库而不是直接注入面板】面板窗口随时会被销毁重建，
     * 内存态的「中转」会随窗口丢失；剪贴板库是持久层，语义也与「复制图片」一致，
     * 识图面板读到的与系统复制图片完全同源。
     */
    private fun launchImageImport(container: FrameLayout) {
        val intent = android.content.Intent(
            context, org.fcitx.fcitx5.android.ui.main.MainActivity::class.java
        ).apply {
            action = INTENT_PICK_IMAGE
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT).show()
        }
    }
    companion object {
        /** 图片导入指令：面板 → MainActivity「帮我收一张图」的暗号。
         *  值等于 <applicationId>.PICK_IMAGE；MainActivity 按 action 匹配。 */
        const val INTENT_PICK_IMAGE = "com.meng.ime.PICK_IMAGE"
        /** 点按 commit 前缀：以它开头的点按 = 完整替换输入框全文（词典词条点按用） */
        const val REPLACE_PREFIX = "\uE000REPLACE\uE000"
        /** 点按 commit 前缀：以它开头 = 通用导出（后面跟 JSON 参数，任意插件可用） */
        const val EXPORT_PREFIX = "\uE000EXPORT\uE000"
        /** 点按 commit 前缀：以它开头 = ACTION 重渲染（JSON 参数回喂插件重新渲染，AI 功能入口） */
        const val ACTION_PREFIX = "\uE002ACTION\uE002"
        /** 点按 commit 前缀：以它开头 = 写插件设置（JSON {"set":[{key,value}]}），落盘后重渲染首屏。
         *  宿主只校验 key 属于该插件 manifest 声明的设置项，不解释 value 语义——
         *  与 EXPORT/ACTION 同级的通用通道，任何面板插件都能用来自持久化自己的配置。 */
        const val SETTINGS_PREFIX = "\uE003SETTING\uE003"
        /** 点按 commit 前缀：以它开头 = 按键注入通道（内容逐字符经 Fcitx.sendKey 送入
         *  fcitx5 编码流，可触发 Rime processor/translator，如万象 Lua 的 /rq /sj）。
         *  与 CommitAction 的本质区别：CommitAction 直接 commitText 上屏、绕过引擎；
         *  本通道与真实键盘按键完全同构。内容仍先经 PluginPanelEvaluator 求值占位符。 */
        const val KEY_PREFIX = "\uE004KEYS\uE004"

        /**
         * 点按 commit 前缀：以它开头 = 图片导入通道（实验性，识图/生图用）。
         *
         * 【输入法场景下的文件选择】IME 是 Service，拿不到 ActivityResult——
         * 不能用 registerForActivityResult 等回调。这里直接 startActivity 拉起
         * 系统选择器（NEW_TASK），用户选完图返回输入法时，面板会重渲染
         * （onCreateView/点按任意格子都会触发），此时从剪贴板库读最新导入的图。
         *
         * 【为什么图片进剪贴板库】很多 App 无法复制图片（微信/QQ 长按图片只有
         * 转发/收藏），用户没法把图弄进系统剪贴板。文件选择器是普适的出口。
         * 宿主把选中文件读进自己的剪贴板库（files/.../clipboard_images/），
         * 识图面板经 ctx.clipboardImages 读——与「系统复制图片」同一通道，
         * 插件零特判。
         */
        const val IMPORT_PREFIX = "\uE007IMPORT\uE007"
        /** 点按 commit 前缀：以它开头 = 通用插件存储通道（JSON {"op":"push"|"clear",...}）。
         *  插件经此持久化运行时数据（如 AI 历史记录），宿主只存不解释语义。
         *  数据落 files/plugins/<id>/store.json，随插件升级保值搬迁。 */
        const val STORE_PREFIX = "\uE008STORE\uE008"
    }
}