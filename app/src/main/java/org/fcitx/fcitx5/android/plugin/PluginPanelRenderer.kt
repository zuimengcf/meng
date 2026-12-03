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
) {
    private val cellHeightPx = dp(44)
    private val tabHeightPx = dp(40)

    /** 渲染整棵 UI 树；非法/空模型返回 null（调用方退化为空面板）。 */
    fun render(model: String): View? = runCatching {
        val node = JSONObject(model)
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
                                    // 主线程同步解码小图（面板已限尺寸）；大图解码慢的话考虑后续换异步
                                    val bmp = BitmapFactory.decodeFile(path.absolutePath)
                                    if (bmp != null) setImageBitmap(bmp)
                                }
                            }
                        }
                    }
                    row.addView(iv, tp)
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
                    gravity = if (span > 1 || cols == 1) {
                        Gravity.START or Gravity.CENTER_VERTICAL
                    } else {
                        Gravity.CENTER
                    }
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

    private fun renderTabs(node: JSONObject, embedBody: Boolean = false): View {
        val tabs = node.optJSONArray("tabs") ?: JSONArray()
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
        for (i in 0 until tabs.length()) {
            val t = tabs.getJSONObject(i)
            val label = t.optString("label", "")
            val body = renderBody(t.optJSONObject("body") ?: JSONObject())
            body.visibility = if (i == 0) View.VISIBLE else View.GONE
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
                // 初始：第一个 tab 高亮
                if (i == 0) {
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
    private fun renderBody(node: JSONObject): View {
        return when (node.optString("type", "label")) {
            "grid" -> renderGrid(node)
            "tabs" -> renderTabs(node, embedBody = true)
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

        /** 单张内联图片上限：4MB（与 NetForwarder 的响应体上限同口径，足够覆盖 1024~1536 的生图） */
        const val IMAGE_DATA_MAX_BYTES = 4 * 1024 * 1024
    }
}
