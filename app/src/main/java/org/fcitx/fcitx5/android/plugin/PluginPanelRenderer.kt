/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.Emoji17TextView
import org.json.JSONArray
import org.json.JSONObject
/**
 * 宿主统一基础组件渲染器：把面板型脚本插件（action=panel, ui=frame）产出的
 * 声明式 UI 树 JSON 翻译成 View，并把点按项经 [commit] 回调上屏。
 *
 * 这是「宿主只开通用通道、UI 由插件自绘」的宿主侧一半：
 * - UI 树由插件脚本 renderPanel() 产出（见 ScriptPlugin.panelModel）；
 * - 本渲染器只实现一套极简、与所有面板通用的原语，不含任何艺术字/符号专用逻辑；
 * - 完全自由绘制（ui:"free"）需另行申请许可，本轮不开放。
 *
 * 支持的基础组件（v1）：
 *   {type:"label", text, size?}
 *   {type:"grid", cols?, cells:[{text, commit?}]}   // commit 缺省 = text；点按上屏 commit
 *   {type:"tabs", tabs:[{label, body:<node>}]}       // 多分类：上排标签 + 下方 body
 *
 * v1.1 新增：grid cell 支持 {image, commit}（贴纸包用）。
 *   - image：插件目录内图片文件名（png/jpg/webp/gif），渲染成缩略图格子；
 *   - 点按时 [commit] 收到 IMAGE_COMMIT_PREFIX + 绝对路径，由宿主窗口层分流到
 *     commitImage（图片直插）而非文本上屏；插件侧不用关心分流细节。
 */
class PluginPanelRenderer(
    private val ctx: Context,
    private val theme: Theme,
    private val commit: (String) -> Unit,
    /** 可选：点按前的展示预求值（把 {count}/{time} 等占位符渲染成可见文本，仅显示不改 commit） */
    private val preview: ((String) -> String)? = null,
    /** 可选：插件安装目录（贴纸包等图片格子用；null 则图片格子显示占位框） */
    private val pluginDir: String? = null,
    /**
     * 可选：标签页选中状态记忆（跨重渲染保留）。
     *
     * 【为什么需要】面板每次点按都会整棵重渲染——写设置、生成码图、扫码结果都走这条路。
     * 若每次都从第一页开始，用户在「样式」页调一个颜色就被弹回「生成」页，
     * 调第二项又要手动点回样式页：设置类面板会变得没法用。
     * 键是「标签路径」（各级 label 用 / 连接），所以一级/二级分类各自独立记住。
     */
    private val tabState: TabState? = null,
) {
    /** 标签页选中态：key = 标签路径，value = 选中下标 */
    class TabState {
        private val map = HashMap<String, Int>()
        fun get(path: String): Int = map[path] ?: 0
        fun set(path: String, index: Int) { map[path] = index }
    }

    private val cellHeightPx = dp(44)
    private val tabHeightPx = dp(40)

    /** 渲染整棵 UI 树；非法/空模型返回 null（调用方退化为空面板）。 */
    fun render(model: String): View? = runCatching {
        val node = JSONObject(model)
        // 插件可声明「这次渲染该停在哪个页签」（根节点 activeTab = 页签名）。
        //
        // 【为什么不让插件调换页签顺序】插件把「结果页」挪到第一位当然也能让用户看到结果，
        // 但页签顺序一变，tabState 里按路径记住的下标就指向了别的页：
        // 用户点「样式」调颜色 → 面板重渲染后顺序又变 → 落在「识别」页。
        // 顺序固定 + 显式声明要切到哪，两件事各自负责，不会互相踩。
        tabState?.let { ts ->
            val want = node.optString("activeTab", "")
            val tabs = node.optJSONArray("tabs")
            if (want.isNotEmpty() && tabs != null) {
                for (i in 0 until tabs.length()) {
                    if (tabs.optJSONObject(i)?.optString("label", "") == want) {
                        ts.set("", i)
                        break
                    }
                }
            }
        }
        val view = renderNode(node)
        // 顶层 grid/label 内容超高时包滚动（tabs 内部已处理，避免双重滚动）；
        // 这是宿主通用能力，任何插件超长列表都能滚。
        if (node.optString("type", "label") != "tabs") {
            ScrollView(ctx).apply {
                setBackgroundColor(theme.keyboardColor)
                addView(view)
            }
        } else {
            view
        }
    }.getOrNull()

    private fun renderNode(node: JSONObject): View {
        return when (node.optString("type", "label")) {
            "grid" -> renderGrid(node)
            "tabs" -> renderTabs(node)
            else -> renderLabel(node)
        }
    }

    private fun renderLabel(node: JSONObject): View {
        val tv = Emoji17TextView(ctx)
        tv.text = node.optString("text", "")
        tv.textSize = node.optDouble("size", 17.0).toFloat()
        tv.setTextColor(theme.keyTextColor)
        // label 也铺统一浮层背景：避免与 grid/tabs 混排时颜色不一致
        tv.setBackgroundColor(theme.keyboardColor)
        tv.setPadding(dp(12), dp(8), dp(12), dp(8))
        // 【v1.4：label 也可点】原来只有 grid 的格子能触发 commit，于是「写完立刻退出」
        // 这类只有一个动作的面板只能画成 grid。可 grid 有 44dp 行高 + 边框，一句话提示
        // 摆进去像按钮，用户会犹豫「点它会不会执行别的」。允许 label 自带 commit 后，
        // 插件就能用「一句话 + 可点」表达「已自动完成，点一下回列表」，与普通文案无差。
        //
        // 只加点击，不改排版：没有 commit 的 label 依旧是纯文本（绝大多数用法）。
        val action = node.optString("commit", "")
        if (action.isNotEmpty()) {
            tv.isClickable = true
            tv.isFocusable = true
            // 可点的 label 给一点反馈底色，否则用户按下去毫无反应会以为卡住
            tv.setOnClickListener { commit(action) }
        }
        return tv
    }

    private fun renderGrid(node: JSONObject): View {
        val cells = node.optJSONArray("cells") ?: JSONArray()
        val cols = node.optInt("cols", 6).coerceIn(1, 12)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.keyboardColor)
        }
        // v1.3：cell 可声明 span（占几列，默认 1）。长说明文字用 span=cols 独占一整行，
        // 不再被挤进三列中的一格、折成一堆两三字的短行。
        val rowGroups = mutableListOf<MutableList<Pair<Int, JSONObject>>>()
        var group = mutableListOf<Pair<Int, JSONObject>>()
        var used = 0
        for (i in 0 until cells.length()) {
            val cell = cells.getJSONObject(i)
            val span = cell.optInt("span", 1).coerceIn(1, cols)
            if (used + span > cols) {
                if (group.isNotEmpty()) rowGroups.add(group)
                group = mutableListOf()
                used = 0
            }
            group.add(span to cell)
            used += span
        }
        if (group.isNotEmpty()) rowGroups.add(group)
        for (rowCells in rowGroups) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(theme.keyboardColor)
            }
            var filledCols = 0
            for ((span, cell) in rowCells) {
                // 所有格子 WRAP_CONTENT + minHeight 保底：单行格子保持 44dp 对齐，
                // 两行文本（如「包住全文」在窄列换行）自动撑开行高而不是被固定高度裁掉
                val tp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    weight = span.toFloat()
                }
                filledCols += span
                // v1.1 图片格子：贴纸包用。image=插件目录内文件名，渲染缩略图，
                // 点按提交 IMAGE_COMMIT_PREFIX + 绝对路径（宿主窗口层分流到 commitImage）。
                val imageName = cell.optString("image", "")
                if (imageName.isNotEmpty()) {
                    // 可选高度（dp）：默认 WRAP_CONTENT 用图片原尺寸——
                    // 贴纸缩略图本来就小，但「生成的二维码」原图 512~1024px，
                    // 直接铺会把整块键盘区顶掉，用户只看得到一个角落。
                    // 给格子一个显式高度，图按 FIT_CENTER 缩进去，整张码仍在可见区域内。
                    val fixH = cell.optInt("imageHeight", 0)
                    val iv = ImageView(ctx).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setPadding(dp(4), dp(4), dp(4), dp(4))
                        // .tgs 走 FILE 通道（按文件提交），位图走 IMAGE 通道（按图片内容提交）。
                        //
                        // 【为什么必须分开】tgs 是 gzip 压缩的 Lottie JSON，不是图像格式。
                        // 用 IMAGE 通道会经 commitImage → MIME application/x-tgsticker，
                        // 目标几乎都不声明支持，commitContent 直接失败（点了没反应）。
                        // FILE 通道按「文件附件」提交：系统分享/接收方按文件名+真实 MIME 处理，
                        // Telegram 能识别成动画贴纸，其它 App 至少能存成文件。
                        val isTgs = imageName.endsWith(".tgs", ignoreCase = true)
                        setOnClickListener {
                            commit(
                                if (isTgs) {
                                    FILE_COMMIT_PREFIX + JSONObject().put("name", imageName).toString()
                                } else {
                                    IMAGE_COMMIT_PREFIX + imageName
                                }
                            )
                        }
                        // 后台加载图片失败也不影响布局（缩略图缺省显示空框）
                        if (pluginDir != null) {
                            val path = java.io.File(pluginDir, imageName)
                            if (path.exists()) {
                                // .tgs（Telegram Lottie 动画贴纸）：gzip 压缩的 Lottie JSON，
                                // BitmapFactory 认不出来（缩略图会是空白格），必须交给 Lottie 解码。
                                // 放到后台线程解码 + 主线程回填：面板一屏可能有几十个贴纸，
                                // 同步解码会让面板打开明显卡顿（这写在主线程的点击路径上）。
                                if (path.name.endsWith(".tgs", ignoreCase = true)) {
                                    loadTgsThumbnail(this, path)
                                } else if (path.name.endsWith(".gif", ignoreCase = true)) {
                                    // GIF 贴纸：按动图播放，而不是只显示第一帧。
                                    // 静态首帧在贴纸面板里等于「猜不出这是哪个动作」，
                                    // 而 GIF 的解码是系统内置能力，代价只是每格一个 AnimatedImageDrawable。
                                    setAnimatedGif(this, path)
                                } else {
                                    // 位图（png/jpg/webp）：后台采样解码。
                                    //
                                    // 【为什么必须挪到后台】这条路径曾经是主线程同步
                                    // `BitmapFactory.decodeFile`。贴纸包一屏 93 张 webp、
                                    // 每张 512×512，全部 addView 进 LinearLayout 后
                                    // 逐张解码：既卡住主线程（面板打开肉眼可见地顿），
                                    // 又按原尺寸各占 1MB 像素内存（93 张约 93MB，能 OOM）。
                                    // 旁边的 .tgs / .gif 两支早就做了后台处理，唯独位图漏了。
                                    //
                                    // 【采样目标必须跟着格子尺寸走，不能写死】
                                    // 这里有两类格子，显示尺寸差三倍以上：
                                    //   贴纸格   → 无 imageHeight，约 56dp 见方
                                    //   码图预览 → imageHeight 190/210dp，长边约 570/630px（3x 屏）
                                    // 早先一律按 56dp 采样，于是 190dp 的预览格把 512px 压到
                                    // 128px 再放大 4 倍显示——这就是「预览图变糊」的直接原因。
                                    // 采样率低于显示尺寸就是不可逆的细节丢失。
                                    loadImageThumbnail(this, path, if (fixH > 0) dp(fixH) else dp(56))
                                }
                            }
                        }
                    }
                    row.addView(iv, if (fixH > 0) LinearLayout.LayoutParams(0, dp(fixH)).apply {
                        weight = span.toFloat()
                    } else tp)
                    continue
                }
                // v1.6 人机验证格子：{webviewUrl:"https://..."}（可选 webviewHeight）。
                // 内嵌真 WebView 加载挑战页（CF Turnstile 等），JS 环境齐全，用户点一下勾选框即可通过。
                // 通过判定与 Cookie 回喂在窗口层 commit 的 WEBVIEW_OK 分支（渲染层只管画）。
                val wvUrl = cell.optString("webviewUrl", "")
                if (wvUrl.isNotEmpty()) {
                    val wvH = cell.optInt("webviewHeight", 260).coerceIn(120, 480)
                    val wv = android.webkit.WebView(ctx).apply {
                        setBackgroundColor(theme.keyboardColor)
                        // 面板高度有限：挑战页可滚动缩放，JS 必开（Turnstile 全靠 JS）
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.loadWithOverviewMode = true
                        settings.useWideViewPort = true
                        // 只加 URL，不加任何插件数据——WebView 与插件沙箱完全隔离
                        loadUrl(wvUrl)
                        webViewClient = object : android.webkit.WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: android.webkit.WebView, request: android.webkit.WebResourceRequest
                            ): Boolean {
                                // 挑战页通过后 CF 常跳回目标域：放行同站导航，外站交给系统浏览器
                                val u = request.url
                                if (u.host != android.net.Uri.parse(wvUrl).host) {
                                    runCatching {
                                        ctx.startActivity(
                                            android.content.Intent(android.content.Intent.ACTION_VIEW, u)
                                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                    return true
                                }
                                return false
                            }
                            override fun onPageFinished(view: android.webkit.WebView, url: String) {
                                super.onPageFinished(view, url)
                                // 每次页面就绪都回喂一次当前 Cookie：插件端按「是否已带 cf_clearance」
                                // 判定挑战是否通过；多喂无害（同值重复设置幂等）。
                                val ck = android.webkit.CookieManager.getInstance()
                                    .getCookie(url).orEmpty()
                                commit(PluginPanelRenderer.WEBVIEW_OK_PREFIX +
                                    JSONObject().put("url", wvUrl).put("cookie", ck).toString())
                            }
                        }
                    }
                    row.addView(wv, LinearLayout.LayoutParams(0, dp(wvH)).apply {
                        weight = span.toFloat()
                    })
                    continue
                }
                // v1.5 网络图片格子：{imageUrl:"https://..."}（可选 imageHeight）。
                // 后台下载 → 缩略图预览 → 点按提交 IMAGE_URL_COMMIT_PREFIX + JSON。
                // 下载由窗口层负责（渲染层只管画）；点按行为与 imageData 一致。
                val imageUrl = cell.optString("imageUrl", "")
                if (imageUrl.isNotEmpty()) {
                    val fixH = cell.optInt("imageHeight", 0)
                    val iv = ImageView(ctx).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setPadding(dp(4), dp(4), dp(4), dp(4))
                        minimumHeight = cellHeightPx
                        // 占位先画个浅色空框，下载失败也保持可点（点按在窗口层会给出错误提示）
                        setBackgroundColor((theme.keyTextColor and 0x00FFFFFF) or 0x18000000)
                        setOnClickListener {
                            commit(
                                IMAGE_URL_COMMIT_PREFIX +
                                    JSONObject().put("url", imageUrl).toString()
                            )
                        }
                    }
                    loadUrlThumbnail(iv, imageUrl, dp(fixH.coerceAtLeast(56)))
                    row.addView(iv, if (fixH > 0) LinearLayout.LayoutParams(0, dp(fixH)).apply {
                        weight = span.toFloat()
                    } else tp)
                    continue
                }
                // v1.2 内联图片数据格子（实验性，AI 生图用）：
                // 字节不在磁盘上，而是脚本从网络响应里拿到的 base64。
                // 渲染缩略图，点按把「同样的 base64」交给窗口层落盘后再直插。
                val imageData = cell.optString("imageData", "")
                if (imageData.isNotEmpty()) {
                    val ext = cell.optString("imageExt", "png").lowercase()
                        .takeIf { it == "png" || it == "jpg" || it == "jpeg" || it == "webp" } ?: "png"
                    val iv = ImageView(ctx).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setPadding(dp(4), dp(4), dp(4), dp(4))
                        // 解码失败就留空框：一张图坏了不该让整个面板崩掉
                        runCatching {
                            val bytes = android.util.Base64.decode(imageData, android.util.Base64.DEFAULT)
                            if (bytes.size <= IMAGE_DATA_MAX_BYTES) {
                                setImageBitmap(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                            }
                        }
                        setOnClickListener {
                            commit(
                                IMAGE_DATA_COMMIT_PREFIX +
                                    JSONObject().put("data", imageData).put("ext", ext).toString()
                            )
                        }
                    }
                    row.addView(iv, tp)
                    continue
                }
                val text = cell.optString("text", "")
                val commitText = cell.optString("commit", text)
                // v1.4 色块格子：{color:"#RRGGBB", text, commit}
                //
                // 【为什么需要】样式面板里「#C62828」这种格子，只把十六进制串写上去
                // 等于让用户盲调——看不出是红还是紫，只能一个个点过去试。
                // 把颜色本身画成小方块，点之前就知道会变成什么。
                // 色值由插件给，宿主只解析；解析失败退化成纯文字格子（不画假色块）。
                val colorHex = cell.optString("color", "")
                val parsedColor = if (colorHex.isNotEmpty()) {
                    runCatching { android.graphics.Color.parseColor(colorHex) }.getOrNull()
                } else null
                if (parsedColor != null) {
                    val box = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER
                        setPadding(dp(6), dp(4), dp(6), dp(4))
                        // 行高与文字格子对齐（View.minimumHeight；minHeight 只有 TextView 有）
                        minimumHeight = cellHeightPx
                        setOnClickListener { commit(commitText) }
                    }
                    // 色块：圆角 + 细描边。纯色块在浅色/深色键盘上都可能和背景融在一起，
                    // 描边用主题文字色的半透明版本，两套主题下都能看出边界。
                    val chip = View(ctx).apply {
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                            cornerRadius = dp(5).toFloat()
                            setColor(parsedColor)
                            setStroke(
                                dp(1),
                                (theme.keyTextColor and 0x00FFFFFF) or 0x55000000,
                            )
                        }
                    }
                    box.addView(chip, LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                        marginEnd = dp(5)
                    })
                    box.addView(Emoji17TextView(ctx).apply {
                        this.text = preview?.invoke(text) ?: text
                        textSize = if (span > 1) 14f else 16f
                        setTextColor(theme.keyTextColor)
                    })
                    row.addView(box, tp)
                    continue
                }
                // 展示文本：有 preview 回调则预求值（如 {count}→12），让用户一眼看到真实句子
                val displayText = preview?.invoke(text) ?: text
                val tv = Emoji17TextView(ctx).apply {
                    this.text = displayText
                    // 跨列说明文字用小字号（一行能装下更多字）；单列页保持原有 18f，
                    // 普通多列格子保持大字号
                    textSize = when {
                        cols == 1 -> 18f
                        span > 1 -> 14f
                        else -> 22f
                    }
                    // 一律居中：与其他插件保持同一视觉风格。
                    //
                    // 早先跨列格子刻意靠左，理由是「长说明文字居中后每行长短不一，
                    // 找不到起始位置」。但同一个面板里一半格子居中、一半靠左，
                    // 切换页签时会明显觉得「换了套 UI」——尤其 barcode/wanxiang 这种
                    // 多页签插件，外观页渲染一个样、说明页渲染另一个样。
                    // 跨列的说明文字通常独占一整行，居中时每行各自居中、左右对称，
                    // 视觉上并不会散；而风格统一带来的收益大于对齐方式的细微得失。
                    gravity = Gravity.CENTER
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                    setTextColor(theme.keyTextColor)
                    // 行高保底：单行格子与旧行为一致（44dp），两行文本自动撑开
                    minHeight = cellHeightPx
                    setOnClickListener { commit(commitText) }
                }
                row.addView(tv, tp)
            }
            // 本轮不足 cols 列时补空位，保持最后一行格子宽度与上面各列一致
            if (filledCols < cols) {
                val tp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    weight = (cols - filledCols).toFloat()
                }
                row.addView(Emoji17TextView(ctx), tp)
            }
            root.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        return root
    }

    private fun renderTabs(node: JSONObject, embedBody: Boolean = false, path: String = ""): View {
        val tabs = node.optJSONArray("tabs") ?: JSONArray()
        // 本层的选中下标：有记忆就沿用（跨重渲染），没有则默认第一页
        val initial = tabState?.get(path) ?: 0
        val sel = if (tabs.length() > 0) initial.coerceIn(0, tabs.length() - 1) else 0
        val outer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.keyboardColor)
        }
        val tabBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(theme.keyboardColor)
        }
        // 正文滚动容器：tabBar 固定顶部，body 超高时滚动（宿主通用能力）。
        // 嵌套（二级分类）时不包 ScrollView——由外层一级 tabs 的 bodyScroll 统一滚动，
        // 避免两级滚动容器嵌套导致滚动冲突。
        val bodyScroll = if (embedBody) null else ScrollView(ctx).apply {
            isFillViewport = false
            setBackgroundColor(theme.keyboardColor)
        }
        val bodyContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.keyboardColor)
        }
        bodyScroll?.addView(bodyContainer)
        val bodies = mutableListOf<View>()
        val tabViews = mutableListOf<TextView>()
        // 只有一个页签时不做「选中态」着色。
        //
        // 【为什么要区分】高亮的意义是「在多页里指出当前在哪一页」——
        // 只有一页时没有任何可对比的对象，那块激活色背景反而像是把标题
        // 误标成了按钮。万象助手的二级页（开关列表、数据分组、数据条目）
        // 全是「单页签 + 一个标题」的结构，标题被刷成高亮色看着就是错的。
        // 所以单页签保留标题文字，但用普通文本色、普通底色。
        val singleTab = tabs.length() == 1
        for (i in 0 until tabs.length()) {
            val t = tabs.getJSONObject(i)
            val label = t.optString("label", "")
            // 子级标签的记忆键：父路径 + 本级 label。用 label 而不是下标，
            // 因为插件重渲染时页签数量/顺序可能变化（结果页会换顺序），
            // 用下标会「点样式却停在生成」。
            val childPath = if (path.isEmpty()) label else "$path/$label"
            val body = renderBody(t.optJSONObject("body") ?: JSONObject(), childPath)
            body.visibility = if (i == sel) View.VISIBLE else View.GONE
            bodies.add(body)
            bodyContainer.addView(body, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            val idx = i
            val tabTv = Emoji17TextView(ctx).apply {
                text = label
                textSize = 15f
                gravity = Gravity.CENTER
                setOnClickListener {
                    bodies.forEachIndexed { j, b -> b.visibility = if (j == idx) View.VISIBLE else View.GONE }
                    // 当前 tab 高亮（激活色背景 + 主色文字），其余回退；一眼看出所在分区
                    // 单页签不高亮：没有别的页可作对比，高亮只会让人以为标题是个按钮
                    if (!singleTab) {
                        tabViews.forEachIndexed { j, tv ->
                            if (j == idx) {
                                tv.setTextColor(theme.genericActiveForegroundColor)
                                tv.setBackgroundColor(theme.genericActiveBackgroundColor)
                            } else {
                                tv.setTextColor(theme.keyTextColor)
                                tv.setBackgroundColor(theme.keyboardColor)
                            }
                        }
                    }
                    // 记住这次选择：下一次整树重渲染（写设置/生成/扫码）还停在这一页
                    tabState?.set(path, idx)
                }
                // 初始高亮：按记忆选中项，而不是写死第一个。
                // 单页签不参与高亮（见 singleTab 的说明）。
                if (i == sel && !singleTab) {
                    setTextColor(theme.genericActiveForegroundColor)
                    setBackgroundColor(theme.genericActiveBackgroundColor)
                } else {
                    setTextColor(theme.keyTextColor)
                    setBackgroundColor(theme.keyboardColor)
                }
            }
            tabViews.add(tabTv)
            val tp = with(LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT)) { weight = 1f; this }
            tabBar.addView(tabTv, tp)
        }
        outer.addView(tabBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, tabHeightPx
        ))
        // body 整体放入滚动容器（tabBar 固定，正文超高可滚）；嵌套时直接放 outer
        if (bodyScroll != null) {
            outer.addView(bodyScroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        } else {
            outer.addView(bodyContainer, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        return outer
    }

    /** tabs 的 body 支持 label/grid 顶层；嵌套 tabs（二级分类）也支持，避免过深时仍可展开。 */
    private fun renderBody(node: JSONObject, path: String = ""): View {
        return when (node.optString("type", "label")) {
            "grid" -> renderGrid(node)
            "tabs" -> renderTabs(node, embedBody = true, path = path)
            else -> renderLabel(node)
        }
    }
    private fun dp(value: Int): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /**
     * .tgs 缩略图：Telegram 动画贴纸是 **gzip 压缩的 Lottie JSON**，不是位图，
     * BitmapFactory 对它只会返回 null（旧行为=面板上一片空白格）。
     *
     * 解码链路：
     *   1. GZIPInputStream 读成 JSON 文本（Lottie 的 fromZipStream 只认 .lottie 的
     *      zip 容器，不认单文件 gzip，所以必须自己解压后走 fromJsonString）；
     *   2. LottieCompositionFactory.fromJsonString → LottieDrawable；
     *   3. 取第 0 帧画成静态 Bitmap 当缩略图。
     *
     * 【为什么用静态帧而不是直接在格子里播放动画】一屏可能有几十个贴纸，
     * 每个都挂一个 LottieAnimationView 各自跑 60fps 动画，输入法键盘面板会被
     * 拖到掉帧，而用户在这一屏只是要「认出是哪个贴纸」。静态首帧足够辨认。
     *
     * 全程在后台线程：解码含 JSON 解析 + 光栅化，主线程同步做会卡住面板打开。
     */
    private fun loadTgsThumbnail(iv: ImageView, file: java.io.File) {
        // ImageView 已被复用到别的格子时不再回填（面板重渲染会新建实例，
        // 这里用 tag 做身份校验，避免旧任务的 Bitmap 盖到新格子上）
        val token = Any()
        iv.tag = token
        Thread {
            val bmp = runCatching { decodeTgsFirstFrame(file) }.getOrNull() ?: return@Thread
            iv.post {
                if (iv.tag === token) iv.setImageBitmap(bmp)
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * 位图缩略图：后台采样解码 + 主线程回填。
     *
     * 【为什么不直接 decodeFile】调用点在 renderGrid 里，而整个渲染跑在
     * Dispatchers.Main.immediate 上——同步解码就是拿主线程去等 IO + 解码。
     * 贴纸包 93 张 512×512 webp 时，这个代价从「略顿」直接变成「打开面板要等」。
     *
     * 【targetPx 从哪来、为什么不能写死】它是这个格子**实际会被画成多大**（像素）。
     * 调用方按格子形态给：无 imageHeight 的贴纸格约 56dp，带 imageHeight 的
     * 码图预览是 190/210dp。早先这里写死 56dp，结果 190dp 的预览格把 512px
     * 的码图采样成 128px 再放大 4 倍显示——「预览图变糊」就是这么来的。
     * 采样低于显示尺寸是不可逆的细节丢失，所以宁可多留像素也不肯欠。
     *
     * 【为什么必须采样】原尺寸 512×512 = 1MB/张，93 张 ≈ 93MB 常驻。
     * 贴纸格子只有 56dp 见方，用原图是纯粹的浪费，且低端机必 OOM。
     * inSampleSize 取 2 的幂（BitmapFactory 只认这个）。
     *
     * 【为什么先把尺寸读出来再算采样率】inJustDecodeBounds 只读文件头、
     * 不分配像素内存，是拿到原始宽高最便宜的方式。
     *
     * 【token 是干什么的】面板每次点按都整棵重渲染，ImageView 是新建实例，
     * 旧的后台任务可能比新的晚完成。回填前比一次 tag，防止旧图盖到新格子上——
     * 与 [loadTgsThumbnail] 同一套做法，那边踩过一次。
     */
    private fun loadImageThumbnail(iv: ImageView, file: java.io.File, targetPx: Int) {
        val token = Any()
        iv.tag = token
        Thread {
            val bmp = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                // 采样率只降不升：inSampleSize 是「除以几」，1 就是原图。
                // 目标是「解码后仍不小于显示尺寸」——宁可多留一点像素，
                // 也不能解码得比显示更小（那才是不可逆的模糊）。
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= targetPx &&
                    bounds.outHeight / (sample * 2) >= targetPx
                ) {
                    sample *= 2
                }
                BitmapFactory.decodeFile(
                    file.absolutePath,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        // 【什么时候必须 ARGB_8888】RGB_565 每像素 2 字节、省一半内存，
                        // 对贴纸那种扁平色块图看不出差别。但二维码预览常带渐变，
                        // 565 每通道只有 5~6 位，渐变色阶会出可见断层。
                        // 所以按「是不是大图」分流：大图（预览、生成结果）走 8888 保画质，
                        // 小图（贴纸格）继续 565 省内存——这类格子一屏可能有近百个。
                        inPreferredConfig = if (targetPx >= dp(96)) {
                            android.graphics.Bitmap.Config.ARGB_8888
                        } else {
                            android.graphics.Bitmap.Config.RGB_565
                        }
                    },
                )
            }.getOrNull() ?: return@Thread
            iv.post {
                if (iv.tag === token) iv.setImageBitmap(bmp)
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * 网络图片格子：后台下载缩略图。
     *
     * 【为什么在渲染层下载而不是等点按】用户得先看到图才能决定要不要发——
     * 「先点再看」的体验在贴纸/生图场景都被验证过是错的（贴纸包一上来就是缩略图）。
     *
     * 【下载边界】只收位图字节（png/jpg/webp/gif 的魔数校验），不写盘——
     * 渲染层拿到字节只画 Bitmap；落盘/直插是窗口层点按路径的事，两处独立下载
     * 会重复拉一次，但格子通常一屏只有几张，代价可接受，换来职责清晰。
     *
     * 【token 与 loadImageThumbnail 同一套】面板每次重渲染 ImageView 都是新实例，
     * 回填前比 tag，防旧任务晚到盖新图。
     */
    private fun loadUrlThumbnail(iv: ImageView, url: String, targetPx: Int) {
        val token = Any()
        iv.tag = token
        Thread {
            val bmp = runCatching {
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 6_000
                conn.readTimeout = 12_000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (MengIME plugin panel)")
                if (conn.responseCode !in 200..299) return@runCatching null
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.size > IMAGE_DATA_MAX_BYTES) return@runCatching null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull() ?: return@Thread
            iv.post {
                if (iv.tag === token) iv.setImageBitmap(bmp)
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * GIF 贴纸：让格子里播放动图。
     *
     * 为什么不只画首帧：贴纸是「动作」，静态帧常常看不出在做什么（比如第 0 帧还只是
     * 一只站着的鸭子），用户得点开才知道发的是什么。GIF 解码是系统能力，
     * 每格一个 AnimatedImageDrawable，不需要宿主写帧循环。
     *
     * API 28 以下没有 AnimatedImageDrawable，退回首帧静态图——
     * 功能降级但不会崩，老设备上贴纸仍然可用。
     */
    private fun setAnimatedGif(iv: ImageView, file: java.io.File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val src = android.graphics.ImageDecoder.createSource(file)
                val drawable = android.graphics.ImageDecoder.decodeDrawable(
                    src,
                    object : android.graphics.ImageDecoder.OnHeaderDecodedListener {
                        override fun onHeaderDecoded(
                            decoder: android.graphics.ImageDecoder,
                            info: android.graphics.ImageDecoder.ImageInfo,
                            source: android.graphics.ImageDecoder.Source,
                        ) {
                            // 按格子尺寸解码，避免 512×512 原图逐个占内存（一屏几十格会爆）
                            decoder.setTargetSize(dp(56), dp(56))
                        }
                    },
                )
                if (drawable is AnimatedImageDrawable) {
                    drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                    iv.setImageDrawable(drawable)
                    drawable.start()
                    return
                }
            }
        }
        // 兜底（含低版本系统、非动图、解码失败）：第一帧静态显示
        val bmp = BitmapFactory.decodeFile(file.absolutePath)
        if (bmp != null) iv.setImageBitmap(bmp)
    }

    /** .tgs → 首帧 Bitmap（后台线程调用；失败返回 null，格子保持空框不影响布局） */
    private fun decodeTgsFirstFrame(file: java.io.File): Bitmap? {
        // Lottie 解析 JSON 需要字符串；tgs 是 gzip，先解压（限制长度防异常文件撑爆内存）
        val json = java.util.zip.GZIPInputStream(file.inputStream().buffered()).use { gz ->
            val buf = java.io.ByteArrayOutputStream()
            val tmp = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = gz.read(tmp)
                if (n < 0) break
                total += n
                // 单个贴纸 JSON 通常几十 KB；超过 8MB 视为异常文件直接放弃
                if (total > 8L * 1024 * 1024) return null
                buf.write(tmp, 0, n)
            }
            buf.toString("UTF-8")
        }
        // fromJsonString 返回 LottieTask（异步执行），本函数已在后台线程，
        // 用 CountDownLatch 等它完成后取 LottieResult（getValue/getException）
        val latch = java.util.concurrent.CountDownLatch(1)
        var lottieResult: com.airbnb.lottie.LottieResult<com.airbnb.lottie.LottieComposition>? = null
        val task = com.airbnb.lottie.LottieCompositionFactory.fromJsonString(json, null)
        task.addListener { c: com.airbnb.lottie.LottieComposition ->
            if (lottieResult == null) {
                lottieResult = com.airbnb.lottie.LottieResult(c)
                latch.countDown()
            }
        }
        task.addFailureListener { e: Throwable ->
            if (lottieResult == null) {
                lottieResult = com.airbnb.lottie.LottieResult(e)
                latch.countDown()
            }
        }
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS) || return null
        val composition = lottieResult?.takeIf { it.exception == null }?.value ?: return null
        val drawable = com.airbnb.lottie.LottieDrawable().apply {
            this.composition = composition
        }
        // 0 号帧（动画起点）：贴纸的起始帧通常已是可辨识的画面
        // 显式声明 Rect 类型：避免 Kotlin 对泛型 Comparable 的推断歧义（编译器报
        // 「operator modifier required on Comparable.compareTo」，与 Lottie 元数据有关）
        val b: android.graphics.Rect = composition.bounds
        val w = if (b.width() > 0) b.width() else 512
        val h = if (b.height() > 0) b.height() else 512
        // 缩略图目标尺寸：与格子高度同量级即可（cellHeightPx=44dp，取 2 倍留清晰度）
        val target = cellHeightPx * 2
        val side = if (target > 1) target else 1
        val bmp = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val scale = target.toFloat() / maxOf(w, h)
        canvas.scale(scale, scale)
        // 居中：LottieDrawable 以 composition 尺寸绘制，按画布中心对齐
        canvas.translate((target / scale - w) / 2f, (target / scale - h) / 2f)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(canvas)
        return bmp
    }

    companion object {
        /**
         * 点按图片格子的 commit 前缀：IMAGE_COMMIT_PREFIX + 图片文件名。
         * 渲染器透传文件名，窗口层拼出插件目录绝对路径并分流到 commitImage（图片直插）。
         */
        const val IMAGE_COMMIT_PREFIX = "\uE001IMAGE\uE001"
        /**
         * 点按「文件」格子的 commit 前缀：FILE_COMMIT_PREFIX + JSON {"name":"文件名"}。
         *
         * 【与 IMAGE 通道的区别】IMAGE 走 commitImage，语义是「把这张图作为图片内容
         * 插入输入框」，宿主会按扩展名推 MIME 并要求目标声明支持该图片类型。
         * 而 .tgs（Telegram 动画贴纸）根本不是一个「图像格式」——它是 gzip 压缩的
         * Lottie JSON，对端把它当**文件附件**接收（Telegram 识别为动画贴纸，
         * 其它 App 至少能当文件保存/转发）。用 commitImage 提交 tgs 属于语义错位：
         * 系统分享/接收方看到的是 application/x-tgsticker 这个非标准 MIME，
         * 多数目标直接拒绝，表现为「点了没反应」。
         *
         * 所以文件类资产走独立通道：宿主只做两件事——校验文件名在该插件目录内，
         * 然后按扩展名给 MIME 交给系统分享/文件提交链路，不在宿主里写死任何
         * 「贴纸」概念。插件想发 tgs、apk、zip、any 任意文件都用这一个前缀。
         */
        const val FILE_COMMIT_PREFIX = "\uE005FILE\uE005"

        /**
         * 图片格子「内联数据」通道（**实验性**，用于 AI 生图）：
         * 格子写 `{ imageData: "<base64>", imageExt: "png" }`，渲染器解码成缩略图，
         * 点按提交 IMAGE_DATA_COMMIT_PREFIX + 同名 JSON，由窗口层落盘到插件目录后再 commitImage。
         *
         * 【为什么不能复用 image 通道】image 指的是「插件目录里已经存在这个文件名」，
         * 而生图的字节是运行时才拿到的（base64 在网络响应里）。脚本没有文件系统访问，
         * 没法自己存盘；所以必须由宿主代为写盘，才能走后续的图片直插/分享链路。
         *
         * 【安全边界】宿主只把 base64 当作图片字节：
         *   - 扩展名白名单限定 png/jpg/webp（不让插件借这个通道写出任意文件类型）；
         *   - 写入目录固定为 files/plugins/<id>/gen/，文件名由宿主自己生成，
         *     插件给不了路径，也就无从穿越；
         *   - 单张上限 [IMAGE_DATA_MAX_BYTES]，防止一次响应把磁盘写满。
         */
        const val IMAGE_DATA_COMMIT_PREFIX = "\uE006IMGDATA\uE006"
        /**
         * 网络图片格子通道（v1.5）：格子写 `{ imageUrl: "https://..." }`，
         * 渲染层后台下载画缩略图，点按提交 IMAGE_URL_COMMIT_PREFIX + `{"url":...}`，
         * 由窗口层下载字节 → 魔数校验 → 落盘到插件目录 gen/ → commitImage 直插。
         *
         * 【为什么不复用 imageData】base64 通道的数据已经在手（响应体里就有），
         * url 通道数据在网络远端——两者落盘时机不同，json 结构也不同（data vs url）。
         * 共用一个前缀会让窗口层同时处理两种 payload，分支里套分支，不如分开。
         *
         * 【安全边界】窗口层下载后必须过 [looksLikeImage] 魔数校验才落盘，
         * url 只允许 http/https，禁止 file/content 等本地 scheme。
         */
        const val IMAGE_URL_COMMIT_PREFIX = "\uE007IMGURL\uE007"

        /** 单张内联图片上限：4MB（与 NetForwarder 的响应体上限同口径，足够覆盖 1024~1536 的生图） */
        const val IMAGE_DATA_MAX_BYTES = 4 * 1024 * 1024

        /**
         * 人机验证格子（v1.6）：格子写 `{ webviewUrl: "https://..." }`（可选 webviewHeight dp）。
         * 渲染层内嵌真 WebView 加载该页——CF Turnstile / reCAPTCHA 这类挑战只有真浏览器
         * 环境（JS + DOM + Cookie）才能通过，QuickJS 沙箱与 HttpURLConnection 都做不了。
         * 挑战通过后（页面导航到非挑战地址或 Cookie 写入），窗口层把 WebView 的 Cookie
         * 存进插件会话表，并提交 WEBVIEW_OK 前缀回调插件——插件据此自动重跑抓取。
         * 【安全边界】窗口层只接受 http/https；Cookie 按 host 存储且只回喂给同 host 的请求。
         */
        const val WEBVIEW_OK_PREFIX = "\uE010WEBOK\uE010"
    }
}
