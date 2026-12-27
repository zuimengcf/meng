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
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.Emoji17TextView
import org.fcitx.fcitx5.android.ui.main.PluginIcons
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
     * 可选：插件 id——**凡因插件而发的网络请求都必须知道「记在谁名下」**。
     *
     * 缩略图下载（[loadUrlThumbnail]）走的是宿主的 INTERNET 权限，不是沙箱；
     * 没有这个 id 就无法经过 NetForwarder 的两道联网开关，也无法落审计日志。
     * null 时（理论上不会发生，面板渲染总是带插件）图片格子退化为占位框——
     * 宁可不显示，不可绕权。
     */
    private val pluginId: String? = null,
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

    /**
     * 图片格子的「点一次就锁住」标记（View tag 名；锁值挂**每格自己身上**）。
     *
     * 【v2：从全局一把锁改为逐格上锁】
     *
     * 原来整个渲染器共用一个 AtomicBoolean，本意是防手抖连点。但它把
     * 「同一张图点两次」和「点两张不同的图」当成了同一件事：
     * 用户点图 A 下载中，接着点图 B——B 的点击被**静默丢弃**，而 A 会先完成。
     * 结果是输入框里出现 A，用户以为自己点的是 B：这正是「总是发出上一张图」
     * 那个反馈的真实成因之一（另一半是下载去重只看长度，已在窗口层修掉）。
     *
     * 锁的正确粒度是「这一格」。同一个格子在下载中再点一次仍然无效（防手抖），
     * 但点别的格子应当正常工作。锁值用 View.setTag 挂在自己身上，
     * 天然随格子生命周期回收，也不需要额外的 Map 去清理。
     *
     * 【为什么需要】图片格子的点按不是即时的：网络图要下字节、内联图要落盘、
     * 文件图要走 commitContent——这几步都在后台线程，用户看不到任何反馈。
     * 手一抖连点两下，就会起两个线程、各自下一次、各调一次 commitImage，
     * 结果输入框里插进两张一样的图（下载慢的时候尤其容易中招）。
     *
     * 用 AtomicBoolean 而不是 Boolean：点按在主线程，但事件可能分散在不同线程派发，
     * 普通布尔会有可见性问题。
     *
     * 锁在「提交动作发出」后释放，所以它是**防连点**，
     * 不是「一次会话只准点一次」——发完一张，下一张照样能点。
     */
    /**
     * 逐格锁的 tag 键。
     *
     * 【为什么必须是资源 id 而不是 generateViewId】View.getTag/setTag 有两套重载：
     * 无参的那套（tag 属性）已经被图片缩略图用作「这次加载的令牌」
     * （见 loadUrlThumbnail 里的 iv.tag = token），字符串键那套在 Android 上
     * 是 getTag(int key)，系统校验 (key >> 24) >= 0x02，只认**应用专属资源 id**。
     * generateViewId() 生成的是从 1 递增的小整数（ setId() 只要求非负），
     * 拿来当 tag 键会直接抛 IllegalArgumentException——线上崩溃
     * 「The key must be an application-specific resource id」正是它。
     * 改用 res/values/plugin_panel_ids.xml 里声明的 id，编译期落在 0x7f… 段，
     * 天然满足校验，与缩略图那个 tag 互不干扰。
     */
    private val imageTapLockTag = R.id.plugin_image_tap_lock

    /**
     * 图片点按锁的持有时长（毫秒）。
     *
     * 取 20 秒：网络图下载的超时是 8 秒连接 + 15 秒读取，20 秒足够覆盖一次正常下载，
     * 又短到用户真想「再发一次」时不用干等。本质上是防手抖连点，不是精确同步——
     * 用一个能覆盖整个下载窗口的定额，比让窗口层回头通知渲染层解锁要稳得多。
     */
    private val TAP_LOCK_MS = 20_000L

    /**
     * 图片格子统一入口：上锁 → 显示加载态 → 执行 → 解锁。
     *
     * 所有因为「点了图片」而产生的提交都从这里过，插件侧不用关心。
     * 返回 true 表示这次真的执行了，false 表示正在处理上一个点按、本次被忽略。
     */
    /**
     * 从一条 commit 指令里扭出「这次真会去下载的地址」；扭不出来就返回空串。
     *
     * 【为什么不能直接用格子上的 imageUrl】
     * 插件的缩略图地址与点按要发的地址**可以不同**，而且这是常见用法：
     * 格子显示 pbs.twimg.com/…?name=small（省流量省时间），点按发 ?name=orig
     * （原图）。这时 window 层 publish 的 key 是原图地址，渲染层却拿缩略图地址
     * 去注册——两边永远对不上，进度一直不回调，圈会一直转。
     *
     * 还要处理「不是下载」的情况：commit 可能是一条 REPLACE/其他通道的普通文字，
     * 那根本就不会有下载。返回空串让转圈退回不确定进度，而不是订阅一个死 key。
     */
    private fun progressKeyOfCommit(raw: String): String {
        if (raw.isEmpty()) return ""
        val payload = when {
            raw.startsWith(IMAGE_URL_COMMIT_PREFIX) -> raw.removePrefix(IMAGE_URL_COMMIT_PREFIX)
            raw.startsWith(IMAGE_SHARE_COMMIT_PREFIX) -> raw.removePrefix(IMAGE_SHARE_COMMIT_PREFIX)
            else -> return ""
        }
        val o = runCatching { JSONObject(payload) }.getOrNull() ?: return ""
        // 分享通道可以是一组：取第一个（窗口层也是从第一个开始下的）
        o.optString("url", "").takeIf { it.isNotEmpty() }?.let { return it }
        val arr = o.optJSONArray("urls") ?: return ""
        for (i in 0 until arr.length()) {
            val u = arr.optString(i, "")
            if (u.isNotEmpty()) return u
        }
        return ""
    }
    private fun commitImageOnce(
        view: android.view.View,
        caption: String,
        /**
         * 这次点按要下载的媒体地址；本地图/内联图没有可观测的下载，传空串。
         *
         * 【为什么由调用方给，而不是在这里从 cell 里翻】本地图（IMAGE_COMMIT_PREFIX）
         * 与内联图（IMAGE_DATA_COMMIT_PREFIX）根本就没有网络读，传进来只会订阅一个
         * 永远不回调的 key，圈会一直转。所以只有网络图那一处传值。
         * 这个 key 必须与窗口层 publish 用的 url 逐字相同，两边不需要握手，
         * 靠同一个字符串对上。用 [progressKeyOfCommit] 从 commit 里扭而不自己拼。
         */
        progressKey: String = "",
        action: () -> Unit,
    ): Boolean {
        // 逐格上锁：只在**这一格**已经处理中时忽略本次点击。
        // 不能用一个全局标记——那样点第二张图会没有任何反应（见字段说明）。
        if (view.getTag(imageTapLockTag) == java.lang.Boolean.TRUE) return false
        view.setTag(imageTapLockTag, true)
        copyCaptionToClipboard(caption)
        /* 【视觉反馈分两层】
         *
         * ① 变暗 + 置灰 + 转圈：立刻让「点到了、正在忙」可见。
         *    网络图下载 8~15 秒，期间图不会变。若只置灰不给动画，用户会以为没反应
         *    而继续戳——旧版每戳一次就是一个新线程，输入框里会插进好几张同样的图。
         *
         * ② 锁在 [TAP_LOCK_MS] 后自动释放，而不是在 action() 返回时就释放。
         *    这是关键：图片的点击处理几乎都是「发出指令就返回」，真正的下载在
         *    窗口层的后台线程里（见 PluginPanelWindow 的 IMAGE_URL 分支）。
         *    若按 action() 返回就解锁，防连点等于没有——下一次点击照样能进来。
         *    用一个定额窗口挡住「手抖连点」这个真实场景，比精确等待下载结束简单得多，
         *    也不会因为下载失败（异常没走到解锁）把锁永久卡住。
         */
        view.isEnabled = false
        view.alpha = 0.45f
        val spinner = SpinnerOverlay(view)
        spinner.show(progressKey)
        view.postDelayed({
            try {
                action()
            } finally {
                view.postDelayed({
                    view.setTag(imageTapLockTag, java.lang.Boolean.FALSE)
                    spinner.hide()
                    view.isEnabled = true
                    view.alpha = 1f
                }, TAP_LOCK_MS)
            }
        }, 0)
        return true
    }

    /**
     * 盖在格子上的加载转圈（纯代码绘制，无资源依赖）。
     *
     * 画在被点那格的 foreground 层上，随点击出现、随动作结束移除。
     * 动画只改 Drawable 的 level（一个整数），不走布局、不重建位图，
     * 面板里几十个格子同时存在时也不会额外占内存。
     */
    private inner class SpinnerOverlay(private val anchor: android.view.View) {
        private var anim: android.animation.ObjectAnimator? = null
        private var drawable: RingDrawable? = null
        /** 当前订阅的下载地址；空串表示这一格没有可报进度的下载（本地图/内联图）。 */
        private var progressKey: String = ""
        private var progressListener: MediaProgress.Listener? = null

        /* 【为什么画在格子自己身上，而不是加个子 View】
         *
         * 面板的格子行是 LinearLayout（见 renderGrid 的 row），没有层叠概念，
         * 往里 addView 只会把转圈挤成并在右边的一列，而不是盖在图上。
         * 而 ImageView 自带 foreground 层——把转圈放那里，天然居中覆盖，
         * 不需要换父容器、也不改动既有布局。

         * 【尺寸必须等布局完成再定】ImageView 刚 new 出来时 width 还是 0，
         * 这时候 setBounds(0,0,0,0) 等于画布没有面积，整圈都画不出来。
         * 原先 "coerceAtLeast(1)" 只是把 0 换成 1，得到 1×1 的隐形转圈。
         * 所以尺寸不在这里定，交给 RingDrawable 在每次 draw 时读 bounds 现算，
         * 并在 setBounds 时按当次的实际宽高重算直径（见 RingDrawable.setBounds）。*/
        /**
         * @param key 这次要下载的媒体地址；有值就订阅真实进度，空串则无限转圈
         */
        fun show(key: String = "") {
            val iv = anchor as? android.widget.ImageView ?: return
            if (anim != null) return
            val d = RingDrawable(
                ring = RING_WIDTH_DP * ctx.resources.displayMetrics.density,
                accent = theme.keyTextColor,
                plate = plateColor(),
            )
            /* 【尺寸两条路都要走】
             *
             * ① 已经量过（多数情况：面板渲染完才点得到）：直接用当前宽高。
             * ② 还没量（width/height 为 0）：不能设 (0,0,0,0)——那等于画布没面积，
             *    弧一帧也画不出来，用户看到的就是「点了没反应」。
             *    挂一个 layout 监听，等真正有了尺寸再设 bounds。
             *
             * 之所以不能只依赖「foreground 会随 layout 自动重设 bounds」：
             * ImageView 确实会在 onSizeChanged 时同步 foreground 的 bounds，
             * 但那只在**尺寸发生变化**时触发。若是给一个已经量好、尺寸不再变的
             * ImageView 设 foreground，就不再有任何 layout 回调，bounds 会一直空着。
             */
            if (iv.width > 0 && iv.height > 0) {
                d.setBounds(0, 0, iv.width, iv.height)
            } else {
                iv.addOnLayoutChangeListener(object : android.view.View.OnLayoutChangeListener {
                    override fun onLayoutChange(
                        v: android.view.View, l: Int, t: Int, r: Int, b: Int,
                        ol: Int, ot: Int, or: Int, ob: Int,
                    ) {
                        if (v.width > 0 && v.height > 0) {
                            d.setBounds(0, 0, v.width, v.height)
                            v.invalidate()
                            v.removeOnLayoutChangeListener(this)
                        }
                    }
                })
            }
            iv.foreground = d
            iv.invalidate()
            /* 【动画只负责「准备好接进度」这件事】
             *
             * level 现在是双职责：有真实进度时它当进度刻度（0..LEVEL_MAX 映射 0..100%），
             * 没真实进度时它当旋转时钟。两种状态共用同一个 ObjectAnimator，
             * 所以这里照常启动——真进度一到，RingDrawable.setProgress 会把 mode
             * 切到 determinate，那个旋转动画随即被 cancel（继续转会让刻度乱跳）。 */
            val a = android.animation.ObjectAnimator.ofInt(d, "level", 0, LEVEL_MAX).apply {
                duration = 900
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
            }
            anim = a
            drawable = d
            a.start()
            // 订阅真实进度：窗口层那边一开始读字节就会回调，这里只管把数字交给 drawable
            progressKey = key
            if (key.isNotEmpty()) {
                val l = MediaProgress.Listener { read, total ->
                    val dd = drawable ?: return@Listener
                    if (total > 0) {
                        // 真进度：停掉旋转，改画帶刻度的弧
                        if (anim?.isStarted == true) {
                            anim?.cancel()
                            anim = null
                        }
                        dd.setProgress(read.toFloat() / total)
                        iv.invalidate()
                    }
                    // total <= 0：服务端没给长度，保持不确定进度（继续转圈，不谎报百分比）
                }
                progressListener = l
                MediaProgress.register(key, l)
            }
        }

        fun hide() {
            // 退订要先做：面板销毁后窗口层的下载线程可能还在报，
            // 留着监听就是往一个已经 detach 的 View 上写。
            progressListener?.let { MediaProgress.unregister(progressKey, it) }
            progressListener = null
            progressKey = ""
            anim?.cancel()
            anim = null
            drawable = null
            (anchor as? android.widget.ImageView)?.foreground = null
        }

        /** 背板底色：只由主题明暗决定，与底下是什么图无关。 */
        private fun plateColor(): Int {
            // keyTextColor 的亮度就是主题明暗的反照：
            //   文字亮（lum 高）⇒ 面板是深色主题 ⇒ 背板取近黑，衬亮色弧
            //   文字暗（lum 低）⇒ 面板是浅色主题 ⇒ 背板取近白，衬暗色弧
            val c = theme.keyTextColor
            val lum = (android.graphics.Color.red(c) * 299 +
                android.graphics.Color.green(c) * 587 +
                android.graphics.Color.blue(c) * 114) / 1000
            val rgb = if (lum > 128) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            // 留两成透明：看得出底下还有张图，又不至于让弧失去对比
            val alpha = if (lum > 128) 0xC0 else 0xD8
            return (rgb and 0x00FFFFFF) or (alpha shl 24)
        }
    }

    /**
     * 加载转圈本体：底下一块圆角背板 + 上面一圈会转的弧。
     *
     * 【为什么不直接画弧】弧直接压在图片像素上时，图片本身有明有暗，
     * 弧会时隐时现、看不出在转；而且纯白弧遇到白底图就完全消失。
     * 加一块半透明圆角背板，弧的对比度就由背板保证，与底下是什么图无关。
     *
     * 【为什么是正圆而不是跟随格子的椭圆】格子是矩形（尤其 span:2 的宽格子），
     * 按 bounds 画椭圆弧会得到一个被横向拉扁的圈，转起来像是变形。
     * 转圈应当是正圆：取宽高较小者定直径，居中摆放。
     */
    private class RingDrawable(
        private val ring: Float,
        /** 弧的颜色，跟面板文字色走，保证任何主题下都能看见 */
        private val accent: Int,
        /** 背板色（ARGB），已含透明度 */
        private val plate: Int,
    ) : android.graphics.drawable.Drawable() {

        private val platePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = plate
        }
        private val arcPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = ring
            strokeCap = android.graphics.Paint.Cap.ROUND
            color = accent
            alpha = 0xEE
        }
        /**
         * 进度轨道（整圈淡底线）。
         *
         * 只在确定进度时画：不确定进度不需要分母，画了轨道反而像个坏掉的进度条。
         * 用同一个 accent 色但压到很低的不透明度——它是参照，不该比实弧抢眼。
         */
        private val trackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = ring
            color = accent
            alpha = 0x38
        }

        /** 圆弧的可见直径上限：格子大时不要把圈画成满格，留出边距更像「加载中」。 */
        private var diameter: Float = 0f
        private var cx: Float = 0f
        private var cy: Float = 0f
        private var plateRadius: Float = 0f
        /**
         * 真实进度（0f..1f）；负数表示还没有真实进度，此时按旋转时钟走。
         *
         * 【为什么用负数当哨兵而不是另开一个 Boolean】下载可能真的停在 0%
         * （刚建连、还没读到第一个字节），0f 不能拿来表示「未知」。
         * 用 -1f 表示未知，0f 就是实打实的「已读 0 字节」，两者不会混淆。
         */
        private var progress: Float = -1f

        override fun setBounds(l: Int, t: Int, r: Int, b: Int) {
            super.setBounds(l, t, r, b)
            val w = (r - l).toFloat()
            val h = (b - t).toFloat()
            cx = l + w / 2f
            cy = t + h / 2f
            /* 【圈的大小：0.42 → 0.26】
             *
             * 0.42 是按「转圈是这一格的主角」定的：弧直径接近短边一半，
             * 背板再加一圈 padding，整块几乎盖满缩略图。用户反馈这个圈太大、
             * 把底下那张图挡得看不清——而点图时用户恰恰要确认「点的是哪张」。
             *
             * 缩到 0.26 之后，圈只占短边四分之一左右，位置仍在正中，
             * 图的大部分露出；描边同时从 2.5dp 收到 2.0dp（见 RING_WIDTH_DP），
             * 免得小圈配上粗笔画像一枚实心点。背板的 padding 也从 2.2 倍收到 1.6 倍，
             * 否则外圈那层半透明圆会比弧本身还显眼。
             * 下限仍按 ring * 3f 兜住小格子（0.26 时短边小于 24px 才会触发）。
             */
            diameter = (kotlin.math.min(w, h) * 0.26f).coerceAtLeast(ring * 3f)
            plateRadius = diameter / 2f + ring * 1.6f
        }

        /**
         * 设置真实进度（0f..1f）。负数 = 回到不确定进度（继续转圈）。
         *
         * 【为什么进度环要留一小段「底环」】下载到一半时，用户需要同时看见两件事：
         * 「还剩多少」（刻度）和「这是个环，不是饼图」（形状）。
         * 所以背板之外再画一圈极淡的整环作轨道，实弧按进度长上去。
         * 没有轨道时，进度 8% 会变成一小段孤零零的弧，看不出它在环上长。
         */
        fun setProgress(p: Float) {
            progress = p.coerceIn(-1f, 1f)
            invalidateSelf()
        }

        override fun draw(canvas: android.graphics.Canvas) {
            if (diameter <= 0f) return
            // 半透明背板（正圆），让弧在任何底图上都有对比度
            canvas.drawCircle(cx, cy, plateRadius, platePaint)
            val half = diameter / 2f
            val box = android.graphics.RectF(cx - half, cy - half, cx + half, cy + half)
            if (progress >= 0f) {
                // ── 确定进度：底环 + 按刻度生长的实弧，不再旋转 ──
                canvas.drawArc(box, -90f, 360f, false, trackPaint)
                // 至少给 3° 的可见量：0 字节时也让人看出「环在这儿，刚开始」
                val sweep = (progress * 360f).coerceIn(3f, 360f)
                canvas.drawArc(box, -90f, sweep, false, arcPaint)
            } else {
                // ── 不确定进度：只画 3/4 圈并旋转（留缺口才读得出在动） ──
                val start = -90f + level.toFloat() / LEVEL_MAX * 360f
                canvas.drawArc(box, start, 270f, false, arcPaint)
            }
        }

        // level 是本 Drawable 的动画时钟：ObjectAnimator 每帧改它，draw 跟着转
        override fun onLevelChange(l: Int): Boolean = true
        override fun setAlpha(alpha: Int) { arcPaint.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { arcPaint.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }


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
                    // 与 renderTabs 同一套兼容读取：label 优先，退回 title
                    val o = tabs.optJSONObject(i)
                    val lb = o?.optString("label", "").orEmpty().ifEmpty { o?.optString("title", "") ?: "" }
                    if (lb == want) {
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
                // 【压暗只在窗口容器那一层做，这里不再重复】
                // 之前每个格子/文字各带 panelTranslucent()，插件只画自己用得到的
                // 区域 → 间隙/下半屏没被覆盖（「压暗漏一半」）。后来改成在这里铺一层，
                // 但容器在 build194 又铺了一次同样的半透明色 → 开关开启时两层
                // 0x99 叠在一起，比设计值更暗。
                // 现在统一由 PluginPanelWindow 的容器负责：那一层铺满整个面板，
                // 位置与 InputView 的背景图完全重合（同一张图，同一次裁切）。
                // 内容层保持透明即可。
                setBackgroundColor(0)
                isFillViewport = true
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
            // 单一图片（新版统一形态）：包成单格 grid 复用既有渲染与提交流程。
            // 不单独写一套图片视图——那会有两处「点按后提交什么」的实现，
            // 迟早分叉成不一致的行为。
            "image" -> renderGrid(JSONObject().apply {
                put("type", "grid")
                put("cols", 1)
                put("cells", JSONArray().put(imageNodeToCell(node)))
            })
            else -> renderLabel(node)
        }
    }

    /**
     * 把 `{type:"image", src:{kind,value}, imageHeight}` 归一化成旧的格子字段。
     *
     * 【为什么要归一化而不是新增分支】宿主下游（缩略图加载、commitImage、
     * FILE 通道提交、copyText 写剪贴板）全都以「格子 + 字段名」为输入。
     * 在入口处一次性翻译成旧字段，下游一行都不用改，也就不会出现
     * 「新形态走通了渲染但提交走丢了」这种半条路的 bug。
     *
     * kind → 旧字段的对应关系就是 schema 里写明的那张表：
     *   ref   → imageRef   （插件目录文件名）
     *   data  → imageData  （内联 base64，需 imageExt）
     *   url   → imageUrl   （远程地址）
     *   share → imageUrl + share 标记（分享意图，按远程地址处理）
     */
    private fun imageNodeToCell(node: JSONObject): JSONObject {
        val src = node.optJSONObject("src")
        val kind = src?.optString("kind", "") ?: ""
        val value = src?.optString("value", "") ?: ""
        return JSONObject().apply {
            when (kind) {
                "data" -> {
                    put("imageData", value)
                    put("imageExt", node.optString("imageExt", "png"))
                }
                "url", "share" -> put("imageUrl", value)
                else -> put("imageRef", value)
            }
            node.optString("copyText", "").takeIf { it.isNotEmpty() }?.let { put("copyText", it) }
            node.optInt("imageHeight", 0).takeIf { it > 0 }?.let { put("imageHeight", it) }
            node.optString("text", "").takeIf { it.isNotEmpty() }?.let { put("text", it) }
        }
    }

    private fun renderLabel(node: JSONObject): View {
        val tv = Emoji17TextView(ctx)
        tv.text = node.optString("text", "")
        tv.textSize = node.optDouble("size", 17.0).toFloat()
        tv.setTextColor(theme.keyTextColor)
        // 【完善化】label 不再自带衬底：整棵树最外层（ScrollView/tabs outer）
        // 已铺统一压暗，插件画到/没画到的区域一致；这里保持透明。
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
            // 结构层不铺纯色（见 ScrollView 注释）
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
                // 结构层不铺纯色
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
                    // 说明文字随图一起写剪贴板：用户在聊天框发完图，粘一下就带上下文
                    val caption = cell.optString("copyText", "")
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
                        // 【2.8.14 图片格可自带 commit】默认点图 = 图片直插；若格子给了
                        // commit（例如图片剪贴板批量模式的「打勾」ACTION），就用它。
                        val imgCommit = cell.optString("commit", "")
                        setOnClickListener {
                            commitImageOnce(this, caption) {
                                commit(
                                    if (imgCommit.isNotEmpty()) imgCommit
                                    else if (isTgs) {
                                        FILE_COMMIT_PREFIX + JSONObject().put("name", imageName).toString()
                                    } else {
                                        IMAGE_COMMIT_PREFIX + imageName
                                    }
                                )
                            }
                        }
                        // 后台加载图片失败也不影响布局（缩略图缺省显示空框）
                        //
                        // 路径统一走 PluginFs.resolveUnder：`image` 可能是裸名
                        // （老契约，等价于根目录下这个文件），也可能是相对路径
                        // （assets/stickers/001.png）。越界时返回 null，这一格就按
                        // 「图不存在」渲染空框 —— 不崩、不越界、也不用手写 .. 检查。
                        //
                        // 【数据包路径也走这里】`@packId/x.png` 要按前缀换根，
                        // 光靠 resolveUnder(pluginDir) 永远找不到——那样数据包里的
                        // 贴纸「列在 ctx.assets 里、点开面板却是空框」，作者会以为
                        // 是自己路径写错了。pluginId 在就交给 resolveInRoots，
                        // 它内部对普通路径的行为与 resolveUnder 完全一致。
                        val path = if (pluginId != null) {
                            PluginFs.resolveInRoots(
                                org.fcitx.fcitx5.android.utils.appContext, pluginId, imageName,
                            )
                        } else {
                            pluginDir?.let { PluginFs.resolveUnder(java.io.File(it), imageName) }
                        }
                        if (path != null && path.exists()) {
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
                    // 【联网权限】WebView 加载挑战页同样是一次「因插件而产生的请求」：
                    // URL 来自插件面板模型，走的是宿主的 INTERNET 权限。
                    // 不拦的话，插件只要把任意地址塞进 webviewUrl 就能让宿主无授权外连，
                    // 而且比缩略图更彻底——那是整页 HTML + JS。
                    //
                    // 未授权时画一行说明而不是空白：空白会让用户以为挑战页加载失败，
                    // 反复点按；写明原因才会让他去打开开关。
                    if (pluginId == null || !NetForwarder.authorizeHostRequest(ctx, pluginId)) {
                        runCatching {
                            NetForwarder.recordHostRequestRejected(
                                pluginId ?: "unknown", wvUrl, "net disabled for plugin"
                            )
                        }
                        row.addView(TextView(ctx).apply {
                            text = ctx.getString(R.string.plugin_webview_net_denied)
                            textSize = 13f
                            // 次级文字色：Theme 没有专门的 sub-text 色，用主文字色压到半透明。
                            // 这和本文件里其他灰字（如 333 行的分隔线）是同一个做法。
                            setTextColor((theme.keyTextColor and 0x00FFFFFF) or 0x80000000.toInt())
                            setPadding(dp(8), dp(8), dp(8), dp(8))
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            weight = span.toFloat()
                        })
                        continue
                    }
                    val wvH = cell.optInt("webviewHeight", 260).coerceIn(120, 480)
                    val wv = android.webkit.WebView(ctx).apply {
                        // WebView 内容页自己有白底，这里保持不透明即可（不能透明否则看不清页面）
                        setBackgroundColor(theme.keyboardColor)
                        // 面板高度有限：挑战页可滚动缩放，JS 必开（Turnstile 全靠 JS）
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.loadWithOverviewMode = true
                        settings.useWideViewPort = true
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
                    // 代理覆盖是异步生效的：等它就绪再 loadUrl，否则首个请求会
                    // 抢在 setProxyOverride 之前发出（等于没走代理）。
                    // WebView 是独立网络栈，不认 java.net.Proxy——要单独套插件的
                    // 代理设置（总开关/每插件三态），否则配了代理后登录页仍直连。
                    WebViewProxy.apply(ctx, pluginId) { wv.loadUrl(wvUrl) }
                    continue
                }
                // v1.5 网络图片格子：{imageUrl:"https://..."}（可选 imageHeight）。
                // 后台下载 → 缩略图预览 → 点按提交 IMAGE_URL_COMMIT_PREFIX + JSON。
                // 下载由窗口层负责（渲染层只管画）；点按行为与 imageData 一致。
                val imageUrl = cell.optString("imageUrl", "")
                if (imageUrl.isNotEmpty()) {
                    // 说明文字随图写剪贴板（同 image 格子）
                    val caption = cell.optString("copyText", "")
                    val fixH = cell.optInt("imageHeight", 0)
                    // 与 imageData 同上：缩略图地址不必等于点按要发的地址。
                    // 典型用法：格子显示 pbs.twimg.com/…?name=small（省流量），
                    // 点按发 ?name=orig（原图）。
                    val urlCommit = cell.optString("commit", "")
                    /* 【缩略图也要能带 Referer（v1.12）】此前只有点按路径（commit 里的 ref）
                     * 支持 Referer，缩略图那条恒不带——Pixiv 的 i.pximg.net 因此必然 403，
                     * 结果就是「图钉在图床上但面板全是空框」。插件只能退回 net 通道自己下
                     * base64 塞 imageData，而 net 每轮只有 8 个请求，多图作品因此一次只能
                     * 取一张、要靠翻页看完——这正是「一个链接里有 9 张图却只能一张张看」
                     * 的成因。
                     * 让缩略图带上 Referer 之后，多图可以全走 imageUrl 格子：宿主在渲染时
                     * 后台并发下载，一个 net 请求都不占，9 张图一次就能全部铺出来。
                     * 只认 http/https，别让它变成给任意地址加任意头的开关。 */
                    val imageRef = cell.optString("imageRef", "").orEmpty()
                        .takeIf { it.startsWith("http://") || it.startsWith("https://") }
                        .orEmpty()
                    val iv = ImageView(ctx).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setPadding(dp(4), dp(4), dp(4), dp(4))
                        minimumHeight = cellHeightPx
                        // 占位先画个浅色空框，下载失败也保持可点（点按在窗口层会给出错误提示）
                        setBackgroundColor((theme.keyTextColor and 0x00FFFFFF) or 0x18000000)
                        setOnClickListener {
                            // 网络图：把「真会去下的那个地址」交给转圈。
                            //
                            // 不能直接传 imageUrl：插件可以用 commit 把点按改到另一个地址
                            // （缩略图 small / 点按 orig），那时 imageUrl 永远不会被下载。
                            // 也不传自己的 imageUrl 当兼容——对不上就退不确定进度，
                            // 至少圈还在转，不会停在一个假的 0%。
                            val pgKey = progressKeyOfCommit(urlCommit).ifEmpty { imageUrl }
                            commitImageOnce(this, caption, pgKey) {
                                if (urlCommit.isNotEmpty()) {
                                    commit(urlCommit)
                                } else {
                                    commit(
                                        IMAGE_URL_COMMIT_PREFIX +
                                            JSONObject().put("url", imageUrl).apply {
                                                if (imageRef.isNotEmpty()) put("ref", imageRef)
                                            }.toString()
                                    )
                                }
                            }
                        }
                    }
                    loadUrlThumbnail(iv, imageUrl, dp(fixH.coerceAtLeast(56)), imageRef)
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
                    // 说明文字随图写剪贴板（同 image 格子）
                    val caption = cell.optString("copyText", "")
                    val ext = cell.optString("imageExt", "png").lowercase()
                        .takeIf { it == "png" || it == "jpg" || it == "jpeg" || it == "webp" } ?: "png"
                    // 【缩略图与原图可以不是同一张】格子里的 base64 默认就是「点按要提交的东西」，
                    // 但解析类插件（Pixiv/X 作品解析）的真实需求相反：
                    //   显示一张小图（省流量、省解码，面板几十张图也不会 OOM）
                    //   点按却要发原图（用户要的是画质，不是缩略图）
                    // 所以格子允许自带 `commit`：填了就用它，不填才走默认的 IMAGE_DATA 通道。
                    // 插件填的通常就是 IMAGE_URL_COMMIT_PREFIX + 原图地址，直接复用已有下载链路。
                    val dataCommit = cell.optString("commit", "")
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
                            commitImageOnce(this, caption) {
                                if (dataCommit.isNotEmpty()) {
                                    commit(dataCommit)
                                } else {
                                    commit(
                                        IMAGE_DATA_COMMIT_PREFIX +
                                            JSONObject().put("data", imageData).put("ext", ext).toString()
                                    )
                                }
                            }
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
                // v1.7 图标格子：{icon:"<内置名|插件id指向的icon.xml>", pluginId?, text, commit}
                //
                // 【为什么要有这种格子】收纳盒原先把每个被收纳插件画成纯文字块，
                // 一列小字挤在一起既难认也难点。插件图标体系（PluginIcons）现成：
                // 插件自带 icon.xml 优先、宿主内置 ic_baseline_* 兜底、全落空回退
                // extension——图标+插件名竖排一格，与「更多」面板里看到的完全一致。
                //
                // 【为什么走 PluginIcons 而不是 ImageView+手写解析】那条路会把
                // 「插件自带图是外部输入」的所有防护（体积上限、runCatching、
                // tint 兼容深色主题）重抄一遍；直接复用现成入口，坏图退回内置，
                // 绝不让一个坏图标拖垮整个面板。
                val iconName = cell.optString("icon", "")
                if (iconName.isNotEmpty()) {
                    val box = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        setPadding(dp(6), dp(10), dp(6), dp(10))
                        minimumHeight = cellHeightPx
                        // commit 允许为空（纯展示格），与文字格子同语义
                        if (commitText.isNotEmpty()) setOnClickListener { commit(commitText) }
                    }
                    // 图标：插件自带（pluginId 指向包根 icon.xml）优先，其次内置名，
                    // 最后 PluginIcons 内部兜底，任何一层失败都不会画出空白格
                    val d = runCatching {
                        PluginIcons.drawableOf(ctx, cell.optString("pluginId", "").ifEmpty { null }, iconName)
                    }.getOrNull()
                    if (d != null) {
                        box.addView(ImageView(ctx).apply {
                            setImageDrawable(PluginIcons.tint(d, theme.keyTextColor))
                            // 28dp：图标格子是收纳盒的主体内容，比状态区 24dp 大一档更易点；
                            // 下方还有名称小字，整格高度由内容自然撑开
                            val s = dp(28)
                            layoutParams = LinearLayout.LayoutParams(s, s).apply { gravity = Gravity.CENTER }
                        })
                    }
                    if (text.isNotEmpty()) {
                        box.addView(Emoji17TextView(ctx).apply {
                            this.text = preview?.invoke(text) ?: text
                            textSize = 13f
                            gravity = Gravity.CENTER
                            maxLines = 2
                            setPadding(dp(2), dp(4), dp(2), 0)
                            setTextColor(theme.keyTextColor)
                        })
                    }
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
                    // 【完善化】文字格子不再自带衬底：整棵树最外层统一压暗，
                    // 插件画到/没画到的区域一致，不再出现「压暗漏一半」。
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
            // 【压暗只在窗口容器那一层做，这里不再重复】tabs 没有外层 ScrollView，
            // 但容器那层本身铺满整个面板（同一张背景图、同一次裁切），tabs outer
            // 保持透明即可，避免开关开启时两层 0x99 叠加变暗。
            setBackgroundColor(0)
        }
        val tabBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            // 【完善化】页签栏不再单独铺衬底：tabs outer 已铺统一压暗，
            // 页签未选中态透出统一背景，选中态仍用激活色标识。
        }
        // 正文滚动容器：tabBar 固定顶部，body 超高时滚动（宿主通用能力）。
        // 嵌套（二级分类）时不包 ScrollView——由外层一级 tabs 的 bodyScroll 统一滚动，
        // 避免两级滚动容器嵌套导致滚动冲突。
        val bodyScroll = if (embedBody) null else ScrollView(ctx).apply {
            isFillViewport = false
            // 结构层不铺纯色
        }
        val bodyContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            // 结构层不铺纯色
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
            // 页签标题：优先读 label，读不到再读 title。
            //
            // 【为什么要兼容两个名字】这里是历史遗留的约定分歧：
            //   · schema/panel.json 与公共库 meng.ui.tabs() 的注释写的是 title；
            //   · 渲染器与现有 17 个插件实际用的是 label。
            // 两边都只认一个名字时，写另一边的插件页签就是空白——不是崩，
            // 是「标题栏一片空白、正文却正常」，最难被当成 bug 报上来。
            // 统一改名要动所有存量插件包，代价远大于在这里多读一个字段。
            val label = t.optString("label", "").ifEmpty { t.optString("title", "") }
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
                                // 【完善化】未选中页签不再带衬底：统一压暗由 tabs outer 负责
                                tv.setBackgroundColor(0)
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
                    // 【完善化】未选中页签不再带衬底：统一压暗由 tabs outer 负责
                    setBackgroundColor(0)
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
    /** 插件面板的半透明衬底：结构层透明、文字/页签用它兜底，让主题背景图透出压暗效果 */
    private fun panelTranslucent(): Int =
        if (org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance()
                .advanced.pluginPanelBackgroundDim.getValue()
        ) (theme.keyboardColor and 0x00FFFFFF) or 0x99000000.toInt()
        else 0x00000000

    private fun dp(value: Int): Int =
        (value * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /**
     * 图片格子声明的「附带文字」→ 系统剪贴板。
     *
     * 【为什么是显式字段，而不是拿 text 就用】第一版是「凡图片格子有 text 就写剪贴板」，
     * 结果把一堆纯界面提示也塞进了用户历史：
     *   `第 1 张`、`🖼️ 生图完成，点按图片 = 插入输入框`、`档 3`、`xxx · 点图片直插原图`。
     * 而宿主的剪贴板历史会把每一次 primaryClip 变化都收进库，用户翻历史时
     * 满屏都是「第 1 张」这种没有内容的行——比不给文字更糟。
     *
     * 所以改成插件显式声明：格子里写 `copyText` 才复制，不写就什么都不做。
     * `text` 仍然只是格子的显示文字（多数图片格子压根不显示），两者互不牵连。
     *
     * 三条约束：
     *  ① 只在 copyText 非空时写 —— 不声明就不碰用户的剪贴板；
     *  ② 失败静默 —— 有的系统在后台限制剪贴板访问，抛异常不该让发图一起失败；
     *  ③ 用系统 ClipboardManager，不用插件里的 ClipboardManager（那是剪贴板历史库，
     *    写它等于凭空往用户的历史里塞一条他没复制过的东西）。
     */
    private fun copyCaptionToClipboard(caption: String) {
        if (caption.isEmpty()) return
        /* 【必须过插件开关】
         *
         * 这一处是「点图直插」路径（IMAGE / IMAGE_DATA 格子），与窗口层的
         * IMGURL / IMGSHARE（走 copyCaptionForShare）是两个入口。原来这里只写
         * 剪贴板、不看设置，于是 autoCopyCaption 只对分享路径生效：用户在
         * 插件设置里关掉「自动复制说明文字」，点图还是往剪贴板里塞——
         * 关了没用，是比没有这个开关更坏的体验。
         *
         * 收口到 PluginHost.autoCopyCaptionEnabled 之后，三处触发点共用同一个
         * 判据，默认值也只有 manifest 一处来源。
         */
        val pid = pluginId ?: return
        if (!org.fcitx.fcitx5.android.plugin.PluginHost.autoCopyCaptionEnabled(pid)) return
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager
            cm?.setPrimaryClip(
                android.content.ClipData.newPlainText("plugin image caption", caption)
            )
        }
    }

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
    private fun loadUrlThumbnail(iv: ImageView, url: String, targetPx: Int, referer: String = "") {
        // 【联网权限】这是「因插件而产生的请求」（插件面板里的图片格），
        // 必须经过插件联网的两道开关。见 NetForwarder.authorizeHostRequest。
        // 没有授权（或拿不到 pluginId）：显示占位框，不下载。
        // 拒绝也落一条日志，让用户在联网页能看出「贴纸没加载是因为没授权」。
        if (pluginId == null) return
        val pid = pluginId
        if (!NetForwarder.authorizeHostRequest(ctx, pid)) {
            runCatching { NetForwarder.recordHostRequestRejected(pid, url, "net disabled for plugin") }
            return
        }
        val token = Any()
        iv.tag = token
        Thread {
            val started = System.nanoTime()
            val bytes = runCatching {
                val conn = NetProxySettings.open(ctx, pid, url) as java.net.HttpURLConnection
                conn.connectTimeout = 6_000
                conn.readTimeout = 12_000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (MengIME plugin panel)")
                if (referer.isNotEmpty()) {
                    conn.setRequestProperty("Referer", referer)
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    NetForwarder.recordHostRequest(
                        pid, url, "GET", code, 0, 0, started, "non-2xx thumbnail"
                    )
                    return@runCatching null
                }
                val bs = conn.inputStream.use { it.readBytes() }
                if (bs.size > IMAGE_DATA_MAX_BYTES) {
                    NetForwarder.recordHostRequest(
                        pid, url, "GET", code, 0, bs.size.toLong(), started, "oversized thumbnail"
                    )
                    return@runCatching null
                }
                NetForwarder.recordHostRequest(
                    pid, url, "GET", code, 0, bs.size.toLong(), started, null
                )
                bs
            }.getOrNull() ?: return@Thread
            val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                .getOrNull() ?: return@Thread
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
         * 加载转圈的 level 满值。
         *
         * Drawable 的 level 是 0..10000 的整数刻度（系统约定），转圈把这个区间
         * 映射成一整圈 360°。用常量而不是散落的魔法数，是因为 RingDrawable
         * 和 ObjectAnimator 两端必须对齐：一端改 3600、另一端还是 10000，
         * 弧就会转不到一圈或多转几圈。
         */
        private const val LEVEL_MAX = 10000
        /**
         * 环的描边宽度（dp）。转圈画在图片格子的正中央，直径已缩到格子的
         * 四分之一左右（见 [RingDrawable.setBounds]），描边必须跟着收细，
         * 否则小圈会被自己的笔画糊成一团。
         */
        private const val RING_WIDTH_DP = 2.0f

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

        /**
         * 「带说明分享」通道（v1.8）：commit 前缀 + JSON `{"url":"…","ref":"…","cap":"…"}`。
         *
         * 【为什么不复用 IMAGE_URL 再加个 cap 字段】两者落点完全不同：
         * IMAGE_URL 是**提交**语义（commitContent 把图插进当前输入框，图会随输入框内容
         * 一起发出去）；本通道是**分享**语义（拉起系统分享面板选 App）。
         * 混用一个前缀，窗口层就得在同一个分支里判「要不要弹分享」，
         * 而这两件事的用户意图本来就不同：一个是「插进来」，一个是「发出去」。
         *
         * 【caption 的真实限制】ACTION_SEND 只有一个 EXTRA_TEXT 能传文字，
         * 各接收端自己解释：WhatsApp/Telegram 显示在图下方当说明，Gmail 进正文，
         * 微信/QQ 不可靠（可能拆成两条或直接丢）。这不是实现缺陷，是协议本身没有
         * caption 槽位——宿主能做的是「把文字放进 EXTRA_TEXT」，剩下的交给接收端。
         *
         * 【安全边界】与 IMAGE_URL 同一套：只收 http/https，下载后过 [looksLikeImage]，
         * 落盘目录固定 gen/、文件名由宿主生成。
         */
        const val IMAGE_SHARE_COMMIT_PREFIX = "\uE008IMGSHARE\uE008"

        /** 单张内联图片上限：24MB。
         *
         *  原来是 4MB（与当时的 NetForwarder 响应上限同口径）。图站插件要把
         *  真正的大图塞进面板，4MB 把绝大部分原图都挡在外面——而且是静默
         *  挡掉（解码后尺寸超限就不 setImageBitmap），用户只看到空框。
         *
         *  取 24MB 而不是跟 [NetForwarder.MAX_RESPONSE_BYTES] 一样给 32MB：
         *  这里是**解码后**的字节数，进到这个分支的已经是 base64 解码完的
         *  原始图片数据，而 32MB 的 PNG 解码成位图后（RGBA，每像素 4 字节）
         *  动辄一二百 MB，低端机上直接 OOM。24MB 覆盖了实测的主流原图
         *  （wallhaven 16MB、yande.re 7MB、pixiv 常 10MB 内），
         *  再大的那些本来也不敢在键盘面板里解码。 */
        const val IMAGE_DATA_MAX_BYTES = 24 * 1024 * 1024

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
