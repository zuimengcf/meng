/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.picker

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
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
import org.fcitx.fcitx5.android.ui.main.TodoFormActivity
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

    /**
     * 标签页选中记忆：整个面板窗口生命周期内有效（跨重渲染）。
     *
     * 面板每次点按都会整棵重渲染（写设置、生成码图、扫码结果都走这条路）。
     * 没有这份记忆，用户在「样式」页调一个颜色就会被弹回第一页，
     * 调第二项又要再点回样式页——设置类面板根本没法用。
     * 键是标签路径（各级 label 用 / 连接），所以一级/三级分类各自独立。
     */
    private val panelTabState = PluginPanelRenderer.TabState()

    override val showTitle = false
    override val title: String = ""
    override fun enterAnimation(lastWindow: InputWindow): Transition? = null
    override fun exitAnimation(nextWindow: InputWindow): Transition? = null

    override fun onCreateView(): android.view.View {
        // 先渲染加载占位，词典搜索/脚本渲染在后台线程完成。
        //
        // 【为什么要设背景】面板模型的形态是「一整棵界面树的一次性返回值」：
        // 页签、网格、每格文字全在 renderPanel 返回的那个字符串里，宿主一次性
        // 建好再挂上来。在它返回之前容器里没有内容——不设背景就是一层透明
        // FrameLayout 盖在键盘区域上，浅色主题下露出的就是一片白（用户说的白屏）。
        // 铺上键盘底色，用户看到的才是「面板正在加载」而不是「输入法坏了」，
        // 窗口切换时的视觉连续性也更好。
        val container = FrameLayout(context).apply {
            setBackgroundColor(theme.keyboardColor)
        }
        // 首屏不铺任何占位。
        //
        // 【为什么把这层占位删掉】它曾经写着「正在准备面板…／首次打开要同步插件数据」，
        // 但这句话在绝大多数场景下是**错的**：面板慢，通常不是宿主在同步数据，
        // 而是插件自己正在发网络请求（`ai ` / `ss ` 前缀会直接跑完改写→检索→问答
        // 整条链路，十几秒）。用户看到的是一句与事实相反的说明，而且它会把插件
        // 真正该显示的等待动画盖住 —— 等于用一句假话替换一份真信息。
        //
        // 现在的分工很干净：
        //   - 纯本地面板（艺术字、符号、词典快速命中）几十毫秒就出内容，
        //     中间**一帧都不该有东西可看**，铺占位只会闪一下。
        //   - 真的要等网络的插件，由它自己在发出请求的那一刻通知宿主
        //     （[loadPanelAsync] 的 onNetStart），宿主再挂带秒表的等待动画。
        //     谁在等、等多久，都由实际动作决定，不靠猜。
        //
        // 容器仍保留键盘底色，避免空 FrameLayout 在浅色主题下露出一片白。
        loadPanelAsync(container)
        return container
    }

    private fun loadPanelAsync(container: FrameLayout, onModel: () -> Unit = {}) {
        // 词典类面板：用当前输入框全文作为查询词（主线程只读一次输入框，很快）
        val query = FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
        scope.launch {
            // 后台线程：宿主侧词典搜索 + 脚本 renderPanel（53MB dict 流式扫描，不碰主线程）
            val model = withContext(Dispatchers.Default) {
                PluginHost.panelModelOf(pluginId, query, onNetStart = { hint ->
                    // 插件要发请求了：此后十几秒不会有任何内容可渲染，把等待动画挂上。
                    // 文案来自插件自己（net 指令的 "waiting" 字段）；没写就用中性提示。
                    // 这个回调在后台线程触发，换 UI 必须回主线程。
                    scope.launch { showWaitingIn(container, hint) }
                })
            }
            onModel()
            renderModelInto(container, model)
        }
    }

    /**
     * 真实等待动画：说清「在等什么」，并带秒表。
     *
     * 文案全部由插件给（net 指令的 `waiting` 字段）。宿主不知道哪个插件在等什么、
     * 等的是模型还是图包还是词表——一旦写死，在其余场景下说的都是错话。
     * 只有插件自己不发文案时，宿主管才兜一句中性的话。
     *
     * 【为什么要带秒表】等网络的面板一次要十几二十秒，期间界面上一个像素都不变。
     * 没有秒表，用户到四十秒就会怀疑卡死、反复关面板重来——而重来只是把漫长的
     * 等待重新开始一遍。数字在走，是「仍在进行」唯一的可见证据。
     *
     * 幂等：容器里已有等待视图时不重复挂（多轮请求会多次触发 onNetStart）。
     */
    private fun showWaitingIn(container: FrameLayout, hint: String?) {
        val tag = WAITING_TAG
        if (container.findViewWithTag<android.view.View>(tag) != null) return
        // 文案由插件给（net 指令的 "waiting" 字段）。宿主只兜一句中性的话——
        // 不写「AI 思考中」，因为宿主不知道是哪个插件、在等什么，写死就是替插件说谎。
        val title = hint?.takeIf { it.isNotBlank() } ?: "正在等待插件响应…"
        val waiting = TextView(context).apply {
            setTag(tag)
            setTextColor(theme.keyTextColor)
            gravity = android.view.Gravity.CENTER
        }
        val startedAt = System.currentTimeMillis()
        val ticker = object : Runnable {
            override fun run() {
                // 面板已被替换（容器不再持有该 View）→ 结束计时，避免泄漏
                if (waiting.parent !== container) return
                val sec = (System.currentTimeMillis() - startedAt) / 1000
                waiting.text = buildString {
                    append(title).append("  ").append(sec).append(" 秒")
                    // 秒数是对抗「以为卡死」的唯一手段：用户看到数字在走，就知道还在跑。
                    // 不在这里写「还要多久」——插件没声明耗时，宿主编不出来。
                    if (sec >= LONG_WAIT_SECONDS) {
                        append("\n\n仍在进行，可继续等，也可以关掉面板重来")
                    }
                }
                waiting.postDelayed(this, 1000)
            }
        }
        waiting.text = title
        container.removeAllViews()
        container.addView(waiting)
        waiting.postDelayed(ticker, 1000)
    }

    /**
     * 覆盖输入框全文：REPLACE 与 REPLACE_RAW 两条通道共用。
     *
     * 【降级规则】replaceCurrentEditorTextForPlugin 在三种情况下会失败：
     * 密码/敏感框（不允许读全文）、没有输入框、读不到完整全文。
     * 这三种都不是「用户不该上屏」，只是「换不了全文」，所以降级为普通插入：
     * 内容照样进得去，只是原文还留在旁边——总比点了没反应好。
     * 敏感框里插入也是用户自己点的，不算越权（既没读取、也没替换原文）。
     */
    private fun commitEditorReplacement(replacement: String) {
        val ok = FcitxInputMethodService.instance
            ?.replaceCurrentEditorTextForPlugin(replacement) == true
        if (!ok) {
            commonKeyActionListener.listener.onKeyAction(
                KeyAction.CommitAction(replacement), KeyActionListener.Source.Keyboard
            )
        }
    }

    /**
     * ACTION 重渲染通道：点按带 ACTION_PREFIX 前缀的格子，把 JSON 参数回喂插件
     * 重新渲染（panelModel(ctxJson=…) 显式传入，绕过自动注入）。
     * AI 类插件用它实现「点按功能 → 发 net 请求（搜索→AI）→ 渲染结果」：
     * 参数完全由插件脚本生成，宿主只透传不解析业务字段。
     */
    private fun handleAction(container: FrameLayout, jsonParams: String, sessionCookie: String? = null) {
        container.removeAllViews()
        // 点按后先不挂占位：多数动作是本地重渲染（切页、翻分组），几十毫秒就出新内容。
        // 真正要等网络的时候，插件会在发出请求的那一刻回调 onNetStart，
        // 由 [showWaitingIn] 挂带秒表的等待动画——不猜、不等错。
        val query = FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
        // 新动作开始：取消上一条还在跑的渲染链（它可能正卡在网络请求上）。
        // 不取消的话，两条链会同时占用连接池并各自计费，见 renderJob 的注释。
        renderJob?.cancel()
        renderJob = scope.launch {
            // 显式 ctxJson：保持 query/设置注入语义由插件自己决定；这里透传动作参数
            val ctxJson = run {
                val o = org.json.JSONObject().put("action", org.json.JSONObject(jsonParams))
                // 人机验证回喂（v1.6）：WebView 挑战通过的 Cookie 透传给插件，
                // 插件据此判定「已通过验证」并自动重跑抓取。
                if (!sessionCookie.isNullOrEmpty()) o.put("cookie", sessionCookie)
                // TODO 表单回喂（v1.6）：TodoFormActivity 提交的 JSON（读走即清空）
                if (TodoFormActivity.result.isNotEmpty()) {
                    o.put("formItem", TodoFormActivity.result)
                    TodoFormActivity.result = ""
                }
                o.toString()
            }
            val model = withContext(Dispatchers.Default) {
                PluginHost.panelModelOf(pluginId, query, ctxJson, onNetStart = { hint ->
                    scope.launch { showWaitingIn(container, hint) }
                })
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
                        // 原样替换通道：REPLACE_RAW 前缀之后的全部字符不做占位符求值，直接覆盖输入框全文。
                        // 顺序必须在 RAW_PREFIX 与 REPLACE_PREFIX 两者之前判断：
                        // 三条前缀互不为前缀（首字符分别是 \uE012 / \uE00C / \uE000），
                        // 但 REPLACE_PREFIX 的判断在后面那个 else 分支里，先拦下最省事、也最不会漏。
                        if (raw.startsWith(REPLACE_RAW_PREFIX)) {
                            commitEditorReplacement(raw.removePrefix(REPLACE_RAW_PREFIX))
                            return@PluginPanelRenderer
                        }
                        // 原样上屏通道：RAW 前缀之后的全部字符**不做占位符求值**直接提交。
                        // 为什么需要：普通点按内容会先过 PluginPanelEvaluator，
                        // 把 {editor}/{count}/{time}/{rand}/{caret} 当成模板替换掉。
                        // 二维码/条码的内容是「别人写好的数据」，可能是 JSON 模板、
                        // 也可能是含 {count} 的文档片段——被求值就成了另一段文本，
                        // 而这种错误不会报错、只会悄悄上屏错内容。
                        if (raw.startsWith(RAW_PREFIX)) {
                            commonKeyActionListener.listener.onKeyAction(
                                KeyAction.CommitAction(raw.removePrefix(RAW_PREFIX)),
                                KeyActionListener.Source.Keyboard
                            )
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
                            exportVia(raw.removePrefix(EXPORT_PREFIX), container)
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
                        // Rime Lua 数据 → 插件词典通道：LUADICT 前缀 + JSON
                        // {"from":"data/tips_show.txt","prefix":"车牌：","out":"dict_car.txt",
                        //  "reverse":true,"merge":true}
                        // 读 Rime 的 lua/ 子树（白名单限定），转成 dict_*.txt 落进插件目录，
                        // 之后由宿主现成的 searchDict 引擎（精确/前缀/子串/释义反查）服务，
                        // 插件不再自己解析、不再自己建索引。
                        if (raw.startsWith(LUADICT_PREFIX)) {
                            applyLuaDict(raw.removePrefix(LUADICT_PREFIX), container)
                            return@PluginPanelRenderer
                        }
                        // 引擎 action 通道：ACT 前缀 + 整数 id（JSON {"id":N}）
                        // 用于激活 fcitx 已注册的状态条 action —— 万象 switches（表情/简繁/
                        // 注释三态/字符集/提示/简码）全部由 updateActionsForSchema 注册成 Action，
                        // 插件从 ctx.actions 拿到 id 后经此通道点一下即可，宿主不解释语义。
                        // 三态开关（注释）点的是子菜单项的 id，同样走这里。
                        if (raw.startsWith(ACT_PREFIX)) {
                            applyAction(raw.removePrefix(ACT_PREFIX), container)
                            return@PluginPanelRenderer
                        }
                        // 码制通道（生成/识别）：见 applyCode
                        if (raw.startsWith(CODE_PREFIX)) {
                            applyCode(raw.removePrefix(CODE_PREFIX), container)
                            return@PluginPanelRenderer
                        }
                        // 素材导入通道：拉起系统选择器，选中后落进插件目录并把文件名写回设置项
                        if (raw.startsWith(ASSET_PREFIX)) {
                            launchAssetImport(raw.removePrefix(ASSET_PREFIX))
                            return@PluginPanelRenderer
                        }
                        // 音效播放通道：插件目录内的音频文件 → 宿主 SoundPool/MediaPlayer 播放。
                        // 插件沙箱不能发声，音乐键盘靠这条通道把「按键」变成「声音」。
                        if (raw.startsWith(SOUND_PREFIX)) {
                            playPluginAudio(raw.removePrefix(SOUND_PREFIX))
                            return@PluginPanelRenderer
                        }
                        // 人机验证通道（v1.6）：WebView 挑战页通过后回喂 Cookie。
                        // Cookie 存进插件会话表（cookies.json），此后 NetForwarder 对同 host
                        // 的请求自动附带——挑战通过的会话就能抓到真实页面了。
                        // 回喂 STORE 指令之外还要重渲染面板，让插件读到新 Cookie 后自动重跑抓取。
                        if (raw.startsWith(PluginPanelRenderer.WEBVIEW_OK_PREFIX)) {
                            val o = runCatching {
                                org.json.JSONObject(raw.removePrefix(PluginPanelRenderer.WEBVIEW_OK_PREFIX))
                            }.getOrNull()
                            val wvUrl = o?.optString("url", "").orEmpty()
                            val cookie = o?.optString("cookie", "").orEmpty()
                            if (wvUrl.isNotEmpty()) {
                                val host = runCatching { java.net.URI(wvUrl).host }.getOrNull().orEmpty()
                                if (host.isNotEmpty() && cookie.isNotEmpty()) {
                                    runCatching {
                                        val f = java.io.File(
                                            java.io.File(context.filesDir, "plugins/$pluginId"), "cookies.json"
                                        )
                                        val map = runCatching {
                                            org.json.JSONObject(f.readText(Charsets.UTF_8))
                                        }.getOrDefault(org.json.JSONObject())
                                        map.put(host, cookie)
                                        f.parentFile?.mkdirs()
                                        f.writeText(map.toString(), Charsets.UTF_8)
                                    }
                                }
                            }
                            // 重渲染（走 ACTION 无操作路径让插件读新 Cookie 后自行决定下一步）：
                            // cookie 通过 ctx.cookie 透传，插件据此判定已过验证并自动重抓。
                            handleAction(
                                container,
                                org.json.JSONObject()
                                    .put("cmd", "web")
                                    .put("fetch", 1)
                                    .toString(),
                                cookie.ifEmpty { null }
                            )
                            return@PluginPanelRenderer
                        }
                        // TODO 表单通道（v1.6）：FORM 前缀 + JSON {"kind":"reminder"|"daily"}。
                        // 拉起顶部小窗 TodoFormActivity（与剪贴板搜索同一形态：独立 Activity，
                        // 有正常输入连线；结果经静态字段 TodoFormActivity.result 回传，
                        // 面板重渲染时由 handleAction 注入 ctx.formItem）。
                        if (raw.startsWith(FORM_PREFIX)) {
                            val kind = runCatching {
                                org.json.JSONObject(raw.removePrefix(FORM_PREFIX)).optString("kind", "reminder")
                            }.getOrDefault("reminder")
                            val intent = android.content.Intent(context, Class.forName("org.fcitx.fcitx5.android.ui.main.TodoFormActivity"))
                                .putExtra("kind", kind)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(intent) }
                            return@PluginPanelRenderer
                        }
                        // 外链打开通道（v1.5）：视频/网页等交给系统浏览器或对应 App 处理。
                        // 视频不做面板内播放——下载+解码+播放整套能力放输入法里既重又越权，
                        // 浏览器/播放器本来就是这个生态里的专家。
                        if (raw.startsWith(OPEN_URL_PREFIX)) {
                            val url = raw.removePrefix(OPEN_URL_PREFIX)
                            // 只允许 http/https，禁止 file/content/market 等其它 scheme
                            if (url.startsWith("http://") || url.startsWith("https://")) {
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(android.content.Intent.ACTION_VIEW)
                                            .setData(android.net.Uri.parse(url))
                                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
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
                        // 网络图片格子（v1.5）：点按后由宿主下载字节，魔数校验后落盘直插。
                        // 与 IMAGE_DATA 的分工：数据在远端（url）还是已在手（base64）。
                        if (raw.startsWith(PluginPanelRenderer.IMAGE_URL_COMMIT_PREFIX)) {
                            val json = raw.removePrefix(PluginPanelRenderer.IMAGE_URL_COMMIT_PREFIX)
                            val o = runCatching { org.json.JSONObject(json) }.getOrNull()
                            val url = o?.optString("url", "").orEmpty()
                            if (url.isEmpty()) return@PluginPanelRenderer
                            // 只允许 http/https：file/content 意味着插件在探测本地文件
                            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                                android.widget.Toast.makeText(
                                    context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT
                                ).show()
                                return@PluginPanelRenderer
                            }
                            Thread {
                                val bytes = runCatching {
                                    val conn = java.net.URL(url).openConnection()
                                        as java.net.HttpURLConnection
                                    conn.connectTimeout = 8_000
                                    conn.readTimeout = 15_000
                                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (MengIME plugin)")
                                    if (conn.responseCode !in 200..299) return@runCatching null
                                    conn.inputStream.use { s ->
                                        val buf = java.io.ByteArrayOutputStream()
                                        val chunk = ByteArray(16 * 1024)
                                        var total = 0
                                        while (true) {
                                            val n = s.read(chunk)
                                            if (n < 0) break
                                            total += n
                                            if (total > PluginPanelRenderer.IMAGE_DATA_MAX_BYTES) {
                                                return@runCatching null
                                            }
                                            buf.write(chunk, 0, n)
                                        }
                                        buf.toByteArray()
                                    }
                                }.getOrNull()
                                if (bytes == null || !looksLikeImage(bytes)) {
                                    android.os.Handler(context.mainLooper).post {
                                        android.widget.Toast.makeText(
                                            context, R.string.plugin_image_unsupported,
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                    return@Thread
                                }
                                // 落盘到插件目录 gen/，文件名按内容哈希（与 IMAGE_DATA 同规则）
                                val dir = java.io.File(context.filesDir, "plugins/$pluginId/gen")
                                if (!dir.isDirectory && !dir.mkdirs()) return@Thread
                                val name = "gen_" + Integer.toHexString(
                                    java.util.Arrays.hashCode(bytes)
                                ) + "_" + bytes.size + "." + sniffImageExt(bytes)
                                val f = java.io.File(dir, name)
                                if (!f.isFile || f.length() != bytes.size.toLong()) {
                                    f.writeBytes(bytes)
                                }
                                android.os.Handler(context.mainLooper).post {
                                    val okImg = FcitxInputMethodService.instance?.commitImage(
                                        f.absolutePath, ""
                                    ) == true
                                    if (!okImg) shareGeneratedImage(context, pluginId, f)
                                }
                            }.apply { isDaemon = true }.start()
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
                                commitEditorReplacement(text.removePrefix(REPLACE_PREFIX))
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
                    tabState = panelTabState,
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
    /** 按魔数推断图片扩展名（下载落盘用；looksLikeImage 已确认是位图才调用） */
    private fun sniffImageExt(b: ByteArray): String = when {
        b[0] == 0x89.toByte() && b[1] == 0x50.toByte() -> "png"
        b[0] == 0x47.toByte() && b[1] == 0x49.toByte() -> "gif"
        b[0] == 0x52.toByte() && b[8] == 0x57.toByte() -> "webp"
        else -> "jpg"
    }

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
     * 引擎 action 激活通道：插件点「表情/简繁/注释/字符集」等开关时走这里。
     *
     * JSON 参数：{"id": 12}  —— fcitx 分配给该 Action 的 id（来自 ctx.actions）。
     *
     * 【为什么要通道】Action 只在 fcitx 进程内有效，插件沙箱拿不到对象，
     * 只能把 id 交回来，由宿主在 fcitx 线程上调 activateAction(id)。
     * 激活后 fcitx 会自己刷新状态并推新的 statusArea，
     * 这里随后以「无 action」重渲染，插件读到的 ctx.actions 就是最新状态。
     *
     * 【安全】只接受整数 id，且只走 FcitxAPI.activateAction；
     * 不存在的 id 由 fcitx 侧静默忽略（lookupActionById 返回空即 return），
     * 插件无法借这个通道做 id 之外的任何事。
     */
    private fun applyAction(jsonParams: String, container: FrameLayout) {
        val id = runCatching {
            org.json.JSONObject(jsonParams).optInt("id", -1)
        }.getOrDefault(-1)
        if (id < 0) return
        val conn = org.fcitx.fcitx5.android.daemon.FcitxDaemon.getFirstConnectionOrNull()
            ?: return
        // 激活要落在 fcitx 线程（runImmediately 内部用引擎自己的 coroutineContext）
        runCatching { conn.runImmediately { activateAction(id) } }
        // 让 fcitx 把新状态推回（statusArea 更新是异步的），稍等再重渲染
        scope.launch {
            kotlinx.coroutines.delay(80)
            container.removeAllViews()
            container.addView(TextView(context).apply {
                text = "加载中…"
                setTextColor(theme.keyTextColor)
                gravity = android.view.Gravity.CENTER
            })
            loadPanelAsync(container)
        }
    }

    /**
     * Rime Lua 数据 → 插件词典通道：任意插件经 LUADICT_PREFIX + JSON 调用。
     *
     * JSON 参数：
     *   from     lua/ 下的相对路径，如 "data/tips_show.txt"（必填）
     *   prefix   只取以此开头的行，如 "车牌："（可选，空=全收）
     *   out      输出文件名，必须 dict*.txt（可选，默认 dict_lua.txt）
     *   reverse  true=右键当「词」、false=左键当「词」（默认 true）
     *   merge    true=同词多释义合并成 "a / b"（默认 true）
     *   autoOrient  逐行按内容判断哪侧是「码」（默认 false）。
     *           万象 tips_show.txt 的方向并不统一：同是车牌，386 行写成
     *           「城市<TAB>码」、364 行写成「码<TAB>城市」，固定 reverse
     *           会把近一半写反，症状是「点赣B 上屏的还是赣B」。
     *           开了它就逐行用 looksLikeCode 判，两种方向都能正确落成码→名。
     *
     * 【为什么这一步必须在宿主做】插件跑在 QuickJS 沙箱里，没有文件系统 API，
     * 读不到 Rime 的 lua/data/ 目录下的 txt；而宿主侧本来就有完整的词典引擎
     * （dict_*.txt → SQLite → 精确/前缀/子串/释义反查 → ctx.results）。
     * 所以这里只做「搬运+改写格式」，转换完就把活交给现成引擎，
     * 插件之后只调 searchDict 的入口，不再自己解析、不占 JS 内存。
     *
     * 写完立刻 invalidateDict：让下一次查询从新文件重建 dict.db。
     * 转换结果回喂 ctx.luaDict，插件据此显示「已导入 N 条」。
     */
    private fun applyLuaDict(jsonParams: String, container: FrameLayout) {
        val parsed = runCatching {
            val o = org.json.JSONObject(jsonParams)
            val from = o.optString("from", "").trim()
            if (from.isEmpty()) return@runCatching null
            Triple(
                from,
                o.optString("prefix", ""),
                o.optString("out", "dict_lua.txt").ifEmpty { "dict_lua.txt" },
            ) to Triple(
                o.optBoolean("reverse", true),
                o.optBoolean("merge", true),
                o.optBoolean("autoOrient", false),
            )
        }.getOrNull()
        if (parsed == null) {
            Toast.makeText(context, R.string.plugin_file_missing, Toast.LENGTH_SHORT).show()
            return
        }
        val (base, flags) = parsed
        val (from, prefix, out) = base
        val (reverse, merge, autoOrient) = flags
        // 目录行前缀：转换时顺带写「有哪些分组」的索引行，
        // 面板才能画出「先选省、再选号段」的两级页（插件无权遍历词典）。
        val catalog = runCatching {
            org.json.JSONObject(jsonParams).optString("catalog", "")
        }.getOrDefault("")
        // 转换含 192KB 文件读取 + 全文解析，别放主线程
        container.removeAllViews()
        container.addView(TextView(context).apply {
            text = "导入中…"
            setTextColor(theme.keyTextColor)
            gravity = android.view.Gravity.CENTER
        })
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                org.fcitx.fcitx5.android.plugin.RimeLuaDict.convert(
                    pluginId = pluginId,
                    from = from,
                    prefix = prefix,
                    out = out,
                    reverse = reverse,
                    merge = merge,
                    autoOrient = autoOrient,
                    catalog = catalog,
                )
            }
            if (res.ok) {
                // 必须显式失效：rename 覆盖时 mtime 可能与旧 dict.db 同毫秒，
                // ScriptPlugin 的 mtime 判定不可靠，关库才能保证重建。
                withContext(Dispatchers.IO) {
                    org.fcitx.fcitx5.android.plugin.RimeLuaDict.invalidateDict(pluginId)
                }
            }
            // 回喂插件重渲染：ctx.action.luaDict = {ok,out,lines,error}
            val ctxJson = org.json.JSONObject()
                .put("action", org.json.JSONObject().put("luaDict", org.json.JSONObject()
                    .put("ok", res.ok)
                    .put("from", from)
                    .put("out", res.outName)
                    .put("lines", res.lines)
                    .put("skipped", res.skipped)
                    .put("error", res.error)))
                .toString()
            // 与 applyCode 同理：重渲染必须带输入框全文，否则插件拿到的 query 变成空，
            // 首屏会从「按当前输入渲染」退化成「按空输入渲染」。
            val query = FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
            val model = withContext(Dispatchers.Default) {
                PluginHost.panelModelOf(pluginId, query, ctxJson)
            }
            renderModelInto(container, model)
        }
    }
    /**
     * 码制通道：生成码图 / 识别图片里的码。见 [CODE_PREFIX]。
     *
     * 参数（JSON）：
     *   op      "encode" | "decode"
     *   —— encode ——
     *   text    要编码的内容（必填）
     *   format  码制 id（默认 qrcode；清单见 ctx.formats）
     *   size    长边像素（可选，0=按内容长度自适应）
     *   margin  静区模块数（可选，-1=默认 2）
     *   ec      纠错等级 L/M/Q/H（仅二维码，可选）
     *   —— 样式（全部可选；一个都不给就是传统黑白方块）——
     *   fg      前景/模块色 "#RRGGBB"（默认黑）
     *   bg      背景色（默认白；深底浅码要把 fg 设浅、bg 设深）
     *   fg2     前景渐变第二色；bg2 背景渐变第二色
     *   gradient  none（默认）/ linear / radial
     *   angle   线性渐变角度，0=左→右，90=上→下
     *   shape   模块形状 square / rounded / extra-rounded / dot / classy / classy-rounded
     *   eyeFrame / eyeBall  定位角外框、内点造型
     *   eyeColor 定位角颜色（可选，默认同前景）
     *   logo    插件目录里的图片文件名（可选，自动留白）
     *   logoScale logo 边长百分比 10~30（默认 22）
     *   logoMargin logo 留白百分比（默认 8）
     *   —— decode ——
     *   source  "clipboard"（剪贴板最新图，默认）| "file"（插件目录里的图）
     *   file    source=file 时的文件名
     *
     * 结果统一回喂 ctx.action.code，插件据此重渲染：
     *   encode → {ok,file,format,bytes,error}
     *   decode → {ok,items:[{text,format,x,y}],error}
     */
    private fun applyCode(jsonParams: String, container: FrameLayout) {
        val o = runCatching { org.json.JSONObject(jsonParams) }.getOrNull() ?: return
        val op = o.optString("op", "")
        // save：把「改设置」和「画图」合成一次点按。
        //
        // 【为什么需要】样式页调一个选项要同时做两件事：记住这个选择、并按新外观重画预览。
        // 而一次点按只有一个 commit 字符串，只能走一条通道——
        // 走 SETTINGS 就画不了新预览（用户看到旧图），走 CODE 就存不下选择（下次进来还原）。
        // 所以让 CODE 指令自带 save：这里先按白名单写设置，下面再用新值画图。
        // 白名单规则与 SETTINGS 通道完全一致：只接受本插件 manifest 声明过的键。
        val save = o.optJSONObject("save")
        if (save != null) {
            val allowed = PluginHost.settingKeysOf(pluginId)
            val it2 = save.keys()
            while (it2.hasNext()) {
                val k = it2.next()
                if (k in allowed) PluginHost.setSetting(pluginId, k, save.optString(k, ""))
            }
        }
        // 生成/识别都是 CPU 密集（大图建 RGB 数组、矩阵运算），别放主线程
        container.removeAllViews()
        container.addView(TextView(context).apply {
            text = if (op == "decode") "识别中…" else "生成中…"
            setTextColor(theme.keyTextColor)
            gravity = android.view.Gravity.CENTER
        })
        scope.launch {
            val payload = withContext(Dispatchers.IO) {
                when (op) {
                    "encode" -> {
                        val text = o.optString("text", "")
                        // 样式（外观自定义）：全部可选，缺省即传统黑白方块。
                        // 注意 logo 是插件目录里的文件名——插件自己放进来的
                        // 贴纸/头像，宿主只按名字读，不接受路径。
                        val st = org.json.JSONObject()
                            .put("fg", o.optString("fg", ""))
                            .put("bg", o.optString("bg", ""))
                            .put("fg2", o.optString("fg2", ""))
                            .put("bg2", o.optString("bg2", ""))
                            .put("gradient", o.optString("gradient", "none"))
                            .put("angle", o.optInt("angle", 0))
                            .put("shape", o.optString("shape", "square"))
                            .put("eyeFrame", o.optString("eyeFrame", "square"))
                            .put("eyeBall", o.optString("eyeBall", "square"))
                            .put("eyeColor", o.optString("eyeColor", ""))
                            // 定位角白环不透明度（40~100）。宿主自己再做一次区间收口，
                            // 插件传非法值也不会画出一张扫不动的码。
                            .put("eyeRingAlpha", o.optInt("eyeRingAlpha", 100))
                            .put("logo", o.optString("logo", ""))
                            .put("logoScale", o.optInt("logoScale", 22))
                            .put("logoMargin", o.optInt("logoMargin", 8))
                            // ↓ 这几个键必须在这里重新落一份。
                            //
                            // 【为什么以前印不出来 / 背景图不生效】下面的 Style(...) 是从 st 里
                            // 读值的，而 st 是这里**新建**的 JSONObject——不是传入的 o。漏掉的键
                            // 就恒为缺省值：caption 永远是空串（所以一个字都不印）、bgImage 永远
                            // 是空串（所以半色调背景一直没画出来）。插件明明发了，宿主自己丢了。
                            //
                            // 【为什么合并成一个 st 而不是两处各读一次】st 还会原样回传给插件
                            // （见下方 .put("style", st)），插件靠它保存「本次实际用了什么样式」。
                            // 两处各读一次必然出现「画的时候用了、回传的时候丢了」的不一致。
                            .put("bgImage", o.optString("bgImage", ""))
                            .put("bgStrength", o.optInt("bgStrength", 0))
                            .put("caption", o.optString("caption", ""))
                            .put("captionSize", o.optString("captionSize", "中"))
                        val r = org.fcitx.fcitx5.android.plugin.CodeMaker.encode(
                            pluginId = pluginId,
                            text = text,
                            formatId = o.optString("format", "qrcode"),
                            size = o.optInt("size", 0),
                            margin = o.optInt("margin", -1),
                            ec = o.optString("ec", ""),
                            style = org.fcitx.fcitx5.android.plugin.CodeMaker.Style(
                                fg = st.optString("fg", ""),
                                bg = st.optString("bg", ""),
                                fg2 = st.optString("fg2", ""),
                                bg2 = st.optString("bg2", ""),
                                gradient = st.optString("gradient", "none"),
                                angle = st.optInt("angle", 0),
                                shape = st.optString("shape", "square"),
                                eyeFrame = st.optString("eyeFrame", "square"),
                                eyeBall = st.optString("eyeBall", "square"),
                                eyeColor = st.optString("eyeColor", ""),
                                eyeRingAlpha = st.optInt("eyeRingAlpha", 100),
                                logo = st.optString("logo", ""),
                                logoScale = st.optInt("logoScale", 22),
                                logoMargin = st.optInt("logoMargin", 8),
                                // 背景图（半色调）：插件给的是插件目录里的文件名，
                                // 宿主自己拼目录，不接外部路径——与 logo 同一套约束。
                                bgImage = st.optString("bgImage", ""),
                                bgStrength = st.optInt("bgStrength", 0),
                                // 码下文字：插件给的已是最终要印的字符串（含自己的
                                // 截断策略）。宿主只排版，放不下就整条不画。
                                caption = st.optString("caption", ""),
                                captionSize = st.optString("captionSize", "中"),
                            ),
                        )
                        org.json.JSONObject()
                            .put("op", "encode")
                            .put("ok", r.ok)
                            .put("file", r.fileName)
                            .put("format", r.format)
                            .put("bytes", r.bytes)
                            .put("error", r.error)
                            // 非致命警告：图生成了，但自检解码没读回原内容。
                            // 走独立字段而不是塞进 error——插件据此提示「调高强度」，
                            // 而不是报「生成失败」（图其实已经在结果页上了）。
                            .put("warning", r.warning)
                            // 回传原文与样式：结果页要支持「换个码制重画 / 换套配色重画」，
                            // 插件不必回读输入框（用户此时可能已经切换了 App），
                            // 也让「预览样式」和「落盘样式」的事实都在插件手上。
                            .put("text", text)
                            .put("size", o.optInt("size", 0))
                            .put("margin", o.optInt("margin", -1))
                            .put("ec", o.optString("ec", ""))
                            // preview=true：这是「样式页的预览」而不是「正式生成」。
                            // 插件据此决定回哪一页——预览要留在样式页看效果，
                            // 正式生成才跳去结果页。宿主不解释语义，只负责原样回传。
                            .put("preview", o.optBoolean("preview", false))
                            .put("style", st)
                    }
                    "decode" -> {
                        val src = o.optString("source", "clipboard")
                        val res = if (src == "file") {
                            org.fcitx.fcitx5.android.plugin.CodeMaker.decode(
                                pluginId, o.optString("file", ""),
                            )
                        } else {
                            // 剪贴板最新一张图：与识图面板同源（ClipboardManager 图片库），
                            // 但这里只需要文件路径，不走 base64 编码（省一次压缩）。
                            val path = runCatching {
                                val mgr = org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
                                kotlinx.coroutines.runBlocking { mgr.getAllByTimeDesc() }
                                    .firstOrNull { !it.sensitive && it.type.startsWith("image/") && !it.imagePath.isNullOrBlank() }
                                    ?.imagePath
                            }.getOrNull()
                            if (path == null) {
                                org.fcitx.fcitx5.android.plugin.CodeMaker.DecodeResult(
                                    false, error = "剪贴板里没有图片",
                                )
                            } else {
                                val f = java.io.File(path)
                                if (!f.isFile) {
                                    org.fcitx.fcitx5.android.plugin.CodeMaker.DecodeResult(
                                        false, error = "剪贴板图片已失效",
                                    )
                                } else {
                                    org.fcitx.fcitx5.android.plugin.CodeMaker.decodeFile(f)
                                }
                            }
                        }
                        val items = org.json.JSONArray()
                        for (it2 in res.items) {
                            items.put(org.json.JSONObject()
                                .put("text", it2.text)
                                .put("format", it2.format)
                                .put("x", it2.x.toDouble())
                                .put("y", it2.y.toDouble()))
                        }
                        org.json.JSONObject()
                            .put("op", "decode")
                            .put("ok", res.ok)
                            .put("items", items)
                            .put("error", res.error)
                    }
                    else -> org.json.JSONObject().put("op", op).put("ok", false).put("error", "unknown op")
                }
            }
            val ctxJson = org.json.JSONObject()
                .put("action", org.json.JSONObject().put("code", payload))
                .toString()
            // 重渲染必须带上输入框全文。
            //
            // 【为什么不能传 null】这是「点一下外观选项 → 重画预览」的必经之路。
            // 传 null 时插件拿不到 query，只能回落到剪贴板或「示例串」，
            // 于是用户明明在输入框里打了内容，调个颜色却发现预览变成了别的文字——
            // 看起来像「预览文字优先级乱了」，实际是宿主把 query 丢了。
            // 与 loadPanelAsync 保持同一来源：输入框全文。
            val query = FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
            val model = withContext(Dispatchers.Default) {
                PluginHost.panelModelOf(pluginId, query, ctxJson)
            }
            renderModelInto(container, model)
        }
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
        // 同一笔写回里顺带更新设置项。
        // 【为什么需要】像「待办清单」这种内容，既要被面板读写（store.json），
        // 又要能在设置页逐条编辑（settings）。分成两笔写就会出现「面板改完、
        // 设置页还是旧的」。插件一次点击只能发一条 commit，所以让这条 commit
        // 顺带带上设置补丁，两类数据在同一个动作里落盘。
        runCatching {
            val arr = org.json.JSONObject(jsonParams).optJSONArray("alsoSet") ?: return@runCatching
            val allowed = PluginHost.settingKeysOf(pluginId)
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val k = it.optString("key", "")
                if (k.isEmpty() || k !in allowed) continue
                PluginHost.setSetting(pluginId, k, it.optString("value", ""))
            }
        }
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
            "setAll" -> {
                // TODO 类插件的全量写回：items 直接整体覆盖 store.json。
                // 宿主只存不解释语义；数组大小软约束 2000 条。
                val parsed = runCatching {
                    org.json.JSONObject(jsonParams).optJSONArray("items")
                }.getOrNull() ?: return
                if (parsed.length() > 2000) return
                runCatching {
                    file.parentFile?.mkdirs()
                    file.writeText(parsed.toString(), Charsets.UTF_8)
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

    /** 通用导出通道：任意插件经 EXPORT_PREFIX + JSON 调用。
     *  JSON 参数：{"format":"txt|md|html|png", "name?": "可选标题（不含扩展名）"}
     *  读输入框全文（空则系统剪贴板最新文本），写 files/documents/ 并弹系统分享。
     *  未给 name 时用正文首句当标题（见 [deriveFileName]）；format=png 时正文排成图片。 */
    private fun exportVia(jsonParams: String, container: FrameLayout? = null) {
        // 解析 JSON 参数：{"format":"txt|md|html|png", "name?":"可选标题", "text?":"可选正文"}
        val parsed = runCatching {
            val o = org.json.JSONObject(jsonParams)
            Triple(
                o.optString("format", "txt").lowercase(),
                o.optString("name", ""),
                o
            )
        }.getOrNull()
        val format = parsed?.first ?: "txt"
        val name = parsed?.second?.takeIf { it.isNotBlank() }
        // 【图片样式由插件决定，宿主只做范围钳制】
        // 之前这套参数是 private const，插件传什么都改不了：想出一张窄边长图、
        // 或者深色底白字，只能改宿主源码重编译。但「排成什么样」本来就是内容
        // 呈现的一部分，与具体插件强相关，不该写死在宿主里。
        // 宿主保留的是安全边界：尺寸上限、字号下限、白名单取值。
        val pngStyle = PngStyle.fromJson(
            parsed?.third,
            // 插件目录：背景图只能从这里读（白名单见 PngStyle.fromJson 的 imageFile）
            java.io.File(context.filesDir, "plugins/$pluginId")
        )
        // 【正文可由插件指定】插件可能对原文做过处理再导出：
        // 文本转图片的「首行颜色指令」（`red 你好 blue` → 红底蓝字，正文「你好」）
        // 就是这一类——指令词不该出现在图里。
        // 但只在插件**显式**给了非空 text 时才采用：text 留空仍走「输入框优先、
        // 剪贴板兜底」的旧路径，否则插件少传一个字段就会导出空文件。
        // 【用 isNotEmpty 而不是 isNotBlank】空白也是内容：用户可能就要一张
        // 带缩进、甚至全是空格的图。isNotBlank 会把 "   " 判成「没内容」，
        // 转而回退读输入框/剪贴板，正文就被换掉了。
        val pluginText = parsed?.third?.optString("text", "")?.takeIf { it.isNotEmpty() }
        // 输入框优先；空则读系统剪贴板最新文本（复制内容常为待导出源）
        // 【isNotEmpty 而不是 isNotBlank】输入框里可能就是一串空格（用户在用空白排版），
        // 那不是「没内容」——用 isNotBlank 会把它判成空，转去读剪贴板，正文被换掉。
        val source = pluginText
            ?: FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
                ?.takeIf { it.isNotEmpty() }
            ?: runCatching {
                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
            }.getOrNull()
            ?: run {
                Toast.makeText(context, R.string.plugin_text_to_file_empty, Toast.LENGTH_SHORT).show()
                return
            }
        // 扩展名 + MIME + 文件名兜底前缀
        val isImage = format == "png"
        val (ext, mime, defPrefix) = when (format) {
            "md" -> Triple("md", "text/markdown", "笔记")
            "html" -> Triple("html", "text/html", "页面")
            "png" -> Triple("png", "image/png", "文字")
            else -> Triple("txt", "text/plain", "文本")
        }
        val dir = java.io.File(context.filesDir, "documents").apply { mkdirs() }
        // 【文件名从正文里长出来，而不是叫「文本_1732...」】
        // 导出的文件会出现在分享面板、文件管理器、聊天记录里，那时正文已经看不见了，
        // 只剩文件名能说明这是什么。所以默认取正文首句（≤16 字，遇到 20 字内的标点/空格
        // 断点则收在断点处），插件显式给了 name 才用 name。
        val base = (name?.let { sanitizeFileName(it).take(40) } ?: deriveFileName(source))
            .ifBlank { defPrefix }
        // 【不再拼毫秒时间戳】名字本身就是用户要的东西（正文首句），后面挂 13 位数字
        // 会让它在分享面板、文件列表里被截断成一串无意义的数字。
        // 重名才加序号：同一天导两次「今天天气」，得到「今天天气.png」「今天天气_2.png」。
        val file = uniqueFile(dir, base, ext)
        // 【图片先出预览，再决定发不发】
        //
        // 以前点「发成图片」是「一步到位」：生成 → 直插输入框。问题是用户在这之前
        // 完全看不到会得到什么——字号合不合适、换行断在哪里、配色在深色聊天背景里
        // 看不看得清，全凭设置页那几个下拉框猜。图片一旦插进输入框就得先删再重来，
        // 而重来要先回去改设置、再点一次。参数越多，这个来回越烦。
        //
        // 所以这里把位图先画进面板：用户看到的就是最终会发出去的那张图，
        // 点「发出」才落盘并直插，点「取消」就什么都没有发生。
        // 预览同时显示实际像素尺寸——自适应宽度后这个值每次都可能不同，
        // 用户需要知道「我这次得到的是一张 420×180 的小卡片还是整宽长图」。
        if (isImage && container != null) {
            val bmp = runCatching { renderTextToPng(source, pngStyle) }.getOrNull()
            if (bmp == null) {
                Toast.makeText(context, R.string.plugin_text_to_file_failed, Toast.LENGTH_SHORT).show()
                return
            }
            showPngPreview(container, bmp) {
                writePngAndCommit(bmp, file, mime)
            }
            return
        }
        val written = if (isImage) {
            val bmp = runCatching { renderTextToPng(source, pngStyle) }.getOrNull()
            if (bmp == null) false else {
                runCatching {
                    java.io.FileOutputStream(file).use { out ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                }.also { bmp.recycle() }.isSuccess
            }
        } else {
            // 内容按格式包装（html 套最小文档骨架，md/txt 原文）
            val content = when (format) {
                "html" -> "<!DOCTYPE html>\n<html>\n<head><meta charset=\"utf-8\"></head>\n<body>\n${source}\n</body>\n</html>\n"
                else -> source
            }
            runCatching { file.writeText(content, Charsets.UTF_8) }.isSuccess
        }
        if (!written) {
            runCatching { file.delete() }
            Toast.makeText(context, R.string.plugin_text_to_file_failed, Toast.LENGTH_SHORT).show()
            return
        }
        // 【图片优先直插，失败才弹分享】
        // 用户点「存成图片」的意图是「把这段文字作为图片发出去」——聊天窗口、朋友圈、
        // 笔记的编辑框里都能直接接收图片。以前这里不管目标是谁都弹系统分享面板，
        // 于是最常见的场景（在聊天输入框里点一下）反而要多走一步：分享面板 → 选中
        // 「图片」→ 再回到原应用。而宿主早就有 commitImage()，剪贴板图片和贴纸包
        // 一直在用它，图片插进当前输入框就是一次点按的事。
        //
        // 文本格式（txt/md/html）不能直插——输入框收不了文件，那个分享面板是必要的。
        if (isImage) {
            val ok = FcitxInputMethodService.instance?.commitImage(file.absolutePath, mime) == true
            if (ok) return
            // 直插失败（目标输入框没声明图片 MIME、或 commitContent 被拒）就落回分享面板。
            // 文件这时不能删——下面还要用它弹分享；分享失败时那个分支才删。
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

    /** 把 dp 换成像素。本类没有 splitties 的 dp 扩展，统一走这里，避免各处重复写 density 计算。 */
    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()

    /**
     * 把生成的图片画进面板供用户确认。
     *
     * 布局从下往上：取消/发出按钮固定底部，图片在上方居中并等比缩放。
     * 缩放用 fitCenter 而不是铺满——预览的意义是「看排版对不对」，
     * 拉伸变形会让人误判行距和字距。
     *
     * 图片本体用 ImageView 直接显示 Bitmap，不落盘：用户点取消时磁盘上
     * 什么都没发生。这也是预览相对「先存再删」的好处。
     *
     * @param onConfirm 点「发出」时回调；回调里负责落盘与直插
     */
    private fun showPngPreview(container: FrameLayout, bmp: Bitmap, onConfirm: () -> Unit) {
        container.removeAllViews()
        val root = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(theme.keyboardColor)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        // 图片区：占满剩余高度
        val img = android.widget.ImageView(context).apply {
            setImageBitmap(bmp)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
        }
        root.addView(img, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        // 尺寸说明：自适应宽度后每次都可能不同，用户需要知道实际得到多大一张
        val info = android.widget.TextView(context).apply {
            text = "${bmp.width} × ${bmp.height} px"
            textSize = 12f
            gravity = android.view.Gravity.CENTER
            setTextColor(theme.keyTextColor)
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(info)
        // 按钮行
        val bar = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        val cancel = android.widget.TextView(context).apply {
            text = "取消"
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setTextColor(theme.keyTextColor)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener {
                // 退出预览、回到插件首屏。不落盘，所以不需要清理任何文件。
                container.removeAllViews()
                loadPanelAsync(container)
            }
        }
        val confirm = android.widget.TextView(context).apply {
            text = "发出"
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setTextColor(theme.genericActiveForegroundColor)
            setBackgroundColor(theme.genericActiveBackgroundColor)
            setPadding(dp(24), dp(10), dp(24), dp(10))
            setOnClickListener {
                // 防连点：一次点按可能触发多次回调（宿主按钮无 disabled 样式）
                isEnabled = false
                onConfirm()
            }
        }
        bar.addView(cancel, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(confirm, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bar)
        container.addView(root)
    }

    /** 预览确认后：位图落盘，然后走与原来一致的「直插优先、失败分享」链路。 */
    private fun writePngAndCommit(bmp: Bitmap, file: java.io.File, mime: String) {
        val ok = runCatching {
            java.io.FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }.isSuccess
        bmp.recycle()
        if (!ok) {
            runCatching { file.delete() }
            Toast.makeText(context, R.string.plugin_text_to_file_failed, Toast.LENGTH_SHORT).show()
            return
        }
        if (FcitxInputMethodService.instance?.commitImage(file.absolutePath, mime) == true) return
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
     * 从正文里取出一个「能当名字」的短标题。
     *
     * 【为什么不能是固定前缀 + 时间戳】导出后的文件离开输入法就只剩文件名：
     * 分享面板里、文件管理器里、聊天记录里都是如此。那时正文已经看不见了，
     * 唯一能说明「这是什么」的就是名字本身。所以默认把正文首句摘出来。
     *
     * 规则（按顺序）：
     *  1. 取首个非空行，剥掉行首/行尾的 Markdown·HTML 结构标记
     *     （`# `、`- `、`&gt; `、`1. `、`&lt;p&gt;`、`&lt;/p&gt;`）；
     *  2. 在 6..20 字之间找第一个句读（。！？!?；;，,、），找到就收在那里——
     *     那是一句话的自然结尾，比硬切断在半个词上更像标题；
     *  3. 找不到就硬切前 16 字，再往回退到最近的空格（≥6 字处），
     *     避免把英文单词从中间劈开；
     *  4. 清洗文件名非法字符；整串不含任何文字/数字（如「。。。」）时返回空，
     *     由调用方落到「文本 / 笔记 / 页面」这类兜底前缀上。
     *
     * 16 与 20 的来源：16 是多数文件列表一行能完整显示的中文字数；
     * 20 是「带标点的完整短语」的上限，超过就不像标题而像一段话了。
     *
     * 【与插件 previewName 必须逐字同口径】面板上显示的「文件名：xxx」如果和这里算出的
     * 不一样，用户看到的就是假预览。改这里必须同步改 text-to-file/plugin/plugin.js。
     */
    private fun deriveFileName(source: String): String {
        val head = source
            .replace("\r\n", "\n")
            .lines()
            .asSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return ""
        val stripped = head
            .replace(Regex("^(#{1,6}\\s+|>\\s*|[-*+]\\s+|\\d+[.)]\\s+|`{3,}\\S*\\s*)"), "")
            .replace(Regex("^<[^>]{1,16}>"), "")
            .replace(Regex("<[^>]{1,16}>$"), "")
            .trim()
        if (stripped.isEmpty()) return ""
        // 在 6..20 字之间找第一个句读
        val punct = "。！？!?；;，,、"
        var breakAt = -1
        val limit = minOf(20, stripped.length - 1)
        var j = 6
        while (j <= limit) {
            if (punct.indexOf(stripped[j]) >= 0) {
                breakAt = j
                break
            }
            j++
        }
        val name = if (breakAt >= 6) {
            stripped.substring(0, breakAt)
        } else if (stripped.length <= 16) {
            // 整句不到 16 字：本来就没被切断，直接用全句。
            // 【不能在这里也退回空格】「Python 是最好的语言吗」只有 14 字，
            // 退回空格会得到「Python」——一个词，比标题短得没道理。
            stripped
        } else {
            val head16 = stripped.take(16)
            // 退回最近的空格：英文句子没有句读，硬切会切在单词中间
            val sp = head16.lastIndexOf(' ')
            if (sp >= 6) head16.substring(0, sp) else head16
        }
        val cleaned = sanitizeFileName(name)
        // 整句都是标点（「。。。。。」）：不是名字，交给调用方用兜底前缀
        return if (NAME_WORD_RE.containsMatchIn(cleaned)) cleaned else ""
    }

    /** 文件名非法字符清洗：与旧实现一致，路径分隔符/Windows 保留字符一律换成下划线。 */
    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_")
            .trim()
            .trimEnd('.', '_', ' ')
            .take(60)

    /**
     * 在 [dir] 里取一个不重名的文件：`base.ext`、`base_2.ext`、`base_3.ext`…
     *
     * 【为什么不用时间戳】这里导出的名字是「正文首句」，本身就是给用户认的。
     * 后面缀 13 位毫秒，在分享面板和文件列表里会被截断成 `今天天气_1733…`，
     * 名字等于白取。重名才编号，正常情况文件名就是正文那一句。
     *
     * 上限 999 次：撞到三位数还在撞，说明是批量导出同一句话，
     * 此时退化成时间戳——宁可名字难看，也不能无限循环或覆盖别人的文件。
     */
    private fun uniqueFile(dir: java.io.File, base: String, ext: String): java.io.File {
        val first = java.io.File(dir, "$base.$ext")
        if (!first.exists()) return first
        for (n in 2..999) {
            val f = java.io.File(dir, "${base}_$n.$ext")
            if (!f.exists()) return f
        }
        return java.io.File(dir, "${base}_${System.currentTimeMillis()}.$ext")
    }

    /**
     * 【文字转图片】可配置的排版参数。
     *
     * 【为什么这些曾经是 private const】最初只有 text-to-file 一个调用方，样式写死最省事。
     * 但这套参数决定的是「图长什么样」——窄边长图还是方形卡片、深底还是白底、
     * 字大还是字小——那是内容呈现的一部分，与具体插件强相关。写死在宿主里，
     * 任何插件想换个排面都得改 Kotlin 重编译，这显然不对。
     *
     * 【宿主保留什么】范围钳制：宽度 320..2160、字号 12..120、行距 1.0..3.0、
     * 留白 0..400、最大高度不超过宽度 ×12、颜色只认 #RRGGBB。插件能在合理
     * 范围内自由排版，但出不了会让下游应用加载失败的极端值（超大位图、全透明底）。
     * 任何一项解析失败或越界，就退回该字段的默认值——一张图不该因为一个参数坏了就出不来。
     */
    /**
     * 逐段样式（pngSpans）：text-to-file 的颜色指令 + 行内 Markdown。
     *
     * color/grad 为 null = 该段用全局字色/字渐变。
     *
     * 【bold/italic/strike/code 为什么不改度量】粗体、斜体在 Android 上是
     * 「合成字形」（Typeface fake bold / skew），不改字符前进宽度；删除线是
     * 纯装饰；行内代码只加底色、**故意不换等宽字体**——等宽字体的字符宽度
     * 与正文字体不同，一旦换了，renderSpansToPng 里「先用纯文本量宽」那一步
     * 量出来的就不是真实宽度，autoFit 会把图收窄到装不下。
     * 这也是为什么标题、列表缩进这些「改度量」的语法没做：那需要连量宽一起改。
     */
    private data class PngSpan(
        val text: String,
        val color: Int?,
        val grad: Pair<Int, Int>?,
        /** 粗体（合成加粗，不改前进宽度） */
        val bold: Boolean = false,
        /** 斜体（合成倾斜，不改前进宽度） */
        val italic: Boolean = false,
        /** 删除线（纯装饰） */
        val strike: Boolean = false,
        /** 行内代码（深色底块，不改字体） */
        val code: Boolean = false,
    )

    private data class PngStyle(
        val width: Int = PNG_WIDTH,
        val padding: Int = PNG_PADDING,
        val textSize: Float = PNG_TEXT_SIZE,
        val lineSpacing: Float = PNG_LINE_SPACING,
        val minHeight: Int = 0,
        val maxHeight: Int = PNG_MAX_HEIGHT,
        val minReadableSize: Float = PNG_MIN_READABLE_SIZE,
        val bgColor: Int = android.graphics.Color.WHITE,
        val textColor: Int = android.graphics.Color.rgb(32, 32, 36),
        val alignCenter: Boolean = false,
        /** 宽度跟着内容收缩（短句出小卡片，长文才占满 width）。 */
        val autoFit: Boolean = true,
        /** autoFit 时允许收到的最窄宽度：比这更窄会挤成竖条，不如多留白。 */
        val minWidth: Int = 240,
        /**
         * 背景渐变：`起色/止色`（如 `#FFFFFF/#F111FF`）。null = 不用渐变，走 [bgColor]。
         *
         * 【为什么是字符串而不是两个 Int】「没设渐变」和「设了渐变但从头到尾一个色」
         * 是两件事，前者走 drawColor、后者走 LinearGradient，用可空对更直白。
         */
        val bgGradient: Pair<Int, Int>? = null,
        /** 文字渐变：同上，与 [bgGradient] 互不影响（可以只给文字渐变、背景纯色）。 */
        val textGradient: Pair<Int, Int>? = null,
        /**
         * 渐变角度（度）。0 = 从左到右，90 = 从上到下（默认），180 = 从右到左，270 = 从下到上。
         *
         * 【为什么默认 90】文字图多是纵向长条，竖向过渡看着稳；横向渐变在窄卡片上
         * 几乎看不出变化。但用户想斜着走 45° 也该给——所以做成可设，不是写死。
         * 背景与文字共用同一个角度：一张图上两个不同方向的渐变会打架。
         */
        val gradientAngle: Float = 90f,
        /**
         * 背景图文件。null = 没有背景图。
         *
         * 【不裁切】铺图走「等比缩到刚好放下」（contain），不是「填满画布再切掉多余」
         * （cover）。用户挑的是完整的照片/海报，被切掉边角等于换了张图。
         * 代价是比例不合时四周留底色——那也比丢内容好。
         */
        val bgImageFile: java.io.File? = null,
        /** 逐行颜色段。非空时按段绘制（每段一色），忽略 textGradient 的全局字渐变。 */
        val spans: List<PngSpan> = emptyList(),
    ) {
        companion object {
            /**
             * 从 EXPORT 通道的 JSON 里读样式。
             *
             * 键名与插件侧一致：pngWidth / pngPadding / pngTextSize / pngLineSpacing /
             * pngMinHeight / pngMaxHeight / pngMinReadableSize / pngBg / pngColor / pngAlign /
             * pngBgGradient / pngTextGradient / pngBgImage。
             * 全部可选——只传想改的那几项，其余走默认。
             *
             * `pngBg` / `pngColor` 用 `#RRGGBB`（也接受 `#AARRGGBB`）。解析失败就保留默认：
             * 一个写错的色值不该让整张图失败。
             *
             * @param pluginDir 本插件目录（`files/plugins/<id>/`）。给了才允许读背景图——
             *   插件只能引用自己目录里的素材，拿不到别的插件的图、也读不到应用私有区的
             *   其它文件。
             */
            fun fromJson(o: org.json.JSONObject?, pluginDir: java.io.File? = null): PngStyle {
                if (o == null) return PngStyle()
                val d = PngStyle()
                fun color(key: String, fallback: Int): Int {
                    val raw = o.optString(key, "").trim()
                    if (raw.isEmpty()) return fallback
                    return runCatching { android.graphics.Color.parseColor(raw) }.getOrDefault(fallback)
                }
                /**
                 * 解析 `起色/止色`。任一端口解不出来就整条作废（返回 null）——
                 * 半条渐变没有意义，宁可退回纯色，也不要画出「白到白」这种看不出差别的图。
                 */
                fun gradient(key: String): Pair<Int, Int>? {
                    val raw = o.optString(key, "").trim()
                    if (raw.isEmpty()) return null
                    val parts = raw.split("/")
                    if (parts.size != 2) return null
                    val a = runCatching { android.graphics.Color.parseColor(parts[0].trim()) }.getOrNull()
                        ?: return null
                    val b = runCatching { android.graphics.Color.parseColor(parts[1].trim()) }.getOrNull()
                        ?: return null
                    return a to b
                }
                /**
                 * 背景图：只接受插件自己目录下的文件名。
                 *
                 * 【为什么只收文件名、不收路径】插件传的是设置项里存的那串名字
                 * （`bgImage.png`）。若放任传绝对路径，任何插件都能让宿主把
                 * `filesDir` 下的任意文件当图读一遍——一个没必要的能力。
                 * 这里做 basename 收敛 + 目录内 canRead 校验，越界的一律当没设。
                 */
                fun imageFile(key: String): java.io.File? {
                    if (pluginDir == null) return null
                    val raw = o.optString(key, "").trim()
                    if (raw.isEmpty()) return null
                    val name = raw.substringAfterLast('/').substringAfterLast('\\')
                    if (name.isEmpty() || name == "." || name == "..") return null
                    val f = java.io.File(pluginDir, name)
                    return f.takeIf { it.isFile && it.canRead() }
                }
                val width = o.optInt("pngWidth", d.width).coerceIn(320, 2160)
                return PngStyle(
                    width = width,
                    padding = o.optInt("pngPadding", d.padding).coerceIn(0, width / 4),
                    textSize = o.optDouble("pngTextSize", d.textSize.toDouble())
                        .toFloat().coerceIn(12f, 120f),
                    lineSpacing = o.optDouble("pngLineSpacing", d.lineSpacing.toDouble())
                        .toFloat().coerceIn(1.0f, 3.0f),
                    // 【默认 0：高度由内容决定】早先这里默认 480，一行字也被撑到 480 高，
                    // 图上就是「几个字 + 一大片空白」。文字转图片的产物是内容卡片，
                    // 高度该跟着字数走；需要固定卡片比例的插件可以显式传 pngMinHeight。
                    minHeight = o.optInt("pngMinHeight", 0).coerceIn(0, width * 12),
                    // 最大高度上限 宽×12：再高下游预览基本都会失败
                    maxHeight = o.optInt("pngMaxHeight", width * 6).coerceIn(width, width * 12),
                    minReadableSize = o.optDouble("pngMinReadableSize", d.minReadableSize.toDouble())
                        .toFloat().coerceIn(8f, 40f),
                    bgColor = color("pngBg", d.bgColor),
                    textColor = color("pngColor", d.textColor),
                    alignCenter = o.optString("pngAlign", "") == "center",
                    // 默认自适应：短句出小卡片，长文才用满宽度。
                    // 传 pngAutoFit = "off"/"false"/"0" 可关掉（要固定尺寸时用）。
                    autoFit = when (o.optString("pngAutoFit", "on").lowercase()) {
                        "off", "false", "0", "no" -> false
                        else -> true
                    },
                    minWidth = o.optInt("pngMinWidth", 240).coerceIn(120, width),
                    bgGradient = gradient("pngBgGradient"),
                    textGradient = gradient("pngTextGradient"),
                    // 角度不做 0..360 归一：负数与 450° 在三角函数里本来就等价，
                    // 归一化只是多一次运算。只挡掉 NaN/Infinity 这种会把 shader 搞崩的值。
                    gradientAngle = o.optDouble("pngGradientAngle", 90.0)
                        .toFloat().takeIf { it.isFinite() } ?: 90f,
                    bgImageFile = imageFile("pngBgImage"),
                    // 逐行颜色段：[{t,c,g}]，c/g 是 #RRGGBB 或 "a/b" 渐变；缺省段用全局色。
                    // 全程 runCatching：一段坏了只丢那一段的颜色，图照出。
                    spans = runCatching {
                        val arr = o.optJSONArray("pngSpans") ?: return@runCatching emptyList()
                        (0 until arr.length()).mapNotNull { i ->
                            val s = arr.optJSONObject(i) ?: return@mapNotNull null
                            val t = s.optString("t", "")
                            if (t.isEmpty()) return@mapNotNull null
                            val cRaw = s.optString("c", "").trim()
                            val gRaw = s.optString("g", "").trim()
                            val c = cRaw.takeIf { it.isNotEmpty() }?.let {
                                runCatching { android.graphics.Color.parseColor(it) }.getOrNull()
                            }
                            val g = gRaw.takeIf { it.isNotEmpty() }?.let { raw ->
                                raw.split("/").takeIf { it.size == 2 }?.let { p ->
                                    val a = runCatching { android.graphics.Color.parseColor(p[0].trim()) }.getOrNull()
                                    val b = runCatching { android.graphics.Color.parseColor(p[1].trim()) }.getOrNull()
                                    if (a != null && b != null) a to b else null
                                }
                            }
                            // 行内样式：只认 true，别的值（"1"、"yes"、缺失）一律当否。
                            // 【为什么不用 optBoolean】它接受 "true"/"false" 字符串，
                            // 也接受 1/0 数字，但插件传的是 JSON true；两者等价，
                            // 只是显式写出来比一个 optBoolean 更容易看出「缺省是 false」。
                            PngSpan(
                                t, c, g,
                                bold = s.optBoolean("b", false),
                                italic = s.optBoolean("i", false),
                                strike = s.optBoolean("s", false),
                                code = s.optBoolean("code", false),
                            )
                        }
                    }.getOrDefault(emptyList()),
                )
            }
        }
    }

    /**
     * 把一段文字排成一张 PNG 位图（用于「文字转图片」）。
     *
     * 【为什么用 StaticLayout 而不是自己断行】中文没有词间空格，一段话里又混着
     * 英文单词和表情符号，自己按字数切行会把单词和 emoji 从中间劈开。StaticLayout
     * 用的是系统排版器：换行、行距、避头尾（标点不出现在行首）都与用户在别处读到的一致。
     *
     * 尺寸（均可由 [style] 覆盖，默认值见对应常量）：
     *  - 宽固定，左右各留 padding，高度按排版结果算，
     *    所以一句话就是一张小卡片，长文才变高；
     *  - 超出 maxHeight 时先按比例缩字号重排（文字转图片的语义是「整段都在图上」，
     *    裁掉一半等于丢内容）；缩到 minReadableSize 仍装不下，才截行加省略号并提示，
     *    此时才允许丢尾部——宁可告诉用户，也不静默吞掉。
     */
    private fun renderTextToPng(source: String, style: PngStyle = PngStyle()): Bitmap? {
        // 逐行颜色段（pngSpans）：插件已把行级颜色指令解析成段，每段自带字色/字渐变。
        // 走专用绘制（每段独立排版+上色），text 参数此时只作占位，不再参与全局排版。
        if (style.spans.isNotEmpty()) return renderSpansToPng(style)
        // 【不要 trim】用户可能就是要一张纯空白/缩进的图（五个空格也该出五个空格的图）。
        // trim 会把「只有空格」变成空串，随后被判成「没内容」直接失败，
        // 表现就是「五个空格和没有一样」。
        val text = source
        if (text.isEmpty()) return null
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            color = style.textColor
            textSize = style.textSize
            typeface = Typeface.DEFAULT
        }
        // 【宽度自适应：先按最宽排，再收到最长那一行的实际宽度】
        // 之前宽度恒为 style.width，一段「晚安」也出 1080px 宽的图，两边全是留白，
        // 聊天窗里显示成一条细长横条，字小得看不清。文字图是内容卡片，宽度该跟最长行走。
        //
        // 做法：先用最大可用宽度排版 → 量出最长行宽度 → 用它 + 留白重排一次。
        //   ① 只量不重排会切错行：宽 1080 排出来的换行位置，收到 400 宽后完全不同；
        //   ② 收窄后再排一次，行数可能变多（长文本来就会），所以重排后高度要重算；
        //   ③ 居中模式下 maxLineWidth 才是内容真实宽度，靠 width 判断会永远等于满宽。
        // 【背景图：画布由这张图决定】设了背景图就不再「宽度跟文字走」——
        // 图是用户挑的那一张，文字要落在它上面。缩小时只等比缩，绝不裁切：
        // 宽度超限就按比例缩小，高度交给图自己；文字放不下时是「加高画布」，
        // 不是「切掉图」也不是「切掉字」。
        val bgBitmap = style.bgImageFile?.let { decodeScaledBitmap(it, style.width) }
        val canvasWidth = bgBitmap?.width ?: style.width
        val maxTextWidth = (canvasWidth - style.padding * 2).coerceAtLeast(1)
        val firstLayout = buildTextLayout(text, paint, maxTextWidth, style.lineSpacing, style.alignCenter)
        val measured = (0 until firstLayout.lineCount)
            .maxOfOrNull { firstLayout.getLineWidth(it) }?.toInt() ?: 0
        // 【收窄也要留呼吸感】三处余量缺一不可：
        //   ① +style.padding*2 是左右留白本身，收到贴边就成了「字顶在画布边缘」；
        //   ② +FIT_SLACK 补 2px——getLineWidth 是浮点测量、真实绘制有亚像素差，
        //      正好卡在边界时右端一个反锯齿像素会被裁掉；
        //   ③ 下限 max(minWidth, 留白占比)——窄到一定程度就不该再收，
        //      否则一行长句会把图挤成竖条，比两边留白更难看。
        val fitFloor = maxOf(style.minWidth, (canvasWidth * FIT_MIN_RATIO).toInt())
        // 有背景图就不收窄：画布尺寸已被图定死，收窄会露出两条图外的底色，
        // 看起来像「图没铺满」，比多留白更难看。
        val fittedWidth = if (bgBitmap != null || !style.autoFit) canvasWidth else {
            (measured + style.padding * 2 + FIT_SLACK).coerceIn(
                minOf(fitFloor, canvasWidth),
                canvasWidth
            )
        }
        val textWidth = (fittedWidth - style.padding * 2).coerceAtLeast(1)
        // 尺寸变了就要重排——收窄后换行位置完全不同，直接复用会切错行
        var layout = if (textWidth == maxTextWidth) firstLayout
        else buildTextLayout(text, paint, textWidth, style.lineSpacing, style.alignCenter)
        // 高度上限：没背景图时 maxHeight 是硬顶；有背景图时至少要装得下整张图，
        // 否则「不裁切」就成了空话。
        val heightCap = maxOf(style.maxHeight, bgBitmap?.height ?: 0)
        // 缩字号重排：每轮按「还差多少高度」等比缩，最多几轮就该收敛
        var guard = 0
        while (
            layout.height + style.padding * 2 > heightCap &&
            paint.textSize > style.minReadableSize &&
            guard < 8
        ) {
            val inner = (heightCap - style.padding * 2).toFloat()
            val next = (paint.textSize * inner / layout.height * 0.98f)
                .coerceAtLeast(style.minReadableSize)
            if (next >= paint.textSize) break
            paint.textSize = next
            layout = buildTextLayout(text, paint, textWidth, style.lineSpacing, style.alignCenter)
            guard++
        }
        // 缩到可读下限还装不下：只保留装得下的行，尾部补省略号并明确告诉用户
        var truncated = false
        if (layout.height + style.padding * 2 > heightCap) {
            val maxTextH = heightCap - style.padding * 2
            val lastLine = layout.getLineForVertical(maxTextH)
            val cut = layout.getLineEnd(lastLine).coerceIn(0, text.length)
            if (cut in 1 until text.length) {
                // 只补省略号，【绝不 trimEnd】——那会把用户写在这一行末尾的空格也吃掉，
                // 明明只是超出高度需要截断，却顺手改了他的正文排版。
                val clipped = text.substring(0, cut) + "…"
                layout = buildTextLayout(clipped, paint, textWidth, style.lineSpacing, style.alignCenter)
                truncated = true
            }
        }
        // 【文字渐变】线性渐变必须挂在 paint 的 shader 上。放在排版之后设、再重排一次，
        // 是因为 shader 的坐标要用最终文字块高度——先设后排版，行数还不知道。
        style.textGradient?.let { g ->
            paint.shader = gradientShader(g, textWidth.toFloat(), layout.height.toFloat(), style.gradientAngle)
            layout = buildTextLayout(text, paint, textWidth, style.lineSpacing, style.alignCenter)
        }
        // 【不清洗任何正文】用户写什么就排什么：前导空格是缩进、连续空格是留白、
        // 空行是间距。StaticLayout 本身会把末尾的 \n 计入行数（"A\n" 就是两行），
        // 所以高度直接用 layout.height，不再额外加减。
        val textHeight = (layout.height + style.padding * 2)
            .coerceIn(style.minHeight, heightCap)
        // 画布高度取「文字需要的」与「图本身高的」二者较大者：多了就加高，
        // 少了就让图自己撑住——两个方向都不裁。
        val height = maxOf(textHeight, bgBitmap?.height ?: 0)
        val bmp = drawLayoutToBitmap(layout, fittedWidth, height, style.padding, style, bgBitmap)
        if (truncated) {
            Toast.makeText(context, R.string.plugin_text_to_file_truncated, Toast.LENGTH_LONG).show()
        }
        return bmp
    }
    /**
     * 逐段上色绘制（pngSpans）：纯色段用 ForegroundColorSpan，渐变段用自定义 CharacterStyle
     * 挂 LinearGradient shader。
     *
     * 【关键：段是「文中连续切块」】各段文本首尾相接拼成一个整体，用一次 StaticLayout 排版，
     * 再按段覆盖颜色——换行、对齐、避头尾与普通文本完全一致。
     * （早先把每段当独立块分别排版再竖着堆，颜色是对的，但每段自己换行，整图成了字幕条。）
     */
    private fun renderSpansToPng(style: PngStyle): Bitmap? {
        val segs = style.spans.filter { it.text.isNotEmpty() }
        if (segs.isEmpty()) return null
        val sb = StringBuilder()
        val ranges = ArrayList<Pair<IntRange, PngSpan>>()
        for (s in segs) {
            val st = sb.length
            sb.append(s.text)
            ranges.add((st until sb.length) to s)
        }
        val plain = sb.toString()
        if (plain.isEmpty()) return null
        val base = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            color = style.textColor
            textSize = style.textSize
            typeface = Typeface.DEFAULT
        }
        // ① 先用无 Span 的纯文本量宽（Span 只改颜色，不影响行宽/行高）
        val maxW = (style.width - style.padding * 2).coerceAtLeast(1)
        val probe = buildTextLayout(plain, base, maxW, style.lineSpacing, style.alignCenter)
        val measured = (0 until probe.lineCount).maxOfOrNull { probe.getLineWidth(it) }?.toInt() ?: 0
        val fitFloor = maxOf(style.minWidth, (style.width * FIT_MIN_RATIO).toInt())
        val fittedWidth = if (!style.autoFit) style.width else {
            (measured + style.padding * 2 + FIT_SLACK).coerceIn(minOf(fitFloor, style.width), style.width)
        }
        val textWidth = (fittedWidth - style.padding * 2).coerceAtLeast(1)
        // ② 缩字号兜高度上限（同全局路径语义）
        val heightCap = maxOf(style.maxHeight, 1)
        var guard = 0
        var probeFit = if (textWidth == maxW) probe
        else buildTextLayout(plain, base, textWidth, style.lineSpacing, style.alignCenter)
        while (probeFit.height + style.padding * 2 > heightCap &&
            base.textSize > style.minReadableSize && guard < 8
        ) {
            val inner = (heightCap - style.padding * 2).toFloat()
            val next = (base.textSize * inner / probeFit.height * 0.98f).coerceAtLeast(style.minReadableSize)
            if (next >= base.textSize) break
            base.textSize = next
            probeFit = buildTextLayout(plain, base, textWidth, style.lineSpacing, style.alignCenter)
            guard++
        }
        // ③ 现在布局尺寸已定，按最终坐标造 span，重排一次（Span 不改度量，行数/高度稳定）
        val ss = android.text.SpannableString(plain)
        for ((rng, span) in ranges) {
            if (rng.isEmpty()) continue
            val g = span.grad
            val c = span.color
            if (g != null) {
                // 渐变轴：该段自己的纵向包围盒，段内一条连续过渡
                val top = probeFit.getLineTop(probeFit.getLineForOffset(rng.first)).toFloat()
                val bottom = probeFit.getLineBottom(probeFit.getLineForOffset(rng.last)).toFloat()
                val shader = runCatching {
                    gradientShader(g, textWidth.toFloat(), (bottom - top).coerceAtLeast(1f), style.gradientAngle)
                }.getOrNull()
                if (shader != null) {
                    ss.setSpan(ShaderSpan(shader), rng.first, rng.last + 1,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    continue
                }
            }
            val col = c ?: g?.first
            if (col != null) {
                ss.setSpan(android.text.style.ForegroundColorSpan(col), rng.first, rng.last + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            // —— 行内 Markdown：全部是「不改度量」的样式 ——
            // 粗体与斜体可以同时挂，StyleSpan 会叠加成合成粗斜体。
            if (span.bold || span.italic) {
                val style = when {
                    span.bold && span.italic -> Typeface.BOLD_ITALIC
                    span.bold -> Typeface.BOLD
                    else -> Typeface.ITALIC
                }
                ss.setSpan(android.text.style.StyleSpan(style), rng.first, rng.last + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (span.strike) {
                ss.setSpan(android.text.style.StrikethroughSpan(), rng.first, rng.last + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (span.code) {
                // 行内代码：深色底块 + 四周一点内边距。
                // 【为什么不换等宽字体】见 PngSpan 的注释：等宽会改字符前进宽度，
                // 让前面「先用纯文本量宽」那一步失真，autoFit 收窄后右端会被裁掉。
                // 单独一种底色已经足够让读者看出「这是代码」，不需要字体参与。
                ss.setSpan(
                    android.text.style.BackgroundColorSpan(codeBackgroundColor(style)),
                    rng.first, rng.last + 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        val layout = buildTextLayout(ss, base, textWidth, style.lineSpacing, style.alignCenter)
        val height = (layout.height + style.padding * 2).coerceIn(style.minHeight, heightCap)
        val bmp = Bitmap.createBitmap(fittedWidth, height, Bitmap.Config.ARGB_8888) ?: return null
        val canvas = Canvas(bmp)
        val g = style.bgGradient
        if (g != null) {
            canvas.drawRect(0f, 0f, fittedWidth.toFloat(), height.toFloat(), android.graphics.Paint().apply {
                shader = gradientShader(g, fittedWidth.toFloat(), height.toFloat(), style.gradientAngle)
            })
        } else {
            canvas.drawColor(style.bgColor)
        }
        style.bgImageFile?.let { f ->
            decodeScaledBitmap(f, fittedWidth)?.let { img ->
                val scale = minOf(fittedWidth.toFloat() / img.width, height.toFloat() / img.height)
                val dw = (img.width * scale).toInt().coerceAtLeast(1)
                val dh = (img.height * scale).toInt().coerceAtLeast(1)
                val left = (fittedWidth - dw) / 2f
                val top = (height - dh) / 2f
                canvas.drawBitmap(img, null, android.graphics.RectF(left, top, left + dw, top + dh),
                    android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            }
        }
        canvas.translate(style.padding.toFloat(), style.padding.toFloat())
        layout.draw(canvas)
        return bmp
    }

    /** 给一段文字挂渐变 shader 的字符样式（ForegroundColorSpan 只能纯色，渐变只能走 shader）。 */
    private class ShaderSpan(private val shader: android.graphics.Shader) :
        android.text.style.CharacterStyle() {
        override fun updateDrawState(tp: TextPaint) {
            tp.shader = shader
        }
    }

    /**
     * 行内代码的底色：取文字色的 12% 盖在背景色上。
     *
     * 【为什么不用固定灰】白底深字配固定灰没问题，但深底白字时固定灰就成了
     * 「深底上的一块灰」，比背景还亮，看起来像挖了个洞。用文字色做淡底则是
     * 反过来的：白字→淡白块（在深底上略亮，正是想要的），黑字→浅灰块（在白底上
     * 略暗）。一个算法两种主题都对，也不用插件多传一个参数。
     */
    private fun codeBackgroundColor(style: PngStyle): Int {
        val fg = style.textColor
        val bg = style.bgColor
        val ratio = 0.12f
        fun mix(a: Int, b: Int, t: Float): Int {
            val ch = { sh: Int ->
                val va = (a shr sh) and 0xFF
                val vb = (b shr sh) and 0xFF
                ((va + (vb - va) * t).toInt()).coerceIn(0, 255)
            }
            return android.graphics.Color.argb(255, ch(16), ch(8), ch(0))
        }
        return mix(bg, fg, ratio)
    }

    private fun buildTextLayout(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        lineSpacing: Float = PNG_LINE_SPACING,
        alignCenter: Boolean = false,
    ): StaticLayout {
        val align =
            if (alignCenter) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(align)
                .setLineSpacing(0f, lineSpacing)
                .setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
        } else {
            @Suppress("DEPRECATION")
            StaticLayout(
                text, paint, width, align, lineSpacing, 0f, false
            )
        }
    }

    /**
     * 把排好的布局画进位图。
     *
     * 三层叠加顺序：底色/渐变 → 背景图 → 文字。文字永远在最上面，
     * 因为它的用途就是「在图上写字」。
     *
     * @param style 样式（提供纯底色与渐变、渐变角度）
     * @param img   背景图（已按目标宽度等比缩好）；null = 没设
     */
    private fun drawLayoutToBitmap(
        layout: StaticLayout,
        width: Int,
        height: Int,
        pad: Int,
        style: PngStyle,
        img: Bitmap? = null,
    ): Bitmap? {
        if (width <= 0 || height <= 0) return null
        return runCatching {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            // ①底色：有渐变就画渐变，否则纯色。
            // 渐变方向竖向（上→下）：文字图多是长条纵向阅读，竖向过渡看着稳；
            // 横向渐变在窄卡片上几乎看不出变化。
            val g = style.bgGradient
            if (g != null) {
                canvas.drawRect(
                    0f, 0f, width.toFloat(), height.toFloat(),
                    android.graphics.Paint().apply {
                        shader = gradientShader(g, width.toFloat(), height.toFloat(), style.gradientAngle)
                    }
                )
            } else {
                canvas.drawColor(style.bgColor)
            }
            // ②背景图：等比放大/缩小到刚好装进画布（contain），居中，不裁切。
            // 【为什么不铺满】铺满要按「取大的那个比例」缩放，超出部分必须切掉，
            // 也就是裁切。用户挑的照片被切边，等于我们替他决定了哪部分不要。
            // contain 的代价是比例不合时四周露底色——那也比丢内容好。
            if (img != null) {
                val scale = minOf(width.toFloat() / img.width, height.toFloat() / img.height)
                val dw = (img.width * scale).toInt().coerceAtLeast(1)
                val dh = (img.height * scale).toInt().coerceAtLeast(1)
                val left = (width - dw) / 2f
                val top = (height - dh) / 2f
                canvas.drawBitmap(
                    img, null,
                    android.graphics.RectF(left, top, left + dw, top + dh),
                    android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
                )
            }
            // ③文字
            canvas.translate(pad.toFloat(), pad.toFloat())
            layout.draw(canvas)
            bmp
        }.getOrNull()
    }

    /**
     * 按角度造一条线性渐变。
     *
     * 【角度定义】与 CSS `linear-gradient(Ndeg)` 一致：0° = 从左到右，90° = 从上到下，
     * 顺时针增。用户脑子里想「斜着来一下」时试出来的角度，和这个定义一致，
     * 不用记我们自定义的约定。
     *
     * 【为什么用包围盒对角线而不是像素坐标】渐变落在 [w,h] 的矩形上时，
     * 沿任意角度的起止点必须从矩形中心向外抵到边界，否则 45° 会只覆盖半个画布、
     * 另一半是纯色（我用 cos/sin 直接乘 w/h 时就踩过这个坑）。
     * 正确做法：单位方向向量 × 矩形在该方向上的半投影长度。
     */
    private fun gradientShader(
        colors: Pair<Int, Int>,
        w: Float,
        h: Float,
        angleDeg: Float,
    ): android.graphics.Shader {
        val rad = Math.toRadians(angleDeg.toDouble())
        val dx = Math.cos(rad).toFloat()
        val dy = Math.sin(rad).toFloat()
        val cx = w / 2f
        val cy = h / 2f
        // 矩形沿 (dx,dy) 方向的半长：两项各取绝对值相加，正是投影长度
        val half = (Math.abs(dx) * w + Math.abs(dy) * h) / 2f
        return android.graphics.LinearGradient(
            cx - dx * half, cy - dy * half,
            cx + dx * half, cy + dy * half,
            colors.first, colors.second,
            android.graphics.Shader.TileMode.CLAMP
        )
    }

    /**
     * 解码一张图，等比缩到宽度不超过 [maxWidth]。
     *
     * 【为什么先量再解】手机相册里的图动辄 4000×3000，直接
     * `BitmapFactory.decodeFile` 会一次性吃掉几十 MB 内存——背景图只是底图，
     * 没必要按原尺寸进内存。先只读 bounds 算出采样率，再按采样率解一次。
     *
     * 【只缩不放】图比目标width小的时候保持原样放大到 width 会让它糊成一片，
     * 所以 inSampleSize 最小为 1，小图就按小尺寸用，不足处露底色。
     *
     * 解码失败（文件损坏、格式不支持）返回 null，调用方按「没有背景图」处理：
     * 一张坏图不该让整张卡片出不来。
     */
    private fun decodeScaledBitmap(file: java.io.File, maxWidth: Int): Bitmap? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
    }.getOrNull()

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

    /**
     * 【素材导入】选一张图 → 落进插件目录 → 把文件名写回本插件的一批设置项。
     *
     * 面板自己不能弹选择器（IME 没有 ActivityResult），所以和 [launchImageImport]
     * 一样借道 MainActivity。区别在于回程要带回「写到哪些设置键」：
     * 走 Intent extra [EXTRA_ASSET_KEYS]，MainActivity 收图后调
     * [PluginHost.importAsset] 落盘 + 写设置，面板重开即读到新值。
     *
     * 参数（JSON）：
     *   key   主设置键（决定默认文件名）；必须在本插件 manifest 声明过
     *   also  附加键数组（可选）：同一文件名要一并写进去的其它键。
     *         插件有「存档位」机制时，导入图需同时写进直连键与当前槽位键。
     *
     * 白名单在这里先校验一次：非法 key 直接吞掉，不去打扰用户。
     * MainActivity 侧还会再校验一次（它拿到的是跨进程边界的字符串）。
     */
    /**
     * 音效播放通道：插件目录内的音频文件由宿主代播（见 [SOUND_PREFIX]）。
     *
     * 【为什么需要】插件沙箱没有任何音频 API，也没有取二进制字节的通道，
     * 音乐键盘「按下就出声」只能把音频打进包、由宿主播。
     *
     * 【实现选择】每次点按新建 MediaPlayer、播完释放：
     * 音乐键盘是单音弹奏，多按同时响不是必需；复用单实例会在快速连点时
     * 互相打断产生爆音。MediaPlayer 能直吃 mp3，且 playbackParams 可变速变调。
     *
     * 【安全边界】文件名不许带路径分隔符；必须真实存在于插件目录内。
     */
    private fun playPluginAudio(params: String) {
        val o = runCatching { org.json.JSONObject(params) }.getOrNull() ?: return
        val name = o.optString("name", "")
        if (name.isEmpty()) return
        // 路径穿越防护：与 IMAGE / FILE 通道同一套规则
        if (name.contains('/') || name.contains('\\') || name.contains("..")) return
        val f = java.io.File(java.io.File(context.filesDir, "plugins/$pluginId"), name)
        if (!f.isFile) {
            Toast.makeText(context, R.string.plugin_file_missing, Toast.LENGTH_SHORT).show()
            return
        }
        val volume = o.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f)
        val rate = o.optDouble("rate", 1.0).toFloat().coerceIn(0.5f, 2.0f)
        val loop = o.optBoolean("loop", false)
        runCatching {
            val player = android.media.MediaPlayer()
            player.setDataSource(f.absolutePath)
            player.setVolume(volume, volume)
            // 变速不变调需要 PlaybackParams；音乐键盘恰恰要「变调」，
            // 所以用 setPlaybackParams 的默认行为（速率直接改变音高），
            // 采样率不同的音色也能统一音高。
            runCatching {
                player.playbackParams = android.media.PlaybackParams()
                    .setSpeed(rate).setPitch(1f)
            }
            player.isLooping = loop
            player.setOnCompletionListener { mp ->
                runCatching { mp.release() }
            }
            player.setOnErrorListener { mp, _, _ ->
                runCatching { mp.release() }
                true
            }
            player.prepare()
            player.start()
        }.onFailure {
            Toast.makeText(context, R.string.plugin_file_missing, Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchAssetImport(params: String) {
        val o = runCatching { org.json.JSONObject(params) }.getOrNull() ?: return
        val key = o.optString("key", "")
        if (key.isEmpty()) return
        val allowed = PluginHost.settingKeysOf(pluginId)
        val keys = buildList {
            add(key)
            o.optJSONArray("also")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotEmpty() && it != key }?.let { add(it) }
                }
            }
        }
        // 只接受本插件 manifest 声明过的设置键——否则任何插件都能改别人的设置项
        if (keys.any { it !in allowed }) return
        val intent = android.content.Intent(
            context, org.fcitx.fcitx5.android.ui.main.MainActivity::class.java
        ).apply {
            action = INTENT_PICK_ASSET
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EXTRA_ASSET_KEYS, keys.toTypedArray())
            putExtra(EXTRA_ASSET_PLUGIN, pluginId)
            o.optString("name", "").takeIf { it.isNotEmpty() }
                ?.let { putExtra(EXTRA_ASSET_NAME, it) }
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT).show()
        }
    }
companion object {
        /** 等待视图的标记：用于「已挂过就别再挂」，多轮请求会多次触发 onNetStart。 */
        private const val WAITING_TAG = "plugin_panel_waiting"

        /**
         * 超过这个秒数就在等待动画里追加一行「仍在进行」。
         *
         * 【为什么是 30】一次真实请求（模型生成、大图包下载）常见的区间是十几到二十几秒。
         * 30 秒之前用户不会怀疑卡死；过了 30 秒开始需要一句安抚，否则就去关面板了，
         * 而关掉只会让这段等待从头再来。
         */
        private const val LONG_WAIT_SECONDS = 30

        /** 【文字转图片】输出图片宽度（px）。1080 是社交平台竖图的常见宽度，缩放不失真。 */
        private const val PNG_WIDTH = 1080
        /** 【文字转图片】内容四周留白（px）。与整图宽度同比例，缩略图上也看得出是留白而非裁切。 */
        private const val PNG_PADDING = 64
        /** 【文字转图片】正文字号（px）。1080 宽下约等于手机上 15sp 的观感。 */
        private const val PNG_TEXT_SIZE = 42f
        /** 【文字转图片】行距倍数。1.5 倍是长文在移动端较舒适的值。 */
        private const val PNG_LINE_SPACING = 1.5f
        /**
         * 【文字转图片】图片高度下限（px）。
         *
         * 一行字也做成 480 高，否则分享出去是一根细条，在聊天窗口里被缩放成看不清的横线。
         */
        private const val PNG_MIN_HEIGHT = 480
        /**
         * 【文字转图片】图片高度上限（px）。
         *
         * 超过这个高度的 PNG 在部分应用（尤其聊天软件预览）会加载失败或直接压成一条。
         * 1080×6480 约等于 6 个屏，正常长度的分享文案够用。
         */
        private const val PNG_MAX_HEIGHT = PNG_WIDTH * 6
        /**
         * 【文字转图片】缩字号重排的下限（px）。
         *
         * 再小在 1080 宽的图上就认不清了——到这一步宁可截断并告诉用户，
         * 也不生成一张「内容全在但没人能读」的图。
         */
        private const val PNG_MIN_READABLE_SIZE = 18f

        /** 自适应宽度时额外补的余量（px）：抵掉测量与绘制的亚像素差，避免右端字被裁。 */
        private const val FIT_SLACK = 2

        /** 自适应宽度时，最多收到原宽的这个比例为止（再窄就挤成竖条，不如留白）。 */
        private const val FIT_MIN_RATIO = 0.34f

        /**
         * 【文件名】「是不是一个能当名字的串」的判据：至少含一个字母、数字或汉字。
         *
         * 与插件 previewName 的 NAME_WORD_RE 同口径。用显式范围而不是 `\p{L}`，
         * 因为 QuickJS 与 JVM 对 Unicode 属性转义的支持并不一致，列范围两边都能跑。
         */
        private val NAME_WORD_RE =
            Regex("[0-9A-Za-z\\u00C0-\\u024F\\u0400-\\u04FF\\u3040-\\u30FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uAC00-\\uD7AF\\uF900-\\uFAFF]")

        /** 图片导入指令：面板 → MainActivity「帮我收一张图」的暗号。
         *  值等于 <applicationId>.PICK_IMAGE；MainActivity 按 action 匹配。 */
        const val INTENT_PICK_IMAGE = "com.meng.ime.PICK_IMAGE"
        /** 素材导入指令：面板 → MainActivity「帮我收一张素材图并设成某些设置项」。 */
        const val INTENT_PICK_ASSET = "com.meng.ime.PICK_ASSET"
        /** 素材导入回程：要写回的插件设置键（String[]，白名单由 PluginHost 校验） */
        const val EXTRA_ASSET_KEYS = "com.meng.ime.extra.ASSET_KEYS"
        /** 素材导入回程：归属插件 id（决定文件落哪个目录） */
        const val EXTRA_ASSET_PLUGIN = "com.meng.ime.extra.ASSET_PLUGIN"
        /** 素材导入回程：希望的落盘文件名（可选） */
        const val EXTRA_ASSET_NAME = "com.meng.ime.extra.ASSET_NAME"
        /** 点按 commit 前缀：以它开头 = 完整替换输入框全文（词典词条点按用） */
        const val REPLACE_PREFIX = "\uE000REPLACE\uE000"
        /**
         * 点按 commit 前缀：原样替换输入框全文——**先按字节取内容，不做占位符求值**。
         *
         * 【为什么在 REPLACE 之外还要一条】REPLACE 通道拿到的是求值后的文本。
         * 对词典、装饰、定式话术这类「模板」内容是对的，模板里写 {editor} 就该换成输入框内容。
         * 但翻译译文是**别人（模型）写好的正文**：一段 JSON 里完全可能带着
         * `{"count": 3}` 或 `见 {editor} 字段` 这样的字面文本，求值后就上了另一段文字，
         * 而且不报错——用户只会以为模型翻错了，去换引擎重试。
         * 所以「机器生成的外部内容回填输入框」走这条：字节即所见。
         */
        const val REPLACE_RAW_PREFIX = "\uE012REPLACERAW\uE012"
        /**
         * 点按 commit 前缀：以它开头 = **原样**上屏（跳过占位符求值）。
         *
         * 【为什么必须单独一条】默认点按会先过 [PluginPanelEvaluator]，
         * 把 {editor}/{count}/{time}/{rand}/{caret} 当模板换成实时值。
         * 这对「模板类」插件是对的，但扫码结果是**别人写好的数据**：
         * 一张码里完全可能就写着 `{"count": 3}` 或 `填入 {editor}` 这样的字面文本，
         * 求值后上屏的就不是码里那句话了——而且不报错，用户只会以为码扫错了。
         *
         * 所以「外部数据回填输入框」一律走这条通道：字节即所见。
         */
        const val RAW_PREFIX = "\uE00CRAW\uE00C"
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

        /**
         * 点按 commit 前缀：以它开头 = Rime Lua 数据搬运通道（JSON，见 applyLuaDict）。
         *
         * 【为什么需要】面板插件跑在 QuickJS 沙箱里，没有文件系统 API，
         * 读不到 Rime 用户目录 lua/data/ 下的 txt（万象 tips、codex 符号都在那）。
         * 宿主侧本来就有完整词典引擎（dict_*.txt → SQLite → 四级查询 → ctx.results），
         * 所以这里只做「读一次 lua → 改写格式 → 落成 dict_*.txt」的搬运，
         * 转换完即交棒给现成引擎，插件之后只走 searchDict，不再自己解析、不占 JS 内存。
         *
         * 白名单：只开放 lua/ 子树，其余 Rime 目录（词库、用户词典、会话状态）不开放。
         */
        const val LUADICT_PREFIX = "\uE009LUADICT\uE009"

        /**
         * 点按 commit 前缀：以它开头 = 激活 fcitx 状态条 action（JSON {"id":N}）。
         *
         * 万象 schema 的 switches（表情/简繁/注释三态/字符集/提示/简码）由
         * rimeengine.cpp 的 updateActionsForSchema 注册成 fcitx Action，
         * 经 ctx.actions 把 {id,name,shortText,isChecked,menu} 交给插件；
         * 插件点一下就把 id 交回来，宿主调 activateAction(id) 让 fcitx 自己翻转。
         * 插件不内置任何开关名/档位数据，万象改 switches 后自动跟随。
         */
        const val ACT_PREFIX = "\uE00AACT\uE00A"

        /**
         * 点按 commit 前缀：以它开头 = 码制通道（JSON，见 applyCode）。
         *
         * 两种操作：
         *   {"op":"encode","text":"...","format":"qrcode","size":512,"ec":"M"}
         *     → 生成码图落进插件目录，回喂 ctx.action.code = {ok,file,format,bytes}
         *       插件拿到 file 就能用 {image:"hello.png"} 格子画出来。
         *   {"op":"decode","source":"clipboard"|"file","file":"x.png"}
         *     → 识别剪贴板最新图 / 插件目录里的图，回喂 ctx.action.code = {ok,items:[{text,format}]}
         *
         * 【为什么由宿主做】插件沙箱没有位图、没有 base64、没有文件系统；
         * 生成与识别都要真实像素运算。插件只负责界面与点按。
         */
        const val CODE_PREFIX = "\uE00BCODE\uE00B"

        /**
         * 点按 commit 前缀：以它开头 = 素材导入通道（JSON，见 [launchAssetImport]）。
         *
         * 【与 IMPORT_PREFIX 的分工】IMPORT 是「给我一张要**识别**的图」——图进剪贴板库，
         * 供识图面板读 `ctx.clipboardImages`；ASSET 是「给我一张要**当素材用**的图」——
         * 图直接落进插件目录、并把文件名写回指定设置项（logo / bgImage），即选即生效。
         *
         * 两者不能合并：识图要的是「最新那张」，素材要的是「一个稳定文件名」。
         * 素材若也进剪贴板库，插件下次开面板还得自己找文件名，而沙箱没有文件系统 API。
         *
         * 参数（JSON）：
         *   key   要写回的设置键（必须是本插件 manifest 声明过的，白名单校验）
         *   name  落盘文件名（可选；空则按 key + 时间戳自动生成）
         */
        const val ASSET_PREFIX = "\uE00DASSET\uE00D"

        /**
         * 点按 commit 前缀：以它开头 = 音效播放通道（JSON，见 [playPluginAudio]）。
         *
         * 【为什么必须有这条通道】插件沙箱只能产出文本/图片/文件，**没有音频播放能力**，
         * 也没有取回二进制字节的途径（net 通道只回文本）。音乐键盘这类插件要「按下就
         * 出声」，只能把音频文件打进包，由宿主代播。
         *
         * 参数（JSON）：
         *   name   插件目录内的音频文件名（mp3/wav/ogg/m4a，安装时已过白名单）
         *   volume 可选，0.0–1.0，缺省 1.0
         *   rate   可选，0.5–2.0 播放速率，缺省 1.0（音高随之变化，用于变调）
         *   loop   可选，true 时循环（长按持续音/背景音），缺省 false
         *
         * 【安全边界】文件名不允许带路径分隔符（防穿越），且必须真实存在于插件目录内。
         * 宿主不解释「这是乐器还是音效」——插件想发什么音频就发什么。
         */
        const val SOUND_PREFIX = "\uE00ESOUND\uE00E"
        /**
         * 点按 commit 前缀：以它开头 = 外链打开通道（v1.5）。
         * commit 内容 = OPEN_URL_PREFIX + 完整 URL（http/https）。
         *
         * 【为什么有这条通道】插件响应里可能出现视频、网页等面板装不下的内容——
         * 面板内嵌播放器既重又越权（浏览器/播放器就是干这个的），转交系统打开。
         * ACTION_VIEW 会按 URL 类型分派：视频链接给播放器/浏览器，网页给浏览器。
         *
         * 【安全边界】只放行 http/https；setPackage 不指定，由系统chooser分派。
         */
        const val OPEN_URL_PREFIX = "\uE00FOPENURL\uE00F"
        /** 点按 commit 前缀：以它开头 = 插件表单窗口通道（JSON {"kind":...}）。
         *  宿主拉起顶部小窗 TodoFormActivity，用户填完提交后经静态字段回传。 */
        const val FORM_PREFIX = "\uE011TODOFORM\uE011"
    }
}