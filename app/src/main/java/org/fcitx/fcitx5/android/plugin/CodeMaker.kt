/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.MultiFormatWriter
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.File

/**
 * 码制编解码的宿主侧实现（ZXing）。
 *
 * 【为什么必须在宿主侧】插件跑在 QuickJS 沙箱里：没有文件系统、没有图像解码、
 * 没有 base64（连 btoa/atob 都没有）。而「把一段文字画成二维码」「从一张图里
 * 读出内容」两件事都要真实位图运算。所以插件只画 UI、宿主做算法，
 * 与 LUADICT / ACT 通道同一个分工。
 *
 * 【为什么不是只做二维码】ZXing 的 core 同时覆盖 15 种码制，
 * 生成与识别各走一个多态入口（MultiFormatWriter / MultiFormatReader），
 * 多支持一种码制的成本几乎只是「名字多一项」——那就不该只给二维码开个专口，
 * 直接做成通用通道，插件要哪种码制都能用（活动码、商品条码、名片码、
 * 票据码、库存条码都是真实场景）。
 */
object CodeMaker {

    /**
     * 支持的码制清单：码制 id → (显示名, ZXing 格式, 能否生成, 能否识别)。
     *
     * 【为什么分「能否生成/识别」两列】ZXing 的生成与识别能力并不对称：
     *   - 一维条码（EAN/UPC/ITF/Codabar/Code39/93/128）都能生成也能识别；
     *   - PDF417 / Aztec / DataMatrix / MaxiCode 能生成，识别在 core 里也支持，
     *     但 MaxiCode 只能识别、不能生成（纯写入器未提供）。
     * 把这张表交给插件（ctx.codeFormats），插件就不必硬编码任何码制名——
     * 宿主升级 ZXing 后新增的码制，插件自动跟着出现。
     */
    val FORMATS: List<FormatInfo> = listOf(
        FormatInfo("qrcode", "二维码", true, true),
        FormatInfo("aztec", "Aztec", true, true),
        FormatInfo("datamatrix", "Data Matrix", true, true),
        FormatInfo("pdf417", "PDF417", true, true),
        FormatInfo("code128", "Code 128", true, true),
        FormatInfo("code39", "Code 39", true, true),
        FormatInfo("code93", "Code 93", true, true),
        FormatInfo("codabar", "Codabar", true, true),
        FormatInfo("ean8", "EAN-8", true, true),
        FormatInfo("ean13", "EAN-13", true, true),
        FormatInfo("upca", "UPC-A", true, true),
        FormatInfo("upce", "UPC-E", true, true),
        // UPC-EAN-EXTENSION-5 不是独立码制，是 EAN 的附加码，单独生成没有意义
        FormatInfo("itf", "ITF（交叉二五）", true, true),
        // —— 以下三种只能识别、不能生成：ZXing 只提供了 reader ——
        // MaxiCode：物流面单（UPS）
        FormatInfo("maxicode", "MaxiCode", false, true),
        // GS1 DataBar（原 RSS）：生鲜/药品的商品条码，国内少见、欧美常见
        FormatInfo("rss14", "GS1 DataBar", false, true),
        FormatInfo("rssexpanded", "GS1 DataBar Expanded", false, true),
    )

    data class FormatInfo(
        val id: String,
        val label: String,
        val canEncode: Boolean,
        val canDecode: Boolean,
    )

    /** 识别结果：一张图里可能同时含多个码（MultiReader），所以是列表 */
    data class Found(
        val text: String,
        val format: String,
        /** 各码在源图中的相对位置（0~1），供插件画框示意；无定位时为空 */
        val x: Float = 0f,
        val y: Float = 0f,
    )

    data class EncodeResult(
        val ok: Boolean,
        val fileName: String = "",
        val format: String = "",
        val bytes: Int = 0,
        val error: String = "",
        /**
          * 非致命警告：图已生成，但可能不好扫。
          *
          * 【为什么单独一个字段而不是走 error】背景图这件事，生成成功 ≠ 能扫出来——
          * 照片暗部多、纹理太密的时候，中心载码块虽然极性正确，但局部二值化仍可能
          * 判错。这种情况下让生成「失败」是错的（用户看不到图，也不知道该调什么），
          * 应当把图给他，同时告知「可以换个对比更明显的图」。
          */
        val warning: String = "",
    )

    data class DecodeResult(
        val ok: Boolean,
        val items: List<Found> = emptyList(),
        val error: String = "",
    )

    /** 生成图的长边像素：二维码内容多时需要足够像素才能扫得动 */
    private const val MAX_EDGE = 1024
    private const val MIN_EDGE = 256

    /**
     * 【历史说明·已移除】这里曾有 PHOTO_SLOT：3×3 子格的点亮序位表。
     *
     * 后来的方案先改成「整模块平涂 + 亮度区间映射」，再改成现在的「照片铺满 +
     * 中心载码」，两张表（PHOTO_SLOT、htMask/hueMask）都已删掉。留这段注释是为了
     * 让后来的人知道那条路为什么被放弃：**信息量上限**。3×3 里中心格必须留给
     * 码值、只有 8 格可自由上色，而且模块亮度为了可扫被压在 26/255 附近，
     * 照片的明暗和饱和度一起塌掉。实测成图与照片的色差中位只剩 4（全量程 255），
     * 视觉模型判断「看不出照片，像彩色噪点矩阵」。
     *
     * 换句话说：不是调参没调好，是这个结构本身装不下照片。
     */
    /** 识别前置缩放：超大图先缩小，避免 OOM（扫码不需要原图分辨率） */
    private const val DECODE_MAX_EDGE = 1600

    fun formatOf(id: String): FormatInfo? =
        FORMATS.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

    /**
     * 生成样式（自定义外观）。全部为空 = 传统黑白方块。
     *
     * 【自由度边界】ZXing 的 Writer 只输出「黑/白模块矩阵」，颜色、形状、logo
     * 都不在它的参数里——但矩阵本身就是模块网格，**自己画**就能做全套视觉定制。
     * 所以这里的做法是：让 Writer 只算「哪些模块是黑的」（1 像素/模块），
     * 再由本类按样式渲染像素。这样能做的定制：
     *   - 前景色/背景色（任意色值，含深色底浅色码）
     *   - 模块形状（方块 / 圆点 / 圆角）
     *   - 静区宽度（模块数）
     *   - 中心 logo（自动留白边，配高纠错等级仍可扫）
     * 做不到的（不是本类限制，是二维码规范限制）：
     *   - 改定位图案（三个角上的回字）—— 改了扫码器就定位不到
     *   - 非整数缩放的「平滑」边缘 —— 会造成模块边界模糊，直接掉识别率
     */
    data class Style(
        /** 前景色（模块色），"#RRGGBB"；空 = 纯黑 */
        val fg: String = "",
        /** 背景色，"#RRGGBB"；空 = 纯白。深底浅码要把 fg 设浅、bg 设深 */
        val bg: String = "",
        /** 前景渐变第二色；空 = 不使用渐变 */
        val fg2: String = "",
        /** 背景渐变第二色；空 = 不使用渐变 */
        val bg2: String = "",
        /** 渐变方式：none / linear（线性）/ radial（径向） */
        val gradient: String = "none",
        /** 线性渐变角度（度）。0=从左到右，90=从上到下 */
        val angle: Int = 0,
        /**
         * 模块形状：square / rounded / extra-rounded / dot / classy / classy-rounded
         *
         * classy 系列是「按邻居自动圆角」：只圆“外面没有相邻黑块”的那几个角，
         * 于是连成一片的区域边缘是圆的、内部接缝是直的——这是 qr-code-styling
         * 里视觉上最“高级”的一档，做法也正是读邻居位（本类自己画才能做到）。
         */
        val shape: String = "square",
        /** 定位角外框形状：square / rounded / extra-rounded / dot */
        val eyeFrame: String = "square",
        /** 定位角内点形状：square / dot */
        val eyeBall: String = "square",
        /** 定位角颜色；空 = 同前景色（想突出三个角就单独设） */
        val eyeColor: String = "",
        /**
         * 定位角「白色分隔环」的不透明度（40~100，默认 100 = 完全不透明）。
         *
         * 【这是什么】三个回字是「黑环 1 : 白环 1 : 黑心 3 : 白环 1 : 黑环 1」
         * 的三层同心结构，中间那圈白环在实现上是「用背景色把 7×7 里内缩一模块
         * 的部分重新盖掉」挖出来的。它是一块**实心背景色**，所以在一张照片或
         * 深色渐变上，这三个角连同它们的白环就是画面里最突兀的东西。
         * 这个旋钮把白环的覆盖力度降下来，让角的颜色透一部分进来，环看起来更柔。
         *
         * 【为什么下限锁在 40】白环唯一的作用是把外框黑环和内心 3×3 隔开，
         * 让扫描器沿中心线扫到「黑白白白黑黑黑」这个 1:1:3:1:1 的节奏。
         * ```
         *   α=100 → 环 = 背景色（黑白码上是纯白，与黑环差 255）
         *   α= 70 → 环 ≈ #4C4C4C（差 76）
         *   α= 40 → 环 ≈ #666666（差 102，仍是安全的灰）
         *   α= 20 → 环 ≈ #333333（差 51，局部二值化开始把 7 模块读成 5 模块）
         * ```
         * 环一旦和黑环糊成一片，回字就不成形，定位直接失败。所以这里收在
         * 40~100，插件侧给的是 100 / 85 / 70 三档。
         */
        val eyeRingAlpha: Int = 100,
        /** 中心 logo：插件目录里的图片文件名；空 = 不加 */
        val logo: String = "",
        /** logo 边长占码图短边的百分比（10~30，默认 22） */
        val logoScale: Int = 22,
        /** logo 周围留白（占 logo 边长的百分比，默认 8） */
        val logoMargin: Int = 8,
        /**
         * 背景图：插件目录里的图片文件名；空 = 不用背景图。
         *
         * 【语义】照片**整张铺满码区**（含静区以外的每一个像素都是照片本身），
         * 二维码直接生成在照片上面：
         * ```
         *   照片 → 铺满 (mw×scale) × (mh×scale)
         *   码值 → 只盖每个模块中心 scale/3 见方的一小块（约占面积 11%）
         * ```
         * 不是网点、不是把照片压成 mw×mh 个色块、也不是整模块平涂。
         * 照片的纹理和层次完整保留（实测模块内亮度 SD 是纯照片的 1.01~1.05 倍，
         * 而「整模块平涂的区间映射」只有 0.5 倍——那才是看起来像马赛克的原因）。
         *
         * 【为什么只盖 1/9 就能扫】解码器在模块中心取样，只要中心那一小块极性
         * 正确，整模块不需要平涂。中心块的亮度锁在极值上（决定极性），色度取自
         * 照片该点的色相再拉到 gamut 边界——黑块是「深橙」而不是纯黑，视觉上
         * 融进照片，但灰度转换后 Y 仍是极值，扫码器照样认。
         *
         * 【必须保护的结构件】三个定位角、定时图案、格式信息、版本信息，以及
         * **校正图案（alignment pattern）**。校正图案这一条最容易漏：版本 2 以上
         * 才有，版本 4（33×33）在 (26,26) 有一个 5×5。它被照片盖掉后，扫描器的
         * 透视校正找不到参照点——实测即使把照片压成纯中灰（完全无纹理）也解不
         * 出来。定位角干净不代表网格能建起来。
         */
        val bgImage: String = "",
        /**
         * 背景图强度 0~100。
         *
         * 0 = 关（照片完全不参与，就是普通二维码）。
         *
         * 大于 0 时照片一定**全对比度铺满**，强度只控制中心载码块的**亮度间隔**：
         * ```
         *   dim = (1 - α) × 40        黑块 Y = dim        白块 Y = 255 - dim
         *   α=100 → 0 / 255（间隔 255，纯黑纯白，最稳）
         *   α= 60 → 16 / 239（间隔 223）
         *   α=  1 → 40 / 215（间隔 175，设计下限）
         * ```
         * 强度越低，中心块越接近照片本身的亮度、越融图，但极性裕量越小。
         *
         * 【为什么下限锁在 175】实测 33 模块 × 模块边长 24~27px × 2 类照片（插画 /
         * 实拍）× 5 种后处理（原图 / 缩 800 / 缩 800+模糊 / JPEG q75 / JPEG q50）：
         * ```
         *   间隔 255（Y 0/255）   → 全部解出
         *   间隔 215（Y 20/235）  → 全部解出
         *   间隔 175（Y 40/215）  → 全部解出   ← 设计下限
         *   间隔 145（Y 55/200）  → 模糊后失败
         * ```
         * 所以 dim 封顶 40，间隔不会低于 175。**日常推荐 80~100**（几乎不损失可扫性）。
         *
         * 【尺寸也很重要】成图长边必须 ≥800，否则聊天软件会二次压缩。见下面
         * floorScale 那段注释：短文本原本只出 444，走 JPEG q50 时中心块边界被
         * 8×8 DCT 分块量化啃掉，1024 的图能过的参数在 444 上过不了。
         */
        val bgStrength: Int = 0,
        /**
         * 码下文字：把编码内容印在图里，随图一起发出去，收图的人不用扫就知道是什么。
         *
         * 【为什么不是一律印】长网址/整段文字印出来能占半个屏幕，还会把码挤小。
         * 所以由插件决定印不印、印多少：`caption` 是**已经截好**的字符串，
         * 宿主只负责排版与绘制，不做截断决策（截断规则属于插件业务）。
         *
         * 【为什么不影响可扫性】文字画在码图**下方新增的一条空白带**上，
         * 不覆盖任何模块，也不动静区——整张图的宽度不变、码原位不动。
         * 哈希里带上它，因为它是「同一内容不同图」的真实差异。
         */
        val caption: String = "",
        /** 码下文字的字号档位：小 / 中 / 大（对应短边百分比） */
        val captionSize: String = "中",
    )

    /**
     * 把文本编码成码图，存进插件目录并返回文件名。
     *
     * 落盘到**插件根目录**（不是子目录）：宿主图片格子只接受根目录的扁平文件名
     * （IMAGE_COMMIT_PREFIX 的路径穿越防护不允许分隔符），放子目录里就画不出来。
     * 文件名由宿主生成（插件给不了路径），按「内容+参数」哈希去重：
     * 同一段文字反复点按不会堆出一串副本。
     */
    fun encode(
        pluginId: String,
        text: String,
        formatId: String = "qrcode",
        size: Int = 0,
        margin: Int = -1,
        ec: String = "",
        style: Style = Style(),
    ): EncodeResult {
        if (text.isEmpty()) return EncodeResult(false, error = "empty text")
        val info = formatOf(formatId) ?: return EncodeResult(false, error = "unknown format: $formatId")
        if (!info.canEncode) return EncodeResult(false, error = "not encodable: ${info.id}")
        val fmt = zxingFormatOf(info.id) ?: return EncodeResult(false, error = "unsupported: ${info.id}")

        // 尺寸：默认按内容长度自适应——短文本 512、长文本 1024，
        // 否则「一大段网址」在小图上会糊成一团，扫不出来。
        val edge = if (size in MIN_EDGE..MAX_EDGE) {
            size
        } else {
            when {
                text.length <= 32 -> 512
                text.length <= 128 -> 768
                else -> MAX_EDGE
            }
        }
        val qz = if (margin in 0..16) maxOf(margin, 1) else 2
        val fgColor = parseColor(style.fg) ?: 0xFF000000.toInt()
        val bgColor = parseColor(style.bg) ?: 0xFFFFFFFF.toInt()
        val fg2Color = parseColor(style.fg2)
        val bg2Color = parseColor(style.bg2)
        // ── 颜色统一调度 ──
        //
        // 【以前的问题】成图里有好几处「自己另取一个色」，跟用户的颜色设计不是一套：
        //   定位角        → 恒用 foreground 的**实色**，渐变色根本到不了三个角
        //   定位角白环    → 恒用 background 的实色，不带渐变
        //   码下文字      → 恒用前景实色
        //   logo 留白块   → 恒用背景实色
        //   照片模式功能区 → 写死纯黑/纯白
        //   一维码        → 只有 fg/bg 两个实色，没有渐变
        // 于是选了「渐变紫夜」之后，模块是渐变的、三个角是纯色块、条码是纯色的，
        // 一张图上同时存在两套配色逻辑。
        //
        // 现在统一成：**任何前景元素都用前景那支画笔（含渐变），任何背景元素都用
        // 背景那支画笔（含渐变）**；只有「用户显式点名要一个颜色」的定位角例外——
        // 那一刻他要的就是那个纯色，不该被渐变盖掉。
        val eyeTint = parseColor(style.eyeColor)
        // 白环不透明度。下限锁 40：环是用来把外框黑环和内心 3×3 隔开的，
        // 太透明就与黑环糊成一片，回字不成形，扫码器直接定位不到（见 Style.eyeRingAlpha）。
        val ringAlpha = style.eyeRingAlpha.coerceIn(40, 100) * 255 / 100

        val ecLevel = when (ec.lowercase()) {
            "l", "low" -> ErrorCorrectionLevel.L
            "q", "quartile" -> ErrorCorrectionLevel.Q
            "h", "high" -> ErrorCorrectionLevel.H
            else -> ErrorCorrectionLevel.M
        }
        // 基础 hints：静区由本类自己画（要按模块网格控制形状），所以这里给 0
        val hints = HashMap<EncodeHintType, Any>().apply {
            put(EncodeHintType.CHARACTER_SET, "UTF-8")
            put(EncodeHintType.MARGIN, 0)
            if (info.id == "qrcode") put(EncodeHintType.ERROR_CORRECTION, ecLevel)
        }

        // 只有这三种是真·二维模块阵，能按模块形状渲染。
        // PDF417 是一维叠层、其余是一维：它们只有「条/空」，圆点/圆角没有意义。
        val moduleGrid = info.id in setOf("qrcode", "aztec", "datamatrix")
        // var 而非 val：码下文字是「画在下方新增一条带」上的，要整张换掉。
        var bmp: Bitmap
        val extraHeight: Int
        // logo 避让区（像素，已对齐到模块网格）。
        // 由下面的 moduleGrid 分支算出：模块循环要按它跳过绘制，drawLogo 要按它定位。
        // 一维码/叠层没有模块网格，保持 null，那条路沿用旧的「铺底块再画」。
        var logoHolePx: android.graphics.Rect? = null
        if (moduleGrid) {
            // 让 Writer 只算模块网格：宽高给 1、静区给 0 → 返回 1 像素/模块的矩阵
            //
            // 【已实测，不是推测】QR 给 1×1 返回 21×21；Aztec 给 1×1 返回 15×15；
            // DataMatrix 给 1×1 返回 10×10 / 32×8（可能是长方形）。
            // 三者都保持「1 像素 = 1 模块」，所以下面按模块数算整数倍不会错。
            val grid = runCatching { MultiFormatWriter().encode(text, fmt, 1, 1, hints) }
                .getOrElse { e -> return EncodeResult(false, error = friendlyEncodeError(e, info.id, text)) }
            val mw = grid.width
            val mh = grid.height
            // ── 背景图：照片铺满 + 中心载码 ──
            // 只对二维码开：Aztec / Data Matrix 的定位结构不在三个角上，
            // 「中心载码」这个几何前提不成立，风险大于收益。
            //
            // 【α 只控制中心块的亮度间隔】照片本身**始终全对比度铺满**，
            // 所以 α 调低是「中心块更融图」，不是「照片更淡」。见 Style.bgStrength。
            val photoAlpha = style.bgStrength.coerceIn(0, 100) / 100f
            val usePhoto = style.bgImage.isNotEmpty() && info.id == "qrcode" && photoAlpha > 0f
            // 整数倍放大：非整数会让模块边界落在半个像素上，识别率明显下降。
            // 中心块占模块的 1/3，所以模块边长必须是 3 的倍数；下限 9 表示中心块
            // 至少 3×3 像素。
            //
            // 【照片模式下另有一条硬下限：成图长边 ≥ 800】这条比 scale=9 更优先。
            // 短文本（≤32 字）走的是 edge=512，rawScale=512/37=13，取 3 的倍数后
            // scale=12，成图只有 37×12 = 444 —— 低于 800 会被聊天软件（Telegram、
            // 微信、QQ 一律如此）重新压成有损缩略图。实测 444 的图走 JPEG q=0.5：
            // 普通二值码能活，但「照片 + 中心载码」在 frac=0.5 档就掉（q75 尚可，
            // q50 挂），因为中心块只有 6×6 像素，JPEG 的 8×8 DCT 分块量化会把
            // 它的边界啃出振铃，极性被拉向中灰。
            //
            // 所以照片模式把 scale 抬到「长边刚好 ≥800」的 3 的倍数：33 模块时
            // ceil(800/37)=22 → 抬到 24 → 成图 888。代价是照片要多做一点面积平均
            // （792×792 ≈ 63 万像素，一次性），收益是不被二次压缩。
            val rawScale = maxOf(1, edge / (maxOf(mw, mh) + qz * 2))
            val total = maxOf(mw, mh) + qz * 2
            val floorScale = (800 + total - 1) / total          // ceil(800 / total)
            val minScale = maxOf(9, ((floorScale + 2) / 3) * 3) // 再向上取 3 的倍数
            val scale = if (usePhoto) maxOf(minScale, (rawScale / 3) * 3) else rawScale
            val w = (mw + qz * 2) * scale
            val h = (mh + qz * 2) * scale
            bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)

            // 照片先按「目标像素尺寸」做面积平均（box filter），再 1:1 贴上画布。
            // 不经 Canvas 缩放：大比例缩小时 Canvas 走双线性，只读少数邻点会混叠。
            // 目标尺寸 = 码区像素数，即 (mw×scale) × (mh×scale)。
            val photoPx = if (usePhoto) {
                loadPhotoPixels(pluginId, style.bgImage, mw * scale, mh * scale)
            } else null

            // ── 背景（可渐变）──
            canvas.drawPaint(paintFor(bgColor, bg2Color, style.gradient, style.angle, w.toFloat(), h.toFloat()))

            // ── 背景画笔（可渐变）：定位角白环、logo 留白共用这一支 ──
            // 【为什么复用同一支而不是每次 new】ROM 的 Graphics 对象在低端设备上是
            // 稀缺资源，而这三个角、每个角两层白，共六次；新建六支 Paint 是纯粹的浪费。
            // 更关键的是「同一支画笔」这件事本身就是语义：白环与背景是同一层。
            val bgPaint = paintFor(bgColor, bg2Color, style.gradient, style.angle, w.toFloat(), h.toFloat())

            // ── 前景画笔（可渐变）：一次建立，所有模块共用 ──
            val fgPaint = paintFor(fgColor, fg2Color, style.gradient, style.angle, w.toFloat(), h.toFloat())
            // 定位角画笔：用户单独点了颜色 → 纯色（他要的就是那个色）；
            // 没点 → 直接复用前景画笔，渐变自然铺过三个角，与模块同源。
            // 【以前这里恒用 fgColor 实色】于是「渐变紫夜」这类方案里，模块是渐变的、
            // 三个角却是纯色块——一眼就能看出是两套配色拼起来的。
            val eyePaint = if (eyeTint != null) {
                android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = eyeTint
                    this.style = android.graphics.Paint.Style.FILL
                    isDither = true
                }
            } else fgPaint
            // 定位角白环画笔：背景画笔 + alpha。
            //
            // 【为什么用拷贝构造而不是改 bgPaint.alpha】bgPaint 还要给别处用；
            // 在共享对象上改 alpha 会让「白环变透明」这个局部选项波及整张图的底色。
            // Paint(Paint) 会把 shader 一起拷过来，所以渐变底上的白环也能跟着渐变走，
            // 而不是退化成一块纯白。
            //
            // 【为什么 alpha 调制的是 shader 而不是 color】设了 shader 之后
            // Paint.color 就不再参与填充，只有 alpha 这一维还能压亮度。Android 的
            // Paint.setAlpha 对 shader 输出做的是乘性调制，正好就是要的效果。
            val ringPaint = android.graphics.Paint(bgPaint).apply { alpha = ringAlpha }

            // 定位角区域：二维码三个角各 7×7。
            // 这里把这三块**跳过**不按普通模块画，最后单独按 eyeFrame/eyeBall 造型，
            // 否则圆角会跟模块形状互相打脸（角是圆的但里面的模块是方块的）。
            val eyeZones = if (info.id == "qrcode") listOf(
                Triple(0, 0, 7), Triple(mw - 7, 0, 7), Triple(0, mh - 7, 7),
            ) else emptyList()
            fun inEyeZone(x: Int, y: Int): Boolean =
                eyeZones.any { (ex, ey, es) -> x >= ex && x < ex + es && y >= ey && y < ey + es }

            // ── 中心 logo 的避让区：与模块网格严格对齐 ──
            //
            // 【为什么不能画完再盖一块】早先的实现是：模块全部画完之后，用一块按
            // **像素**居中的圆角背景块把中心糊掉。那本质是打补丁，不是避让：
            //   ① 像素尺寸必然跨半格，圆角外侧会残留半个模块的锯齿边；
            //   ② 想盖住残留，只能靠 pad 把底块撑大一圈——用户看到的那圈「白边」
            //      就是这么来的，而它抹掉的模块比 logo 实际需要的多得多；
            //   ③ 底下那些模块先被画出来再被盖掉，纯粹是白画。
            // 现在反过来：先把 logo 需要的空位换算成**整数个模块**，模块循环直接跳过，
            // 空位的边天然落在网格线上，不会有残边；纠错冗余要扛的擦除面积也恰好
            // 等于 logo 真正占的面积。
            var holeX0 = 0
            var holeY0 = 0
            var holeM = 0
            // 【为什么限定 qrcode】Aztec 的定位靶心就在正中心，Data Matrix 的
            // 定位结构贴着两条边——在中心挖空会直接毁掉它们的识别核心。
            // 这两种格式没有「中心安全区」这个概念，只能沿用旧路径（画完再盖），
            // 不做避让。它们的 logo 本来就不是推荐用法。
            if (style.logo.isNotEmpty() && info.id == "qrcode") {
                val pct = style.logoScale.coerceIn(10, 30)
                val margin = style.logoMargin.coerceIn(0, 40) / 100f
                // 先按「logo + 留白」算期望像素边长，再换算成模块数。
                val wantPx = minOf(w, h) * pct / 100f * (1f + margin * 2f)
                var hm = Math.round(wantPx / scale)
                // 取奇数：模块数奇、码的模块数也奇时，空位才能以中心模块为中心对称。
                if (hm % 2 == 0) hm++
                // 两侧各留 8 模块：定位角 7 格 + 一格间隔，保证空位绝不碰三个「回」字。
                val maxHole = maxOf(3, minOf(mw, mh) - 16)
                hm = hm.coerceIn(3, maxHole)
                if (hm % 2 == 0) hm = maxOf(3, hm - 1)
                // 【已知取舍：版本 ≥7 的中心校正图案会被空位吃掉】
                // 版本 7 起，校正图案的坐标里有一个正好落在几何中心（alignCenters
                // 对 mw=45 给出 (22,22)）。任何「码心 logos」都必然压住它，这不是
                // 本次改动引入的——旧实现盖住的那块比现在更大。剩下 5 个校正图案
                // 仍可支撑透视校正，只是容错余量比无 logo 时低。
                // 若哪天要彻底解决，只能把 logo 移出中心（比如贴角），那是另一个产品决策。
                holeM = hm
                holeX0 = mw / 2 - hm / 2
                holeY0 = mh / 2 - hm / 2
                logoHolePx = android.graphics.Rect(
                    (holeX0 + qz) * scale, (holeY0 + qz) * scale,
                    (holeX0 + hm + qz) * scale, (holeY0 + hm + qz) * scale,
                )
            }

            val shape = style.shape.lowercase()
            val r = android.graphics.RectF()

            // ── 照片铺满：整块码区 1:1 贴，然后才在上面生成二维码 ──
            // 顺序很重要：先照片、后码。这样人眼看到的是照片（基线），码是叠加物，
            // 模块之间不会因为平涂色块而出现「马赛克网格」。
            val photoW = mw * scale
            val photoH = mh * scale
            if (photoPx != null) {
                val pm = android.graphics.Bitmap.createBitmap(
                    photoW, photoH, android.graphics.Bitmap.Config.ARGB_8888,
                )
                pm.setPixels(photoPx, 0, photoW, 0, 0, photoW, photoH)
                val inset = (qz * scale).toFloat()
                canvas.drawBitmap(pm, inset, inset, null)
                pm.recycle()
            }

            // ── logo 空位：整块铺背景（含渐变） ──
            //
            // 【为什么必须在照片之后铺这件事不能省】照片是整块 1:1 铺满码区的。
            // 若只在下面的模块循环里 `continue`，空位露出来的就是照片纹理——
            // 那不是「空位」，是一块被跳过的照片，logo 贴上去等于一点留白都没有。
            // 所以这里先用背景画笔把空位实心刷一遍，模块循环再跳过那里的模块。
            //
            // alpha 拉满：空白块同时承担「压掉照片」的职责，用户若在 bg 里写了
            // #AARRGGBB，跟着透就会漏照片进来（与照片模式功能区的处理同理）。
            if (logoHolePx != null) {
                canvas.drawRect(
                    logoHolePx, android.graphics.Paint(bgPaint).apply { alpha = 255 },
                )
            }

            // 中心载码块边长：模块的 1/3，且至少 3px。
            val cell = maxOf(3, (scale / 3))
            val cellOff = (scale - cell) / 2
            // 中心块的亮度：α=100 时纯黑/纯白，α 越低越接近中灰（更融图）。
            // 间隔下限 175 —— 实测 145 档模糊后失败，175 档全过。
            val dim = (1f - photoAlpha) * 40f
            // 功能区（定时图案/格式信息/版本信息）在照片模式下要整块实心，
            // 白模块必须有白底盖住照片。共用一块画笔，避免每模块新建。
            val funcPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                this.style = android.graphics.Paint.Style.FILL
            }

            for (y in 0 until mh) {
                for (x in 0 until mw) {
                    val dark = grid.get(x, y)
                    if (inEyeZone(x, y)) {
                        // 定位角整块跳过：由下面单独按 1:1:3:1:1 造型绘制。
                        // 背景图绝不参与——三个回字是扫描器建立网格的唯一依据。
                        continue
                    }
                    // logo 空位：整块跳过，一个模块都不画。
                    //
                    // 【为什么放在功能区/中心载码之前】photoPx != null 时那两条分支也是
                    // 「画点什么」；若排在它们后面，空位里会留下定时图案的实心条和
                    // 中心载码的小方块，等于没避让。空位就是空位，先短路掉。
                    if (holeM > 0 && x >= holeX0 && x < holeX0 + holeM &&
                        y >= holeY0 && y < holeY0 + holeM
                    ) {
                        continue
                    }
                    val left = ((x + qz) * scale).toFloat()
                    val top = ((y + qz) * scale).toFloat()

                    if (photoPx != null && inFunctionArea(x, y, mw, mh)) {
                        // ── 功能区：整块实心压掉照片 ──
                        //
                        // 【为什么必须压掉，哪怕只是白模块】定时图案是「黑白黑白黑」五段
                        // 条纹，扫码器靠它测每个模块的像素宽度。条纹里如果夹着照片纹理，
                        // 局部二值化会把纹理切成一堆小段，模块宽度就测歪了——这是
                        // 「照片铺满」最容易踩的坑，而且只在定时图案这一行一列上出现。
                        //
                        // 白模块也要填：照片是在最底层整块铺的，不填白等于把照片留在
                        // 定时图案的「白条纹」里。早先版本这里写的是 if (!dark) continue，
                        // 白模块直接落到下面的通用分支，于是白条纹留下了照片。
                        //
                        // 【颜色】以前写死纯黑/纯白——于是「霓虹深色」这类方案里，
                        // 整张图是青蓝渐变 + 深底，唯独定时图案那一行一列是刺眼的白条。
                        // 现在改走同一套画笔：黑模块用前景（含渐变），白模块用背景。
                        //
                        // 【照片模式下仍要把照片压掉】所以要的是「不透明」的画笔。
                        // 若用户在背景里设了 alpha（#AARRGGBB），这里会漏照片进来——
                        // 所以 alpha 一律拉满：功能区不承担融图，唯一任务是让结构量准。
                        //
                        // 【为什么要搬 shader 而不只是搬 color】前景/背景画笔可能是渐变，
                        // 只取 fgColor/bgColor 会让定时图案又变回纯色——那正是原来的毛病。
                        // 把 shader 一起接过来，功能区才真的是「同一层图案的一部分」。
                        val src = if (dark) fgPaint else bgPaint
                        funcPaint.color = if (dark) fgColor else bgColor
                        funcPaint.shader = src.shader
                        funcPaint.alpha = 255
                        canvas.drawRect(left, top, left + scale, top + scale, funcPaint)
                        continue
                    }

                    if (photoPx != null && !inFunctionArea(x, y, mw, mh)) {
                        // ── 中心载码：只盖模块中心 1/3 见方的小块 ──
                        //
                        // 【为什么整块不再平涂】已实测：整模块平涂时，模块内的亮度
                        // SD 只有纯照片的 0.47 倍——照片纹理被压掉一半，那才是
                        // 「看着像马赛克」的数学来源。中心载码后 SD 回到 1.01~1.05 倍，
                        // 也就是照片几乎原样保留。
                        //
                        // 【为什么 1/9 面积就够扫】解码器在模块中心取样。中心块极性
                        // 正确、四周是照片，ZXing 的 8×8 分块二值化仍能切出网格——
                        // 前提是校正图案（alignment pattern）必须干净，见 inFunctionArea。
                        //
                        // 【颜色怎么定】中心块色相取自照片该点的颜色，亮度锁在极值：
                        // 黑块 Y≈dim（暗橙），白块 Y≈255-dim（亮橙）。灰度转换后
                        // 极性间隔 175~255，扫码器认；人眼看到的是同色系深浅，融进照片。
                        val cx = minOf(photoW - 1, x * scale + scale / 2)
                        val cy = minOf(photoH - 1, y * scale + scale / 2)
                        val c = photoPx[cy * photoW + cx]
                        val yTarget = if (dark) dim else 255f - dim
                        val cellPaint = android.graphics.Paint().apply {
                            color = colorAtY((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF, yTarget)
                            this.style = android.graphics.Paint.Style.FILL
                        }
                        canvas.drawRect(
                            left + cellOff, top + cellOff,
                            left + cellOff + cell, top + cellOff + cell,
                            cellPaint,
                        )
                        continue
                    }

                    if (!dark) continue
                    when (shape) {
                        "dot" -> canvas.drawCircle(
                            left + scale / 2f, top + scale / 2f, scale * 0.46f, fgPaint,
                        )
                        "rounded" -> {
                            r.set(left, top, left + scale, top + scale)
                            canvas.drawRoundRect(r, scale * 0.3f, scale * 0.3f, fgPaint)
                        }
                        "extra-rounded" -> {
                            r.set(left, top, left + scale, top + scale)
                            canvas.drawRoundRect(r, scale * 0.5f, scale * 0.5f, fgPaint)
                        }
                        // classy：只把「外侧没有相邻黑块」的角变圆，连片区域边缘圆润、
                        // 内部接缝保持直角——读邻居位才能做到，是最“高级”的一档。
                        "classy", "classy-rounded" -> {
                            val big = scale * (if (shape == "classy-rounded") 0.48f else 0.32f)
                            val tl = !isDark(grid, x - 1, y) && !isDark(grid, x, y - 1)
                            val tr = !isDark(grid, x + 1, y) && !isDark(grid, x, y - 1)
                            val br = !isDark(grid, x + 1, y) && !isDark(grid, x, y + 1)
                            val bl = !isDark(grid, x - 1, y) && !isDark(grid, x, y + 1)
                            // 用四段路径拼出「按需圆角」的形状：这样每个角可以独立决定圆不圆
                            val path = android.graphics.Path()
                            path.moveTo(left + if (tl) big else 0f, top)
                            path.lineTo(left + scale - if (tr) big else 0f, top)
                            if (tr) path.quadTo(left + scale, top, left + scale, top + big)
                            path.lineTo(left + scale, top + scale - if (br) big else 0f)
                            if (br) path.quadTo(left + scale, top + scale, left + scale - big, top + scale)
                            path.lineTo(left + if (bl) big else 0f, top + scale)
                            if (bl) path.quadTo(left, top + scale, left, top + scale - big)
                            path.lineTo(left, top + if (tl) big else 0f)
                            if (tl) path.quadTo(left, top, left + big, top)
                            path.close()
                            canvas.drawPath(path, fgPaint)
                        }
                        else -> canvas.drawRect(left, top, left + scale, top + scale, fgPaint)
                    }
                }
            }

            // ── 定位角：外框 7×7「回」字 + 内点 3×3 ──
            // 关键约束（ISO/IEC 18004）：必须保持 1:1:3:1:1 的黑白比例。
            // 所以只能改「角的圆度」和颜色，不能把三层结构改成实心/空心——
            // 那是扫码器定位时唯一依赖的东西。
            if (eyeZones.isNotEmpty()) {
                val frameRound = when (style.eyeFrame.lowercase()) {
                    "rounded" -> scale * 0.3f
                    "extra-rounded" -> scale * 0.5f
                    "dot" -> scale * 0.5f
                    else -> 0f
                }
                for ((ex, ey, es) in eyeZones) {
                    val left = ((ex + qz) * scale).toFloat()
                    val top = ((ey + qz) * scale).toFloat()
                    val size = es * scale.toFloat()
                    if (style.eyeFrame.lowercase() == "dot") {
                        // 圆框：实心圆 + 内圈背景色 + 中心实心点，三段同心仍满足 1:1:3:1:1
                        canvas.drawCircle(left + size / 2f, top + size / 2f, size / 2f, eyePaint)
                        // 白环：用背景画笔（含渐变）覆盖，alpha 由 eyeRingAlpha 控制。
                        // 【为什么要带 alpha】这一圈原本是「实心背景色」，在照片或深色底上
                        // 就是画面里最扎眼的三块白。降 alpha 让角的颜色透一点进来，
                        // 环变成「灰环」，视觉上软下来，但 1:1:3:1:1 的宽度比例一点没变。
                        canvas.drawCircle(
                            left + size / 2f, top + size / 2f, size * 5f / 14f, ringPaint,
                        )
                        canvas.drawCircle(left + size / 2f, top + size / 2f, size * 3f / 14f, eyePaint)
                    } else {
                        // 外框：7×7 实心 → 挖掉 5×5 → 补回 3×3，得到「回」字
                        r.set(left, top, left + size, top + size)
                        canvas.drawRoundRect(r, frameRound, frameRound, eyePaint)
                        val inset = scale.toFloat()
                        r.set(left + inset, top + inset, left + size - inset, top + size - inset)
                        canvas.drawRoundRect(r, frameRound * 0.7f, frameRound * 0.7f, ringPaint)
                        val innerInset = scale * 2f
                        r.set(left + innerInset, top + innerInset, left + size - innerInset, top + size - innerInset)
                        if (style.eyeBall.lowercase() == "dot") {
                            canvas.drawCircle(
                                left + size / 2f, top + size / 2f, (size - innerInset * 2f) / 2f, eyePaint,
                            )
                        } else {
                            val ballRound = if (frameRound > 0f) frameRound * 0.5f else 0f
                            canvas.drawRoundRect(r, ballRound, ballRound, eyePaint)
                        }
                    }
                }
            }
            extraHeight = h
        } else {
            // 一维/叠层：Writer 直接给像素矩阵，只做尺寸裁剪 + 上色
            val barH = maxOf(120, edge / 4)
            val matrix = runCatching { MultiFormatWriter().encode(text, fmt, edge, barH, hints) }
                .getOrElse { e -> return EncodeResult(false, error = friendlyEncodeError(e, info.id, text)) }
            val w = matrix.width
            val h = matrix.height
            // 一维码的高度通常远大于实际条高，按非空行裁掉，避免一条细线
            var top = -1
            var bottom = -1
            for (y in 0 until h) {
                var hasBar = false
                for (x in 0 until w) if (matrix.get(x, y)) { hasBar = true; break }
                if (hasBar) {
                    if (top < 0) top = y
                    bottom = y
                }
            }
            if (top < 0) { top = 0; bottom = h - 1 }
            val pad = maxOf(4, h / 12)
            val ct = maxOf(0, top - pad)
            val cb = minOf(h - 1, bottom + pad)
            val ch = cb - ct + 1
            bmp = android.graphics.Bitmap.createBitmap(w, ch, android.graphics.Bitmap.Config.ARGB_8888)
            // 【为什么改成用 Canvas 画，而不是逐像素填 IntArray】
            // 原实现把每个像素算成 fgColor/bgColor 再 setPixels，物理上就不可能有渐变——
            // 它只能表达两个纯色。于是「渐变紫夜」方案里，二维码是渐变的、条码却是纯紫的，
            // 同一张图两套配色。改用 Canvas 后可以直接套用同一套 paintFor，渐变自动生效。
            //
            // 【为什么这里要另外建两支画笔，而不是复用上面的 fgPaint/bgPaint】
            // 两条：① 作用域——那两支在 moduleGrid 分支里，这里根本看不见；
            // ② 抗锯齿——条码是一根根竖条，边缘必须硬。上面那两支带 ANTI_ALIAS_FLAG，
            // 若矩形边界落在非整数像素上会被羽化，条宽测量随之偏掉。这里明确关掉。
            //
            // 【性能】一维码每行只有几段连续黑条，按「连续段」画矩形是每行几个 drawRect；
            // 逐像素版则是 w×ch 次整数运算加一次 setPixels 全拷。前者更省。
            val barBgPaint = paintFor(bgColor, bg2Color, style.gradient, style.angle, w.toFloat(), ch.toFloat())
                .apply { isAntiAlias = false }
            val barFgPaint = paintFor(fgColor, fg2Color, style.gradient, style.angle, w.toFloat(), ch.toFloat())
                .apply { isAntiAlias = false }
            val canvas = android.graphics.Canvas(bmp)
            canvas.drawPaint(barBgPaint)
            for (y in ct..cb) {
                var x = 0
                while (x < w) {
                    if (!matrix.get(x, y)) { x++; continue }
                    // 找这一行连续的黑色段，整段画一个矩形
                    val runStart = x
                    while (x < w && matrix.get(x, y)) x++
                    canvas.drawRect(
                        runStart.toFloat(), (y - ct).toFloat(), x.toFloat(), (y - ct + 1).toFloat(), barFgPaint,
                    )
                }
            }
            extraHeight = ch
        }

        // 中心 logo：模块循环已经按 logoHolePx 跳过那片区域，这里只把图嵌进去。
        // 背景块也不再另铺——空位在模块循环之前就刷好了（见 logo 空位那段）。
        //
        // 【必须在文字带之前】drawLogo 是按 bmp 的坐标定位的。先加高再画，
        // 中心会落到「码 + 带」的整体中心——也就是码的下半部，看着像 logo 掉下去了；
        // 而避让区是按模块网格算出来的，加高后位置也不会变，但画顺序仍要留在前面
        // 以保证 logo 不被文字带的底色盖住。
        if (style.logo.isNotEmpty()) {
            runCatching {
                // 留白块的颜色跟随背景画笔（含渐变、跟当前画布同尺寸同角度），
                // 而不是只递一个 bgColor 纯色。
                drawLogo(
                    bmp, pluginId, style.logo,
                    paintFor(bgColor, bg2Color, style.gradient, style.angle, bmp.width.toFloat(), bmp.height.toFloat()),
                    style.logoScale, style.logoMargin, logoHolePx,
                )
            }
        }

        // ── 码下文字：把内容印在码图下方的一条新增空白带 ──
        //
        // 【为什么新增一条带，而不是画在码里】码里没有安全区：静区（qz 模块）
        // 是扫描器建立边界的依据，数据区一动就影响识别。所以在下方**加高画布**，
        // 码原位不动、宽度不变，文字完全落在码之外——对可扫性零影响。
        //
        // 【太长就整条不显示，不截断也不折行】理由有三：
        //   ① 截断会骗人。"https://example.com/very/long/pa…" 看着像完整链接，
        //      用户照着念/手抄反而错得更离谱——显示半截比不显示更糟。
        //   ② 折行会把图撑长。两行文字带来的额外高度可能超过码本身，
        //      聊天软件还可能把它压成有损缩略图，码反而扫不动了。
        //   ③ 这条带子本来只是「方便一眼认出是什么」，不是必须品。
        //      放不下就干脆不加高、图保持原样，功能降级但没有任何副作用。
        //
        // 判据用 measureText 实测宽度：中英混排时「字数 × 系数」那种估算必然错。
        if (style.caption.isNotEmpty()) {
            val capText = style.caption
            // 字号档位：占码图短边的百分比。太大抢戏、太小看不清，三档够用。
            val pct = when (style.captionSize) {
                "小", "small" -> 3.2f
                "大", "large" -> 5.2f
                else -> 4.2f
            }
            val textPx = (minOf(bmp.width, bmp.height) * pct / 100f).coerceAtLeast(10f)
            // 文字画笔先只定字体度量；颜色/渐变要等到底带尺寸确定后再套，
            // 因为 shader 的坐标空间是按画布算的，用旧尺寸会让渐变色段错位。
            val capPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                this.textSize = textPx
                // 无衬线：码是几何图形，配衬线字会显得脏；中文在多数机器上也会
                // 自动落到系统黑体，两端观感一致。
                typeface = android.graphics.Typeface.SANS_SERIF
                textAlign = android.graphics.Paint.Align.CENTER
            }
            // 留 8% 边距，两侧各 4%：文字贴到图边会显得挤，也容易被裁切。
            val maxW = bmp.width * 0.92f
            val textW = capPaint.measureText(capText)
            // 放不下 → 整条跳过，图保持原样（不加高、不画、不截断）
            if (textW <= maxW) {
                val lineH = textPx * 1.35f
                val padTop = textPx * 0.55f
                val padBottom = textPx * 0.55f
                val bandH = (padTop + lineH + padBottom).toInt()
                val withCap = android.graphics.Bitmap.createBitmap(
                    bmp.width, bmp.height + bandH, android.graphics.Bitmap.Config.ARGB_8888,
                )
                val capCanvas = android.graphics.Canvas(withCap)
                // 先把原码整张贴上去（含它自己的背景色/渐变与已画好的 logo）
                capCanvas.drawBitmap(bmp, 0f, 0f, null)
                // 文字带底色跟随背景（含渐变）：白底黑码 → 白带黑字，浑然一体。
                // 用了背景图时 bg 是码的底色而不是照片，接在下面也不会突兀。
                //
                // 【为什么用整张 withCap 的高度建 shader】文字带是画布的下半截，
                // 但渐变必须与上面码区**同一条轴、同一个相位**——那样这一条带才像是
                // 码图自然的延伸而不是另贴一块。用整张高度建渐变，色段就接得上。
                val capBandH = withCap.height.toFloat()
                val capBandPaint = paintFor(
                    bgColor, bg2Color, style.gradient, style.angle, withCap.width.toFloat(), capBandH,
                )
                capCanvas.drawRect(
                    0f, bmp.height.toFloat(), withCap.width.toFloat(), withCap.height.toFloat(),
                    capBandPaint,
                )
                // 文字颜色跟随前景（含渐变）：深底浅字的方案里，文字自然是浅色的；
                // 原来写死 fgColor，于是「霓虹深色」的青蓝渐变码下面挂着一行纯色字。
                val capTextPaint = paintFor(
                    fgColor, fg2Color, style.gradient, style.angle, withCap.width.toFloat(), capBandH,
                ).apply {
                    this.textSize = textPx
                    typeface = android.graphics.Typeface.SANS_SERIF
                    textAlign = android.graphics.Paint.Align.CENTER
                    isAntiAlias = true
                }
                capCanvas.drawText(capText, withCap.width / 2f, bmp.height + padTop + textPx, capTextPaint)
                bmp.recycle()
                bmp = withCap
            }
        }

        // 文件名：插件给不了路径，宿主按内容哈希命名（去重 + 无穿越面）
        // 样式字段必须全进哈希：漏一个就会出现「改了渐变/定位角，但文件名没变
        // → 读到上一张旧图」的假成功。图片格子按文件名加载，文件名即缓存键。
        val key = buildString {
            append(info.id).append('|').append(edge).append('|').append(margin)
            append('|').append(ec).append('|')
            append(style.fg).append('|').append(style.bg).append('|')
            append(style.fg2).append('|').append(style.bg2).append('|')
            append(style.gradient).append('|').append(style.angle).append('|')
            append(style.shape).append('|')
            append(style.eyeFrame).append('|').append(style.eyeBall).append('|')
            append(style.eyeColor).append('|')
            // 白环不透明度必须进哈希：它改变的是三个角的实际像素。
            // 漏了就会出现「滑到 70% 但图没变」——文件名没变，图片格子按旧名加载。
            append(style.eyeRingAlpha).append('|')
            append(style.logo).append('|').append(style.logoScale).append('|').append(style.logoMargin)
            // 背景图必须进哈希：换了照片或改了强度，若文件名不变，
            // 图片格子会按旧名加载到上一张码——面板上看着「点了没反应」。
            append('|').append(style.bgImage).append('|').append(style.bgStrength)
            // 码下文字必须进哈希：它改变的是成图高度与下方那条带。
            // 漏了就会出现「开了文字开关，图没变」——文件名撞了，图片格子
            // 按旧名加载到上一张（缓存键就是文件名本身）。
            append('|').append(style.caption).append('|').append(style.captionSize)
            append('|').append(text)
        }
        val name = "code_" + Integer.toHexString(key.hashCode()) + "_" + extraHeight + ".png"
        val dir = File(org.fcitx.fcitx5.android.utils.appContext.filesDir, "plugins/$pluginId")
        if (!dir.isDirectory && !dir.mkdirs()) {
            return EncodeResult(false, error = "cannot create plugin dir")
        }
        val dst = File(dir, name)
        val bytes = runCatching {
            val out = java.io.ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }.getOrElse { e ->
            bmp.recycle()
            return EncodeResult(false, error = "compress failed: ${e.message}")
        }
        bmp.recycle()
        val written = runCatching {
            if (!dst.isFile || dst.length() != bytes.size.toLong()) dst.writeBytes(bytes)
            dst.length().toInt()
        }.getOrElse { e ->
            return EncodeResult(false, error = "write failed: ${e.message}")
        }
        // 顺手清理旧码图：样式页每调一个参数就重画一张预览（文件名随样式变），
        // 调二十个参数就堆二十张 512~1024px 的 PNG 在插件目录里，没人回收。
        // 只删自己产出的 code_*.png，用户放进来的 logo/头像一律不动。
        runCatching { pruneOldCodeFiles(dir, keep = CODE_FILES_KEEP) }

        // ── 自检：自己解一次 ──
        // 【为什么生成完还要解码一遍】背景图是唯一一种「画得出来但可能扫不动」
        // 的样式。前面的几何保护（中心载码块、定位角、定时图案、校正图案）保证的是
        // 「按规范画对了」，但照片本身的明暗分布仍可能让局部二值化判错——
        // 这种失败在面板上完全看不出来，只有对方扫的时候才发现。
        //
        // 代价是每次生成多一次解码（1024² 图约 10~30ms），可以接受：
        // 换来的是一条「这张码我验证过能读出来」的保证。
        //
        // 只在用了背景图时自检：普通黑白码不需要验，别为常见路径多花时间。
        //
        // 【为什么这里重新判断而不是复用上面的 usePhoto】usePhoto 是
        // moduleGrid 分支里的局部变量，作用域到不了这里；而判断条件本身很便宜
        // （两个字段比较），重算一遍比把它提到块外更不容易出错。
        var warning = ""
        if (style.bgImage.isNotEmpty() && info.id == "qrcode" && style.bgStrength > 0) {
            val back = runCatching { decodeFile(dst) }.getOrNull()
            val selfOk = back?.ok == true && back.items.any { it.text == text }
            if (!selfOk) {
                warning = "这张码本机试着读了一次，没能读回原内容。" +
                    "背景照片明暗太极端或纹理太密时会出现这种情况——" +
                    "把「照片强度」调到 80 以上，或换一张对比更清楚的图，重画即可。"
            }
        }
        return EncodeResult(true, fileName = name, format = info.id, bytes = written, warning = warning)
    }

    /** 码图文件保留上限（按最后修改时间保留最新的 N 张） */
    private const val CODE_FILES_KEEP = 16

    /**
     * 删除过期的 code_*.png。
     *
     * 【为什么按时间而不是按引用】面板是无状态重渲染的：插件只持有「这一次的文件名」，
     * 上一张是否还被某个页面引用，宿主无从得知。按时间保留最新 N 张是够用的近似——
     * 用户来回切的也就是最近几张，再早的那些重画一次就有。
     */
    private fun pruneOldCodeFiles(dir: File, keep: Int) {
        val olds = dir.listFiles { f ->
            f.isFile && f.name.startsWith("code_") && f.name.endsWith(".png", ignoreCase = true)
        } ?: return
        if (olds.size <= keep) return
        olds.sortByDescending { it.lastModified() }
        for (i in keep until olds.size) olds[i].delete()
    }

    /**
     * 从图片文件识别码。
     *
     * 两条识别路径（依次尝试）：
     *  1. **多码扫描**：[QRCodeMultiReader]-同级的 [MultiFormatReader] 一次只认一个码；
     *     要「一张图里有好几个码」就得用 Multi 系列。这里用 [MultiFormatReader] 单码
     *     走 HybridBinarizer（对光照不均更稳），失败再走 GlobalHistogram（对大色块更稳）。
     *  2. 二维码多码：图里可能贴了两个二维码（支付宝/微信并列），
     *     用 QRCodeMultiReader 一次全拿出来。
     *
     * 【为什么先缩小】手机截图动辄 2400×1080，直接建 RGB 数组要 10MB+；
     * 扫码需要的分辨率远低于此，先缩到长边 1600 既省内存也更快。
     */
    fun decode(pluginId: String, fileName: String): DecodeResult {
        val name = fileName.trim()
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name.contains("..")) {
            return DecodeResult(false, error = "bad file name")
        }
        val dir = File(org.fcitx.fcitx5.android.utils.appContext.filesDir, "plugins/$pluginId")
        val f = File(dir, name)
        if (!f.isFile) return DecodeResult(false, error = "file not found: $name")
        return decodeFile(f)
    }

    fun decodeFile(f: File): DecodeResult {
        val bmp = runCatching { decodeScaled(f) }.getOrNull()
            ?: return DecodeResult(false, error = "decode image failed")
        return try {
            decodeBitmap(bmp)
        } finally {
            bmp.recycle()
        }
    }

    /** 识别一张已解码的位图（面板里剪贴板图片也走这条） */
    fun decodeBitmap(bmp: Bitmap): DecodeResult {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return DecodeResult(false, error = "empty image")
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        // 第一轮：二维码多码（并列码最常见）
        runCatching {
            val src = RGBLuminanceSource(w, h, px)
            val reader = QRCodeMultiReader()
            val hints = HashMap<DecodeHintType, Any>().apply {
                put(DecodeHintType.TRY_HARDER, true)
                put(DecodeHintType.CHARACTER_SET, "UTF-8")
            }
            val res = reader.decodeMultiple(BinaryBitmap(HybridBinarizer(src)), hints)
            if (res != null && res.isNotEmpty()) {
                return DecodeResult(
                    true,
                    res.map { r -> foundOf(r.text, r.barcodeFormat, r.resultPoints, w, h) }.distinctBy { it.text },
                )
            }
        }

        // 第二轮：任意码制单码，两种二值化各试一次。
        //
        // 【为什么两种都试】HybridBinarizer 按局部块自适应，适合照片/光照不均；
        // GlobalHistogramBinarizer 用整图直方图，适合「大面积纯色背景 + 清晰码」
        // （截图、海报）。只试一种时，另一类图会识别不出而没有任何线索。
        val sources = listOf<() -> RGBLuminanceSource>(
            { RGBLuminanceSource(w, h, px) },
        )
        for (mk in sources) {
            for (binarizer in listOf<com.google.zxing.Binarizer>(
                HybridBinarizer(mk()),
                GlobalHistogramBinarizer(mk()),
            )) {
                val out = runCatching {
                    val reader = MultiFormatReader().apply {
                        setHints(
                            mapOf(
                                DecodeHintType.TRY_HARDER to true,
                                DecodeHintType.CHARACTER_SET to "UTF-8",
                                // 不过滤码制：用户给的图可能是任意码，先认出内容比「限定格式」有用
                                DecodeHintType.POSSIBLE_FORMATS to FORMATS
                                    .filter { it.canDecode }
                                    .mapNotNull { zxingFormatOf(it.id) },
                            ),
                        )
                    }
                    reader.decode(BinaryBitmap(binarizer))
                }.getOrNull()
                if (out != null) {
                    return DecodeResult(true, listOf(foundOf(out.text, out.barcodeFormat, out.resultPoints, w, h)))
                }
            }
        }
        // 旋转 90° 再试一次：竖着拍的条码（一维码尤其常见）横放才认得出
        val rotated = runCatching {
            val m = android.graphics.Matrix().apply { postRotate(90f) }
            val rb = Bitmap.createBitmap(bmp, 0, 0, w, h, m, true)
            try {
                decodeBitmapOnce(rb)
            } finally {
                if (rb !== bmp) rb.recycle()
            }
        }.getOrNull()
        if (rotated != null) return DecodeResult(true, listOf(rotated))
        return DecodeResult(
            false,
            error = if (w < 64 || h < 64) "图片太小（${w}×${h}），扫码需要至少 64×64" else "未识别到码",
        )
    }

    /** 单码单次识别（供旋转重试复用，避免递归套 decodeBitmap） */
    private fun decodeBitmapOnce(bmp: Bitmap): Found? {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return null
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val src = RGBLuminanceSource(w, h, px)
        for (binarizer in listOf<com.google.zxing.Binarizer>(
            HybridBinarizer(src),
            GlobalHistogramBinarizer(src),
        )) {
            val r = runCatching { MultiFormatReader().decode(BinaryBitmap(binarizer)) }.getOrNull()
            if (r != null) return foundOf(r.text, r.barcodeFormat, r.resultPoints, w, h)
        }
        return null
    }

    /**
     * YUV 平面数据直接识别（未来接相机预览用；当前相机权限被明确排除，
     * 保留此入口是为了「导入图片」之外的另一种来源——如截图流式帧）。
     */
    fun decodeYuv(data: ByteArray, width: Int, height: Int): DecodeResult {
        val src = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
        for (binarizer in listOf<com.google.zxing.Binarizer>(
            HybridBinarizer(src),
            GlobalHistogramBinarizer(src),
        )) {
            val r = runCatching { MultiFormatReader().decode(BinaryBitmap(binarizer)) }.getOrNull()
            if (r != null) {
                return DecodeResult(true, listOf(foundOf(r.text, r.barcodeFormat, r.resultPoints, width, height)))
            }
        }
        return DecodeResult(false, error = "未识别到码")
    }

    private fun foundOf(
        text: String,
        fmt: BarcodeFormat?,
        points: Array<com.google.zxing.ResultPoint>?,
        w: Int,
        h: Int,
    ): Found {
        val p = points?.firstOrNull()
        return Found(
            text = text,
            format = idOfZxingFormat(fmt),
            x = if (p != null && w > 0) (p.x / w).coerceIn(0f, 1f) else 0f,
            y = if (p != null && h > 0) (p.y / h).coerceIn(0f, 1f) else 0f,
        )
    }

    /** 读图并缩到 [DECODE_MAX_EDGE] 内（两段式采样，防 OOM） */
    private fun decodeScaled(f: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= DECODE_MAX_EDGE ||
            bounds.outHeight / (sample * 2) >= DECODE_MAX_EDGE
        ) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeFile(
            f.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        val maxEdge = maxOf(decoded.width, decoded.height)
        if (maxEdge <= DECODE_MAX_EDGE) return decoded
        val ratio = DECODE_MAX_EDGE.toFloat() / maxEdge
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * ratio).toInt().coerceAtLeast(1),
            (decoded.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun zxingFormatOf(id: String): BarcodeFormat? = when (id.lowercase()) {
        "qrcode" -> BarcodeFormat.QR_CODE
        "aztec" -> BarcodeFormat.AZTEC
        "datamatrix" -> BarcodeFormat.DATA_MATRIX
        "pdf417" -> BarcodeFormat.PDF_417
        "code128" -> BarcodeFormat.CODE_128
        "code39" -> BarcodeFormat.CODE_39
        "code93" -> BarcodeFormat.CODE_93
        "codabar" -> BarcodeFormat.CODABAR
        "ean8" -> BarcodeFormat.EAN_8
        "ean13" -> BarcodeFormat.EAN_13
        "upca" -> BarcodeFormat.UPC_A
        "upce" -> BarcodeFormat.UPC_E
        "itf" -> BarcodeFormat.ITF
        "maxicode" -> BarcodeFormat.MAXICODE
        else -> null
    }

    private fun idOfZxingFormat(fmt: BarcodeFormat?): String = when (fmt) {
        BarcodeFormat.QR_CODE -> "qrcode"
        BarcodeFormat.AZTEC -> "aztec"
        BarcodeFormat.DATA_MATRIX -> "datamatrix"
        BarcodeFormat.PDF_417 -> "pdf417"
        BarcodeFormat.CODE_128 -> "code128"
        BarcodeFormat.CODE_39 -> "code39"
        BarcodeFormat.CODE_93 -> "code93"
        BarcodeFormat.CODABAR -> "codabar"
        BarcodeFormat.EAN_8 -> "ean8"
        BarcodeFormat.EAN_13 -> "ean13"
        BarcodeFormat.UPC_A -> "upca"
        BarcodeFormat.UPC_E -> "upce"
        BarcodeFormat.ITF -> "itf"
        BarcodeFormat.MAXICODE -> "maxicode"
        BarcodeFormat.UPC_EAN_EXTENSION -> "upc-extension"
        else -> "unknown"
    }

    /** 供插件生成选项列表：只有能生成的码制才出现在「生成」页 */
    fun encodable(): List<FormatInfo> = FORMATS.filter { it.canEncode }

    /**
     * 把 ZXing 抛出的编码异常翻译成用户能照做的说明。
     *
     * 【为什么必须翻译】ZXing 的异常文案是写给调用方开发者看的英文，
     * 比如「Message contains characters outside ISO-8859-1 encoding.」——
     * 用户在键盘上打了句中文、点「Data Matrix」，看到这行只会以为是插件坏了。
     * 而这其实是**码制规范限制**：Data Matrix 的 ECC200 默认字符集是 ISO-8859-1，
     * 装不下中文。换成二维码/Aztec/PDF417 就行，这句话必须说出来。
     */
    private fun friendlyEncodeError(e: Throwable, formatId: String, text: String): String {
        val raw = e.message ?: e.javaClass.simpleName
        val lower = raw.lowercase()
        val hasCjk = text.any { it.code >= 0x2E80 }
        return when {
            lower.contains("iso-8859-1") || lower.contains("latin") ->
                if (formatId == "datamatrix")
                    "Data Matrix 装不下中文（它的字符集是 ISO-8859-1）。改用二维码、Aztec 或 PDF417。"
                else
                    "这个码制装不下当前内容的字符。改用二维码或 PDF417 试试。"
            // 内容超容量是最常见的另一种失败：EAN/UPC 长度固定、二维码约 2900 字节
            lower.contains("too big") || lower.contains("too long") ||
                lower.contains("data too large") || lower.contains("capacity") ->
                "内容太长，超出「${formatOf(formatId)?.label ?: formatId}」的容量上限。缩短内容，或改用 PDF417 / Data Matrix。"
            // 一维码对字符集/长度有硬约束（EAN-13 必须 12~13 位数字等）
            lower.contains("invalid") || lower.contains("not encodable") ->
                "内容不符合「${formatOf(formatId)?.label ?: formatId}」的格式要求" +
                    if (formatId in setOf("ean8", "ean13", "upca", "upce", "itf")) {
                        "（这类商品条码只接受数字，且位数固定）"
                    } else ""
            hasCjk && formatId in setOf("ean8", "ean13", "upca", "upce", "itf", "codabar", "code39", "code93") ->
                "「${formatOf(formatId)?.label ?: formatId}」只能编码数字/大写字母，装不下中文。"
            else -> "生成失败：$raw"
        }
    }

    /**
     * 读模块网格上的一位；越界一律当「白」。
     *
     * classy 系列判断某个角要不要圆，靠的就是四个邻居：
     * 邻居在网格外（也就是码的边缘）必须返回 false，否则最外圈模块永远不圆角，
     * 整张码看上去反而像被裁掉了边框。
     */
    private fun isDark(g: com.google.zxing.common.BitMatrix, x: Int, y: Int): Boolean =
        x >= 0 && y >= 0 && x < g.width && y < g.height && g.get(x, y)

    /**
     * 造一支画笔：纯色，或按 gradient 造线性/径向渐变。
     *
     * 为什么要「一支笔 + 一个 Shader」而不是逐模块算颜色：Shader 的坐标是画布坐标，
     * 一支笔贯穿整张图绘制，所有模块共享同一条渐变轴，颜色是连续过渡的；
     * 逐模块自行插值则会得到一圈一圈的色带。
     *
     * @param c1 起始色（纯色时唯一色）
     * @param c2 终止色；null 或与 c1 相同 → 退化为纯色
     * @param gradient none / linear / radial
     * @param angle  线性渐变角度，0=左→右，90=上→下
     */
    private fun paintFor(
        c1: Int,
        c2: Int?,
        gradient: String,
        angle: Int,
        w: Float,
        h: Float,
    ): android.graphics.Paint {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            isDither = true
        }
        val mode = gradient.lowercase()
        if (c2 == null || c1 == c2 || mode == "none" || mode.isEmpty()) {
            paint.color = c1
            return paint
        }
        paint.shader = if (mode == "radial") {
            android.graphics.RadialGradient(
                w / 2f, h / 2f, maxOf(w, h) / 2f,
                intArrayOf(c1, c2), null,
                android.graphics.Shader.TileMode.CLAMP,
            )
        } else {
            val rad = Math.toRadians(angle.toDouble())
            val dx = kotlin.math.cos(rad).toFloat()
            val dy = kotlin.math.sin(rad).toFloat()
            // 半长取「宽高在轴上的投影和」的一半：保证矩形四角都被渐变覆盖，
            // 否则对角线方向会在角上出现没走完渐变的纯色块。
            val half = (kotlin.math.abs(w * dx) + kotlin.math.abs(h * dy)) / 2f
            android.graphics.LinearGradient(
                w / 2f - dx * half, h / 2f - dy * half,
                w / 2f + dx * half, h / 2f + dy * half,
                c1, c2, android.graphics.Shader.TileMode.CLAMP,
            )
        }
        return paint
    }

    /**
     * "#RRGGBB" / "#AARRGGBB" / "#RGB" → ARGB int；解析失败返回 null（调用方用默认色）。
     *
     * 为什么不直接用 android.graphics.Color.parseColor：它对非法输入抛异常，
     * 而这里是「插件传来的字符串」，非法值应当退回默认色而不是让整张图生成失败。
     */
    private fun parseColor(s: String): Int? {
        val t = s.trim()
        if (t.isEmpty()) return null
        val hex = t.removePrefix("#")
        return runCatching {
            when (hex.length) {
                3 -> {
                    // #RGB → 每位复制一份变成 #RRGGBB
                    val r = hex[0].digitToInt(16)
                    val g = hex[1].digitToInt(16)
                    val b = hex[2].digitToInt(16)
                    (0xFF shl 24) or (r * 17 shl 16) or (g * 17 shl 8) or (b * 17)
                }
                6 -> (0xFF shl 24) or hex.toLong(16).toInt()
                8 -> hex.toLong(16).toInt()
                else -> 0
            }
        }.getOrNull()
    }

    /**
     * 判断某模块是否属于「功能图案」——这些位置的模块外观不能改。
     *
     * 【为什么必须保护】二维码不只有数据区，扫描器读码前先用它们建立坐标系：
     *   - 定时图案（timing pattern）：第 6 行 / 第 6 列，黑白交替的标尺，
     *     扫描器靠它算出「一个模块多少像素」；改了尺寸估计就错，整张图读不出。
     *   - 格式信息：第 8 行左段 + 第 8 列上段，存纠错等级与掩码号；
     *     还有副本在第 8 行右段、第 8 列下段。读错就等于用错的掩码去解。
     *   - 版本信息（版本 ≥ 7，即 45×45 以上）：两个 6×3 小块，
     *     在第 6 行/列旁边——注意这与定时图案紧邻。
     *
     * 参考实现的 go-qrcode 能靠 v.Type() 区分 FINDER/DATA，我们只有 ZXing 的
     * 裸布尔矩阵，所以按规范的**固定坐标**算出来。好处是不依赖 ZXing 内部结构。
     *
     * 定位角（7×7 三块）不在这里处理——调用方已用 inEyeZone 跳过。
     */
    private fun inFunctionArea(x: Int, y: Int, mw: Int, mh: Int): Boolean {
        // 定时图案：横竖各一条，位于第 6 行 / 第 6 列（0 基）
        if (y == 6 || x == 6) return true
        // 格式信息：
        //   第 8 行：x 在 [0,8] （左侧）或 [mw-8, mw-1] （右侧）
        //   第 8 列：y 在 [0,8] （上侧）或 [mh-7, mh-1] （下侧）
        if (y == 8 && (x <= 8 || x >= mw - 8)) return true
        if (x == 8 && (y <= 8 || y >= mh - 7)) return true
        // 版本信息：仅版本 ≥ 7（模块数 ≥ 45）。两个 3×6 块贴在右上和左下。
        if (mw >= 45) {
            if (x >= mw - 11 && x <= mw - 9 && y <= 5) return true
            if (y >= mh - 11 && y <= mh - 9 && x <= 5) return true
        }
        // ── 校正图案（alignment pattern）──
        //
        // 【这一条漏掉的时候，整个背景图功能都是坏的】版本 2 以上才有校正图案，
        // 5×5、中心恒黑、外面一圈白、再外面一圈黑。它和定位角一样是「扫描器用来
        // 建立网格」的结构件：被照片盖掉后，透视校正找不到参照点，整张码解不出来。
        //
        // 实测证据：33×33（版本 4）在 (26,26) 有一个校正图案。漏掉它时，即使把
        // 照片压成纯中灰（完全没有纹理干扰），解码也全部失败；补上后同样条件下
        // 2 类照片 × 5 种后处理（含 JPEG q75/q50）全部通过。
        //
        // 与定位角/定时图案重叠的位置不是真校正图案（那几个是「假」坐标），跳过。
        for (ay in alignCenters(mw)) {
            for (ax in alignCenters(mw)) {
                if (x < ax - 2 || x > ax + 2 || y < ay - 2 || y > ay + 2) continue
                if (inEyes(x, y, mw, mh)) continue
                if (y == 6 || x == 6) continue
                if (y == 8 && (x <= 8 || x >= mw - 8)) continue
                if (x == 8 && (y <= 8 || y >= mh - 7)) continue
                return true
            }
        }
        return false
    }

    /** 三个定位角区域（各 7×7） */
    private fun inEyes(x: Int, y: Int, mw: Int, mh: Int): Boolean {
        if (x < 7 && y < 7) return true
        if (x >= mw - 7 && y < 7) return true
        if (x < 7 && y >= mh - 7) return true
        return false
    }

    /**
     * QR 规范里校正图案的中心坐标（ISO/IEC 18004 附录 E）。
     *
     * 只列到版本 10（模块数 ≤ 57）：再大的码在插件里很少见，而且模块边长会小到
     * 中心载码块不足 3px，那时本来就不该开背景图。
     */
    private fun alignCenters(mw: Int): IntArray {
        return when ((mw - 17) / 4) {
            2 -> intArrayOf(6, 18)
            3 -> intArrayOf(6, 22)
            4 -> intArrayOf(6, 26)
            5 -> intArrayOf(6, 30)
            6 -> intArrayOf(6, 34)
            7 -> intArrayOf(6, 22, 38)
            8 -> intArrayOf(6, 24, 42)
            9 -> intArrayOf(6, 26, 46)
            10 -> intArrayOf(6, 28, 50)
            else -> intArrayOf(6)
        }
    }

    /**
     * 把照片色 (r,g,b) 的**色相**保住，亮度精确设成 yTarget。
     *
     * 【为什么用 CbCr 而不是 HSV】HSV 的 V 是「RGB 三个分量里的最大值」，不是亮度。
     * V=26 的纯红是 (26,1,1)，真实亮度 Y 只有 0.299×26 ≈ 7.8——黑得看不见。
     * 而扫码器（ZXing）转灰度后**只看 Y，CbCr 完全不参与**。
     * 所以正确做法是：Y 精确锁定，色度（CbCr）尽量拉满到 gamut 边界。
     * 这样「颜色最浓」和「可扫性不变」可以同时拿到。
     *
     * boost = 0.92 给一点余量：顶到边界后 JPEG 压缩会有微小溢出，留 8% 更稳。
     *
     * 色度模长 < 1.5 的（照片里本来就是灰的地方）直接给灰，
     * 不硬染色——否则噪点会被染成彩色，很脏。
     */
    private fun colorAtY(r: Int, g: Int, b: Int, yTarget: Float, boost: Float = 0.92f): Int {
        val cb = -0.168736 * r - 0.331264 * g + 0.5 * b
        val cr = 0.5 * r - 0.418688 * g - 0.081312 * b
        val y = yTarget.coerceIn(0f, 255f)
        if (Math.hypot(cb, cr) < 1.5) {
            val v = y.toInt().coerceIn(0, 255)
            return android.graphics.Color.rgb(v, v, v)
        }
        // 找色度能放大到多少倍还不出色域
        var best = 1.0
        var s = 1.0
        while (s <= 80.0) {
            val nr = y + 1.402 * cr * s
            val ng = y - 0.344136 * cb * s - 0.714136 * cr * s
            val nb = y + 1.772 * cb * s
            if (nr < -0.5 || nr > 255.5 || ng < -0.5 || ng > 255.5 || nb < -0.5 || nb > 255.5) break
            best = s
            s += 0.15
        }
        val k = 1.0 + (best - 1.0) * boost
        val nr = (y + 1.402 * cr * k).toInt().coerceIn(0, 255)
        val ng = (y - 0.344136 * cb * k - 0.714136 * cr * k).toInt().coerceIn(0, 255)
        val nb = (y + 1.772 * cb * k).toInt().coerceIn(0, 255)
        return android.graphics.Color.rgb(nr, ng, nb)
    }

    /**
     * 读背景图 → 按面积平均缩放到「码区像素尺寸」→ 返回逐像素 ARGB 数组。
     *
     * 【为什么返回整张像素数组，而不是每模块一个色值】这是本功能真正的分水岭。
     * 只看「每模块一个平均色」时，模块内的照片纹理必然被抹平，模块变成一个纯色
     * 方块——成图上就是一格一格的马赛克。实测模块内亮度 SD 只有纯照片的 0.47 倍，
     * 而人眼认「是不是照片」主要靠的正是这块纹理。
     *
     * 现在返回逐像素：模块内部保留原始照片的连续像素，只在模块中心另画一小块载码，
     * 其余 8/9 面积是原样照片。实测模块内 SD 回到纯照片的 1.01~1.05 倍。
     *
     * 【为什么自己算面积平均，而不是 createScaledBitmap】实测同一张照片：
     * 面积平均 vs 双线性缩到 99 再取均值，模块亮度平均差 4.1 级、最大差 31.7 级
     * （全量程 255）。视觉模型判「面积平均：色块内部干净、无杂色」/「双线性：
     * 边缘柔化但明显偏色、发脏发浑」。那 4 级是**结构化**偏色，不是随机噪声，
     * 所以看起来更脏。
     *
     * 【比例】按「拉满」处理（stretch，不裁剪）：裁掉两侧会把照片主体切掉，
     * 压扁虽然变形但内容完整。
     *
     * 返回 null = 读不到图（文件不存在/解码失败），调用方自动退回普通绘制。
     */
    private fun loadPhotoPixels(pluginId: String, name: String, tw: Int, th: Int): IntArray? {
        val n = name.trim()
        // 路径穿越防护：与 drawLogo 一致，插件只能读自己目录下的扁平文件名
        if (n.isEmpty() || n.contains('/') || n.contains('\\') || n.contains("..")) return null
        if (tw <= 0 || th <= 0) return null
        val dir = File(org.fcitx.fcitx5.android.utils.appContext.filesDir, "plugins/$pluginId")
        val f = File(dir, n)
        if (!f.isFile) return null
        val src = runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(f.absolutePath, bounds)
            if (bounds.outWidth <= 0) return null
            // ── 跳采倍数的上限：目标尺寸的 2 倍就够 ──
            //
            // 面积平均需要「每个目标像素至少覆盖 1 个源像素」，多留 2 倍让平均有意义
            // （1 倍等于点取样）。再往上留没有收益，只是白占内存：实测与全量平均的
            // 模块亮度差，×2 是 0.25 级、×8 是 1.82 级、×32 是 6.29 级（最大 62，
            // 全量程 255）——所以宁可多解一点像素，也不要跳太狠。
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= tw * 2 &&
                bounds.outHeight / (sample * 2) >= th * 2
            ) sample *= 2
            android.graphics.BitmapFactory.decodeFile(
                f.absolutePath,
                android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
            )
        }.getOrNull() ?: return null

        try {
            val sw = src.width
            val sh = src.height
            if (sw <= 0 || sh <= 0) return null
            val out = IntArray(tw * th)
            // ── 按行缓冲，不整图取像素 ──
            //
            // 【为什么不用一个 IntArray(sw*sh)】实测负载：无锡实拍 4914×3686，
            // 跳采后 2457×1843 = 453 万像素。一个 IntArray 就是 18MB，加上
            // 解码出来的 Bitmap 本身（ARGB_8888 又 18MB），峰值 40MB 上下——
            // 低端机上这就是一次 OOM。而这 453 万个元素里，绝大多数只是
            // 「参与一次加权平均就被丢掉」。
            //
            // 改成按源图行缓冲：一次只留一行（2457 个 int = 10KB）。面积平均
            // 天然是「按目标行独立」的——目标行 ty 只用到源行 [sy0, sy1)，
            // 算完就换下一行，不需要整图驻留。
            //
            // 【为什么不能简单地「先缩成小图再取像素」】Android 的 createScaledBitmap
            // 走双线性，实测与面积平均的模块亮度平均差 4.1 级、最大差 31.7 级，
            // 而且偏色是结构性的（看着发脏）。所以宁可自己写 box filter。
            val rowBuf = IntArray(sw)
            // 每个目标列的累加器：hR/hG/hB 存通道和，hN 存已累加的源像素个数。
            // 提在循环外只分配一次：目标行数最多 792，若每行新建 4 个数组就是
            // 三千多次小对象分配，纯属给 GC 添乱。每行开头清空即可（O(tw)）。
            val hR = IntArray(tw)
            val hG = IntArray(tw)
            val hB = IntArray(tw)
            val hN = IntArray(tw)
            for (ty in 0 until th) {
                val sy0 = (ty.toLong() * sh / th).toInt().coerceIn(0, sh - 1)
                val sy1 = ((ty + 1).toLong() * sh / th).toInt().coerceIn(sy0 + 1, sh)
                java.util.Arrays.fill(hR, 0)
                java.util.Arrays.fill(hG, 0)
                java.util.Arrays.fill(hB, 0)
                java.util.Arrays.fill(hN, 0)
                for (yy in sy0 until sy1) {
                    src.getPixels(rowBuf, 0, sw, 0, yy, sw, 1)
                    for (tx in 0 until tw) {
                        val sx0 = (tx.toLong() * sw / tw).toInt().coerceIn(0, sw - 1)
                        val sx1 = ((tx + 1).toLong() * sw / tw).toInt().coerceIn(sx0 + 1, sw)
                        var sr = 0; var sg = 0; var sb = 0
                        for (xx in sx0 until sx1) {
                            val c = rowBuf[xx]
                            sr += (c shr 16) and 0xFF
                            sg += (c shr 8) and 0xFF
                            sb += c and 0xFF
                        }
                        hR[tx] += sr; hG[tx] += sg; hB[tx] += sb
                        hN[tx] += sx1 - sx0
                    }
                }
                for (tx in 0 until tw) {
                    val n = hN[tx]
                    out[ty * tw + tx] = if (n <= 0) {
                        0xFF000000.toInt()
                    } else {
                        (0xFF shl 24) or
                            ((hR[tx] / n) shl 16) or
                            ((hG[tx] / n) shl 8) or
                            (hB[tx] / n)
                    }
                }
            }
            return out
        } catch (e: Exception) {
            return null
        } finally {
            src.recycle()
        }
    }

    /**
     * 把 logo 嵌进码图中央的空位。
     *
     * 【这一版是「避让」，不是「覆盖」】调用方先在模块网格上留出一个整数模块见方的
     * 空位（[holePx]，已含静区偏移），模块循环跳过那里，背景也已在空位上刷好；
     * 本函数只负责把 logo 画进这个空位，**不再自己铺任何底块**。
     *
     * 旧实现在这里铺圆角背景块盖住模块，靠 pad 遮残边，视觉上是一圈白边补丁。
     * 现在空位的边界就是网格线，留白量由 logoMargin 直接控制，不需要再糊一层。
     *
     * [holePx] 为 null（一维码/叠层没有模块网格）时退回旧路径：按 [padPaint] 铺底块。
     * logo 从插件目录读（插件自己放进来的贴纸/头像），文件名同样走穿越防护。
     * 读不到就静默跳过——没有 logo 的码仍然是能扫的码。
     */
    private fun drawLogo(
        bmp: Bitmap,
        pluginId: String,
        logoName: String,
        padPaint: android.graphics.Paint,
        scalePct: Int = 22,
        marginPct: Int = 8,
        holePx: android.graphics.Rect? = null,
    ) {
        val name = logoName.trim()
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name.contains("..")) return
        val dir = File(org.fcitx.fcitx5.android.utils.appContext.filesDir, "plugins/$pluginId")
        val f = File(dir, name)
        if (!f.isFile) return
        val logo = runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(f.absolutePath, bounds)
            if (bounds.outWidth <= 0) return
            var sample = 1
            val target = maxOf(bmp.width, bmp.height) / 4
            while (bounds.outWidth / (sample * 2) >= target || bounds.outHeight / (sample * 2) >= target) {
                sample *= 2
            }
            android.graphics.BitmapFactory.decodeFile(
                f.absolutePath,
                android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
            )
        }.getOrNull() ?: return

        try {
            val canvas = android.graphics.Canvas(bmp)
            // 留白比例：logoMargin 是「留白宽度占 logo 边长的百分比」，
            // 语义沿用旧实现，插件侧滑块不需要改。
            val margin = marginPct.coerceIn(0, 40) / 100f
            val paintFlags = android.graphics.Paint.ANTI_ALIAS_FLAG or
                android.graphics.Paint.FILTER_BITMAP_FLAG
            val side: Float
            val left: Float
            val top: Float
            if (holePx != null && holePx.width() > 0) {
                // ── 避让路径：空位已经由调用方在网格上留好，这里只往里面画 ──
                //
                // 【logo 边长怎么定】空位边长 H 里要装下「logo + 两侧留白」：
                //   H = side + 2 * side * margin  →  side = H / (1 + 2 * margin)
                // 这样 logoMargin 调大时 logo 变小、留白变宽，空位总尺寸不变——
                // 模块网格的擦除面积只由空位决定，改滑块不会悄悄改变可扫性。
                val h = holePx.width().toFloat()
                side = h / (1f + 2f * margin)
                left = holePx.left + (h - side) / 2f
                top = holePx.top + (h - side) / 2f
            } else {
                // ── 旧路径：一维码/叠层没有模块网格，只能按像素居中盖一块底 ──
                // 这条路上仍然需要底块：没有网格可避让，模块是画满的。
                val pct = scalePct.coerceIn(10, 30)
                side = (minOf(bmp.width, bmp.height) * pct / 100f).toInt()
                    .coerceIn(24, 400).toFloat()
                left = (bmp.width - side) / 2f
                top = (bmp.height - side) / 2f
                val pad = side * margin
                val padResolved = android.graphics.Paint(padPaint).apply {
                    this.style = android.graphics.Paint.Style.FILL
                    // 底块必须完全不透明：它同时承担「遮住底下数据模块」的职责。
                    // 若背景色带 alpha（#AARRGGBB）而这里跟着透，模块会从留白里露出来。
                    alpha = 255
                }
                val rect = android.graphics.RectF(
                    left - pad, top - pad, left + side + pad, top + side + pad,
                )
                canvas.drawRoundRect(rect, side * 0.18f, side * 0.18f, padResolved)
            }
            // 中心裁剪：按短边等比缩放到 side，多余部分裁掉（避免头被拉扁）
            val src = minOf(logo.width, logo.height)
            val sx = (logo.width - src) / 2
            val sy = (logo.height - src) / 2
            val srcRect = android.graphics.Rect(sx, sy, sx + src, sy + src)
            val dstRect = android.graphics.Rect(
                left.toInt(), top.toInt(), (left + side).toInt(), (top + side).toInt(),
            )
            canvas.drawBitmap(logo, srcRect, dstRect, android.graphics.Paint(paintFlags))
        } finally {
            logo.recycle()
        }
    }
}
