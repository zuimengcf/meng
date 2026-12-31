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
import org.fcitx.fcitx5.android.plugin.CommandRouter
import org.fcitx.fcitx5.android.plugin.MediaProgress
import org.fcitx.fcitx5.android.plugin.NetForwarder
import org.fcitx.fcitx5.android.plugin.NetProxySettings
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
    /**
     * 由宿主命令入口（[CommandRouter]）带进来的参数；普通打开面板时为 null。
     *
     * 【为什么不在窗口里自己再读一次输入框】能进来这个构造，说明「看」和「用」之间
     * 隔了一次点按：用户敲 `.calc 1+1` 时输入框是这句话，点「更多」的瞬间宿主已经
     * 把它解析成 `cmd=calc, arg="1+1"`。若面板再从输入框读一次，读到的是**同一句话**，
     * 于是路由白做——命令名又混回参数里，插件还得自己再剥一遍。
     * 所以解析结果必须随窗口一起进来，而不是在窗口里重新发明。
     *
     * 首屏（[loadPanelAsync]）与每次点按重渲染（[handleAction]）都要带上它，
     * 否则插件点一下就把参数丢了——「1+1=2」点完变成空面板，是最难解释的 bug。
     */
    private val command: CommandRouter.Parsed? = null,
    /**
     * 首屏就绪时直接给插件的 ctxJson（只用于「一打开就跑某个动作」的场景，
     * 例如图片剪贴板把识图交给 AI 助手：{"action":{"feature":"vision","img":"x.jpg"}}）。
     *
     * 与 [command] 一样，属于「这一次点按」的参数，必须由发起方钉住；
     * 面板内再点按走 [handleAction]，由插件自己决定透传什么。
     */
    private val initialCtx: String? = null,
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
    /** 最近一次点按的 action JSON：WebView 登录/验证回喂时沿用，回到原面板重试 */
    private var lastActionJson: String = ""
    /**
     * 画布卡片位图缓存：url → Bitmap。
     *
     * 【为什么要有】预览页里改一个设置项（多图铺排、头像形状…）就要重合成一次
     * 卡片指令表；图还是那几张，没缓存就得每点一次重下 4 张原图（每张几百 KB）。
     * 上限 24 张，超了按插入序丢最早的一张（LinkedHashMap + removeEldestEntry）。
     */
    private var canvasImgCache: MutableMap<String, Bitmap> = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean = size > 24
        }
    )
    /** 预览页设置抽屉是否处于展开状态（重合成后要保持展开，不然每点一下抽屉又收回去） */
    private var previewDrawerOpen = false
    /** 这一次 drawCanvasVia 是「重合成」（不是新卡片）→ 不要重置抽屉状态 */
    private var drawerKeepNext = false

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
    /**
     * 插件面板没有标题，但必须有返回键。
     *
     * 面板整块区域由插件自绘，顶栏那行是唯一露出来的宿主控件；
     * 返回键没了就退不回键盘，只能靠系统手势把输入法整个收起再唤起。
     */
    override val showBackButton = true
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
            // 【不要在容器上再画一遍主题背景图】
            // InputView 的 customBackground（ImageView，CENTER_CROP）已经把主题背景
            // 从顶栏一路铺到面板底部，是整个输入法唯一的那一份背景。
            // 这里若再设 background = theme.backgroundDrawable()，就是同一张图被
            // 画第二次，且 Drawable 背景按容器矩形拉伸、与那层 CENTER_CROP 的裁切
            // 不一致——用户看到的就是「顶栏一个背景、插件区又冒出一个背景」。
            //
            // 所以容器只负责「压暗」这一层：压暗开关关（默认）→ 完全透明，让
            // InputView 那层背景原样透出来，与顶栏天然连续；开关开 → 半透明压暗，
            // 盖在同一个背景之上，仍然是一张图。
            setBackgroundColor(panelTranslucent())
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

    /**
     * 把命令解析结果写进 ctxJson 的公共片段。
     *
     * 【为什么放在窗口侧、而不是 ScriptPlugin 里自动读输入框】见 [command] 的注释：
     * 路由结果是一次性的、属于「这一次点按」，宿主必须在打开窗口时把它钉住；
     * ScriptPlugin 每次渲染都重新读输入框，读到的是实时内容，跟路由时那一刻可能已经不同
     * （用户点完面板又改了输入框）。钉住的语义必须由发起方负责。
     *
     * 【为什么字段名是 arg/argv/cmd 而不是照搬 query】query 是「输入框全文」的既有语义，
     * 已有几十个插件在读它，含义不能改。新字段是「**剥掉前缀与命令名之后**的干净参数」，
     * 与 query 并存、互不覆盖：插件想自己看原文读 query，想直接用参数读 arg。
     */
    private fun commandCtx(o: org.json.JSONObject): org.json.JSONObject {
        val c = command ?: return o
        // 已有同名键则不动：ACTION 通道（点按重渲染）由插件自己决定透传什么，
        // 宿主不该在那条路径上把它覆盖成首屏的旧参数。
        if (!o.has("cmd")) o.put("cmd", c.cmd)
        if (!o.has("arg")) o.put("arg", c.rest)
        if (!o.has("argv")) o.put("argv", org.json.JSONArray(c.argv))
        // 插件要在提示里复述命令（如「未知参数，用法：.calc 表达式」）时可以带上原始前缀，
        // 这样用户敲的是 `／calc` 就回显 `／calc`，不会显示成他没敲过的 `.`。
        if (!o.has("cmdPrefix")) o.put("cmdPrefix", c.prefix.toString())
        return o
    }

    private fun loadPanelAsync(container: FrameLayout, onModel: () -> Unit = {}) {
        // 词典类面板：用当前输入框全文作为查询词（主线程只读一次输入框，很快）
        val query = FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
        // 命令入口进来的面板：query 换成「干净参数」，让读 query 的老插件也拿到正确值。
        //
        // 【为什么连 query 一起换掉】新插件该读 ctx.arg，但免不了有插件历史上就是
        // 拿 query 当参数的（`calc` 这类单参数命令尤其如此）。若 query 仍是
        // `.calc 1+1`，它就得多写一遍剥前缀的逻辑——正是这套机制要消灭的东西。
        // 所以：命令入口进来时 query = 参数，与 arg 一致；非命令入口时 query 保持原文。
        val effQuery = command?.rest ?: query
        scope.launch {
            // 后台线程：宿主侧词典搜索 + 脚本 renderPanel（53MB dict 流式扫描，不碰主线程）
            val model = withContext(Dispatchers.Default) {
                // 命令入口才带 ctxJson；普通打开时传 null 保持原样。
                //
                // 【为什么普通打开不硬塞一个 "{}"】ScriptPlugin 内部对 ctxJson 的处理是
                // 「以它为底、缺什么补什么」，所以 "{}" 与 null 对它等价；但原生插件
                // （NativePanelHook）拿到的是原始字符串，null 与 "{}" 在那边可能是两种语义。
                // 命令入口是本次新增的能力，只在新路径上附加，不去动老路径的入参形态。
                val ctxJson = when {
                    command != null -> commandCtx(org.json.JSONObject()).toString()
                    !initialCtx.isNullOrEmpty() -> initialCtx
                    else -> null
                }
                PluginHost.panelModelOf(pluginId, effQuery, ctxJson, onNetStart = { hint ->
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
            // 【完善化】等待态铺满容器 + 统一压暗：与正文一致，不露出容器亮背景
            setBackgroundColor(0)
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
        container.addView(
            waiting,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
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
     * 清空输入框（CLEAR 通道）。
     *
     * 【为什么不用 commitEditorReplacement("")】那条路是「全选 + commitText(空串)」，
     * 而多数 App 收到空串 commit 会当作空操作（InputConnection.commitText 返回 false
     * 或干脆什么都不做）。宿主拿到 false 就降级成 CommitAction("")，同样无效——
     * 用户点「清空」看到的是毫无反应。所以这里直接调服务端的三段式兜底实现。
     *
     * 失败时留一句提示，不要静默：清空是用户主动要求的动作，没清掉必须让他知道，
     * 否则他会以为已经清了，接着往下粘贴，旧内容就带进新消息里了。
     */
    private fun clearEditorForPlugin() {
        val ok = FcitxInputMethodService.instance?.clearEditorTextForPlugin() == true
        if (!ok) {
            android.widget.Toast.makeText(
                context, "当前输入框不支持清空", Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * 把一段原文写进系统剪贴板（[CLIPBOARD_PREFIX] 通道）。
     *
     * ===== 为什么用系统 ClipboardManager 而不是插件自己的剪贴板库 =====
     * 输入法里另有一份「剪贴板历史」（[org.fcitx.fcitx5.android.input.clipboard] 那套库），
     * 它会把每次变化都收进库并在候选栏里列出。写它等于凭空往用户的历史里
     * 塞一条他没复制过的东西——翻历史时满屏都是插件塞的诊断报告。
     * 所以这里只走系统剪贴板：用户复制、去别的 App 粘贴，历史库那边
     * 由它自己的监听逻辑决定收不收，宿主不越权替它记账。
     *
     * ===== 为什么要 Toast =====
     * 这条通道**不上屏**，用户点完屏幕上看不到任何变化。没有反馈的话
     * 他会以为没生效，然后反复点——而每点一次都要把几十 KB 重新搬一遍。
     * 一句「已复制」是这条通道唯一的可见证据，不能省。
     *
     * ===== 为什么失败静默 =====
     * 某些系统/某些前台状态下剪贴板访问会被拒（后台限制、企业策略）。
     * 这不该让面板崩掉，也不值得弹错误——用户再点一次通常就好了。
     */
    private fun copyTextToClipboard(text: String) {
        if (text.isEmpty()) return
        val ok = runCatching {
            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("plugin panel", text))
            cm != null
        }.getOrDefault(false)
        // 文案里带上长度：用户能据此判断「是不是复制到了完整的那份」。
        // 报告被截断时这一条最有用。
        val msg = if (ok) "已复制（${text.length} 字）" else "复制失败：系统拒绝了剪贴板访问"
        android.widget.Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    /**
     * ACTION 重渲染通道：点按带 ACTION_PREFIX 前缀的格子，把 JSON 参数回喂插件
     * 重新渲染（panelModel(ctxJson=…) 显式传入，绕过自动注入）。
     * AI 类插件用它实现「点按功能 → 发 net 请求（搜索→AI）→ 渲染结果」：
     * 参数完全由插件脚本生成，宿主只透传不解析业务字段。
     */
    private fun handleAction(container: FrameLayout, jsonParams: String, sessionCookie: String? = null) {
        lastActionJson = jsonParams
        container.removeAllViews()
        // 点按后先不挂占位：多数动作是本地重渲染（切页、翻分组），几十毫秒就出新内容。
        // 真正要等网络的时候，插件会在发出请求的那一刻回调 onNetStart，
        // 由 [showWaitingIn] 挂带秒表的等待动画——不猜、不等错。
        val query = FcitxInputMethodService.instance?.readCurrentEditorTextForPlugin()
        // 命令入口的面板：点按重渲染也必须带着同一套参数（见 [command] 的注释）。
        val effQuery = command?.rest ?: query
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
                // 命令参数一并带上：插件点一次格子就重渲染，若这里不带，
                // 第二次渲染就只剩 action、参数全丢——面板会「点一下就变空」。
                commandCtx(o).toString()
            }
            val model = withContext(Dispatchers.Default) {
                PluginHost.panelModelOf(pluginId, effQuery, ctxJson, onNetStart = { hint ->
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
        // 插件在结果页模型里放一次性指令，宿主在渲染前执行掉、再从模型里剥掉。
        // 目前两条：autoStore（自动留存，如 AI 历史记录）、autoClear（生成后清空输入框）。
        // 都只执行一次、都不回给渲染器——渲染器不认识这些键，留着只是脏数据。
        var effectiveModel = model
        if (model != null && model.isNotBlank()) {
            runCatching {
                val root = org.json.JSONObject(model)
                val auto = root.optJSONObject("autoStore")
                if (auto != null) {
                    root.remove("autoStore")
                    applyStore(auto.toString(), container, reRender = false)
                }
                // 生成后清空：只有插件在**产物已经落地**的那一刻才会带这条，
                // 生成失败自然不带，所以宿主不需要再判断「这次算不算成功」。
                //
                // 【为什么用模型指令而不是做成可点按的格子】清空必须在「生成成功之后」
                // 发生。做成格子就把时机交给了用户——生成完不点，提示词就一直留着；
                // 先点别的再回头点，清掉的就是另一段内容。放在结果页模型里，
                // 时机由插件掌握。
                //
                // 【为什么宿主不自己判断该不该清】宿主不知道插件这一次做了什么。
                // 文本类插件（词典、复读、高级短语）的产物就是输入框内容本身，
                // 替它猜只会把用户刚打的字删掉。开不开、成不成功，插件比宿主清楚。
                if (root.optBoolean("autoClear", false)) {
                    root.remove("autoClear")
                    if (FcitxInputMethodService.instance?.clearEditorTextForPlugin() == false) {
                        // 清不掉要说一声，不能静默：用户以为清了，接着往下粘贴，
                        // 旧内容就带进新消息里了。
                        android.widget.Toast.makeText(
                            context, "当前输入框不支持清空", Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                effectiveModel = root.toString()
            }
        }
        /* 【重合成卡片】预览页里点了设置项（头像形状/多图铺排/翻译行…）之后，
         * 宿主把插件给的那条 recompose action 再送一遍，插件按新设置重新算好
         * 一份指令表，以模型根上的 canvasSpec 返回。这里直接重画进预览，
         * 不走面板渲染 —— 点一下「多图：完整」，眼前这张卡立刻就是新样子。 */
        if (effectiveModel != null && effectiveModel.isNotBlank()) {
            val cs = runCatching {
                org.json.JSONObject(effectiveModel).optJSONObject("canvasSpec")
            }.getOrNull()
            if (cs != null) {
                // 重合成：保持设置抽屉的展开状态，不然每点一次抽屉就弹回收起。
                // 注意 drawCanvasVia 是异步的（下载+绘制在线程里，showPngPreview 回到
                // 主线程才跑），所以这个标记由 showPngPreview 消费，不在这里清。
                drawerKeepNext = true
                drawCanvasVia(cs.toString(), container)
                return
            }
        }
        renderPanelModel(container, effectiveModel)
    }

    /** 真正做渲染的那一层（模型里的一次性指令已在 [renderModelInto] 剥掉） */
    private fun renderPanelModel(container: FrameLayout, model: String?) {
        scope.launch {
            val rendered: android.view.View = if (model == null || model.isBlank()) {
                // 面板模型缺失：给出可读提示而非静默空面板（脚本 renderPanel 失败/超时/未定义）
                TextView(context).apply {
                    text = "面板渲染失败"
                    setTextColor(theme.keyTextColor)
                    // 【完善化】失败态也铺满容器 + 统一压暗
                    setBackgroundColor(0)
                    gravity = android.view.Gravity.CENTER
                }
            } else {
                // 插件安装目录：贴纸包等图片格子在此目录下找图（渲染器拼接绝对路径）
                val pluginDir = java.io.File(
                    context.filesDir, "plugins/$pluginId"
                ).takeIf { it.isDirectory }?.absolutePath
                val renderer = PluginPanelRenderer(context, theme,
                    pluginId = pluginId,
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
                        // 清空输入框通道：前缀之后不带内容，发来即清。
                        // 判断放在原样替换/RAW 之前——它的首字符是 \uE013，与前缀们
                        // （\uE012 / \uE00C / \uE000）互不为前缀，靠前靠后都不会误判，
                        // 但清空是「动作」而不是「一段要上屏的文本」，理应先拦。
                        // 写剪贴板通道：前缀之后的原文进系统剪贴板，不上屏。
                        //
                        // 判断放在 REPLACE_RAW / RAW 之前：三条前缀首字符分别是
                        // \uE016 / \uE012 / \uE00C，互不为前缀，靠前靠后都不会误判；
                        // 但它与「替换/上屏」是两种不同归宿，先拦下语义最清楚。
                        if (raw.startsWith(CLIPBOARD_PREFIX)) {
                            copyTextToClipboard(raw.removePrefix(CLIPBOARD_PREFIX))
                            return@PluginPanelRenderer
                        }
                        if (raw.startsWith(CLEAR_PREFIX)) {
                            clearEditorForPlugin()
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
                        // 收纳箱：点某一项 → 切到那个插件的面板。
                        //
                        // 【为什么是「切」而不是「叠」】收纳的作用是「一层入口」，
                        // 用户点进去就是要用那个插件；再叠一层窗口，返回时还要退两次。
                        // 这里直接替换当前面板窗口，返回即回到键盘，路径最短。
                        // 带初始动作的插件跳转：前缀 + {"plugin":"ai-assistant","ctx":{...}}
                        // 与 OPEN_PLUGIN 的区别只是多带一份首屏 ctx（一打开就跑某个功能，
                        // 例如图片剪贴板把「识图」交给 AI 助手）。
                        if (raw.startsWith(OPEN_PLUGIN_CTX_PREFIX)) {
                            val o = runCatching {
                                org.json.JSONObject(raw.removePrefix(OPEN_PLUGIN_CTX_PREFIX))
                            }.getOrNull()
                            val target = o?.optString("plugin", "").orEmpty()
                            val ctx = o?.optJSONObject("ctx")?.toString()
                            val canOpen = target.isNotEmpty() && PluginHost.snapshot().any {
                                it.manifest.id == target && it.manifest.action == "panel"
                            }
                            if (canOpen) {
                                windowManager.attachWindow(
                                    PluginPanelWindow(target, initialCtx = ctx)
                                )
                            } else {
                                Toast.makeText(
                                    context, "这个插件没有面板入口", Toast.LENGTH_SHORT
                                ).show()
                            }
                            return@PluginPanelRenderer
                        }
                        if (raw.startsWith(OPEN_PLUGIN_PREFIX)) {
                            val target = raw.removePrefix(OPEN_PLUGIN_PREFIX)
                            // 目标必须是「存在的面板型插件」：收纳箱可能缓存了旧 id，
                            // 或指向一个没有面板的插件（settings/data 型）。
                            val canOpen = target.isNotEmpty() && PluginHost.snapshot().any {
                                it.manifest.id == target && it.manifest.action == "panel"
                            }
                            if (canOpen) {
                                windowManager.attachWindow(
                                    org.fcitx.fcitx5.android.input.picker.PluginPanelWindow(target)
                                )
                            } else {
                                Toast.makeText(
                                    context, "这个插件没有面板入口", Toast.LENGTH_SHORT
                                ).show()
                            }
                            return@PluginPanelRenderer
                        }
                        // 收纳箱：全部取回 → 清空收纳集合后重渲染（盒子会变空态）。
                        //
                        // 清的是 StatusAreaOrder 里那份唯一真相，所以「更多」面板
                        // 下次打开时这些插件就已经回到原位了 —— 两处不会不一致。
                        if (raw.startsWith(UNTUCK_ALL_PREFIX)) {
                            val keys = org.fcitx.fcitx5.android.input.status.StatusAreaOrder
                                .tuckedKeys(context)
                            keys.forEach {
                                org.fcitx.fcitx5.android.input.status.StatusAreaOrder
                                    .setTucked(context, it, false)
                            }
                            Toast.makeText(context, "已全部取回", Toast.LENGTH_SHORT).show()
                            handleAction(container, "{}")
                            return@PluginPanelRenderer
                        }
                        // 通用导出通道：EXPORT 前缀 + JSON 参数（任意插件可用，非 text-to-file 专属）
                        if (raw.startsWith(EXPORT_PREFIX)) {
                            exportVia(raw.removePrefix(EXPORT_PREFIX), container)
                            return@PluginPanelRenderer
                        }
                        // 通用画布通道：前缀 + 绘制指令表（见 PluginCanvasDrawer）。
                        // 版式由插件算好，宿主只把指令翻译成像素。
                        if (raw.startsWith(XCARD_PREFIX)) {
                            drawCanvasVia(raw.removePrefix(XCARD_PREFIX), container)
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
                            // 非 web 命令（如 Pixiv 登录）沿用登录前的动作，回到原面板重试。
                            val redo = if (lastActionJson.isNotEmpty()) lastActionJson
                                else org.json.JSONObject().put("cmd", "web").put("fetch", 1).toString()
                            handleAction(container, redo, cookie.ifEmpty { null })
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
                            val relPath = runCatching {
                                // 新写法 {"path":"assets/x.tgs"}；老写法 {"name":"x.tgs"}
                                // 两个键都认 —— 老插件的包已经发出去了，改不了它。
                                val o = org.json.JSONObject(payload)
                                o.optString("path", "").ifEmpty { o.optString("name", "") }
                            }.getOrDefault("")
                            if (relPath.isEmpty()) return@PluginPanelRenderer
                            // 路径解析统一走 PluginFs：越界/绝对路径在那里抛，
                            // 这里用 resolveOrNull 拿 null 就静默退出（与改造前的
                            // 「检测到 .. / 分隔符就 return」行为一致，用户看不到报错）。
                            //
                            // 【为什么不再自己判 contains("..")】那种判断挡不住
                            // `a/../b` 之外的所有形态（符号链接、编码），而 PluginFs
                            // 用 canonicalPath 比前缀，只有一处判据。少一处手写检查，
                            // 就少一处可能漏掉的洞。
                            val absPath = org.fcitx.fcitx5.android.plugin.PluginFs.resolveInRoots(
                                context, pluginId, relPath
                            ) ?: return@PluginPanelRenderer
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
                                var ext = o.optString("ext", "png").lowercase()
                                    .takeIf { it == "png" || it == "jpg" || it == "jpeg" || it == "webp" } ?: "png"
                                if (data.isEmpty()) return@runCatching null
                                var bytes = android.util.Base64.decode(data, android.util.Base64.DEFAULT)
                                if (bytes.isEmpty() || bytes.size > PluginPanelRenderer.IMAGE_DATA_MAX_BYTES) {
                                    return@runCatching null
                                }
                                // 只收图片字节：文件头不对就拒，别让插件借这个通道写任意文件
                                if (!looksLikeImage(bytes)) return@runCatching null
                                // 【发图一律 png】webp 后缀接收端不认（微信/QQ 会拒），转成真 PNG
                                if (ext == "webp" || sniffImageExt(bytes) == "webp") {
                                    bytes = webpToPng(bytes)
                                    ext = "png"
                                }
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
                        // 带说明分享（v1.8）：下载原图 → 落盘 → 拉起系统分享面板，图与文字一起交出。
                        // 与 IMAGE_URL 的分工是「发出去」vs「插进来」，详见前缀处的注释。
                        if (raw.startsWith(PluginPanelRenderer.IMAGE_SHARE_COMMIT_PREFIX)) {
                            val json = raw.removePrefix(PluginPanelRenderer.IMAGE_SHARE_COMMIT_PREFIX)
                            val o = runCatching { org.json.JSONObject(json) }.getOrNull()
                            val cap = o?.optString("cap", "").orEmpty()
                            val wantName = o?.optString("name", "").orEmpty()
                            /* 【音乐标签】插件可给 meta:{title,artist,album}，下载落盘后
                             * 写进 mp3 的 ID3v2 标签——接收方在聊天里看到的是歌名而不是
                             * 一串乱码。不是 mp3 或写失败都静默跳过，不影响分享本身。 */
                            val metaO = o?.optJSONObject("meta")
                            val musicMeta = if (metaO != null) {
                                org.fcitx.fcitx5.android.plugin.Id3TagWriter.Meta(
                                    title = metaO.optString("title", ""),
                                    artist = metaO.optString("artist", ""),
                                    album = metaO.optString("album", ""),
                                )
                            } else null
                            /* 【单文件与多文件两个入口】
                             * `url` 是单文件（旧契约，音频/视频分享一直用它）；
                             * `urls` 是数组，用于「一次分享一组图」（Pixiv/X 九宫格）。
                             * 合并成一个列表处理：只有 1 个就照旧 ACTION_SEND，
                             * 多个就走 ACTION_SEND_MULTIPLE。
                             *
                             * 【为什么不强制插件改用数组】旧插件只传 url，改了就要同步改
                             * 所有插件。两条都认，谁在用什么就用什么。 */
                            val rawUrls = mutableListOf<String>()
                            val single = o?.optString("url", "").orEmpty()
                            if (single.isNotEmpty()) rawUrls.add(single)
                            val arr = o?.optJSONArray("urls")
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val s = arr.optString(i, "")
                                    if (s.isNotEmpty()) rawUrls.add(s)
                                }
                            }
                            // 只认 http/https：file/content 意味着插件在探测本地文件
                            val urls = rawUrls.filter {
                                it.startsWith("http://") || it.startsWith("https://")
                            }.take(MEDIA_SHARE_MAX_FILES)
                            if (urls.isEmpty()) {
                                android.widget.Toast.makeText(
                                    context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT
                                ).show()
                                return@PluginPanelRenderer
                            }
                            if (!NetForwarder.authorizeHostRequest(context, pluginId)) {
                                runCatching {
                                    NetForwarder.recordHostRequestRejected(
                                        pluginId, urls.first(), "net disabled for plugin"
                                    )
                                }
                                android.widget.Toast.makeText(
                                    context, NetForwarder.hintOf("net_disabled_plugin"),
                                    Toast.LENGTH_SHORT
                                ).show()
                                return@PluginPanelRenderer
                            }
                            val referer = o?.optString("ref", "").orEmpty()
                                .takeIf { it.startsWith("http://") || it.startsWith("https://") }
                                .orEmpty()
                            Thread {
                                /* 【从「图」扩到「媒体」（v1.12），再从「一个」扩到「一组」】
                                 *
                                 * 这条通道的语义是「把远端的东西交给系统分享」，本就
                                 * 不该限定是图还是片、是一个还是一组。下载那段（流式写盘、
                                 * 魔数判格式、命名去重、超限中止）已抽进 downloadShareMedia，
                                 * 这里只负责「把一组地址逐个下下来，然后一次性交出去」。
                                 *
                                 * 【多文件命名】每个文件都带序号前缀（1of9_…），这样落在
                                 * 接收端消息里的顺序与面板里看到的顺序一致，不会因为文件名
                                 * 排序而被搅乱；wantName 里本来就有标题，前缀只补序号。 */
                                val files = ArrayList<java.io.File>(urls.size)
                                val multi = urls.size > 1
                                for (idx in urls.indices) {
                                    val nm = if (multi && wantName.isNotEmpty()) {
                                        "${idx + 1}of${urls.size}_$wantName"
                                    } else {
                                        wantName
                                    }
                                    val f = downloadShareMedia(context, pluginId, urls[idx], referer, nm, musicMeta)
                                    if (f != null) files.add(f)
                                }
                                android.os.Handler(context.mainLooper).post {
                                    if (files.isEmpty()) {
                                        android.widget.Toast.makeText(
                                            context, R.string.plugin_image_unsupported,
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    } else if (files.size == 1) {
                                        shareImageWithCaption(context, files[0], cap)
                                    } else {
                                        shareFilesWithCaption(context, files, cap)
                                    }
                                }
                            }.apply { isDaemon = true }.start()
                            return@PluginPanelRenderer
                        }
                        // 网络图片格子（v1.5）：点按后由宿主下载字节，魔数校验后落盘直插。
                        // 与 IMAGE_DATA 的分工：数据在远端（url）还是已在手（base64）。
                        /* 【v1.14：这条通道也能带说明文字】
                         *
                         * 在推文解析里「点缩略图」想要的其实是「把这张原图连正文一起发出去」，
                         * 但 IMGURL 原来是纯图片直插：图进输入框，正文留在面板上，用户还得
                         * 自己回去复制一遍。之前只在 IMGSHARE（分享通道）上补了文字，漏了这条
                         * 更常用的「直接发送」路径——用户看到的正是「发送没带文字」。
                         *
                         * cap 的处理与分享通道同一口径：能随图交出去的地方都放一份（分享面板的
                         * EXTRA_TEXT / 剪贴板），接收端读哪处就哪处生效。cap 为空时行为与旧版
                         * 完全一致，老插件不受影响。 */
                        if (raw.startsWith(PluginPanelRenderer.IMAGE_URL_COMMIT_PREFIX)) {
                            val json = raw.removePrefix(PluginPanelRenderer.IMAGE_URL_COMMIT_PREFIX)
                            val o = runCatching { org.json.JSONObject(json) }.getOrNull()
                            val url = o?.optString("url", "").orEmpty()
                            val cap = o?.optString("cap", "").orEmpty()
                            /* 【复制放在点按入口，而不是下载回调里】
                             *
                             * 原来这段在 post 回调里写成 `if (okImg) copyCaption(...)`，
                             * 于是只有「图片确实插进输入框」那一次才复制：第二张图点下去时
                             * 输入框里已经有图了，commitImage 的返回值不再是成功，或者
                             * 走的是分享兜底，用户看到的就是「只有第一张复制了」。
                             *
                             * 说明文字与「这张图最终以什么方式交出去」无关——用户点这张图，
                             * 要的就是「这张图配这段文案」。所以在解析出 cap 的那一刻就复制，
                             * 下载失败、直插失败、转分享，文字都已经在剪贴板里了。
                             * 每次点按都会走一遍这里，第几张都一样。 */
                            copyCaptionForShare(context, pluginId, "", cap)
                            if (url.isEmpty()) return@PluginPanelRenderer
                            // 只允许 http/https：file/content 意味着插件在探测本地文件
                            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                                android.widget.Toast.makeText(
                                    context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT
                                ).show()
                                return@PluginPanelRenderer
                            }
                            // 【联网权限】这是「因插件而产生的请求」：图片地址来自插件面板模型。
                            // 与缩略图那条路径（PluginPanelRenderer.loadUrlThumbnail）同一口径——
                            // 未授权就不下载，并落一条拒绝日志。缩略图被拦、点按却能下，
                            // 等于留了一个后门：插件只要把真图放在 commit 里就能绕过开关。
                            if (!NetForwarder.authorizeHostRequest(context, pluginId)) {
                                runCatching {
                                    NetForwarder.recordHostRequestRejected(
                                        pluginId, url, "net disabled for plugin"
                                    )
                                }
                                android.widget.Toast.makeText(
                                    context, NetForwarder.hintOf("net_disabled_plugin"),
                                    Toast.LENGTH_SHORT
                                ).show()
                                return@PluginPanelRenderer
                            }
                            // 【Referer 由插件按需指定】部分图床把 Referer 当必填项：
                            // Pixiv 的 i.pximg.net 不带 Referer 一律 403（带不带都能下的是
                            // pbs.twimg.com 那类公开 CDN）。宿主编不出「该带什么 Referer」，
                            // 只有插件知道这张图来自哪个站，所以由插件的 commit JSON 传 ref。
                            // 只认 http/https：别让它变成给任意地址加任意头的开关。
                            val referer = o?.optString("ref", "").orEmpty()
                                .takeIf { it.startsWith("http://") || it.startsWith("https://") }
                                .orEmpty()
                            Thread {
                                val bytes = runCatching {
                                    val conn = NetProxySettings.open(context, pluginId, url)
                                        as java.net.HttpURLConnection
                                    conn.connectTimeout = 8_000
                                    conn.readTimeout = 15_000
                                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (MengIME plugin)")
                                    if (referer.isNotEmpty()) {
                                        conn.setRequestProperty("Referer", referer)
                                    }
                                    if (conn.responseCode !in 200..299) return@runCatching null
                                    /* 【真实进度的分母来自响应头】
                                     *
                                     * key 就是这次要下的地址：渲染层点图时订阅的就是 cell 里的
                                     * imageUrl，与这里拼出 commit JSON 用的是同一个字符串，
                                     * 两层靠它对上，不需要额外握手。
                                     *
                                     * Content-Length 不存在时是 -1，原样传下去：渲染层据此
                                     * 保持不确定进度（继续转圈），不谎报百分比。 */
                                    val expectLen = conn.contentLength.toLong()
                                    MediaProgress.reset(url)
                                    try {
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
                                                // 每读满一块报一次（16KB），慢网下也不会刷得过密
                                                MediaProgress.publish(url, total.toLong(), expectLen)
                                            }
                                            buf.toByteArray()
                                        }
                                    } finally {
                                        // 成功/超限/断流都走到这，缓存不会漏到下轮
                                        MediaProgress.finish(url)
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
                                // 【发图一律 png】webp 后缀接收端不认，转成真 PNG 再落盘
                                var bytesOut = bytes
                                var extOut = sniffImageExt(bytes)
                                if (extOut == "webp") {
                                    bytesOut = webpToPng(bytes)
                                    extOut = "png"
                                }
                                val name = "gen_" + Integer.toHexString(
                                    java.util.Arrays.hashCode(bytesOut)
                                ) + "_" + bytesOut.size + "." + extOut
                                val f = java.io.File(dir, name)
                                if (!f.isFile || f.length() != bytesOut.size.toLong()) {
                                    f.writeBytes(bytesOut)
                                }
                                android.os.Handler(context.mainLooper).post {
                                    val okImg = FcitxInputMethodService.instance?.commitImage(
                                        f.absolutePath, ""
                                    ) == true
                                    /* 【图片进输入框的同时把正文放进剪贴板】
                                     *
                                     * 「点缩略图」在推文解析里的意思就是「这张图连正文一起发」。
                                     * 图插进输入框了，正文却没进任何地方——用户还得回面板找那一格
                                     * 复制。所以图插成功后顺手把 cap 写进剪贴板：用户按下发送，
                                     * 再粘贴一次就是完整的一条。
                                     *
                                     * 图片本身走的是输入框直插而不是 ACTION_SEND，没有
                                     * EXTRA_TEXT 这个槽位，剪贴板是唯一能捎带文字的地方。
                                     * 直插失败转分享时交给 shareGeneratedImage 负责，它会把 cap 带上。 */
                                    if (!okImg) shareGeneratedImage(context, pluginId, f, cap)
                                }
                            }.apply { isDaemon = true }.start()
                            return@PluginPanelRenderer
                        }
                        // 图片格子：IMAGE 前缀 → 拼插件目录绝对路径 → commitImage 图片直插
                        if (raw.startsWith(PluginPanelRenderer.IMAGE_COMMIT_PREFIX)) {
                            val imageName = raw.removePrefix(PluginPanelRenderer.IMAGE_COMMIT_PREFIX)
                            /* 【本地图格子也支持带说明】
                             *
                             * 老契约里 IMAGE 前缀只有文件名，没有文字槽位。但事件分发是同
                             * 一个落点：插件完全可能把「本地图片 + 正文」一起交出去（例如
                             * 已经下载好的推文图）。支持 `{"name":"x.jpg","cap":"…"}` 这种
                             * JSON 写法，纯文件名时退回原名——老插件一行不用改。
                             *
                             * 解析自己写，不复用 JSONObject 的宽松行为：名字里可能有 `{`
                             * `"` 之类字符，先试 JSON 解析失败就当纯文件名。 */
                            val cap2 = runCatching {
                                if (imageName.startsWith("{")) {
                                    org.json.JSONObject(imageName).optString("cap", "")
                                } else ""
                            }.getOrDefault("")
                            // JSON 写法还支持 path 键（相对路径）；纯文件名仍按老语义走根目录。
                            val relImg = if (imageName.startsWith("{")) {
                                runCatching {
                                    val o = org.json.JSONObject(imageName)
                                    o.optString("path", "").ifEmpty { o.optString("name", "") }
                                }.getOrDefault("")
                            } else imageName
                            // 统一走 PluginFs 解析（见 FILE 通道处的说明）
                            val absPath = org.fcitx.fcitx5.android.plugin.PluginFs.resolveInRoots(
                                context, pluginId, relImg
                            ) ?: return@PluginPanelRenderer
                            val ok = FcitxInputMethodService.instance?.commitImage(
                                absPath.absolutePath, ""
                            ) == true
                            // 点按即复制，与 IMGURL 同一口径：第几张图都复制
                            copyCaptionForShare(context, pluginId, absPath.name, cap2)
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
                        setBackgroundColor(0)
                        gravity = android.view.Gravity.CENTER
                    }
            }
            container.removeAllViews()
            container.addView(
                rendered,
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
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
    /**
     * 【webp 一律转成真 PNG】插件发图给聊天应用时，.webp 这个后缀很多接收端不认，
     * 微信/QQ 会显示成「不是图片」或直接拒发。所以发图链路一律落地成 .png。
     *
     * 【但只改后缀不够】把 webp 字节写成 .png 文件名，接收端按 .png 去解就得靠
     * 猜格式，猜不到照样失败。这里解码后重新按 PNG 编码，名字和内容对得上。
     * 解码失败（文件其实不是图）就原样返回，交给上层按原样处理。
     */
    private fun webpToPng(bytes: ByteArray): ByteArray = runCatching {
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: return@runCatching bytes
        val out = java.io.ByteArrayOutputStream(bytes.size)
        val ok = bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        if (ok) out.toByteArray() else bytes
    }.getOrDefault(bytes)
    /** 按魔数推断图片扩展名（下载落盘用；looksLikeImage 已确认是位图才调用） */
    private fun sniffImageExt(b: ByteArray): String = when {
        b[0] == 0x89.toByte() && b[1] == 0x50.toByte() -> "png"
        b[0] == 0x47.toByte() && b[1] == 0x49.toByte() -> "gif"
        b[0] == 0x52.toByte() && b[8] == 0x57.toByte() -> "webp"
        else -> "jpg"
    }
    /**
     * 按最大边降采样解码。
     *
     * 【为什么必须降采样】画布卡片的配图是作品原图：Pixiv 常见 3000×4300（ARGB_8888 ≈ 50MB），
     * 九宫格九张就是 450MB，BitmapFactory 直接抛 OOM 被 runCatching 吞掉 → images 里没有
     * 这个 url → drawImage 什么都不画 → 格子留着 media 底色，用户看到「黑屏/黑块」。
     * 这里先用 inJustDecodeBounds 量原尺寸，按 maxEdge 算 inSampleSize，再真解码一次。
     * 格子最多半幅宽，降到画布宽的 1.5 倍足够清晰。
     */
    private fun decodeSampled(bytes: ByteArray, maxEdge: Int): Bitmap? {
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val w = opts.outWidth; val h = opts.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        var longEdge = maxOf(w, h)
        while (longEdge / 2 >= maxEdge) {
            sample *= 2
            longEdge /= 2
        }
        val real = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, real)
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
     * 按魔数认「可以拿去分享的媒体」，返回扩展名；认不出返回 null。
     *
     * 【实现已抽到 [PluginMediaSniff]】这里是 View 层，跑不起单元测试；
     * 而「mp4 认不认得出」这种判断一旦错了，用户只看到一句「不支持的图片格式」，
     * 写代码的人永远不知道是哪条分支拒的。所以判定逻辑搬进一个纯函数对象，
     * 用真实文件头字节直接测（见 PluginMediaSniffTest）。此处只保留委托。
     */
    private fun sniffMediaExt(b: ByteArray, len: Int = b.size): String? =
        org.fcitx.fcitx5.android.plugin.PluginMediaSniff.sniffExt(b, len)
    // 分享通道的准入判据就是 sniffMediaExt(...) != null：认得出来就能发图片或视频，
    // 认不出来一律拒。不另包一个 Boolean 函数——那只会让「认不出」这条唯一重要的
    // 信息在中转时被压成一个 false，调用方还得回头再猜一次。

    /**
     * 分享媒体的落盘名。插件可给一个语义名（歌名/标题），宿主直接用它当文件名，
     * 不再缀内容哈希——用户明确过「歌名 + 歌手基本不可能重复」，重复时宿主会
     * 覆盖同名旧文件并分享新内容，符合「分享的是最新的」直觉。
     *
     * 语义名要清洗：去掉路径分隔、控制字符和文件系统保留字符，防目录穿越与
     * 隐藏文件；扩展名一律以魔数识别为准（不信任插件传入的扩展名，免得被
     * 注入 .html 之类）。空语义名退回原来的 gen_<哈希16>_<字节> 形式。
     */
    /**
     * 算一个文件的 SHA-256（小写十六进制）。
     *
     * 【为什么需要它】下载去重原本只看「长度相等」，那不足以证明是同一份内容：
     * 同一作品的两张图常常落在同一个文件名上（插件的 wantName 只带标题与 id），
     * 长度又可能碰巧相等，于是复用了旧文件 —— 用户点第二张却发出第一张。
     * 真正的判据只能是内容本身，也就是这个哈希（下载时本来就边读边算了，
     * 只是没拿来比）。
     *
     * 分块读、不整段进内存：这里要验证的是几十 MB 的视频/图包。
     */
    private fun sha256Of(file: java.io.File): String? = runCatching {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    private fun shareFileName(want: String, hex: String, total: Long, ext: String): String {
        val b = StringBuilder()
        for (c in want) {
            if (c.code < 0x20 || c == '/' || c == '\\' || c == ':' || c == '*' ||
                c == '?' || c == '"' || c == '<' || c == '>' || c == '|'
            ) continue
            if (b.length >= 96) break
            b.append(c)
        }
        var base = b.toString().trim().trim('.').trim()
        val dot = ".$ext"
        if (base.endsWith(dot, ignoreCase = true)) {
            base = base.dropLast(dot.length).trimEnd('.', ' ')
        }
        if (base.isEmpty()) return "gen_" + hex.take(16) + "_" + total + "." + ext
        return base + "." + ext
    }

    /**
     * 把一张图连同说明文字一起交给系统分享。
     *
     * 【为什么必须有独立函数】IMAGE_SHARE 通道下载完要把「图 + 说明」一起送出去，
     * 而现有 [shareGeneratedImage] 只图纸、不带任何文字。两者不能合并：
     * shareGeneratedImage 是「直插失败后的兜底」（用户本来想要的只是插进输入框），
     * 此时塞一段说明进去会莫名其妙多出一段用户没要求的文字；
     * 本函数是「用户明确要求分享并配文」，说明就是他要的一部分。
     *
     * 【caption 走 EXTRA_TEXT】Android 的 ACTION_SEND 没有 caption 槽位，只有
     * EXTRA_TEXT 一个文本出口。接收端各自解释：WhatsApp/Telegram 显示在图下方，
     * Gmail 进正文，微信/QQ 可能拆条或丢弃。宿主只负责「把文字放进去」。
     *
     * 【ClipData 必须设】部分接收端（尤其 8.0+ 的 targetSdk 检查）只从 ClipData
     * 取 URI 权限授予，只有 EXTRA_STREAM 时会出现「图打不开」的偶发失败。
     *
     * @param caption 说明文字；空串表示不带（退化成纯图分享）
     */
    private fun shareImageWithCaption(
        context: android.content.Context,
        file: java.io.File,
        caption: String,
    ) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val mime = org.fcitx.fcitx5.android.plugin.PluginMediaSniff.mimeOf(file.extension)
            val subject = caption.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mime
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                if (caption.isNotEmpty()) {
                    putExtra(android.content.Intent.EXTRA_TEXT, caption)
                    putExtra(android.content.Intent.EXTRA_SUBJECT, subject)
                    putExtra(android.content.Intent.EXTRA_TITLE, subject)
                }
                clipData = android.content.ClipData.newRawUri(
                    if (caption.isNotEmpty()) caption else file.name, uri
                )
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            /* 微信发单图同样不读 EXTRA_TEXT，只在输入框里留一行「发送给谁」。
             * 所以这里和 [shareFilesWithCaption] 一样先把说明写进剪贴板：
             * 图发出去之后长按粘贴即可，不用回面板找复制按钮。 */
            copyCaptionForShare(context, pluginId, file.name, caption)
            context.startActivity(
                android.content.Intent.createChooser(intent, file.name)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 下载一个远端媒体到插件 gen 目录，返回落盘文件；失败返回 null。
     *
     * 【抽成独立函数的原因】分享通道现在既支持单文件（url），也支持多文件（urls）。
     * 两条路径的下载部分完全一样（流式写盘、魔数判格式、命名去重、超限中止），
     * 留在分支里就得复制一份，两边任意一处改了另一处忘了。
     *
     * 【边下边写盘】不整段读进内存：视频动辄几十 MB，一次性 ByteArray 加上之后的
     * 落盘拷贝，低端机上直接 OOM。哈希流式喂 MessageDigest，只为命名去重。
     * 先写 .part 再改名，中途超时/超限留下的半截文件不会顶着正式文件名。
     */
    private fun downloadShareMedia(
        context: android.content.Context,
        pluginId: String,
        url: String,
        referer: String,
        wantName: String,
        musicMeta: org.fcitx.fcitx5.android.plugin.Id3TagWriter.Meta? = null,
    ): java.io.File? = runCatching {
        val conn = NetProxySettings.open(context, pluginId, url) as java.net.HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (MengIME plugin)")
        if (referer.isNotEmpty()) {
            conn.setRequestProperty("Referer", referer)
        }
        if (conn.responseCode !in 200..299) return@runCatching null
        val dir = java.io.File(context.filesDir, "plugins/$pluginId/gen")
        if (!dir.isDirectory && !dir.mkdirs()) return@runCatching null
        val tmp = java.io.File.createTempFile("dl_", ".part", dir)
        val head = ByteArray(16)
        var headLen = 0
        var total = 0L
        val md = java.security.MessageDigest.getInstance("SHA-256")
        /* 【真实进度的分母来自响应头】
         *
         * 与 IMGURL 那条路径同一口径：key 就是这次要下的地址。
         *
         * 多图分享（urls 数组）时逐个调用本函数，每张图各自报自己的字节数，
         * 互不干扰。渲染层订阅的 key 是格子上的 imageUrl，所以通常只有对应
         * 那一张（一般是首图）会把弧点亮——其余几张共用同一个转圈，
         * 报上去反而会让弧在几张图之间来回跳。宁可不报，不报比乱跳好。
         *
         * Content-Length 缺失时为 -1，原样传下去，渲染层据此保持不确定进度。 */
        val expectLen = conn.contentLength.toLong()
        MediaProgress.reset(url)
        try {
            conn.inputStream.use { s ->
                java.io.FileOutputStream(tmp).use { out ->
                    val chunk = ByteArray(16 * 1024)
                    while (true) {
                        val n = s.read(chunk)
                        if (n < 0) break
                        if (headLen < head.size) {
                            val m = minOf(n, head.size - headLen)
                            System.arraycopy(chunk, 0, head, headLen, m)
                            headLen += m
                        }
                        md.update(chunk, 0, n)
                        total += n
                        if (total > MEDIA_SHARE_MAX_BYTES) return@runCatching null
                        out.write(chunk, 0, n)
                        MediaProgress.publish(url, total, expectLen)
                    }
                }
            }
        } finally {
            // 失败路径（含超限提前 return）都要把 .part 清掉
            if (tmp.isFile && tmp.length() != total) tmp.delete()
            // 进度缓存同理：成功/超限/断流都别漏到下轮
            MediaProgress.finish(url)
        }
        if (total <= 0) return@runCatching null
        var ext = sniffMediaExt(head, headLen) ?: run {
            tmp.delete()
            return@runCatching null
        }
        /* 【发图一律 png】远端给的是 webp 时，很多聊天接收端不认这个后缀
         * （微信/QQ 直接当非图片），所以解开重编成真 PNG
         * 再落盘——只改名字不改内容，接收端照样解不开。
         * 视频/音频不受影响，只动 webp。 */
        if (ext == "webp") {
            val png = webpToPng(tmp.readBytes())
            tmp.writeBytes(png)
            ext = "png"
        }
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        /* 【去重必须验内容，不能只看长度】
         *
         * 原来的判据是 `f.isFile && f.length() == total`：只要同名文件长度碰巧
         * 相等，就直接认定「已经下过同一份内容」并复用——于是把**上一张图**交了出去。
         * 这在多图解析里极易发生：插件的 wantName 往往只带标题与作品 id
         * （见 dreamworks 的 "1of9_标题_作品id"），同一作品的两张图落在同一个
         * 文件名上，长度又常常接近；用户点第二张，发出去的还是第一张。
         *
         * 现在先比内容哈希（就是上面算的那个 SHA-256，本来只用于兜底命名）。
         * 一致才复用；不一致说明是**另一份内容恰好同名**，不能覆盖——
         * 覆盖会把上一条消息仍在读取的文件抽换掉（接收端会看到半截图）。
         * 所以改用带哈希后缀的名字，两份都留着，各发各的。 */
        val cand = java.io.File(dir, shareFileName(wantName, hex, total, ext))
        val sameContent = cand.isFile && cand.length() == total &&
            runCatching { sha256Of(cand) == hex }.getOrDefault(false)
        // 同名但内容不同 → 换一个带内容指纹的名字（前 8 位就够区分，且仍看得懂原名）
        val f = if (!cand.isFile || sameContent) {
            cand
        } else {
            java.io.File(dir, shareFileName(wantName + "_" + hex.take(8), hex, total, ext))
        }
        val fAlreadySame = f.isFile && f.length() == total &&
            runCatching { sha256Of(f) == hex }.getOrDefault(false)
        if (fAlreadySame) {
            tmp.delete()          // 真的同一份内容，复用
        } else {
            if (f.isFile) f.delete()
            if (!tmp.renameTo(f)) {
                tmp.delete()
                return@runCatching null
            }
        }
        /* 【音乐标签写在最后】去重/复用判据都基于下载原始内容（hex/total），
         * 写标签会改字节，所以必须是这一步之后。写失败不影响分享——
         * Id3TagWriter 内部吞异常，返回 false 而已；重复点同一首时它自己幂等。 */
        if (musicMeta != null) {
            org.fcitx.fcitx5.android.plugin.Id3TagWriter.apply(f, musicMeta)
        }
        f
    }.getOrNull()

    /**
     * 把多个文件连同说明文字一次性交给系统分享。
     *
     * 【为什么单开一个函数而不是改 shareImageWithCaption】
     * Android 的两个 Action 是分开的：单文件 ACTION_SEND 带 EXTRA_STREAM，
     * 多文件 ACTION_SEND_MULTIPLE 带 EXTRA_STREAM 的 ArrayList<Uri>。混在一个函数里
     * 用一个布尔参数切换，只会让「单发」那条最常用的路径也去背多文件的分支。
     *
     * 【说明文字要三处都放】多图分享里「文字丢了」是这套 Intent 最典型的翻车点，
     * 而且不是宿主漏写：
     *   - 有的接收端只读 EXTRA_TEXT（Telegram 会把图与图注一起发）；
     *   - 有的只读 EXTRA_SUBJECT / EXTRA_TITLE；
     *   - 微信/QQ 这类多图接收端**完全不读 EXTRA_TEXT**，只认 EXTRA_STREAM；
     *   - 系统分享面板的预览只取 ClipData 的 label，label 空着时连预览都是空的。
     * 所以三处都写一遍，能读到哪处就哪处生效。接收端自己全都不读的（微信多图），
     * 宿主没法替它读——插件侧另给一格「复制说明文字」兜底。
     *
     * 【ClipData 是多个 Uri 拼的】ACTION_SEND_MULTIPLE 下 ClipData 必须逐个 newUri
     * 再 addItem，漏一个那个文件在接收端就打不开。FLAG_GRANT_READ_URI_PERMISSION
     * 同时给在 Intent 和 ClipData 上，覆盖不同接收端的读取方式。
     *
     * 【MIME 收敛到大类】分享面板按 type 过滤候选 App。一组图都是图片时写成
     * image 通配就够；不要写成全通配 —— 那样连「发给通讯录」都会冒出来。组内 MIME 不一致时
     * （首张 png、其余 jpg）也必须收敛到顶层大类，否则部分接收端会因为 type 与实际
     * 不符而拒收。
     *
     * @param caption 说明文字；空串表示不带
     */
    private fun shareFilesWithCaption(
        context: android.content.Context,
        files: List<java.io.File>,
        caption: String,
    ) {
        if (files.isEmpty()) return
        try {
            val auth = "${context.packageName}.fileprovider"
            val uris = files.map {
                androidx.core.content.FileProvider.getUriForFile(context, auth, it)
            }
            val mime = org.fcitx.fcitx5.android.plugin.PluginMediaSniff.mimeOf(files[0].extension)
            val commonMime = when {
                mime.startsWith("image/") -> "image/*"
                mime.startsWith("video/") -> "video/*"
                mime.startsWith("audio/") -> "audio/*"
                else -> mime
            }
            val title = if (files.size == 1) files[0].name else "分享 ${files.size} 个文件"
            // 说明文字可能很长（一整条推文正文），标题槽位只要第一行
            val subject = caption.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
                type = commonMime
                putParcelableArrayListExtra(
                    android.content.Intent.EXTRA_STREAM,
                    java.util.ArrayList(uris)
                )
                if (caption.isNotEmpty()) {
                    putExtra(android.content.Intent.EXTRA_TEXT, caption)
                    putExtra(android.content.Intent.EXTRA_SUBJECT, subject)
                    putExtra(android.content.Intent.EXTRA_TITLE, subject)
                }
                /* 【ClipData 的 label 也写说明】系统分享面板的预览区、以及一部分
                 * 只从 ClipData 取文字的接收端，认的就是这个 label。之前传的是空串，
                 * 于是「多图 + 说明」在那些地方看起来就像只发了图。 */
                val label = if (caption.isNotEmpty()) caption else title
                val cd = android.content.ClipData.newRawUri(label, uris[0])
                for (i in 1 until uris.size) cd.addItem(android.content.ClipData.Item(uris[i]))
                clipData = cd
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            /* 【顺手把说明文字放进剪贴板】
              *
              * 微信 / QQ 收多图时根本不读 EXTRA_TEXT，发过去就只有图没有字——这是
              * 接收端的实现，宿主改不了。用户能做的只有「发完图再粘贴一段」，
              * 而原来这一步要用户自己回面板、找那一格「复制说明文字」、再点一下，
              * 等于把一件本来该顺手完成的事拆成了三步。
              *
              * 所以在拉起分享面板之前先把正文写进剪贴板：用户挑完接收端、把图发出去，
              * 直接在输入框长按粘贴就行，不必再回来点一次。这里写入的正是用户眼前
              * 这条推文的正文，不存在「覆盖掉他不知道的剪贴板内容」这回事。
              */
            copyCaptionForShare(context, pluginId, title, caption)
            context.startActivity(
                android.content.Intent.createChooser(intent, title)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(context, R.string.plugin_image_unsupported, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 分享/直插时把说明文字写进剪贴板。
     *
     * 【为什么要有开关】绝大多数接收端（Telegram、多数社交 App）自己会读
     * EXTRA_TEXT，文字跟着消息一起走，不需要剪贴板。而写剪贴板是**全局副作用**：
     * 会把用户原先复制的东西顶掉，在部分输入法/应用里还会触发「已复制」提示。
     * 用户明确要过这个能力（微信/QQ 收图不读文字），也该有权关掉它。
     *
     * 设置项 `autoCopyCaption`（插件 manifest 的 settings 里声明，默认开）：
     *   - "false" 时完全不动剪贴板，只走 Intent 的文字槽位；
     *   - 其余值（含未声明）都按开处理——老插件没这一项，行为与之前一致。
     *
     * 剪贴板写入本身是尽力而为：某些系统在后台线程调用会抛 SecurityException，
     * 那不该让一次分享失效，所以整体包在 runCatching 里。
     *
     * @param label 剪贴板条目的标签（聊天软件会拿它当标题）
     */
    private fun copyCaptionForShare(
        context: android.content.Context,
        pluginId: String,
        label: String,
        caption: String,
    ) {
        if (caption.isEmpty()) return
        // 默认值只有一处来源：插件 manifest 的 defaultValue（见 PluginHost.autoCopyCaptionEnabled）。
        // 写死 "true" 会让插件改默认值后此处不跟随，用户看到「设置关了却还在复制」。
        if (!org.fcitx.fcitx5.android.plugin.PluginHost.autoCopyCaptionEnabled(pluginId)) return
        runCatching {
            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, caption))
        }
    }

    /**
     * 图片直插失败时的兜底：按插件设置决定是否拉起系统分享面板。
     *
     * @param caption 可选说明文字。直插失败的场景里，文字往往已经随 IMGURL 的 cap
     *                传进来了，分享出去时就该一起走；不传（老调用点）时行为不变。
     */
    private fun shareGeneratedImage(
        context: android.content.Context,
        pluginId: String,
        file: java.io.File,
        caption: String = "",
    ) {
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
            val subject = caption.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = when (file.extension.lowercase()) {
                    "png" -> "image/png"
                    "gif" -> "image/gif"
                    "webp" -> "image/webp"
                    "jpg", "jpeg" -> "image/jpeg"
                    else -> "image/*"
                }
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                if (caption.isNotEmpty()) {
                    putExtra(android.content.Intent.EXTRA_TEXT, caption)
                    putExtra(android.content.Intent.EXTRA_SUBJECT, subject)
                    putExtra(android.content.Intent.EXTRA_TITLE, subject)
                }
                clipData = android.content.ClipData.newRawUri(
                    if (caption.isNotEmpty()) caption else file.name, uri
                )
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            copyCaptionForShare(context, pluginId, file.name, caption)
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
        container.addView(
            TextView(context).apply {
                text = "加载中…"
                setTextColor(theme.keyTextColor)
                // 【完善化】提示态铺满容器 + 统一压暗
                setBackgroundColor(0)
                gravity = android.view.Gravity.CENTER
            },
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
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
            container.addView(
                TextView(context).apply {
                    text = "加载中…"
                    setTextColor(theme.keyTextColor)
                    // 【完善化】提示态铺满容器 + 统一压暗
                    setBackgroundColor(0)
                    gravity = android.view.Gravity.CENTER
                },
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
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
        container.addView(
            TextView(context).apply {
                text = "导入中…"
                setTextColor(theme.keyTextColor)
                // 【完善化】提示态铺满容器 + 统一压暗
                setBackgroundColor(0)
                gravity = android.view.Gravity.CENTER
            },
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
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
        container.addView(
            TextView(context).apply {
                text = if (op == "decode") "识别中…" else "生成中…"
                setTextColor(theme.keyTextColor)
                // 【完善化】提示态铺满容器 + 统一压暗
                setBackgroundColor(0)
                gravity = android.view.Gravity.CENTER
            },
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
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
            container.addView(
                TextView(context).apply {
                    text = "加载中…"
                    setTextColor(theme.keyTextColor)
                    // 【完善化】提示态铺满容器 + 统一压暗
                    setBackgroundColor(0)
                    gravity = android.view.Gravity.CENTER
                },
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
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
        // 【webp 与 png 同走绘制管线】renderTextToPng 只负责把文字画成 Bitmap，
        // 输出编码在落盘处按扩展名选压缩格式，所以这里把 webp 当 isImage 看待，
        // 下面的压缩分支据此选 CompressFormat.WEBP（见落盘处的版本分支）。
        val isImage = format == "png" || format == "webp"
        val (ext, mime, defPrefix) = when (format) {
            "md" -> Triple("md", "text/markdown", "笔记")
            "html" -> Triple("html", "text/html", "页面")
            "png" -> Triple("png", "image/png", "文字")
            "webp" -> Triple("webp", "image/webp", "文字")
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
            showPngPreview(container, bmp) { outBmp ->
                writePngAndCommit(outBmp, file, mime)
                // 预览确认后才真落盘：用户点「发出」才清，点「取消」什么都不该变——
                // 取消时输入框里的正文还得留着给他重新调参数再排一次。
                if (parsed?.third?.optBoolean("clear", false) == true) {
                    FcitxInputMethodService.instance?.clearEditorTextForPlugin()
                }
            }
            return
        }
        val written = if (isImage) {
            val bmp = runCatching { renderTextToPng(source, pngStyle) }.getOrNull()
            if (bmp == null) false else {
                runCatching {
                    java.io.FileOutputStream(file).use { out ->
                        // 【webp 编码】PNG 保持 100 无损原样；webp 走有损 95：
                        // Bitmap.CompressFormat.WEBP_LOSSLESS 要 API 30，
                        // 本工程 minSdk=24，24-29 上只能用 WEBP（有损）。
                        // 文字图是纯色块 + 大段文字，95 档的肉眼损失可忽略，
                        // 体积比 PNG 小一个量级（实测同图 1/5 左右）——
                        // 这正是 Telegram 语录贴纸选 webp 的原因。
                        val cf = if (ext == "webp") Bitmap.CompressFormat.WEBP
                                 else Bitmap.CompressFormat.PNG
                        bmp.compress(cf, if (ext == "webp") 95 else 100, out)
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
        // 导出成功 → 按插件要求清空输入框。
        // 【时机必须在这里】放在落盘并验证成功之后：写失败、图片渲染失败都在上面
        // return 掉了，那些时候输入框里的正文还是唯一的副本，清掉就找不回来了。
        // 【为什么用 JSON 字段而不是让插件多发一次 CLEAR】一次点按只有一个 commit
        // 字符串，EXPORT 前缀已经占满，再想清空就得发第二次点按——用户不会点两下。
        if (parsed?.third?.optBoolean("clear", false) == true) {
            FcitxInputMethodService.instance?.clearEditorTextForPlugin()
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

    /**
     * 通用画布通道：CANVAS 前缀 + 绘制指令 JSON → 画成位图并进面板预览。
     *
     * 【宿主只当一支笔】版式（配色、圆角、间距、几宫格配图）全部由插件算好，
     * 宿主只把指令表翻译成像素（见 [org.fcitx.fcitx5.android.plugin.PluginCanvasDrawer]）。
     * 所以「X 卡片长什么样」不会住在宿主里，下一个要画卡片的插件也不用改宿主。
     *
     * 本方法只做两件宿主独有的事：
     *  1. 把指令里出现过的 image url 下回来并解码（插件沙箱没有图片解码能力）；
     *  2. 复用文字图那条「先预览、点发出才落盘」的确认流程。
     */
    private fun drawCanvasVia(jsonParams: String, container: FrameLayout? = null) {
        val spec = runCatching { org.json.JSONObject(jsonParams) }.getOrNull()
        if (spec == null) {
            Toast.makeText(context, R.string.plugin_text_to_file_failed, Toast.LENGTH_SHORT).show()
            return
        }
        // 收集命令里用到的图片地址（去重）。只收 http/https，别的 scheme 一律不碰。
        //
        // 【为什么要扫 cmds 里的所有 url，而不是只认某个 op 名】协议换成 Canvas 2D
        // 命令流之后，发图的那条叫 `drawImage`（老协议叫 `op:"image"`）。直接
        // 「有 url 字段就下」比按名字白名单更稳：将来再加 `createPattern` 之类
        // 带 url 的命令，这里不用跟着改。
        //
        // 【ref：部分图源要 Referer 才肯给图】pximg（Pixiv 的图床）无 Referer 必回 403，
        // 面板里那些缩略图格子早就靠 imageRef 绕过了，但卡片图片走的是这条路，
        // 之前没带。于是同一个地址：格子能显示、卡片里是个空框。现在命令里可以写
        // `ref`（只能是 http/https），下载时原样当 Referer 发。
        val urls = LinkedHashSet<String>()
        val refs = HashMap<String, String>()
        val cmds = spec.optJSONArray("cmds") ?: spec.optJSONArray("ops")
        if (cmds != null) {
            for (i in 0 until cmds.length()) {
                val op = cmds.optJSONObject(i) ?: continue
                val u = op.optString("url", "").trim()
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    urls.add(u)
                    val rf = op.optString("ref", "").trim()
                    if (rf.startsWith("http://") || rf.startsWith("https://")) refs[u] = rf
                }
            }
        }
        val title = spec.optString("name", "").trim().ifBlank { "卡片" }
        /* 【合成动画】下载原图 + 绘制位图要好几秒（多图卡片尤其慢：每张几百 KB～几 MB）。
         * 以前这段时间界面上一点变化都没有，用户以为点空了/卡死。
         * 和等网络一样挂上带秒表的等待提示——插件给不出文案，宿主这里说清在做什么。 */
        if (container != null && !drawerKeepNext) showWaitingIn(container, "正在合成卡片…")
        Thread {
            fun fetch(url: String): Bitmap? {
                // 【位图缓存】设置项改一下就重合成一次卡片，图还是那几张。
                // 不缓存的话每点一次「多图：完整」就要重下 4 张原图（每张几百 KB）。
                synchronized(canvasImgCache) { canvasImgCache[url] }?.let { return it }
                // 与 IMGURL 同一口径：联网开关没开就不下载，不越权
                if (!NetForwarder.authorizeHostRequest(context, pluginId ?: "")) return null
                return runCatching {
                    val conn = NetProxySettings.open(context, pluginId ?: "", url) as java.net.HttpURLConnection
                    conn.connectTimeout = 8_000
                    conn.readTimeout = 15_000
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (MengIME plugin)")
                    // 命令里写 `ref` 就原样当 Referer 发——pximg 无 Referer 必 403。
                    refs[url]?.let { conn.setRequestProperty("Referer", it) }
                    if (conn.responseCode !in 200..299) return@runCatching null
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (bytes.isEmpty() || bytes.size > PluginPanelRenderer.IMAGE_DATA_MAX_BYTES) return@runCatching null
                    if (!looksLikeImage(bytes)) return@runCatching null
                    /* 【必须按画布宽降采样解码】Pixiv 原图常见 3000×4300，ARGB_8888 一张就是
                     * 50MB；九宫格九张＝450MB，必然 OOM → decode 返回 null → 该格留成
                     * media 底色（用户看到的「黑屏/黑块」）。这里按 inSampleSize 降到
                     * 最长边 ≈ 画布宽 ×1.5，既够清晰（格子最多半幅宽）又不炸内存。 */
                    decodeSampled(bytes, maxEdge = maxOf(1080, spec.optInt("width", 1080) * 3 / 2))
                }.getOrNull()?.also { bm ->
                    // 【真的写回缓存】以前只读不写：每点一次设置就把九张原图重下一遍，
                    // 卡片越复杂越慢，慢到用户以为卡死。写进去，重合成就只重绘不重下。
                    synchronized(canvasImgCache) { canvasImgCache[url] = bm }
                }
            }
            val images = java.util.Collections.synchronizedMap(HashMap<String, Bitmap>())
            /* 【并发下载】以前 `for (u in urls) fetch(u)` 是串行的：头像原图 + 头像备用
             * 代理 + 配图最多 4 张，6 个地址排队走，只要有一张慢（8s 连接超时）整张卡
             * 就被拖住。图与图之间互不依赖，直接开 4 路线程并发，再等齐即可
             * （上限仍由每路的 connect/read 超时兜底，不会无限等）。 */
            if (urls.isNotEmpty()) {
                val pool = java.util.concurrent.Executors.newFixedThreadPool(
                    minOf(4, urls.size).coerceAtLeast(1)
                )
                val latch = java.util.concurrent.CountDownLatch(urls.size)
                for (u in urls) {
                    pool.execute {
                        try {
                            fetch(u)?.let { images[u] = it }
                        } catch (_: Throwable) {
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                latch.await(45, java.util.concurrent.TimeUnit.SECONDS)
                pool.shutdownNow()
            }
            // 【换色数据只下载一次】重画换色后的卡片时复用同一批位图：
            // 点色块是纯本地重绘，绝不为换色再发任何网络请求。
            val bmp = runCatching {
                org.fcitx.fcitx5.android.plugin.PluginCanvasDrawer.draw(spec, images)
            }.getOrNull()
            android.os.Handler(context.mainLooper).post {
                if (bmp == null) {
                    Toast.makeText(context, R.string.plugin_text_to_file_failed, Toast.LENGTH_SHORT).show()
                    return@post
                }
                val dir = java.io.File(context.filesDir, "documents").apply { mkdirs() }
                val base = sanitizeFileName(title).take(20).ifBlank { "卡片" }
                val file = uniqueFile(dir, base, "png")
                if (container != null) {
                    showPngPreview(container, bmp, images, spec) { outBmp ->
                        writePngAndCommit(outBmp, file, "image/png")
                    }
                } else {
                    writePngAndCommit(bmp, file, "image/png")
                }
            }
        }.apply { isDaemon = true }.start()
    }
    /** 把 dp 换成像素。本类没有 splitties 的 dp 扩展，统一走这里，避免各处重复写 density 计算。 */
    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()

    /**
     * 半透明同色相衬底：面板正文压在主题背景图上时，文字层用这个底色
     * 既保留背景透出（压暗观感），又保证文字可读。
     * 保留键盘色相的 alpha 全清掉，换成固定半透明黑（60%）。
     */
    private fun panelTranslucent(): Int =
        if (org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance()
                .advanced.pluginPanelBackgroundDim.getValue()
        ) (theme.keyboardColor and 0x00FFFFFF) or 0x99000000.toInt()
        else 0x00000000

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
    private fun showPngPreview(
        container: FrameLayout,
        bmp: Bitmap,
        images: Map<String, Bitmap>? = null,
        spec: org.json.JSONObject? = null,
        onConfirm: (Bitmap) -> Unit
    ) {
        container.removeAllViews()
        // 新卡片（非重合成）：抽屉回到默认收起；重合成时保持展开（标记用完即清）
        val keepDrawer = drawerKeepNext
        drawerKeepNext = false
        if (!keepDrawer) previewDrawerOpen = false
        val root = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            // 【完善化】预览页也统一压暗：主题背景从容器铺进来，这里再压一层，
            // 与正文（ScrollView/tabs outer 统一压暗）一致，不露出容器亮背景。
            setBackgroundColor(0)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        // 当前显示的那张（换色重画后会被替换）：「发出」发出去的是它，不是最初那张
        var shown = bmp
        /* 图片区：可上下滚动的长图预览。
         * 【为什么不再 FIT_CENTER + weight=1】卡片高度是动态的（多图「完整显示」
         * 会按图比例撑高，2160 画布能到 4000+）：在「占满剩余高度」的框里等比缩放，
         * 图越高宽就被压得越窄——抽屉一展开再吃掉 126dp 高度，预览直接缩成一条
         * 细缝，什么都看不清（用户反馈「打开卡片设置后缩略图几乎看不见」）。
         * 现在改为宽度贴面板、高度按原比例（adjustViewBounds），套 ScrollView：
         * 长图纵向着看，抽屉展开只减少可视区，不再改变图的尺寸。 */
        val img = android.widget.ImageView(context).apply {
            setImageBitmap(bmp)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
        }
        val imgScroll = android.widget.ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
        }
        imgScroll.addView(img, android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(imgScroll, android.widget.LinearLayout.LayoutParams(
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
/* 【主题色块行】只有带主题数据的画布预览才有（spec.themes 十套；老 spec 只有 colors）。
         * 点色块 = 换一份现成的绘制指令表本地重画：不回插件（回插件 = ACTION 重渲染 =
         * 整链重新抓取）、不发请求、更不会进发送流程。图还在这屏上，看到的立刻就是换过之后的结果。
         * 【为什么优先取 spec.themes 而不是换色】渐变/藏青/落日这些主题根本不是同一版式换色：
         * 渐变底、大 X 水印、投影、金边条、字号字重全都不同，只替换 fillStyle 出来的是一张
         * 「同版式换了颜色」的普通卡片。所以有 themes[主题名] 就直接拿那份完整指令表；
         * 只有老 spec（没有 themes）才退回 recolorForPreview 换色。 */
        val themeOrder = spec?.optJSONArray("themeOrder")
        val themeLabel = spec?.optJSONObject("themeLabel")
        val themes = spec?.optJSONObject("themes")
        val colors = spec?.optJSONObject("colors")
        val chipNames = ArrayList<String>()
        val chipLabels = ArrayList<String>()
        if (themeOrder != null) {
            /* 【当前主题也要有色块】插件生成 themes 时故意排除当前主题（当前那份
             * 就是 spec 自己，不重复挂）。以前这里要求 themes 里有才显示 chip，
             * 结果当前主题的色块整个不出现，高亮 indexOf 找不到就回落到第一个
             * （深黑）——用户设了「渐变」，卡片是渐变、色块行却点亮「深黑」。
             * 现在当前主题也纳入（tn == spec.theme），点击时回落到 spec 本身重画。 */
            val curTheme = spec?.optString("theme", "") ?: ""
            for (i in 0 until themeOrder.length()) {
                val tn = themeOrder.optString(i, "")
                if (tn.isEmpty()) continue
                if (themes?.optJSONObject(tn) == null && tn != curTheme) continue
                chipNames.add(tn)
                val lb = themeLabel?.optString(tn, "") ?: ""
                chipLabels.add(lb.ifEmpty { tn })
            }
        }
        if (chipNames.isEmpty() && colors != null) {
            // 老 spec 兼容：只有一张颜色映射表，四套颜色版（渐变等版式主题做不出来，仅作降级）
            chipNames.addAll(listOf("black", "white", "navy", "gradient"))
            chipLabels.addAll(listOf("深黑", "白底", "藏青", "渐变"))
        }
        if (spec != null && chipNames.isNotEmpty()) {
            val chips = ArrayList<android.widget.TextView>()
            // 十套一行排不下：横向滚动，色块宽度随文字，滑一下能看到全部
            val scroll = android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
            }
            val row = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER
            }
            fun focusChip(idx: Int) {
                chips.forEachIndexed { j, chip ->
                    if (j == idx) {
                        chip.setTextColor(theme.genericActiveForegroundColor)
                        chip.setBackgroundColor(theme.genericActiveBackgroundColor)
                    } else {
                        chip.setTextColor(theme.keyTextColor)
                        chip.setBackgroundColor(0)
                    }
                }
            }
            val startTheme = spec.optString("theme", "black").ifEmpty { "black" }
            var curIdx = chipNames.indexOf(startTheme).let { if (it < 0) 0 else it }
            for (ti in chipNames.indices) {
                val tn = chipNames[ti]
                val chip = android.widget.TextView(context).apply {
                    text = chipLabels[ti]
                    textSize = 13f
                    gravity = android.view.Gravity.CENTER
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                }
                chip.setOnClickListener {
                    if (ti == curIdx) return@setOnClickListener
                    // 优先：插件已经为这套主题预生成好的完整指令表（零请求、零往返）
                    val target = themes?.optJSONObject(tn)
                    val curThemeNow = spec?.optString("theme", "") ?: ""
                    val next: org.json.JSONObject? = when {
                        target != null -> target
                        // 当前主题就是 spec 自己（themes 里故意没挂它）
                        tn == curThemeNow -> spec
                        colors != null -> colors.optJSONObject(tn)?.let {
                            org.fcitx.fcitx5.android.plugin.PluginCanvasDrawer.recolorForPreview(spec, it)
                        }
                        else -> null
                    }
                    if (next == null) {
                        Toast.makeText(context, "这套主题没法本地重画", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val nb = runCatching {
                        org.fcitx.fcitx5.android.plugin.PluginCanvasDrawer.draw(
                            next, images ?: emptyMap()
                        )
                    }.getOrNull()
                    if (nb == null) {
                        Toast.makeText(context, R.string.plugin_text_to_file_failed, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    shown = nb
                    img.setImageBitmap(nb)
                    info.text = "${nb.width} × ${nb.height} px"
                    curIdx = ti
                    focusChip(ti)
                    /* 【点色块 = 记住选择】以前换主题只是本屏本地重画，关掉卡片下一次
                     * 又回到设置里那个旧主题（「设置没有被记忆」）。这里把选中的主题名
                     * 写回插件设置（spec.themeKey 由插件给，只有 manifest 声明过的键
                     * 在白名单里才写得进去），下次合成直接按它来，不用再点。 */
                    val tk = spec.optString("themeKey", "").trim()
                    if (tk.isNotEmpty() && tk in PluginHost.settingKeysOf(pluginId ?: "")) {
                        runCatching { PluginHost.setSetting(pluginId ?: "", tk, tn) }
                    }
                }
                chips.add(chip)
                row.addView(chip, android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ))
            }
            focusChip(curIdx)
            scroll.addView(row)
            root.addView(scroll)
        }
        /* 【主题之外的其他设置项也能在预览页记住】主题行只管底色；头像形状 /
         * 徽章色 / 多图铺排 / 互动行 / 时间行 / 翻译行 / 宽度 同样不该每次都回设置页
         * 去改。插件在 spec.settingChips 里给出要展示的项（key / label / options，
         * 选项写作 "value|显示名"），宿主渲染成一行行可点选项：点一下写回同名插件
         * 设置（走 settingKeysOf 白名单校验，同 applySettings），写完下次合成按新值。
         * 这些项没有预生成指令表，没法本地重画，所以只落盘并提示，不换当前这张图。 */
        val settingChips = spec?.optJSONArray("settingChips")
        if (settingChips != null && settingChips.length() > 0 && !pluginId.isNullOrEmpty()) {
            val pid = pluginId!!
            val allowed = PluginHost.settingKeysOf(pid)
            /* 【收进抽屉】每项一行的话，五六项设置就能把预览图整个顶出面板。
             * 改成一个默认收起的「⚙ 设置」抽屉：点开才占高度，收起时只占一行，
             * 预览图永远在按钮行上方留得住。抽屉内部限高可滚，项再多也不撑爆。 */
            val drawer = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.VERTICAL
            }
            val drawerBody = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                visibility = if (previewDrawerOpen) android.view.View.VISIBLE else android.view.View.GONE
            }
            var expanded = previewDrawerOpen
            // 【声明先于 toggle】toggle 的点击回调里要引用 bodyScroll，
            // Kotlin 局部变量必须先声明后捕获，否则编译报 Unresolved reference
            val bodyScroll = android.widget.ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
            }
            // 最多约三行的高度：项再多也在这里滚，不往上顶预览
            bodyScroll.layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(96)
            )
            bodyScroll.addView(drawerBody)
            bodyScroll.visibility = if (previewDrawerOpen) android.view.View.VISIBLE else android.view.View.GONE
            val toggle = android.widget.TextView(context).apply {
                text = if (previewDrawerOpen) "⚙ 设置 ▴" else "⚙ 设置 ▸"
                textSize = 12f
                setTextColor(theme.keyTextColor)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    expanded = !expanded
                    previewDrawerOpen = expanded
                    val vis = if (expanded) android.view.View.VISIBLE else android.view.View.GONE
                    drawerBody.visibility = vis
                    // ScrollView 本身是固定高度，必须一起藏，否则收起时仍占 96dp
                    bodyScroll.visibility = vis
                    text = if (expanded) "⚙ 设置 ▴" else "⚙ 设置 ▸"
                }
            }
            drawer.addView(toggle)
            drawer.addView(bodyScroll)
            root.addView(drawer)
            for (si in 0 until settingChips.length()) {
                val item = settingChips.optJSONObject(si) ?: continue
                val key = item.optString("key", "").trim()
                if (key.isEmpty() || key !in allowed) continue
                val label = item.optString("label", key).ifEmpty { key }
                val opts = item.optJSONArray("options") ?: continue
                if (opts.length() == 0) continue
                val vals = ArrayList<String>()
                val names = ArrayList<String>()
                for (oi in 0 until opts.length()) {
                    val rawOpt = opts.optString(oi, "")
                    val sp = rawOpt.indexOf('|')
                    if (sp > 0) {
                        vals.add(rawOpt.substring(0, sp))
                        names.add(rawOpt.substring(sp + 1).ifEmpty { rawOpt.substring(0, sp) })
                    } else if (rawOpt.isNotEmpty()) {
                        vals.add(rawOpt); names.add(rawOpt)
                    }
                }
                if (vals.isEmpty()) continue
                var curVal = PluginHost.settingOf(pid, key, PluginHost.settingDefaultOf(pid, key, vals[0]))
                val rowScroll = android.widget.HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                }
                val rowBox = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val tag = android.widget.TextView(context).apply {
                    text = label
                    textSize = 12f
                    setTextColor(theme.keyTextColor)
                    setPadding(dp(8), dp(4), dp(6), dp(4))
                }
                rowBox.addView(tag)
                val chipViews = ArrayList<android.widget.TextView>()
                fun refreshRow() {
                    chipViews.forEachIndexed { j, v ->
                        if (vals[j] == curVal) {
                            v.setTextColor(theme.genericActiveForegroundColor)
                            v.setBackgroundColor(theme.genericActiveBackgroundColor)
                        } else {
                            v.setTextColor(theme.keyTextColor)
                            v.setBackgroundColor(0)
                        }
                    }
                }
                for (vi in vals.indices) {
                    val vval = vals[vi]
                    val chip = android.widget.TextView(context).apply {
                        text = names[vi]
                        textSize = 12f
                        gravity = android.view.Gravity.CENTER
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                                setOnClickListener {
                                    if (vval == curVal) return@setOnClickListener
                                    curVal = vval
                                    runCatching { PluginHost.setSetting(pid, key, vval) }
                                    refreshRow()
                                    /* 【立刻生效】设置写完就请插件按新值重算一份指令表
                                     * （spec.recompose 是插件给的重合成 action，带了
                                     *  当前推文/作品的 id），宿主收到 canvasSpec 直接重画。
                                     * 没有 recompose 的老 spec 才退回「下次合成生效」。 */
                                    val rc = spec?.optJSONObject("recompose")
                                    if (rc != null) {
                                        Toast.makeText(context, "$label → ${names[vi]}", Toast.LENGTH_SHORT).show()
                                        handleAction(container, rc.toString())
                                    } else {
                                        Toast.makeText(context, "已记住：$label → ${names[vi]}（下次合成生效）", Toast.LENGTH_SHORT).show()
                                    }
                                }
                    }
                    chipViews.add(chip)
                    rowBox.addView(chip, android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    ))
                }
                refreshRow()
                rowScroll.addView(rowBox)
                drawerBody.addView(rowScroll)
            }
        }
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
                // 传当前显示的那张：换色后「发出」发出去的是换过色的图
                onConfirm(shown)
            }
        }
        bar.addView(cancel, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(confirm, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bar)
        container.addView(
            root,
            android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    /** 预览确认后：位图落盘，然后走与原来一致的「直插优先、失败分享」链路。 */
    private fun writePngAndCommit(bmp: Bitmap, file: java.io.File, mime: String) {
        val ok = runCatching {
            java.io.FileOutputStream(file).use { out ->
                // webp 预览版与正式落盘共用此函数：编码选择见 exportVia 落盘处的注释
                val cf = if (file.extension.equals("webp", true)) Bitmap.CompressFormat.WEBP
                         else Bitmap.CompressFormat.PNG
                bmp.compress(cf, if (file.extension.equals("webp", true)) 95 else 100, out)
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
         * 固定画面比例（高度 ÷ 宽度）。0 = 不锁，高度跟内容走。
         *
         * 【锁了比例就锁住画布】宽度照 style.width，高度 = 宽 × 本值，
         * 字装不下就缩字号（minReadableSize 是下限）。锁比例时 autoFit 失效——
         * 「跟内容收窄」和「按比例定死」是互斥的两件事。
         */
        val aspect: Float = 0f,
        /**
         * 不锁比例时的最大高宽比（高度 ÷ 宽度）。
         *
         * 【细条治理】宽度跟着内容收窄、高度由行数决定，两者不联动就会出
         * 400×6000 的竖条。这里给高度设一道比例闸：超了就缩字号重排，
         * 缩到可读下限还超才截断。2 是长图还能一眼看完的分界。
         */
        val maxAspect: Float = 2f,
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
         * 角度是不是插件**明确指定**的。
         *
         * 【为什么需要这个布尔】`gradientAngle = 90` 有两种可能：一是插件没传（默认值），
         * 二是插件就想 90°。这两者在气泡卡上画的不是同一根轴——官方预设是
         * `createLinearGradient(0,0,w,h)` 那条对角线，而 90° 是纯纵向。
         * 只看数值分不开，所以另立一面旗：没传就照官方对角线画，传了才按角度来。
         */
        val gradientAngleExplicit: Boolean = false,
        /**
         * 背景图文件。null = 没有背景图。
         *
         * 【不裁切】铺图走「等比缩到刚好放下」（contain），不是「填满画布再切掉多余」
         * （cover）。用户挑的是完整的照片/海报，被切掉边角等于换了张图。
         * 代价是比例不合时四周留底色——那也比丢内容好。
         */
        val bgImageFile: java.io.File? = null,
        /**
         * 圆形头像图（quote 语录卡）。null = 不画。
         *
         * 与 [bgImageFile] 的区别：背景图铺满整卡（contain），头像是左上角的
         * 一个圆（LyoSU/quote-api 的 avatar 列语义），文字右移让位。
         * 同一套安全校验：只收插件目录内的文件名（basename 收敛 + canRead）。
         *
         * 【只在 pngSpans 路径生效】单段文字路径（renderTextToPng 无 spans）不画头像：
         * 那条路的排版是「一段流式文字」，没有名字行也没有左列概念，硬塞一个圆
         * 只会让文字莫名其妙右移。头像的语义是「这条消息的发送者」，属于聊天记录
         * 形态（多段），所以只跟 spans 走。
         */
        val avatarFile: java.io.File? = null,
        /**
         * 文字头像：没有 [avatarFile] 时，用这个字符串的首字画在头像圆里。空 = 不画。
         *
         * 【为什么要这个】头像图要用户去相册挑一张才有，第一次用 quote 的人
         * 手里没有图——这时候整张语录卡是「纯文字 + 左边一块空白」，看起来像
         * 排版错了。用名字首字补上，形状和位置与图片头像完全一致，只是里面
         * 是字不是照片；等用户真去导了图，这里自动换成图，布局一点不用动。
         *
         * 首字取「一个字符」不是「一个字」：emoji 是代理对（两个 Char），
         * 按 Char 取会切出半个 emoji 画出方块。
         */
        val avatarText: String = "",
        /**
         * 文字头像的底色（#RRGGBB）。0 = 用 [bgColor] 反色。
         *
         * 【为什么让插件传】插件侧已有「名字 → 七色表」的稳定取色（同一名字
         * 永远同色）。宿主自己再算一遍就得在两处维护同一张表，色值迟早飘。
         */
        val avatarColor: Int = 0,
        /**
         * 文字头像的渐变终止色（#RRGGBB）。0 = 不渐变，用 [avatarColor] 平涂。
         *
         * 原项目 avatar.js 的头像圆是「上浅下深」的纵向双色，七组配对写在
         * accent-colors.js 里，且与名字色表**不是同一套**（名字 #ff8e86 对应
         * 头像 #ff885e→#ff516a）。宿主只拿到一个主色就只能自己压暗猜副色，
         * 猜出来的圆偏灰、跟原图放一起一眼能看出不是同一个。让插件把配对一起
         * 传来，两边就不用各维护一份色表。
         */
        val avatarColor2: Int = 0,
        /**
         * 右上角头衔（badge）：一句话的标签，如「东坡居士」「半山」。空 = 不画。
         *
         * 【为什么要有它】语录卡只有「名字 + 正文」的时候，读者分不清这是引用还是
         * 作者自称；补一个头衔就等于补上一行「他当时是什么身份」。位置订在名字行
         * 的最右端（不是单独一行），因为语录卡高度本来就随正文长，多一行空行
         * 会把短句撑成方片。
         *
         * 【宽度的账怎么算】头衔只占名字那一行，正文照旧可以铺满 contentW。
         * 所以量宽时是 `max(正文最宽行, 名字宽 + 间隙 + 头衔宽, 最小宽)`，
         * 不是把正文可用宽减掉头衔——减了会让长文凭空多折一行。
         */
        val badge: String = "",
        /** 头衔底色（#RRGGBB）。0 = 跟名字同色（名字段自带的那一色）。 */
        val badgeColor: Int = 0,
        /** 头衔底色的渐变终止色。0 = 平涂 [badgeColor]。 */
        val badgeColor2: Int = 0,
        /**
         * 九宫格画框：插件目录里的一张 `.9.png`。null = 不用画框。
         *
         * 【为什么是「画框」而不是「背景图」】背景图走 contain（等比缩到刚好放下、
         * 四周留底色），因为它是用户挑的一整张照片；画框的语义正好相反——它必须
         * 铺满整个卡片、只把中间那条带子拉长，四角花纹原地不动。两者的缩放规则
         * 互斥，所以是两个字段，不是同一个字段的两种模式。
         */
        val frameFile: java.io.File? = null,
        /** 逐行颜色段。非空时按段绘制（每段一色），忽略 textGradient 的全局字渐变。 */
        val spans: List<PngSpan> = emptyList(),
        /**
         * 气泡模式：按 LyoSU/quote-api 的 glass 预设画「墙 + 气泡 + 尾巴 + 头像列」。
         *
         * 【为什么是一个开关而不是一堆参数】原项目的全部设计 token（radius 25 /
         * inset 16 / tailSize 14 / avatar 50 / avatarGap 10 / shadowPad 12 /
         * shadowPadTop 4 / name 20 / stackTight 14）都是「24px 正文基准」的逻辑值，
         * 靠一个 scale 统一缩放。这里同样只认 textSize：k = textSize / 24，
         * 全部尺寸由 k 折算。插件多传十个数字只会让两边慢慢飘。
         *
         * 【开了它，padding 与 lineSpacing 就不再生效】气泡有自己的 inset（16k）
         * 与原项目固定的 lineHeight（1.2em）。如果还让 pngPadding=56 参与，卡片
         * 会比原项目胖一圈——"照原项目画" 的前提就是这些值不被外部覆盖。
         */
        val bubble: Boolean = false,
        /**
         * 是否画「墙」（气泡外那一整片暗色渐变底）。
         *
         * 【为什么要能关掉】墙是原项目「聊天截图」形态的一部分——它假定这张图
         * 是铺在某个界面里的。但语录卡常被直接贴到别处（聊天、文档、白底页面），
         * 那片墙就成了一个突兀的长方块：白白多占一大圈，还自带一个跟目标页面
         * 毫不相干的底色。关掉之后画布保留透明，只剩气泡和头像，贴到哪都融得进去。
         *
         * 传 `pngWall = off/false/0` 关闭；默认开，保持老插件的样子不变。
         */
        val wall: Boolean = true,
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
                // 【可读下限要跟着画布缩放】minReadableSize 是「再小就认不清」的物理底线，
                // 它取决于字号相对画布的比例，不是绝对像素。1080 宽下 18px 尚可辨认，
                // 但同一个 18px 放到 320 宽的小卡片上就是巨字，放到 2160 宽的大图上
                // 又几乎看不见。按宽度等比缩放，才能让「可读」在任何宽度下同义。
                val readable = (d.minReadableSize * width / 1080f).coerceIn(8f, 40f)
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
                    minReadableSize = o.optDouble("pngMinReadableSize", readable.toDouble())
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
                    // 固定比例：0/缺省 = 不锁。
                    //
                    // 【顺序不能反】必须先把「没设/≤0」判成 0，再做区间钳制。
                    // 早先写成 `optDouble(...,0.0).coerceIn(0.2f, 5f) ?: 0f`：
                    // 没传时拿到 0，钳制把它抬到 0.2 —— 于是每张图都被当成
                    // 「锁 0.2」处理，高度 = 宽 × 0.2，成品全成了超宽横条。
                    // 钳制只该约束「真的设了比例」的那一侧。
                    aspect = o.optDouble("pngAspect", 0.0).toFloat()
                        .takeIf { it.isFinite() && it > 0f }?.coerceIn(0.2f, 5f) ?: 0f,
                    maxAspect = o.optDouble("pngMaxAspect", 2.0).toFloat()
                        .takeIf { it.isFinite() && it > 0f }?.coerceIn(0.5f, 12f) ?: 2f,
                    bgGradient = gradient("pngBgGradient"),
                    textGradient = gradient("pngTextGradient"),
                    // 角度不做 0..360 归一：负数与 450° 在三角函数里本来就等价，
                    // 归一化只是多一次运算。只挡掉 NaN/Infinity 这种会把 shader 搞崩的值。
                    gradientAngle = o.optDouble("pngGradientAngle", 90.0)
                        .toFloat().takeIf { it.isFinite() } ?: 90f,
                    // 插件是不是明确指定了角度：JSON 里有没有这个键。没有就走气泡卡
                    // 的官方对角线渐变，有才按角度画（见 gradientAngleExplicit 的注释）。
                    gradientAngleExplicit = o.has("pngGradientAngle"),
                    bgImageFile = imageFile("pngBgImage"),
                    avatarFile = imageFile("pngAvatar"),
                    // 文字头像兜底：只在没导图时才用。首字在这里只做 trim，
                    // 真正切首字在绘制处做（那里才知道要不要按码点切）。
                    avatarText = o.optString("pngAvatarText", "").trim(),
                    // 0 = 未指定，绘制时按底色反色算
                    avatarColor = color("pngAvatarColor", 0),
                    /* 文字头像的渐变终止色（#RRGGBB）。0 = 不渐变，用 avatarColor 平涂。
                     *
                     * 【为什么要第二个色】原项目 avatar.js 的头像是一个上浅下深的
                     * 纵向双色圆，七组配对写死在 accent-colors.js 里，且**与名字色
                     * 表不是同一套**（名字 #ff8e86 对头像 #ff885e→#ff516a）。
                     * 宿主只拿到一个主色就只能自己压暗一档猜副色——猜出来的圆偏灰，
                     * 跟原图放在一起一眼能看出不是同一个。让插件把配对一起传来，
                     * 宿主就不用再猜（那张表已经在插件侧，重复维护迟早会飘）。
                     */
                    avatarColor2 = color("pngAvatarColor2", 0),
                    /* 右上角头衔：文字 + 一对底色。三个都是可选，全缺省就什么都不画。
                     *
                     * 【为什么底色要一对】头衔在一个小圆角块里，平涂一个色会显得比气泡
                     * 「闷」；官方 badge 是同一色相上浅下深的短渐变。给一对色，插件那边
                     * 直接复用名字七色表里的搭配，宿主不再自己压暗猜。
                     */
                    badge = o.optString("pngBadge", "").trim(),
                    badgeColor = color("pngBadgeColor", 0),
                    badgeColor2 = color("pngBadgeColor2", 0),
                    frameFile = imageFile("pngFrame"),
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
                    // 气泡模式：传 pngBubble=on/true/1 打开。默认关——老插件的卡片
                    // 是「纯色底 + 文字」，突然多出气泡和头像列会把它挤变形。
                    bubble = when (o.optString("pngBubble", "off").lowercase()) {
                        "on", "true", "1", "yes" -> true
                        else -> false
                    },
                    // 墙（气泡外那层暗底）：传 pngWall=off/false/0 关掉，画布留透明。
                    // 不传就保持开——老插件的图一直是带墙的，不能悄悄换样子。
                    wall = when (o.optString("pngWall", "on").lowercase()) {
                        "off", "false", "0", "no" -> false
                        else -> true
                    },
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
        // 【画框先解析，因为它决定留白】点九图右侧、下侧的黑标记写着「作者建议的内容内缩」，
// 但那只作参考：这套素材给的 36，而它的角花一直画到 105px。按 36 排版，
// 第一个字就会压在角花上。真正的硬约束是「不可拉伸边带有多宽」——
// 边带是 1:1 不缩放的死区，文字进去了就是压花纹。所以用 contentInset。
// 与用户的 pngPadding 取大：用户想留更多白听用户的；留得比花纹还少听画框的。
val frame = style.frameFile?.let { parseNineSlice(it) }
        val pad = if (frame != null) maxOf(style.padding, frame.contentInset) else style.padding
        val canvasWidth = bgBitmap?.width ?: style.width
        val maxTextWidth = (canvasWidth - pad * 2).coerceAtLeast(1)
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
        // 【有画框同理】画框是「一圈花纹 + 中间一片底」，收窄到只剩花纹宽度时
        // 角花会互相挤住，看起来像两道框叠在一起。画框也必须有最小宽度：
        // 至少装得下左右两条边（这是 NineSlice.minWidth 的物理含义）。
        val fittedWidth0 = if (bgBitmap != null || !style.autoFit || style.aspect > 0f) canvasWidth else {
            (measured + pad * 2 + FIT_SLACK).coerceIn(
                minOf(maxOf(fitFloor, frame?.minWidth ?: 0), canvasWidth),
                canvasWidth
            )
        }
        // 【细条治理：宽度要为将来的高度负责】
        //
        // 上面算出的宽度只考虑了「最长一行有多宽」，完全没考虑「这张图将有多高」。
        // 于是「很多行短句」的内容（诗歌、清单、逐行换行的文案）会得到一条
        // 400 多宽、六千多高的竖条——宽度小是因为每行就几个字，高度大是因为行多。
        // 这两件事在收窄这一步被割裂计算了，成品就成了不利阅读的细条。
        //
        // 修法：先按原宽度探一次高度，若高宽比会超过 style.maxAspect（默认 2，即 1:2），
        // 就把画布加宽到「高度 ÷ 上限比例」所需的最小宽度。
        // 加宽在这里是安全的——内容是逐行换行的短句，加宽不会改变行数
        // （最长行 + 留白仍在），画布变宽只是左右留白多一些，成品从细条变成正常竖版。
        // 加宽仍不够（行实在太多），才交给下面的缩字号/截断兜底去处理。
        val fittedWidth = if (fittedWidth0 >= canvasWidth) fittedWidth0 else {
            val probeH = buildTextLayout(
                text, paint, (fittedWidth0 - pad * 2).coerceAtLeast(1),
                style.lineSpacing, style.alignCenter
            ).height
            val needW = ((probeH + pad * 2) / style.maxAspect).toInt()
            if (needW > fittedWidth0) {
                (needW + pad * 2 + FIT_SLACK).coerceIn(fittedWidth0, canvasWidth)
            } else fittedWidth0
        }
        val textWidth = (fittedWidth - pad * 2).coerceAtLeast(1)
        // 尺寸变了就要重排——收窄后换行位置完全不同，直接复用会切错行
        var layout = if (textWidth == maxTextWidth) firstLayout
        else buildTextLayout(text, paint, textWidth, style.lineSpacing, style.alignCenter)
        // 高度上限：没背景图时 maxHeight 是硬顶；有背景图时至少要装得下整张图，
        // 否则「不裁切」就成了空话。
        //
        // 【比例也要卡，不能只卡绝对值】maxHeight 默认是「满宽 × 6」这个
        // 与画布宽度无关的绝对值。宽度一旦被收窄（短句小卡片、或 fitFloor 抬高），
        // 就出现「400 宽却允许 6480 高」的错配，成品仍是超长条。
        // 这里再加一道 `fittedWidth × style.maxAspect` 的闸，两个上限取小的那个：
        // 绝对值管「再长下游预览会崩」，比例管「再长就不好看了」。
        // 背景图高度仍用 maxOf 兜在外面——图是用户选的，必须装得下。
        val heightCap = maxOf(
            if (style.aspect > 0f) (fittedWidth * style.aspect).toInt()
            else minOf(style.maxHeight, (fittedWidth * style.maxAspect).toInt()),
            bgBitmap?.height ?: 0
        )
        // 缩字号重排：每轮按「还差多少高度」等比缩，最多几轮就该收敛
        var guard = 0
        while (
            layout.height + pad * 2 > heightCap &&
            paint.textSize > style.minReadableSize &&
            guard < 8
        ) {
            val inner = (heightCap - pad * 2).toFloat()
            val next = (paint.textSize * inner / layout.height * 0.98f)
                .coerceAtLeast(style.minReadableSize)
            if (next >= paint.textSize) break
            paint.textSize = next
            layout = buildTextLayout(text, paint, textWidth, style.lineSpacing, style.alignCenter)
            guard++
        }
        // 缩到可读下限还装不下：只保留装得下的行，尾部补省略号并明确告诉用户
        var truncated = false
        if (layout.height + pad * 2 > heightCap) {
            val maxTextH = heightCap - pad * 2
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
        val textHeight = (layout.height + pad * 2)
            .coerceIn(style.minHeight, heightCap)
        // 【锁比例时高度定死】heightCap 已经是「宽 × 比例」，直接用，不再跟着内容缩——
        // 否则「1:1」在短句上会出一个 1080×200 的扁条，锁比例就白锁了。
        val fixedHeight = if (style.aspect > 0f) heightCap else textHeight
        // 画框是「必须铺满」的，所以有画框时画布不能再跟着文字收窄——一收窄，
        // 花纹边就得压缩，那是画框最不能接受的事。
        val height = maxOf(fixedHeight, bgBitmap?.height ?: 0, frame?.minHeight ?: 0)
        val bmp = drawLayoutToBitmap(layout, fittedWidth, height, pad, style, bgBitmap, frame)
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
    /**
     * 把 [ranges] 里的颜色/渐变/Markdown 样式挂到 [ss] 上。
     *
     * 【为什么单独抽出来】「单卡片」与「气泡卡」两条绘制路径挂的是同一套样式，
     * 早先这段是 renderSpansToPng 里的内联循环；气泡路径要复用，复制一遍等于
     * 埋一处「两边迟早不一致」。`layout` 只被渐变轴用到（取该段的纵向包围盒）。
     */
    private fun applySpanStyles(
        ss: android.text.SpannableString,
        ranges: List<Pair<IntRange, PngSpan>>,
        layout: StaticLayout,
        textWidth: Float,
        style: PngStyle,
    ) {
        for ((rng, span) in ranges) {
            if (rng.isEmpty()) continue
            val g = span.grad
            val c = span.color
            if (g != null) {
                // 渐变轴：该段自己的纵向包围盒，段内一条连续过渡
                val top = layout.getLineTop(layout.getLineForOffset(rng.first)).toFloat()
                val bottom = layout.getLineBottom(layout.getLineForOffset(rng.last)).toFloat()
                val shader = runCatching {
                    gradientShader(g, textWidth, (bottom - top).coerceAtLeast(1f), style.gradientAngle)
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
                val styleType = when {
                    span.bold && span.italic -> Typeface.BOLD_ITALIC
                    span.bold -> Typeface.BOLD
                    else -> Typeface.ITALIC
                }
                ss.setSpan(android.text.style.StyleSpan(styleType), rng.first, rng.last + 1,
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
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 气泡卡（LyoSU/quote-api glass 预设）
    // ═══════════════════════════════════════════════════════════════════════
    //
    // 原项目的所有设计 token 都是「24px 正文基准」的逻辑 px，由 scale 统一放大。
    // 这里保持同一套账：k = textSize / 24，下面的常量全部 = 原值 × k。
    // 好处是插件只传一个字（pngTextSize），十来个尺寸自动成比例，不会互相飘。
    //
    // 尺寸的推导链（与 composer.js 完全一致）：
    //   chrome   = avatar 50 + avatarGap 10 + inset.x*2 32 + shadowPad 12 = 104
    //   textMax  = width - chrome*k
    //   bubbleW  = max(正文最宽行, 名字宽, minWidth) + inset*2
    //   bubbleH  = inset + nameCap + stackTight + 正文可见高 + inset
    //   totalW   = (avatar + avatarGap)*k + bubbleW + shadowPad*k
    //   totalH   = shadowPadTop*k + max(bubbleH, avatarH) + shadowPad*k
    //   avatarY  = totalH - shadowPad*k - avatar*k - 2k      ← 头像底对齐气泡底
    //
    // 【正文可见高】不是 StaticLayout 的高度，而是「(行数-1)*1.2em + 大写高」：
    // 原项目的文字画布按 cap 线/基线裁过（canvas-utils setOptical），末行的
    // descent 是悬空留白，不算进可见高度。用 layout.height 会让气泡底部多出
    // 一条 descender 的空。

    /** 气泡卡：墙 + 气泡（含左下尾巴）+ 玻璃边 + 头像列 + 名字/正文。 */
    private fun renderBubbleCard(style: PngStyle): Bitmap? {
        val segs = style.spans.filter { it.text.isNotEmpty() }
        if (segs.isEmpty()) return null
        // 名字行：插件约定「粗体段打头，跟着一个纯换行段」。没有粗体段 = 无名卡。
        val nameSpan = segs.first().takeIf { it.bold && segs.size >= 2 }
        val bodyFrom = if (nameSpan != null) 1 else 0
        val nameText = nameSpan?.text?.trim().orEmpty()

        // 正文：拼成一段，同时记住每段的字符区间（颜色要按段上）。
        val bodyBuf = StringBuilder()
        val bodyRanges = ArrayList<Pair<IntRange, PngSpan>>()
        for (i in bodyFrom until segs.size) {
            val sp = segs[i]
            var t = sp.text
            if (bodyBuf.isEmpty()) t = t.trimStart('\n', ' ', '\t')
            val st = bodyBuf.length
            bodyBuf.append(t)
            if (t.isNotEmpty()) bodyRanges.add((st until bodyBuf.length) to sp)
        }
        val bodyText = bodyBuf.toString().trimEnd('\n', ' ', '\t')
        if (bodyText.isEmpty() && nameText.isEmpty()) return null

        val k = style.textSize / 24f
        val radius = 25f * k
        val inset = 16f * k
        val glass = 2f * k
        val tailSize = 14f * k
        val avatarSide = 50f * k
        val avatarGap = 10f * k
        val shadowPad = 12f * k
        val shadowPadTop = 4f * k
        val stackTight = 14f * k
        val nameSize = 20f * k
        val lineH = style.textSize * 1.2f
        val minBubbleW = 100f * k

        val bodyPaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = style.textSize
            color = style.textColor
            typeface = Typeface.DEFAULT
        }
        val bodyCap = capHeightOf(bodyPaint)
        val bodyFm = bodyPaint.fontMetrics
        // 让 StaticLayout 的行距正好等于 1.2em：行高 = (descent-ascent)*mult
        val oneLine = (bodyFm.descent - bodyFm.ascent).coerceAtLeast(1f)
        val lineMult = lineH / oneLine

        val namePaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = nameSize
            color = style.textColor
            typeface = Typeface.DEFAULT_BOLD
            /* 【不要再加 isFakeBoldText】DEFAULT_BOLD 已经是字体的粗体字面（700 上下），
             * 再叠一层假粗会在笔画边缘横向加描边——中文尤其明显，横画被填成一坨、
             * 小字糊成墨块。原项目名字行只到 700，没有第二层加粗；早先两者叠用，
             * 出来就是「名字比正文胖一圈」。 */
        }
        val nameCap = capHeightOf(namePaint)
        val nameFm = namePaint.fontMetrics
        // ── 头衔（tag）：名字行最右端的小药丸 ────────────────────────────
        // 【照原项目的 drawTag 来，不自己设计】
        // 原项目（composer.js / drawTag）只有下面这一种画法，参数全部来自
        // styles.js 的 tag 段与 fonts.micro：
        //   字号   = fonts.micro = 15（名字 20 的 0.75 倍，不是 0.8）
        //   字重   = 常规 —— drawLabel 没传 bold，头衔从不加粗
        //   底色   = 强调色本身，globalAlpha = tag.tint = 0.15，平涂
        //   文字色 = 同一个强调色（不按底色明暗翻转成黑/白）
        //   胶囊   = 圆角取 h/2，padX 8 / padY 4
        //   无角色色（member）→ 不画块，只有 microAlpha 0.65 的灰字
        // 之前这里是自己发挥的：0.8 倍粗体、纵向渐变、按亮度切黑白字，
        // 出来像另一个 App 的徽章。现在逐项对齐。
        val badgeText = style.badge
        val badgePaint = if (badgeText.isNotEmpty()) TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = 15f * k
            /* 常规字重：原项目 drawLabel(text, size, color) 没有 bold 选项，
             * 头衔是全卡片最轻的一级信息，权重靠颜色区分而不是靠加粗。 */
            typeface = Typeface.DEFAULT
            color = style.textColor
        } else null
        val badgePadX = 8f * k
        val badgePadY = 4f * k
        val badgeGap = 8f * k           // sp.inline = 8
        // 有角色色才有药丸；没有角色色时只是个纯文字标签，不占左右 padding
        val badgeIsPill = style.badgeColor != 0
        val badgeW = badgePaint?.let {
            val tw = it.measureText(badgeText)
            if (badgeIsPill) Math.ceil((tw + badgePadX * 2).toDouble()).toFloat() else tw
        } ?: 0f
        // 原项目用 optical 裁掉上下留白：h = 字体盒高 − (ascent−cap) − descent + 2·padY
        //                        = cap 高 + 2·padY
        val badgeH = badgePaint?.let {
            capHeightOf(it) + (if (badgeIsPill) badgePadY * 2 else 0f)
        } ?: 0f


        // ── 量宽：可用宽 = width - chrome ──────────────────────────────────
        // 【单位】chrome 是「24px 基准」的逻辑值，而 style.width 记的是原项目的
        // outerWidth（同样是逻辑 px，传 800 就是 800 逻辑）。两者同量纲，所以
        // 必须先减再乘 k。旧写法把 chrome 先乘 k 再减，等于把文字预算砍到
        // 1/k 宽（800-147=653 而不是 (800-104)*1.417=986），同一句话会多折
        // 两行、卡片被挤高——这就是「预览和运行不是同一个」的直接来源。
        val chromeLogical = 50f + 10f + 16f * 2 + 12f
        val textMax = ((style.width - chromeLogical) * k).coerceAtLeast(style.textSize * 2f)
        val probeLayout = if (bodyText.isNotEmpty())
            buildTextLayout(bodyText, bodyPaint, textMax.toInt(), lineMult, false) else null
        val bodyW = probeLayout?.let { lay ->
            (0 until lay.lineCount).maxOfOrNull { lay.getLineWidth(it) } ?: 0f
        } ?: 0f
        val nameW = if (nameText.isNotEmpty()) namePaint.measureText(nameText) else 0f
        // 名字行要装下「名字 + 间隔 + 头衔」三样，所以这一行的宽度单独算，
        // 再和正文最宽行、最小宽取大。**不从正文预算里扣头衔**：正文铺满
        // contentW 是正常的，头衔只跟名字挤在同一行末尾。
        val nameRowW = if (badgePaint != null && nameText.isNotEmpty()) {
            nameW + badgeGap + badgeW
        } else maxOf(nameW, badgeW)
        val contentW = maxOf(bodyW, nameRowW, minBubbleW - inset * 2).coerceAtLeast(1f)
        val bubbleW = contentW + inset * 2

        val textBlockH = if (probeLayout != null && bodyText.isNotEmpty()) {
            (probeLayout.lineCount - 1) * lineH + bodyCap
        } else 0f
        // 名字行高 = max(名字 cap, 头衔块高)。
        // 【为什么取大而不相加】头衔是「挂在名字那一行右端」的小药丸，不是第二行；
        // 两者高度差不多时取大即可。头衔块略高时（小屏大字号下会出现）以它为准，
        // 否则正文会压住药丸的下半截。
        val nameRowH = maxOf(nameCap, badgeH)
        /* 【名字块高度只能算一次，两处共用】「名字行 + 与正文的间隔」这段高度，
         * 气泡高度和正文首行基线**必须用同一个值**。早先气泡高度里写成
         * `if (有名字或头衔) nameRowH + stackTight else 0f`，而基线写成无条件的
         * `nameRowH + stackTight`——无名卡（只写正文、不写「名字:」）时，气泡
         * 不预留这一行，基线却照样往下顶 28k，正文整个被推到气泡下缘之外，
         * 再被画布裁掉半截。表现就是「气泡是空的，字掉在下面」。
         * 现在把这段高度提成一个变量，两边都读它，不会再各算各的。 */
        val nameBlockH = if (nameText.isNotEmpty() || badgePaint != null) nameRowH + stackTight else 0f
        val bubbleH = inset + nameBlockH + textBlockH + inset

        // ── 卡片尺寸（composer.js 的 measure/place）────────────────────────
        // 【outerPad：整卡四周的外留白】原账里左边靠 bubbleX（头像列 60k）、
        // 上 4k、右/下 12k——这个 12k 是给「墙 + 阴影」准备的，wall 关掉后
        // 气泡和尾巴就几乎贴着画布边，贴到白底文档里会显得顶死了。
        // 统一加一圈 outerPad（20k）：四边等距、随字号缩放，wall 开时只是
        // 让底色板略宽一圈（视觉无伤），wall 关时是实打实的透明留白。
        val outerPad = 20f * k
        // 底部额外加大：气泡尾巴向下凸、头像底对齐气泡底，视觉重心本来就压在
        // 下缘，同值留白看着比顶部挤。底部给 outerPad 的两倍。
        val bottomPad = outerPad * 2f
        val bubbleX = outerPad + avatarSide + avatarGap
        val bubbleY = outerPad + shadowPadTop
        val avatarH = avatarSide + 2f * k
        val totalW = bubbleX + bubbleW + shadowPad + outerPad
        val totalH = bubbleY + maxOf(bubbleH, avatarH) + shadowPad + bottomPad
        val avatarY = maxOf(outerPad, totalH - shadowPad - bottomPad - avatarSide - 2f * k)

        val w = totalW.toInt().coerceAtLeast(1)
        val h = totalH.toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) ?: return null
        val canvas = Canvas(bmp)

        // 气泡两色：插件传 pngBgGradient（原项目的 backgroundColor one/two）。
        val (one, two) = style.bgGradient ?: (style.bgColor to style.bgColor)

        // ── ① 墙：从气泡色推导的暗色 + 四点自由渐变（5%）─────────────────
        //
        // 【墙可以关】pngWall=off 时整片底都不画，画布保持全透明。此时阴影、
        // 玻璃边、气泡、头像照旧——「透明」指的是气泡**外面**那块地方，
        // 不是把气泡也做成半透明。这样才能把语录卡贴到任意背景上，
        // 而不是永远带一块跟目标页面无关的深色板。
        if (style.wall) {
            drawBubbleWall(canvas, bmp, w, h, one)
        }

        // ── ② 气泡路径（含左下尾巴的贝塞尔角变形）────────────────────────
        val path = bubblePath(bubbleW, bubbleH, radius, tailSize)
        val m = android.graphics.Matrix().apply { setTranslate(bubbleX, bubbleY) }
        path.transform(m)

        // 投影：黑色 24%、模糊 6k、下移 2k
        run {
            val shadowPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.argb(61, 0, 0, 0)   // 0.24
                maskFilter = android.graphics.BlurMaskFilter(
                    (6f * k).coerceAtLeast(0.1f), android.graphics.BlurMaskFilter.Blur.NORMAL
                )
            }
            canvas.save()
            canvas.translate(0f, 2f * k)
            canvas.drawPath(path, shadowPaint)
            canvas.restore()
        }

        // 填充：默认照官方 createLinearGradient(0,0,bubbleW,bubbleH) 的**对角线**过渡
        // （上左暗 → 下右亮，肉眼看是斜的）。如果插件显式传了 pngGradientAngle，
        // 就按那个角度走——两者不是一回事，所以用「有没有传」来区分，不能用
        // 角度值本身判断（90 既是默认值，也是一个合法的显式角度）。
        run {
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.shader = if (style.gradientAngleExplicit) {
                // 【不能直接调 gradientShader】那个函数把渐变中心算在 (w/2, h/2)，
                // 即画布左上角起算；而气泡是平移到 (bubbleX, bubbleY) 画的，
                // 直接用会让渐变轴整体左移上移一段。这里加上偏移量重算一遍。
                val rad = Math.toRadians(style.gradientAngle.toDouble())
                val dx = Math.cos(rad).toFloat()
                val dy = Math.sin(rad).toFloat()
                val half = (Math.abs(dx) * bubbleW + Math.abs(dy) * bubbleH) / 2f
                val cx = bubbleX + bubbleW / 2f
                val cy = bubbleY + bubbleH / 2f
                android.graphics.LinearGradient(
                    cx - dx * half, cy - dy * half,
                    cx + dx * half, cy + dy * half,
                    one, two, android.graphics.Shader.TileMode.CLAMP
                )
            } else {
                android.graphics.LinearGradient(
                    bubbleX, bubbleY, bubbleX + bubbleW, bubbleY + bubbleH, one, two,
                    android.graphics.Shader.TileMode.CLAMP
                )
            }
            canvas.drawPath(path, paint)
        }

        // ── ③ sheen：暗气泡顶部一道 5% 白，到 0.6 高度归零（亮气泡不画） ──
        if (!isLightColor(one)) {
            canvas.save()
            canvas.clipPath(path)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.shader = android.graphics.LinearGradient(
                bubbleX, bubbleY, bubbleX, bubbleY + bubbleH * 0.6f,
                android.graphics.Color.argb(13, 255, 255, 255),   // 0.05
                android.graphics.Color.argb(0, 255, 255, 255),
                android.graphics.Shader.TileMode.CLAMP
            )
            canvas.drawRect(bubbleX, bubbleY, bubbleX + bubbleW, bubbleY + bubbleH, paint)
            canvas.restore()
        }

        // ── ④ 名字 + 正文（在玻璃边之下画，边压在内容上）──────────────────
        val textX = bubbleX + inset
        canvas.save()
        canvas.translate(textX, 0f)
        if (nameText.isNotEmpty()) {
            /* 【名字要跟着整行居中，不是贴上缘】原项目里名字和头衔同在一个 row，
             * 那个 row 的 align 按「头衔是不是药丸」取 center/end，而这个 align 会
             * 施加到 row 的**所有**子节点上——名字也算。药丸（cap+2·padY ≈ 18.7k）
             * 比名字的 cap（≈14.3k）高，所以整行高由药丸决定，名字被下推
             * (nameRowH − nameCap)/2。早先我把名字钉在 inset+nameCap，比原图高
             * 约 2k，凑近看名字和头衔的基线不在一条水平线上。
             * 没有头衔时 nameRowH == nameCap，这个偏移是 0，与原来一致。 */
            val baseline = bubbleY + inset + (nameRowH - nameCap) / 2f + nameCap
            val p = android.graphics.Paint(namePaint).apply {
                color = nameSpan?.color ?: style.textColor
            }
            /* 【名字不要横向渐变】原项目在名字上叠了一层 gradientTint(color →
             * colorLuminance(+0.25))，那是给「大标题」用的：字号够大时能看出
             * 从左到右的明暗过渡。语录卡的名字只有 20k（正文的 0.83 倍），
             * 这么短的一行里塞渐变，肉眼只会读成「右边发白发脏」，而且和右边
             * 同色的头衔药丸一比，像是两套配色。现在名字平涂，颜色由插件给，
             * 渐变交给整张卡片（墙 + 气泡），分工清楚。 */
            canvas.drawText(nameText, 0f, baseline, p)
        }
        // 头衔：名字行最右端的小药丸。先画块再画字，字压在块上。
        //
        // 【为什么对齐到 contentW 右端而不是气泡内边】contentW 是「正文装得下的宽度」，
        // 卡片就是按它撑出来的；对齐到气泡内边（contentW + inset）会让头衔比正文
        // 右出一截，短正文时尤其明显——眼睛会看到一颗孤零零的方块挂在右边。
        //
        // 【画法逐项照原项目 drawTag】
        //   块 = 强调色 itself，整块 globalAlpha 0.15（样式里的 tag.tint），平涂圆角 h/2
        //   字 = 同一个强调色，常规字重，基线压在 padY + capHeight
        // 没有强调色（member 一类没有角色）时不画块，只留 0.65 透明度的灰字。
        // 早先这里是自绘的纵向渐变块 + 按亮度切黑/白字，跟原项目根本不是一个东西。
        if (badgePaint != null) {
            val accent = style.badgeColor
            val bCap = capHeightOf(badgePaint)
            if (accent != 0) {
                // 胶囊底色：强调色原样，靠整体 alpha 压到 15%——
                // 不是「把强调色调暗」，两者在深色卡片上差别很明显：
                // 调暗会得到一块灰，压 alpha 得到的是一层带色的薄雾。
                val bx = (contentW - badgeW).coerceAtLeast(0f)
                val by = bubbleY + inset + nameCap / 2f - badgeH / 2f
                val rr = badgeH / 2f
                val rp = android.graphics.Path().apply {
                    addRoundRect(bx, by, bx + badgeW, by + badgeH, rr, rr,
                        android.graphics.Path.Direction.CW)
                }
                val bp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = accent
                    alpha = Math.round(0.15f * 255f)   // tag.tint
                }
                canvas.drawPath(rp, bp)
                val np = android.graphics.Paint(badgePaint).apply { color = accent }
                canvas.drawText(badgeText, bx + badgePadX, by + badgePadY + bCap, np)
            } else {
                /* 无角色色：原项目走 drawLabel(text, micro, textColor, {alpha: microAlpha})，
                 * 没有块、没有 padding，只有一行比正文更淡的字。 */
                val bx = (contentW - badgeW).coerceAtLeast(0f)
                val by = bubbleY + inset + nameCap / 2f - badgeH / 2f
                val np = android.graphics.Paint(badgePaint).apply {
                    color = style.textColor
                    alpha = Math.round(0.65f * 255f)   // microAlpha
                }
                canvas.drawText(badgeText, bx, by + bCap, np)
            }
        }
        if (probeLayout != null && bodyText.isNotEmpty()) {
            val ss = android.text.SpannableString(bodyText)
            for ((rng, sp) in bodyRanges) {
                val a = rng.first.coerceIn(0, ss.length)
                val b = (rng.last + 1).coerceIn(0, ss.length)
                if (b <= a) continue
                val col = sp.color ?: sp.grad?.first
                if (col != null) {
                    ss.setSpan(
                        android.text.style.ForegroundColorSpan(col), a, b,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                if (sp.bold || sp.italic) {
                    ss.setSpan(
                        android.text.style.StyleSpan(
                            when {
                                sp.bold && sp.italic -> Typeface.BOLD_ITALIC
                                sp.bold -> Typeface.BOLD
                                else -> Typeface.ITALIC
                            }
                        ), a, b, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            /* 【宽度必须向上取整，不能截断】contentW 是浮点最大值（= 最宽那行的宽度）。
             * 下面按这个宽度重新排版时，若把 .toInt() 截断，可用宽就比最宽行少不到 1px，
             * 末一个字被挤到下一行 —— 卡片高度是按 probe 的行数算的，于是最后一行
             * 落在气泡外，被画布裁掉半截。这正是「有概率错位」：只在行宽刚好贴着
             * contentW 的整数边界时出现，换一段文字就不复现。向上取整即可保证
             * 「重新排版的行数 ≤ probe 的行数」。 */
            val lay = buildTextLayout(ss, bodyPaint, (contentW + 0.999f).toInt().coerceAtLeast(1), lineMult, false)
            // 首行基线落在「名字块高 + 正文 cap 高」。nameBlockH 与气泡高度用的是
            // 同一个变量（见上面的定义）：无名卡时它是 0，正文就贴着气泡上内边，
            // 不会再有「字跑到气泡外」的错位。
            val wantBaseline = bubbleY + inset + nameBlockH + bodyCap
            val dy = wantBaseline - lay.getLineBaseline(0)
            canvas.translate(0f, dy)
            lay.draw(canvas)
        }
        canvas.restore()

        // ── ⑤ 玻璃边：等细边 + 左上高光唇 + 右下反光，全裁在路径内 ────────
        drawBubbleGlass(canvas, path, bubbleW, bubbleH, bubbleX, bubbleY, radius, glass, isLightColor(one))

        // ── ⑥ 头像：最后画，压住尾巴尖（这就是「连在一起」的来源）────────
        val hasAvatar = style.avatarFile != null || style.avatarText.isNotEmpty()
        if (hasAvatar) {
            drawBubbleAvatar(canvas, style, avatarSide, avatarY, outerPad)
        }
        return bmp
    }

    /** 大写字母高（cap height）：原项目用 'H' 的 actualBoundingBoxAscent。 */
    private fun capHeightOf(paint: TextPaint): Float {
        val r = android.graphics.Rect()
        paint.getTextBounds("H", 0, 1, r)
        return r.height().toFloat().coerceAtLeast(1f)
    }

    /** color.js lightOrDark：HSP 亮度 > 127.5 视为亮色。 */
    private fun isLightColor(c: Int): Boolean {
        val r = android.graphics.Color.red(c)
        val g = android.graphics.Color.green(c)
        val b = android.graphics.Color.blue(c)
        return Math.sqrt(0.299 * r * r + 0.587 * g * g + 0.114 * b * b) > 127.5
    }

    /** color.js colorLuminance：c + c*lum，逐通道夹到 0..255。 */
    private fun adjustLuminance(c: Int, lum: Float): Int {
        fun ch(v: Int): Int = (v + v * lum).toInt().coerceIn(0, 255)
        return android.graphics.Color.rgb(
            ch(android.graphics.Color.red(c)),
            ch(android.graphics.Color.green(c)),
            ch(android.graphics.Color.blue(c)),
        )
    }

    /**
     * canvas-utils.js 的 bubblePath：尾巴是「左下角的角变形」，不是三角形。
     *
     * 底边从气泡左边平伸出去 tailSize，再用一条三次贝塞尔收回左边——
     * 控制点 (-t*0.4, h) 让底部继续保持平直，控制点 (0, h-bl*0.3) 让上半段
     * 贴着左边竖起来。所以看到的是一条「下缘平、上缘圆」的舌头，
     * 而不是一个等腰三角。
     */
    private fun bubblePath(w: Float, h: Float, r: Float, tailSize: Float): android.graphics.Path {
        val rr = minOf(r, w / 2f, h / 2f)
        val p = android.graphics.Path()
        p.moveTo(rr, 0f)
        p.lineTo(w - rr, 0f)
        p.arcTo(w - rr * 2, 0f, w, rr * 2, -90f, 90f, false)
        p.lineTo(w, h - rr)
        p.arcTo(w - rr * 2, h - rr * 2, w, h, 0f, 90f, false)
        if (tailSize > 0f) {
            p.lineTo(-tailSize, h)                       // 底边平伸出去
            p.cubicTo(-tailSize * 0.4f, h, 0f, h - rr * 0.3f, 0f, h - rr)
        } else {
            p.lineTo(0f, h - rr)
        }
        p.lineTo(0f, rr)
        p.arcTo(0f, 0f, rr * 2, rr * 2, 180f, 90f, false)
        p.close()
        return p
    }

    /**
     * 墙：generate.js 的 wallpaperPalette(dark) + freeformGradient + grain。
     *
     * 【为什么从气泡色推导】原项目的墙不是随便一个深色，而是「气泡色的同相更深一档」，
     * 这样气泡才能浮在墙上面而不融进去。这里保留同一条推导链：
     *   base = hsl(h, clamp(s,0.2,0.4), clamp(l*0.45, 0.035, 0.07))
     * 【省掉了什么】原项目还有一层 doodle 花纹（用 1440px 的 pattern_02.png 平铺、
     * 按渐变着色）。那张图 483KB，宿主包里没有；这里只画「渐变 + 颗粒」——
     * 也就是没有花纹的纯 gradint 墙。结构（base/glow/颗粒）一致，视觉上更静。
     */
    private fun drawBubbleWall(canvas: Canvas, bmp: Bitmap, w: Int, h: Int, bubble: Int) {
        val (hue, sat, lum) = rgbToHsl(bubble)
        val neutral = sat < 0.1f
        val base = if (neutral) android.graphics.Color.rgb(0x0b, 0x0b, 0x10) else
            hslToColor(hue, sat.coerceIn(0.2f, 0.4f), (lum * 0.45f).coerceIn(0.035f, 0.07f))
        canvas.drawColor(base)
        val colors = if (neutral) {
            intArrayOf(
                android.graphics.Color.rgb(0xfe, 0xc4, 0x96),
                android.graphics.Color.rgb(0xdd, 0x6c, 0xb9),
                android.graphics.Color.rgb(0x96, 0x2f, 0xbf),
                android.graphics.Color.rgb(0x4f, 0x5b, 0xd5),
            )
        } else {
            intArrayOf(
                hslToColor(hue + 40f, 0.65f, 0.70f),
                hslToColor(hue + 10f, 0.60f, 0.62f),
                hslToColor(hue - 25f, 0.60f, 0.56f),
                hslToColor(hue - 55f, 0.60f, 0.62f),
            )
        }
        // freeformGradient：四点权重 (0.9 - d)^4，在 96 × gh 的小网格上算完再放大
        freeformGradient(w, h, colors, 0.05f)?.let { g ->
            /* 【半像素 overscan，不能直接铺满】原项目把 96 宽的小图放大时，
             * 源矩形取 (0.5, 0.5)–(gw-1, gh-1) 而不是整张——否则最外那一行像素
             * 会被横向拉成一条比周围亮的带子，贴在气泡四边就是一圈假边。
             * 这里用 setRectToRect 复刻同一个源矩形。 */
            val mtx = android.graphics.Matrix()
            mtx.setRectToRect(
                android.graphics.RectF(0.5f, 0.5f, g.width - 1f, g.height - 1f),
                android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat()),
                android.graphics.Matrix.ScaleToFit.FILL
            )
            canvas.drawBitmap(g, mtx, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            g.recycle()
        }
        /* 【颗粒必须在这里撒，不能等气泡画完】原项目的顺序是
         * base → glow → grain → （气泡）。颗粒是墙自己的材质，只该落在那片暗色上；
         * 如果改成整张卡画完再撒，气泡、头像、文字会一起被噪点污染，字边缘起毛。
         * 这里墙铺满整张画布，所以直接对位图撒——墙之外没有 alpha=0 的区域。 */
        addGrain(bmp, 3f)
    }

    /**
     * 细颗粒：原项目 generate.js 的 addGrain。
     *
     * 【为什么墙一定要有颗粒】墙是一大片极暗的四点渐变，8-bit 色深下相邻色阶之间
     * 只有 1–2 个量化步，放大到几百像素宽就成了一圈圈同心色带（banding）。
     * 撒一点 ±1.5 的随机噪声正好落在量化误差里，把台阶打碎成噪点——这就是
     * 「胶片颗粒」在原项目里的唯一用途，不是装饰。
     *
     * 用固定种子的 LCG（与原项目同一套常数），所以同一张卡每次渲染噪声一致，
     * 可复现、可缓存，不会因为「这次刚好撒得难看」而不稳定。
     *
     * 全透明像素直接跳过：墙之外的地方 alpha=0，加噪声也看不见，
     * 省一半遍历时间，也不会在导出后意外出现噪点。
     */
    private fun addGrain(bmp: Bitmap, amount: Float) {
        if (amount <= 0f) return
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        var seed = 1234567L
        for (i in px.indices) {
            seed = (seed * 1103515245L + 12345L) and 0x7fffffffL
            val c = px[i]
            val a = (c ushr 24) and 0xFF
            if (a == 0) continue
            val n = (seed.toFloat() / 0x7fffffffL - 0.5f) * amount
            val r = (((c shr 16) and 0xFF) + n).toInt().coerceIn(0, 255)
            val g = (((c shr 8) and 0xFF) + n).toInt().coerceIn(0, 255)
            val b = ((c and 0xFF) + n).toInt().coerceIn(0, 255)
            px[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
    }

    /**
     * Telegram 的自由渐变：每个像素是四个色点的加权混合，权重 (0.9 − 距离)⁴。
     * 在 96 宽的小网格上算（原项目同样做法），再 FILTER_BITMAP 放大——
     * 这样「平滑」是构造出来的，不靠模糊，边缘也不会有一圈亮带。
     */
    private fun freeformGradient(w: Int, h: Int, colors: IntArray, alpha: Float): Bitmap? {
        if (w <= 0 || h <= 0) return null
        val gw = 96
        val gh = (gw.toFloat() * h / w).toInt().coerceIn(8, 256)
        val pts = floatArrayOf(0.8f, 0.1f, 0.35f, 0.25f, 0.2f, 0.9f, 0.65f, 0.75f)
        val rgb = Array(4) { i ->
            floatArrayOf(
                android.graphics.Color.red(colors[i]).toFloat(),
                android.graphics.Color.green(colors[i]).toFloat(),
                android.graphics.Color.blue(colors[i]).toFloat(),
            )
        }
        val small = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888) ?: return null
        val px = IntArray(gw * gh)
        val invW = 1f / (gw - 1).coerceAtLeast(1)
        val invH = 1f / (gh - 1).coerceAtLeast(1)
        for (y in 0 until gh) {
            for (x in 0 until gw) {
                val nx = x * invW
                val ny = y * invH
                var r = 0f; var g = 0f; var b = 0f; var sum = 0f
                for (i in 0 until 4) {
                    val dx = nx - pts[i * 2]
                    val dy = ny - pts[i * 2 + 1]
                    val d = (0.9f - Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()).coerceAtLeast(0f)
                    val wgt = d * d * d * d
                    r += rgb[i][0] * wgt
                    g += rgb[i][1] * wgt
                    b += rgb[i][2] * wgt
                    sum += wgt
                }
                val s = if (sum <= 0f) 1f else sum
                px[y * gw + x] = android.graphics.Color.argb(
                    (alpha * 255f).toInt().coerceIn(0, 255),
                    (r / s).toInt().coerceIn(0, 255),
                    (g / s).toInt().coerceIn(0, 255),
                    (b / s).toInt().coerceIn(0, 255),
                )
            }
        }
        small.setPixels(px, 0, gw, 0, 0, gw, gh)
        return small
    }

    /**
     * canvas-utils.js 的 paintGlass：不是「描边」，而是「玻璃的边缘怎么吃光」。
     *
     * 三层：
     *   ① 均匀细边 rgba(255,255,255,0.06)——让气泡在同色墙上有边界；
     *   ② 左上高光唇：0.45 → 0，衰减轴 t = x/(3w) + y/reach，reach = min(h/2, r*1.2)
     *      ——所以它只在左上角最亮，沿两条边在「一个圆角半径」内就熄掉；
     *   ③ 右下反光：0.08 → 0，同一套轴取反——光从右下出去时的一道弱边。
     *
     * stroke 是骑在路径中线上的，靠 clip 只留内侧一半，所以有效宽度是设定值的一半。
     */
    private fun drawBubbleGlass(
        canvas: Canvas, path: android.graphics.Path,
        w: Float, h: Float, ox: Float, oy: Float, radius: Float, lw: Float, light: Boolean,
    ) {
        if (lw <= 0f) return
        canvas.save()
        canvas.clipPath(path)
        val reach = minOf(h / 2f, radius * 1.2f).coerceAtLeast(1f)
        val p = 1f / (3f * w)
        val q = 1f / reach
        val kk = p * p + q * q

        fun lipPaint(sx: Float, sy: Float, a: Float, width: Float): android.graphics.Paint {
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = width
            }
            // 渐变轴：单位方向 × 半投影长度，长度取 1/|(p,q)|
            val len = 1f / Math.sqrt(kk.toDouble()).toFloat()
            val shader = android.graphics.LinearGradient(
                ox, oy, ox + sx * len, oy + sy * len,
                android.graphics.Color.argb((a * 255f).toInt().coerceIn(0, 255), 255, 255, 255),
                android.graphics.Color.argb(0, 255, 255, 255),
                android.graphics.Shader.TileMode.CLAMP
            )
            paint.shader = shader
            return paint
        }

        // ① 均匀细边
        canvas.drawPath(path, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = lw
            color = android.graphics.Color.argb(15, 255, 255, 255)  // 0.06
        })
        if (!light) {
            // ② 左上高光唇
            canvas.drawPath(path, lipPaint(1f, 1f, 0.45f, lw * 1.5f))
            // ③ 右下反光
            run {
                val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = lw
                }
                val len = 1f / Math.sqrt(kk.toDouble()).toFloat()
                paint.shader = android.graphics.LinearGradient(
                    ox + w, oy + h, ox + w - len, oy + h - len,
                    android.graphics.Color.argb(20, 255, 255, 255),   // 0.08
                    android.graphics.Color.argb(0, 255, 255, 255),
                    android.graphics.Shader.TileMode.CLAMP
                )
                canvas.drawPath(path, paint)
            }
        }
        canvas.restore()
    }

    /** 头像：贴左缘、底对齐气泡底，后画覆盖尾巴尖。 */
    /** left：头像列在画布上的左缘 x。外留白（outerPad）加入后 bubbleX 不再是
     *  avatarSide+avatarGap，头像列必须跟着平移，不能写死从画布 0 起算。 */
    private fun drawBubbleAvatar(canvas: Canvas, style: PngStyle, side: Float, top: Float, left: Float = 0f) {
        val cx = left + side / 2f
        val cy = top + side / 2f
        val r = side / 2f
        val bmpIn = style.avatarFile?.let { decodeScaledBitmap(it, 256) }
        if (bmpIn != null) {
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.shader = android.graphics.BitmapShader(
                bmpIn, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP
            )
            val srcSide = minOf(bmpIn.width, bmpIn.height).toFloat().coerceAtLeast(1f)
            val sc = side / srcSide
            /* 【本地矩阵必须带上圆心】BitmapShader 的本地矩阵是「位图坐标 → 画布坐标」，
             * 位图原点在画布 (0,0)。早先只 postTranslate 了「居中裁切」的偏移，
             * 漏了圆心 (cx-r, cy-r)，于是整张图被贴到画布左上角：圆里只截到图片的
             * 左上那一角，看起来就像「头像只换了上半边」，下半边还是底下的首字圆。
             * 正确做法是：把裁切后的方块左上角对齐到圆的左上角。 */
            val offX = (bmpIn.width - srcSide) / 2f
            val offY = (bmpIn.height - srcSide) / 2f
            paint.shader.setLocalMatrix(android.graphics.Matrix().apply {
                setScale(sc, sc)
                postTranslate(cx - r - offX * sc, cy - r - offY * sc)
            })
            canvas.drawCircle(cx, cy, r, paint)
            return
        }
        val ch = style.avatarText
        if (ch.isEmpty()) return
        val first = String(Character.toChars(ch.codePointAt(0)))
        val fill = if (style.avatarColor != 0) style.avatarColor else {
            // 没指定就按「正文色的 18% 压在底色上」算：深底得淡白圆、亮底得淡黑圆
            fun mix(sh: Int): Int {
                val a = (style.bgColor shr sh) and 0xFF
                val b = (style.textColor shr sh) and 0xFF
                return (a + (b - a) * 0.18f).toInt().coerceIn(0, 255)
            }
            android.graphics.Color.argb(255, mix(16), mix(8), mix(0))
        }
        /* 【为什么要第二个色】原项目 avatar.js 的头像是一个上浅下深的纵向双色圆，
         * 七组配对写死在 accent-colors.js 里，且**与名字色表不是同一套**
         * （名字 #ff8e86 对头像 #ff885e→#ff516a）。宿主只拿到一个主色就只能
         * 自己压暗一档猜副色——猜出来的圆偏灰，跟原图放一起一眼能看出不是同一个。
         * 插件把配对一起传来（pngAvatarColor2），宿主就不用再猜。
         */
        val fill2 = if (style.avatarColor2 != 0) style.avatarColor2 else adjustLuminance(fill, -0.18f)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.shader = android.graphics.LinearGradient(
            cx, cy - r, cx, cy + r,
            fill, fill2,
            android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, paint)
        // 首字：0.48em（avatar.js avatarImageLetters），600 字重，居中
        val gp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = side * 0.48f
            textAlign = android.graphics.Paint.Align.CENTER
            /* 【600，不是 700 叠假粗】原项目是 `600 ${size}px NotoSans`，字重正好落在
             * 常规与粗体之间。DEFAULT_BOLD 是 700 的字面，再叠 isFakeBoldText 等于
             * 在 700 的笔画上横向加描边——首字只有一个字符、字号又大（0.48×头像直径），
             * 叠出来是「涨胖的圆点」，跟原图一对比就露。这里只保留 700，不再叠假粗。 */
            typeface = Typeface.DEFAULT_BOLD
        }
        val fm = gp.fontMetrics
        canvas.drawText(first, cx, cy - (fm.ascent + fm.descent) / 2f, gp)
    }

    /** color.js hexToHsl。 */
    private fun rgbToHsl(c: Int): Triple<Float, Float, Float> {
        val r = android.graphics.Color.red(c) / 255f
        val g = android.graphics.Color.green(c) / 255f
        val b = android.graphics.Color.blue(c) / 255f
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        val l = (mx + mn) / 2f
        if (mx == mn) return Triple(0f, 0f, l)
        val d = mx - mn
        val sat = if (l > 0.5f) d / (2f - mx - mn) else d / (mx + mn)
        val hue = when (mx) {
            r -> ((g - b) / d + (if (g < b) 6f else 0f)) / 6f
            g -> ((b - r) / d + 2f) / 6f
            else -> ((r - g) / d + 4f) / 6f
        }
        return Triple(hue * 360f, sat, l)
    }

    /** color.js hslToHex。 */
    private fun hslToColor(h: Float, s: Float, l: Float): Int {
        val hue = (((h % 360f) + 360f) % 360f) / 360f
        fun hue2rgb(p: Float, q: Float, t0: Float): Float {
            var t = t0
            if (t < 0f) t += 1f
            if (t > 1f) t -= 1f
            return when {
                t < 1f / 6f -> p + (q - p) * 6f * t
                t < 1f / 2f -> q
                t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
                else -> p
            }
        }
        val r: Float; val g: Float; val b: Float
        if (s == 0f) {
            r = l; g = l; b = l
        } else {
            val q = if (l < 0.5f) l * (1f + s) else l + s - l * s
            val p = 2f * l - q
            r = hue2rgb(p, q, hue + 1f / 3f)
            g = hue2rgb(p, q, hue)
            b = hue2rgb(p, q, hue - 1f / 3f)
        }
        return android.graphics.Color.rgb(
            (r * 255f).toInt().coerceIn(0, 255),
            (g * 255f).toInt().coerceIn(0, 255),
            (b * 255f).toInt().coerceIn(0, 255),
        )
    }

    private fun renderSpansToPng(style: PngStyle): Bitmap? {
        val segs = style.spans.filter { it.text.isNotEmpty() }
        if (segs.isEmpty()) return null
        // 气泡卡是完全独立的一套几何（墙/气泡/尾巴/头像列），不复用「流式文字 + 让一列」
        // 的近似做法：那条路的 padding 是外圈留白，气泡的 inset 是气泡内壁留白，
        // 两者语义不同，混在一起改哪边都会让另一边错位。
        if (style.bubble) return renderBubbleCard(style)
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
        // 【画框先解析：它决定留白】用 contentInset 而非标记值，
        // 与设置里的 pngPadding 取大（细节见 renderTextToPng 的同名注释）。
        val frame = style.frameFile?.let { parseNineSlice(it) }
        val pad = if (frame != null) maxOf(style.padding, frame.contentInset) else style.padding
        // 【头像列必须在量宽之前定下来】
        //
        // 早先的顺序是「先按纯文字量宽定画布 → 再把文字右移让出头像列」。结果是
        // 可用文字宽度 = fittedWidth - pad - (pad + avatarSide + avatarGap)，
        // 比按文字算出来的宽度整整少一列头像——正文只要超过这个宽度就换行，
        // 用户看到的就是「一句话被折成两行、整张卡看着挤变形」。
        //
        // 现在把头像尺寸提到最前面，让「测宽 → 定画布宽 → 定文字宽」三步用同一个
        // 占位值，账只有一套。（图片头像与文字头像同尺寸，见下方 avatarChar 注释。）
        var avatarBmp: Bitmap? = null
        var avatarChar = ""
        if (style.avatarFile != null) {
            avatarBmp = decodeScaledBitmap(style.avatarFile, 256)
        }
        if (avatarBmp == null && style.avatarText.isNotEmpty()) {
            avatarChar = String(Character.toChars(style.avatarText.codePointAt(0)))
        }
        val hasAvatar = avatarBmp != null || avatarChar.isNotEmpty()
        // 头像边长取正文行高的 2.6 倍（约两行字），gap 取 0.7 倍——与 drawLayout 里
        // 的取值保持一致，改了那边这里也要跟着改，否则宽度又对不上。
        var avatarSide = if (hasAvatar) style.textSize * 2.6f else 0f
        val avatarGap = if (hasAvatar) style.textSize * 0.7f else 0f
        val extra = if (hasAvatar) (avatarSide + avatarGap).toInt() else 0
        val maxW = (style.width - pad * 2 - extra).coerceAtLeast(1)
        val probe = buildTextLayout(plain, base, maxW, style.lineSpacing, style.alignCenter)
        val measured = (0 until probe.lineCount).maxOfOrNull { probe.getLineWidth(it) }?.toInt() ?: 0
        val fitFloor = maxOf(style.minWidth, (style.width * FIT_MIN_RATIO).toInt())
        // 画框有物理最小宽度（左右两条边之和），收得比它还窄就会两道框互相压
        val fittedWidth0 = if (!style.autoFit || style.aspect > 0f) style.width else {
            // + extra：头像列也是内容宽的一部分，不算进去就会把正文挤窄
            (measured + pad * 2 + extra + FIT_SLACK).coerceIn(
                minOf(maxOf(fitFloor, frame?.minWidth ?: 0), style.width),
                style.width
            )
        }
        // 【细条治理】与 renderTextToPng 同一修正：宽度不能只顾「最长一行」，
        // 还要保证成品不会变成 400×6000 的竖条。详见那边的注释。
        val fittedWidth = if (fittedWidth0 >= style.width) fittedWidth0 else {
            val probeH = buildTextLayout(
                plain, base, (fittedWidth0 - pad * 2 - extra).coerceAtLeast(1),
                style.lineSpacing, style.alignCenter
            ).height
            val needW = ((probeH + pad * 2) / style.maxAspect).toInt()
            if (needW > fittedWidth0) {
                (needW + pad * 2 + extra + FIT_SLACK).coerceIn(fittedWidth0, style.width)
            } else fittedWidth0
        }
        val textWidth = (fittedWidth - pad * 2 - extra).coerceAtLeast(1)
        // ② 缩字号兜高度上限（同全局路径语义）
        // 有画框时高度下限是画框自身的不可拉伸高，否则上下花纹会被压扁
        //
        // 【与 renderTextToPng 同一道比例闸】细节见那边的注释：只卡 maxHeight
        // 这个绝对值，宽度收窄后就会放出一根又细又长的条。
        val heightCap = maxOf(
            if (style.aspect > 0f) (fittedWidth * style.aspect).toInt()
            else minOf(style.maxHeight, (fittedWidth * style.maxAspect).toInt()),
            frame?.minHeight ?: 0,
            1
        )
        var guard = 0
        var probeFit = if (textWidth == maxW) probe
        else buildTextLayout(plain, base, textWidth, style.lineSpacing, style.alignCenter)
        while (probeFit.height + pad * 2 > heightCap &&
            base.textSize > style.minReadableSize && guard < 8
        ) {
            val inner = (heightCap - pad * 2).toFloat()
            val next = (base.textSize * inner / probeFit.height * 0.98f).coerceAtLeast(style.minReadableSize)
            if (next >= base.textSize) break
            base.textSize = next
            probeFit = buildTextLayout(plain, base, textWidth, style.lineSpacing, style.alignCenter)
            guard++
        }
        // ③ 现在布局尺寸已定，按最终坐标造 span，重排一次（Span 不改度量，行数/高度稳定）
        val ss = android.text.SpannableString(plain)
        applySpanStyles(ss, ranges, probeFit, textWidth.toFloat(), style)
        val layout = buildTextLayout(ss, base, textWidth, style.lineSpacing, style.alignCenter)
        val height = (layout.height + pad * 2).coerceIn(style.minHeight, heightCap)
        // 锁比例时高度定死（同 renderTextToPng）
        val cardHeight = if (style.aspect > 0f) heightCap else height
        val bmp = Bitmap.createBitmap(fittedWidth, cardHeight, Bitmap.Config.ARGB_8888) ?: return null
        val canvas = Canvas(bmp)
        val g = style.bgGradient
if (g != null) {
            canvas.drawRect(0f, 0f, fittedWidth.toFloat(), cardHeight.toFloat(), android.graphics.Paint().apply {
                shader = gradientShader(g, fittedWidth.toFloat(), cardHeight.toFloat(), style.gradientAngle)
            })
        } else {
            canvas.drawColor(style.bgColor)
        }
        // 【头像（quote 语录卡）】圆形小头像，画在文字区左上、与首行文字并排。
        //
        // 原版 LyoSU/quote-api 的布局：头像 50px 在气泡左列，名字在右上。
        // 这里没有气泡列布局（StaticLayout 是整段流式排版），所以采用「文字整体
        // 右移 + 头像占左列」的近似：有头像时把文字画布向右让出 (side + gap)，
        // 头像画在让出的左列、垂直方向与名字行对齐（顶部对齐，取自 styles.js 的
        // avatarAlign: 'top'——classic 预设的做法）。
        //
        // 【为什么画在 translate 之前】背景在 (0,0) 坐标系画，文字在 (pad,pad) 之后的
        // 平移坐标系画；头像属于「内容元素」，应与文字同坐标系，但又要在文字之前
        // （名字行不与头像重叠的部分在头像右侧，重叠部分本来就是空格让出的）。
        // 头像的尺寸与「有没有头像」在量宽之前就定了（见上方 extra 的注释），
        // 这里只算文字区起点。因为 fittedWidth 已经把 extra 计入，文字区宽度
        // 恰好等于前面排版用的 textWidth——不需要再重排一次。
        // 卡片高度已经定了，收一下头像：不许画到卡外（极端留白 + 单行短句时才会触发）。
        if (hasAvatar) {
            avatarSide = avatarSide.coerceAtMost((cardHeight - pad * 2).toFloat().coerceAtLeast(1f))
        }
        val textPad = (pad + avatarSide + avatarGap).toInt()
        val layout2 = layout
        style.bgImageFile?.let { f ->
            decodeScaledBitmap(f, fittedWidth)?.let { img ->
                val scale = minOf(fittedWidth.toFloat() / img.width, cardHeight.toFloat() / img.height)
                val dw = (img.width * scale).toInt().coerceAtLeast(1)
                val dh = (img.height * scale).toInt().coerceAtLeast(1)
                val left = (fittedWidth - dw) / 2f
                val top = (cardHeight - dh) / 2f
                canvas.drawBitmap(img, null, android.graphics.RectF(left, top, left + dw, top + dh),
                    android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            }
        }
        // 画框：与单段路径同样铺满整张卡片（顺序：底色 → 背景图 → 画框 → 头像 → 文字）
        if (frame != null) {
            renderFrame(frame, fittedWidth, cardHeight)?.let { f ->
                canvas.drawBitmap(f, 0f, 0f, null)
                f.recycle()
            }
        }
        // 头像：圆形裁剪。用 BitmapShader 而不是 clipPath——后者在硬件加速画布上
        // 某些 API 级别有锯齿边。抗锯齿画笔 + shader 圆形是标准做法。
        if (avatarBmp != null) {
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.shader = android.graphics.BitmapShader(
                avatarBmp,
                android.graphics.Shader.TileMode.CLAMP,
                android.graphics.Shader.TileMode.CLAMP,
            )
            // 源图长宽比不一定 1:1，shader 默认从 (0,0) 取样会拉伸——
            // 用 matrix 把源图裁成中心正方形再映射到目标圆。
            val srcSide = minOf(avatarBmp.width, avatarBmp.height).toFloat()
            val matrix = android.graphics.Matrix().apply {
                val scale = avatarSide / srcSide
                setScale(scale, scale)
                // 中心裁剪：把源图中心平移到目标圆心（0,0）
                postTranslate(-(avatarBmp.width - srcSide) / 2f * scale, -(avatarBmp.height - srcSide) / 2f * scale)
            }
            paint.shader.setLocalMatrix(matrix)
            canvas.drawCircle(pad + avatarSide / 2f, pad + avatarSide / 2f, avatarSide / 2f, paint)
        } else if (avatarChar.isNotEmpty()) {
            // 文字头像：同位置、同半径的实心圆 + 居中首字。
            //
            // 底色：插件没指定就用正文色的 18% 浓度压在背景上——深底得淡白圆、
            // 亮底得淡黑圆，一个算法两种主题都对（与行内代码底色同一套思路）。
            val cx = pad + avatarSide / 2f
            val cy = pad + avatarSide / 2f
            val r = avatarSide / 2f
            val fill = if (style.avatarColor != 0) style.avatarColor else {
                val fg = style.textColor
                val bg = style.bgColor
                fun mixCh(sh: Int): Int {
                    val a = (bg shr sh) and 0xFF
                    val b = (fg shr sh) and 0xFF
                    return (a + (b - a) * 0.18f).toInt().coerceIn(0, 255)
                }
                android.graphics.Color.argb(255, mixCh(16), mixCh(8), mixCh(0))
            }
            canvas.drawCircle(cx, cy, r, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = fill
            })
            // 首字：用文字色画，字号取头像直径的 0.62（中文单字在这个比例下
            // 四周还有余量；再大就贴边，再小就显得圆里空）。基线居中用
            // FontMetrics 校正，而不是「圆心 + 0.35×字号」这种经验值——
            // 不同字体 ascent/descent 差别很大，经验值在中文字体上会偏下。
            val gp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = style.textColor
                textSize = avatarSide * 0.62f
                textAlign = android.graphics.Paint.Align.CENTER
                isFakeBoldText = true
            }
            val fm = gp.fontMetrics
            val baseline = cy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(avatarChar, cx, baseline, gp)
        }
        // 【锁比例时文字垂直居中】高度定死了，字若不居中就会全部堆在顶部，
// 底下留一大片空——看起来像图没画完。居中让留白上下对称。
        val vOffset = if (style.aspect > 0f) ((cardHeight - layout2.height) / 2 - pad).coerceAtLeast(0) else 0
        canvas.translate(textPad.toFloat(), (pad + vOffset).toFloat())
        layout2.draw(canvas)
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
        frame: NineSlice? = null,
    ): Bitmap? {
        if (width <= 0 || height <= 0) return null
        return runCatching {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            // 【有画框时底色从哪来】两套素材的四角花纹之间是实心底色（每张图自己
            // 带的那片米白/浅蓝/黑），它本身就是卡片的底色。这时再先刷一层
            // bgColor 没有意义（会被画框整块盖住），但如果画框是透明中心版，
            // 底色就该透出来。所以顺序不变：底色 → 背景图 → 画框 → 文字，
            // 画框压在底色之上、文字之上的只有花纹本身。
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
            // ③画框：九宫格铺满整张卡片，四角花纹原样、只拉中间那条带。
            if (frame != null) {
                renderFrame(frame, width, height)?.let { f ->
                    canvas.drawBitmap(f, 0f, 0f, null)
                    f.recycle()
                }
            }
            // ④文字
            // 锁比例时高度由比例定死，字按内容高度居中——否则字全堆在顶部，
            // 底下空一大块，看着像图没画完。
            val vOffset = if (style.aspect > 0f)
                ((height - pad * 2 - layout.height) / 2).coerceAtLeast(0) else 0
            canvas.translate(pad.toFloat(), (pad + vOffset).toFloat())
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
     * 一张按 Android 点九规范解析好的画框。
     *
     * 【为什么自己解析而不是等 aapt 编译】点九的「点九」两字全在那个 1px 边框上：
     * 左边一列黑像素说明「纵向哪一段可以拉伸」，上边一行黑像素说明「横向哪一段
     * 可以拉伸」，右下两边的黑像素说明内容内缩多少。这四串像素是**公开明文**，
     * 读一遍就够，不构成难度。而 aapt 编译只发生在 `res/drawable/` 里——插件
     * 的图在 `files/plugins/<id>/`，根本走不到那一步。自己读，插件就能自带画框。
     *
     * 坐标全部用**去掉标记边之后的图坐标**（[art] 就是那张图），
     * 免得每个绘制点都要记得减 1。
     */
    private class NineSlice(
        /** 去掉 1px 标记边的图本体。 */
        val art: Bitmap,
        /** 横向可拉伸段（左段右边界，不含）。 */
        val x0: Int,
        val x1: Int,
        /** 纵向可拉伸段（上段下边界，不含）。 */
        val y0: Int,
        val y1: Int,
        /**
         * 内容内缩（右下两侧标记给出，仅作记录）。
         *
         * 【为什么留着但不用】宿主的排版全程是「一个 pad 上下左右通用」
         * （见 buildTextLayout 的 width 与 canvas.translate），要改成四边各异就得
         * 把排版、宽度自适应、行宽测量全部改成非对称，那是一次大改，收益只是几像素。
         * 当前统一用一个 pad，取四边的硬约束 contentInset；这四个原值留在这里是因为
         * 它们是解析出的完整信息，日后若真要非对称排版可直接拿来用。
         */
        val padLeft: Int,
        val padTop: Int,
        val padRight: Int,
        val padBottom: Int,
    ) {
        val minWidth: Int get() = art.width - (x1 - x0)
        val minHeight: Int get() = art.height - (y1 - y0)

        /**
         * 内容必须避开的最小内缩：四条**不可拉伸边带**的最大宽度。
         *
         * 【为什么不能用 padLeft 那一组】那四个值来自图片右下两侧的黑标记，写的是
         * 「作者建议的内容内缩」。实测这套素材给的是 36，但它四角的角花一直画到
         * 105px——也就是说照着 36 排版，字的头一个字就会压在角花上。标记值只能算
         * 下限，真正的硬约束是「边带有多宽」，因为边带是 1:1 不缩放的死区。
         *
         * 【为什么 105 也得接受】文字区被挤到 105 之后，卡片会自动长高
         * （见 renderTextToPng 的 textHeight = 文字高 + pad*2），上下两条角花之间
         * 自然空出一段直边来放字——这正是画框卡片该有的样子，不是被裁掉。
         */
        val contentInset: Int
            get() = maxOf(x0, y0, art.width - x1, art.height - y1)
    }

    /**
     * 读一张 `.9.png` 的分界线。
     *
     * 【容错优先级】点九标记坏掉的图不该让整张卡片出不来，但也不该被当成普通图
     * 硬铺（那会把黑边画出来）。所以分两级退化：
     *   - 标记读不出来（不同步、不连续）→ 按「四边各留 1/3」的保守九宫格用；
     *   - 连标记边都没有（是张普通 png）→ 直接当画框用，四边都是装饰、不拉伸，
     *     铺不下就居中裁——比把黑标记当花纹画上去体面得多。
     *
     * 【判定「有标记边」】四边里至少两条有黑像素、且至少有透明像素，才算点九。
     * 只要求「有黑」会把一张黑边照片误判；只要求「有透明」会把圆角图误判。
     */
    private fun parseNineSlice(file: java.io.File): NineSlice? = runCatching {
        val src = android.graphics.BitmapFactory.decodeFile(file.absolutePath) ?: return null
        val bmp = if (src.config == Bitmap.Config.ARGB_8888) src
        else src.copy(Bitmap.Config.ARGB_8888, false) ?: src
        val w = bmp.width
        val h = bmp.height
        // 太小：连两条边都不够，直接当普通图用
        if (w < 3 || h < 3) return null
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        fun at(x: Int, y: Int) = px[y * w + x]
        /** 标记像素：不透明黑。点九规范要求标记是纯黑，实际会带一点抗锯齿，放宽到 <40。 */
        fun isMark(c: Int): Boolean {
            val a = (c ushr 24) and 0xFF
            if (a < 200) return false
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            return r < 40 && g < 40 && b < 40
        }
        fun isClear(c: Int): Boolean = ((c ushr 24) and 0xFF) < 40
        /**
         * 在一条边上找可拉伸段：连续的黑像素区间。
         *
         * 【为什么取「最长的一段」而不是「全部并集」】规范允许多段可拉伸区，
         * 但多段的意义是「缩放时按比例分配」，用在卡片画框上只会让花纹被拉成
         * 几节。这里只认最长那段，其余当装饰不动。
         */
        fun longestRun(vals: (Int) -> Int, n: Int): IntRange? {
            var best: IntRange? = null
            var start = -1
            for (i in 0 until n) {
                if (isMark(vals(i))) {
                    if (start < 0) start = i
                } else if (start >= 0) {
                    if (best == null || i - start > best!!.last - best!!.first + 1) best = start until i
                    start = -1
                }
            }
            if (start >= 0 && (best == null || n - start > best!!.last - best!!.first + 1)) {
                best = start until n
            }
            return best
        }
        // 四边是否有标记/透明像素：用来判断「这到底是不是点九」
        var markEdges = 0
        var clearSeen = false
        val topRow = longestRun({ x -> at(x, 0) }, w)
        val leftCol = longestRun({ y -> at(0, y) }, h)
        val botRow = longestRun({ x -> at(x, h - 1) }, w)
        val rightCol = longestRun({ y -> at(w - 1, y) }, h)
        for (i in 0 until w) {
            if (isMark(at(i, 0)) || isMark(at(i, h - 1))) markEdges++
            if (isClear(at(i, 0)) || isClear(at(i, h - 1))) clearSeen = true
        }
        for (i in 0 until h) {
            if (isMark(at(0, i)) || isMark(at(w - 1, i))) markEdges++
            if (isClear(at(0, i)) || isClear(at(w - 1, i))) clearSeen = true
        }
        val looksNine = markEdges > 0 && clearSeen
        // 裁掉标记边：只有确认是点九才裁，否则一张普通图会被白挖掉一圈。
        val art = if (looksNine) {
            Bitmap.createBitmap(bmp, 1, 1, w - 2, h - 2)
        } else bmp
        val aw = art.width
        val ah = art.height
        // 标记段用的是「含标记边」的坐标，换算到 art 坐标要减 1。
        val sx = topRow?.let { (it.first - 1)..(it.last - 1) }?.takeIf { it.first >= 0 && it.last < aw }
        val sy = leftCol?.let { (it.first - 1)..(it.last - 1) }?.takeIf { it.first >= 0 && it.last < ah }
        val third = { n: Int -> (n / 3).coerceAtLeast(1) }
        val rx = sx ?: (third(aw) until (aw - third(aw)))
        val ry = sy ?: (third(ah) until (ah - third(ah)))
        // 内容内缩：右下标记；没有就按可拉伸段的位置推（拉出来的中间带就是内容区）。
        val padL = ((botRow?.first ?: (rx.first + 1)) - 1).coerceIn(0, aw)
        val padT = ((rightCol?.first ?: (ry.first + 1)) - 1).coerceIn(0, ah)
        val padR = if (botRow != null) aw - ((botRow.last).coerceIn(0, aw)) else aw - rx.last - 1
        val padB = if (rightCol != null) ah - ((rightCol.last).coerceIn(0, ah)) else ah - ry.last - 1
        NineSlice(
            art, rx.first, rx.last + 1, ry.first, ry.last + 1,
            padL.coerceAtLeast(0), padT.coerceAtLeast(0),
            padR.coerceAtLeast(0), padB.coerceAtLeast(0),
        )
    }.getOrNull()

    /**
     * 把画框铺满 [w]×[h]，返回铺好的位图（调用方自行回收）。
     *
     * 【为什么用 drawBitmap 画九块，而不是 new NinePatch + draw】两者结果一样，
     * 但 NinePatchChunk 是私有二进制布局，一旦平台改了字段顺序就是静默错位；
     * 九块 drawBitmap 的语义完全写在代码里，看得见、改得动。
     *
     * 【四条边要不要 FILTER_BITMAP】角要（缩放到目标尺寸要平滑），
     * 中间那条带子是纯色或重复纹理，放大时开 FILTER 会糊成一片渐变，
     * 所以边带与中部一律 NEAREST，只有四角开 FILTER。
     */
    private fun renderFrame(ns: NineSlice, w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0) return null
        return runCatching {
            val art = ns.art
            val aw = art.width
            val ah = art.height
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            val smooth = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            val crisp = android.graphics.Paint()
            // 目标图上，四个不可拉伸区的尺寸 = 原图对应侧尺寸；中间段吃掉剩余空间。
            // （九宫格的本质就是这句话：边角原样，中间伸缩。）
            val lw = ns.x0
            val rw = aw - ns.x1
            val th = ns.y0
            val bh = ah - ns.y1
            // 【画框比卡片还小】原图 242px、卡片可能只有 200px 宽。这时按比例整体缩小，
            // 而不是让四角互相压住——压住会出现「两道边框交错」的脏边。
            val sx = if (w < lw + rw) w.toFloat() / (lw + rw) else 1f
            val sy = if (h < th + bh) h.toFloat() / (th + bh) else 1f
            if (sx < 1f || sy < 1f) {
                val dw = (lw * sx).toInt().coerceAtLeast(1)
                val dw2 = (rw * sx).toInt().coerceAtLeast(1)
                val dh = (th * sy).toInt().coerceAtLeast(1)
                val dh2 = (bh * sy).toInt().coerceAtLeast(1)
                val src = android.graphics.Rect(0, 0, aw, ah)
                val dst = android.graphics.Rect(0, 0, dw + dw2, dh + dh2)
                if (w <= dw + dw2 && h <= dh + dh2) {
                    c.drawBitmap(art, src, dst, smooth)
                    return@runCatching out
                }
            }
            val midW = (w - lw - rw).coerceAtLeast(0)
            val midH = (h - th - bh).coerceAtLeast(0)
            fun blk(sx0: Int, sy0: Int, sx1: Int, sy1: Int, dx: Int, dy: Int, dw: Int, dh: Int, p: android.graphics.Paint) {
                if (dw <= 0 || dh <= 0) return
                c.drawBitmap(
                    art,
                    android.graphics.Rect(sx0, sy0, sx1, sy1),
                    android.graphics.Rect(dx, dy, dx + dw, dy + dh),
                    p
                )
            }
            // 四角
            blk(0, 0, ns.x0, ns.y0, 0, 0, lw, th, smooth)
            blk(ns.x1, 0, aw, ns.y0, w - rw, 0, rw, th, smooth)
            blk(0, ns.y1, ns.x0, ah, 0, h - bh, lw, bh, smooth)
            blk(ns.x1, ns.y1, aw, ah, w - rw, h - bh, rw, bh, smooth)
            // 四条边（只在一个方向上伸缩）
            blk(ns.x0, 0, ns.x1, ns.y0, lw, 0, midW, th, crisp)
            blk(ns.x0, ns.y1, ns.x1, ah, lw, h - bh, midW, bh, crisp)
            blk(0, ns.y0, ns.x0, ns.y1, 0, th, lw, midH, crisp)
            blk(ns.x1, ns.y0, aw, ns.y1, w - rw, th, rw, midH, crisp)
            // 正中
            blk(ns.x0, ns.y0, ns.x1, ns.y1, lw, th, midW, midH, crisp)
            out
        }.getOrNull()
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
         * 分享通道单文件上限：64MB。
         *
         * 【为什么不复用 IMAGE_DATA_MAX_BYTES（24MB）】那个 24MB 是**解码后**的
         * 位图字节上限，防的是「BitmapFactory 把 32MB PNG 解成 200MB RGBA 位图」。
         * 分享通道根本不解码：它只把文件原样交给系统分享面板，接收端自己决定怎么办。
         * 拿位图的尺子去量视频，结果是「两分钟的手机视频都发不出去」——X 上的
         * 短视频普遍 5~30MB，稍长的就超。
         *
         * 【为什么是 64 而不是更大】磁盘和流量的护栏还是要有：插件写错地址、
         * 对端给了一个 2GB 的镜像，不能让它悄悄占满应用私有目录。
         * 64MB 覆盖实测视频的绝大多数，同时留出一条能一眼看出异常的边界。
         *
         * 与 IMAGE_DATA 的另一个区别是：这里**边下边写盘**，不整段进内存，
         * 所以上限不再受堆大小约束，只需考虑磁盘与等待时长。
         */
        private const val MEDIA_SHARE_MAX_BYTES = 64L * 1024 * 1024

        /**
         * 一次多图分享最多几个文件。
         *
         * 【为什么要有上限】IMGSHARE 的 `urls` 允许插件一次给一串地址。每个文件都要
         * 完整下载、落盘、再交给系统分享面板，文件越多等待越长；系统分享 Intent 的
         * 总大小也要在一次 Binder 事务里传完（ClipData 里放 URI 本身不大，但接收端
         * 拿到后要逐个读）。9 张是面板一屏（三行三列）的上限，也是 Pixiv 单作品的
         * 常见上限量级——再多用户也不会在一次分享里全发出去。
         */
        private const val MEDIA_SHARE_MAX_FILES = 9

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
        /**
         * 点按 commit 前缀：以它开头 = **清空输入框**，后面不带任何内容。
         *
         * 【为什么不能复用 REPLACE 通道】REPLACE 走的是「全选 → commitText(替换文本)」，
         * 清空就该是 commitText("")。但空串在多数 App 里被当成空操作（返回 false 或
         * 什么都不做），宿主于是降级成 CommitAction("")，一样静默失败——用户看到的是
         * 「点了清空没反应」。所以清空单独开一条：先试 commitText("")，不行就
         * deleteSurroundingText 兜底，都不行才算失败。
         *
         * 【谁该发这条】生成类功能（生图、生语音、导出文件）在**产物已经落地之后**发，
         * 那时输入框里的提示词/正文已经没有用处，留着只会碍事。发不发由各插件自己的
         * 设置开关决定，宿主不替它们判断——插件比宿主清楚这一次生成是否真的成功。
         * 用在「上下屏文本」类插件（词典、复读、高级短语）上是错的：那些插件的产物
         * 就是输入框内容本身，清空等于把用户刚打的字删了。
         */
        const val CLEAR_PREFIX = "\uE013CLEAR\uE013"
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

        /**
         * 点按 commit 前缀：以它开头 = **打开另一个插件的面板**（前缀之后是插件 id）。
         *
         * 【为什么需要这条】收纳插件是一个容器：它自己的面板里列出的是别人的入口，
         * 点一下必须能真的进到那个插件的面板去。没有这条通道，收纳就只能「显示」
         * 被收纳的插件，点了毫无反应——那正是「只是一层藏起来」而不是「套一层入口」。
         *
         * 【为什么由宿主实现而不是插件自己跳】面板窗口的创建与窗口栈管理在宿主手里
         * （`windowManager.attachWindow`），插件沙箱够不到。这里只是把「我要去哪个
         * 插件的面板」这个意图翻译成一次窗口切换。
         *
         * 【码位】现有通道占 \uE000~\uE013，本条取 \uE014；首字符互不相同，
         * 与前缀链「互不为前缀」的前提一致（见上方各条注释里的说明）。
         */
        const val OPEN_PLUGIN_PREFIX = "\uE014OPENPLUGIN\uE014"

        /**
         * 点按 commit 前缀：跳转另一个插件面板并带上首屏 ctx（JSON）。
         *
         * JSON = {"plugin":"ai-assistant","ctx":{"action":{"feature":"vision","img":"x.jpg"}}}。
         * 与 [OPEN_PLUGIN_PREFIX] 同样只做窗口切换，只是多带了一份「一打开就做什么」的入参。
         * 图片剪贴板的「识图」走这条：识图属于 AI 助手的功能，不在本插件里重实现。
         */
        const val OPEN_PLUGIN_CTX_PREFIX = "\uE018OPENPLUGINCTX\uE018"

        /**
         * 点按 commit 前缀：以它开头（不带参数）= **把收纳的插件全部放回原处**。
         *
         * 前缀之后不携带内容：语义固定为「清空全部收纳状态」。收纳状态由
         * [org.fcitx.fcitx5.android.input.status.StatusAreaOrder] 统一持有，
         * 这里清的是同一份数据，所以「更多」面板会立刻跟着恢复。
         *
         * 码位取 \uE015，理由同上。
         */
        const val UNTUCK_ALL_PREFIX = "\uE015UNTUCK\uE015"
        /**
         * 点按 commit 前缀：**把前缀之后的原文写进系统剪贴板**，不上屏、不改输入框。
         *
         * ===== 为什么需要这条通道 =====
         *
         * 面板里的文字格子原本只有两种归宿：点一下上屏（commit 是普通字符串），
         * 或者压根不可点（没有 commit）。而有一类文字天生不该上屏——
         * 诊断报告、错误堆栈、生成的配置片段、导出的 JSON。
         * 它们动辄几十行，上屏等于把用户正在写的东西冲掉；
         * 但用户确实需要把它「拿走」，交给另一个 App 或发给开发者。
         *
         * 在此之前插件能做的只有两件更糟的事：让用户自己长按选中（面板格子
         * 不可选），或者把内容上屏再手动复制（污染输入框）。这条通道把
         * 「我要这段文字」和「我要把它上屏」彻底分开。
         *
         * ===== 为什么写「原文」而不解析参数 =====
         *
         * 与 RAW 通道同理：报告里可能含 `{count}`、`{}`、JSON 大括号，
         * 过一遍 PluginPanelEvaluator 就会把模板替换掉，交到开发者手里的是
         * 一份被改过的证据。这里原样搬运，一个字符都不动。
         *
         * 码位取 \uE016，理由同上：首字符与现有各通道互不相同。
         */
        const val CLIPBOARD_PREFIX = "\uE016CLIP\uE016"
        /**
         * 点按 commit 前缀：**画一张画布**（插件给绘制指令，宿主照着重绘）。
         *
         * 前缀之后是绘制指令表 JSON：
         *   {
         *     width, height, bg | bgGradient[], bgGradDir,
         *     ops: [ rect / clipRound / clipEnd / line / text / path / image ]
         *   }
         * 字段与语义完整写在 [org.fcitx.fcitx5.android.plugin.PluginCanvasDrawer] 的注释里。
         *
         * 【为什么是「指令表」而不是「一份卡片数据」】第一版宿主里写了一个 XCardDrawer，
         * 把「X 帖子卡片长什么样」（主题色表、圆角 28、9:16 配图比例、1/2/3/4 图网格、
         * 认证徽章直径……）全搬进了宿主。那是错的：版式是插件对内容的判断，宿主只该
         * 有一支笔。现在宿主只会画矩形/文字/线/路径/图片/裁剪，任何卡片长什么样都在
         * 插件里——下一个插件要画别的卡片，不用再改宿主。
         *
         * 【依赖 downloading】image 指令只收 http/https；下载仍过 NetForwarder 联网开关，
         * 与 IMGURL / IMGSHARE 同一口径。图片由宿主解码（QuickJS 沙箱没有解码能力）。
         *
         * 码位取 \uE017：现有通道占 \uE000~\uE016，首字符互不相同。
         */
        const val XCARD_PREFIX = "\uE017XCARD\uE017"
    }
}