/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.plugin

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * 通用画布：把插件给的一串 **Canvas 2D 命令** 画成位图。
 *
 * 【为什么换成 Canvas 2D 语法】插件跑在 QuickJS 沙箱里（没有 Canvas、没有 Font、
 * 没有图片解码），但「怎么排」是插件的事，宿主只该有一支笔。原来那套自定义指令集
 * （rect/text/path/…）逼着插件把模板里的 `arcTo`、`arc`、`fill()/stroke()` 状态机
 * 改写成我的手写方言，改一次错一次：X 徽标画歪、对钩偏移、徽章圆心算错。
 * 换成 Canvas 2D 语法后，模板代码几乎能逐行照搬，只剩两处必须留给宿主：
 *
 *  1. `measureText()` —— 沙箱里没有字体，字宽只有宿主知道。
 *     所以 `fillText` / `fillTextWrap` 可以带 `id`，宿主量完宽度写进 `vars[id]`；
 *     之后任何数值参数都能写成 `"@id+21"` 引用它（见 [evalNum]）。
 *  2. `drawImage()` —— 沙箱里没有 Image 对象，只能给 URL 让宿主下载解码。
 *
 * 协议：
 * ```
 * {
 *   "width": 1200, "height": 630,
 *   "bg": "#050505",                 // 或 bgGradient: ["#a","#b"] + bgGradDir
 *   "cmds": [
 *     {"c":"fillStyle","v":"#000"},
 *     {"c":"beginPath"},
 *     {"c":"roundRect","x":34,"y":6,"w":1132,"h":263,"r":26},
 *     {"c":"fill"},
 *     {"c":"fillText","text":"月聆宫","x":130,"y":40,"id":"uname"},
 *     {"c":"arc","x":"@uname+21","y":40,"r":14,"a0":0,"a1":6.2832},
 *     {"c":"fill"}
 *   ]
 * }
 * ```
 *
 * 每个 `c` 的名字就是同名的 Canvas 2D 调用；参数名尽量对齐（`x/y/w/h/r/x1/y1/cpx/…`）。
 * 扩展（Canvas 没有的）只有四条：`roundRect`（圆角矩形，Canvas 2023 才有，直接内置）、
 * `fillTextWrap`（自动缩字号+折行+截断，要量字宽，只能宿主做）、
 * `drawImage` 的 `r`（圆角裁切）与 `fit`（cover/contain）。
 */
object PluginCanvasDrawer {

    private const val OPENING_TIGHT = "，。、；：？！）】」』…·"

    /** 一条文字量好之后的样子：折行结果 + 最终字号 + 行高 + 最宽行宽。 */
    private class TextFit(val size: Float, val lines: List<String>, val lineHeight: Float, val width: Float)

    /**
     * Canvas 2D 的绘图状态快照。
     *
     * 【为什么是不可变 data class】`save()` 要能原样回到旧状态，`restore()` 要整份弹回来。
     * 一份十六个字段的可变对象手写深浅拷贝，漏一个字段就是「save 之后改的字号没还原」。
     */
    private data class St(
        val fillStyle: Int = Color.BLACK,
        val fillShader: Shader? = null,
        val strokeStyle: Int = Color.BLACK,
        val strokeShader: Shader? = null,
        val lineWidth: Float = 1f,
        val lineCap: Paint.Cap = Paint.Cap.BUTT,
        val lineJoin: Paint.Join = Paint.Join.MITER,
        val alpha: Float = 1f,
        val fontSize: Float = 32f,
        val bold: Boolean = false,
        val textAlign: String = "left",
        val textBaseline: String = "alphabetic",
        val fillRule: Path.FillType = Path.FillType.WINDING,
        val shadowColor: Int = 0,
        val shadowBlur: Float = 0f,
        val shadowDx: Float = 0f,
        val shadowDy: Float = 0f,
    )

    /** 解析颜色：`#RGB/#ARGB/#RRGGBB/#AARRGGBB`，并兼容 `rgb()/rgba()` 写法。 */
    private fun parseColor(raw0: String): Int? {
        val raw = raw0.trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith("rgba(", true) || raw.startsWith("rgb(", true)) {
            val body = raw.substringAfter("(").substringBeforeLast(")")
            val parts = body.split(",").map { it.trim().toFloatOrNull() ?: return null }
            if (parts.size < 3) return null
            val a = if (parts.size >= 4) (parts[3] * 255f).toInt().coerceIn(0, 255) else 255
            return Color.argb(
                a,
                parts[0].toInt().coerceIn(0, 255),
                parts[1].toInt().coerceIn(0, 255),
                parts[2].toInt().coerceIn(0, 255),
            )
        }
        return runCatching { Color.parseColor(raw) }.getOrNull()
    }

    /**
     * 数值参数求值：可以是数字，也可以是 `"@id+21"` 这样的表达式。
     *
     * 【为什么要有】字宽只有宿主知道（`measureText`）。插件想在「昵称右边缘 +21px」
     * 放个徽章，就只能引用宿主量出来的宽度。做成双向表达式（加减都行）而不是
     * 「给每条指令各加一个 dx 字段」，是因为偏移方向不确定，表达式一次说清。
     */
    private fun evalNum(s0: String, vars: Map<String, Float>, def: Float): Float {
        val s = s0.trim()
        if (s.isEmpty()) return def
        var i = 0
        var total = 0f
        var sign = 1f
        while (i < s.length) {
            val c = s[i]
            if (c == ' ') { i++; continue }
            if (c == '+' || c == '-') { sign = if (c == '-') -1f else 1f; i++; continue }
            if (c == '@') {
                var j = i + 1
                while (j < s.length && (s[j].isLetterOrDigit() || s[j] == '_')) j++
                if (j == i + 1) return def
                total += sign * (vars[s.substring(i + 1, j)] ?: 0f)
                i = j
            } else {
                var j = i
                while (j < s.length && (s[j].isDigit() || s[j] == '.')) j++
                if (j == i) return def
                val t = s.substring(i, j).toFloatOrNull() ?: return def
                total += sign * t
                i = j
            }
            sign = 1f
        }
        return total
    }

    private fun num(o: JSONObject, key: String, vars: Map<String, Float>, def: Float = 0f): Float {
        if (!o.has(key)) return def
        return when (val v = o.opt(key)) {
            is Number -> v.toFloat()
            is String -> evalNum(v, vars, def)
            else -> def
        }
    }

    /** 逐字折行：标点不放行首（与中文排版惯例一致）。 */
    private fun wrap(text: String, maxW: Float, paint: Paint): List<String> {
        val out = ArrayList<String>()
        for (para in text.split("\n")) {
            var line = ""
            for (ch in para) {
                val candidate = line + ch
                val isClosing = OPENING_TIGHT.indexOf(ch) >= 0
                if (paint.measureText(candidate) > maxW && line.isNotEmpty() && !isClosing) {
                    out.add(line)
                    line = if (ch == ' ') "" else ch.toString()
                } else {
                    line = candidate
                }
            }
            out.add(line)
        }
        return out
    }

    /**
     * 把一段文字塞进 w×h 的盒子：先按 size 排，装不下就缩字号，缩到 minSize 还装不下
     * 就截断加省略号。与插件侧 `xcFit` 同一套规则——两边各算一遍，算不一样就会出现
     * 「插件按 3 行留的位置，宿主只画出 2 行」。
     */
    private fun fitText(
        text: String, maxW: Float, maxH: Float,
        start: Float, minSize: Float, lineSpacing: Float, bold: Boolean,
    ): TextFit {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        var size = max(start, minSize)
        var lines: List<String>
        var lh = size * lineSpacing
        while (size > minSize) {
            paint.textSize = size
            lines = wrap(text, maxW, paint)
            lh = size * lineSpacing
            if (lines.size * lh <= maxH) break
            size = max(minSize, min(size - max(2f, size * 0.05f), size - 0.01f))
        }
        paint.textSize = size
        var fitted = wrap(text, maxW, paint).toMutableList()
        lh = size * lineSpacing
        // 【取整要加容差】3 行 × 56.8 = 170.39999999999998，/56.8 得 2.99999…，
        // toInt() 直接变成 2 —— 字明明排得下却少一行，末尾还平白多出个省略号。
        val maxLines = max(1, (maxH / lh + 1e-6f).toInt())
        if (fitted.size > maxLines) {
            val cut = ArrayList(fitted.subList(0, maxLines))
            var last = cut[maxLines - 1]
            while (last.isNotEmpty() && paint.measureText("$last…") > maxW) last = last.drop(1)
            cut[maxLines - 1] = "$last…"
            fitted = cut
        }
        val width = fitted.maxOfOrNull { paint.measureText(it) } ?: 0f
        return TextFit(size, fitted, lh, width)
    }

    /**
     * 建渐变的 Shader。
     *
     * `grad` 是色卡；线性给 `x0,y0,x1,y1`，没给就按 `x,y,w,h` + `dir`（h/v/diag）推；
     * 径向给 `cx,cy,r0,r1`（radial=true）。
     */
    private fun makeShader(o: JSONObject, vars: Map<String, Float>): Shader? {
        val arr = o.optJSONArray("grad") ?: return null
        if (arr.length() < 2) return null
        val cols = (0 until arr.length()).mapNotNull { parseColor(arr.optString(it, "")) }
        if (cols.size < 2) return null
        // 色标位置：`stops:[0,0.55,1]`（对应 addColorStop）。不给就均匀分布。
        val stArr = o.optJSONArray("stops")
        val stops = if (stArr != null && stArr.length() == cols.size) {
            FloatArray(cols.size) { stArr.optDouble(it, it.toDouble() / (cols.size - 1)).toFloat() }
        } else if (cols.size == 2) null else FloatArray(cols.size) { it.toFloat() / (cols.size - 1) }
        val ints = IntArray(cols.size) { cols[it] }
        if (o.optBoolean("radial", false)) {
            val cx = num(o, "cx", vars)
            val cy = num(o, "cy", vars)
            val r1 = max(num(o, "r1", vars, 1f), 0.001f)
            return RadialGradient(cx, cy, r1, ints, stops, Shader.TileMode.CLAMP)
        }
        var x0 = if (o.has("x0")) num(o, "x0", vars) else Float.NaN
        var y0 = if (o.has("y0")) num(o, "y0", vars) else Float.NaN
        var x1 = if (o.has("x1")) num(o, "x1", vars) else Float.NaN
        var y1 = if (o.has("y1")) num(o, "y1", vars) else Float.NaN
        if (x0.isNaN() || y0.isNaN() || x1.isNaN() || y1.isNaN()) {
            val x = num(o, "x", vars)
            val y = num(o, "y", vars)
            val w = num(o, "w", vars)
            val h = num(o, "h", vars)
            when (o.optString("dir", "diag")) {
                "h" -> { x0 = x; y0 = y; x1 = x + w; y1 = y }
                "v" -> { x0 = x; y0 = y; x1 = x; y1 = y + h }
                else -> { x0 = x; y0 = y; x1 = x + w; y1 = y + h }
            }
        }
        return LinearGradient(x0, y0, x1, y1, ints, stops, Shader.TileMode.CLAMP)
    }

    /** 把当前状态的填充/描边/文字/阴影/透明度灌进一支 Paint。 */
    private fun paintOf(st: St, stroke: Boolean): Paint {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        if (stroke) {
            p.style = Paint.Style.STROKE
            p.color = st.strokeStyle
            p.shader = st.strokeShader
            p.strokeWidth = st.lineWidth
            p.strokeCap = st.lineCap
            p.strokeJoin = st.lineJoin
        } else {
            p.style = Paint.Style.FILL
            p.color = st.fillStyle
            p.shader = st.fillShader
        }
        p.textSize = st.fontSize
        p.typeface = if (st.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        // 【乘而不是替换】Paint.setAlpha 会整体替换颜色的 alpha 通道：插件给的
        // 半透明色（如渐变主题面板 rgba(10,10,40,.30)，alpha=77）会被这里
        // 一刀写成 255，半透明叠层全变成不透明色块——渐变主题只剩边框透出
        // 渐变的「边框卡」就是这么来的。正确语义是 Canvas 的 globalAlpha：
        // 与颜色自带 alpha 相乘。shader 的 alpha 在渐变色标里，照常相乘。
        val baseAlpha = if (stroke) Color.alpha(st.strokeStyle) else Color.alpha(st.fillStyle)
        p.alpha = ((st.alpha.coerceIn(0f, 1f) * baseAlpha).toInt()).coerceIn(0, 255)
        if (st.shadowColor != 0 && st.shadowBlur > 0f) {
            p.setShadowLayer(st.shadowBlur, st.shadowDx, st.shadowDy, st.shadowColor)
        }
        return p
    }

    /**
     * 把 y 按 `textBaseline` 折算成真正的基线。
     *
     * 【要跟 Canvas 2D 一个字面都不差】`top` 是「em 盒顶」= 基线 - ascent（**不是** + 字号）；
     * `middle` 是 (ascent+descent)/2 的中点。原来写 `y + size` 是一种「近似 top」，
     * 于是正文和头部行总是差十几像素，昵称与 @用户名就叠在一起。
     */
    private fun baselineOf(st: St, y: Float, p: Paint): Float {
        val fm = p.fontMetrics
        return when (st.textBaseline) {
            "top", "hanging" -> y - fm.ascent
            "middle" -> y - (fm.ascent + fm.descent) / 2f
            "bottom" -> y - fm.descent
            else -> y                        // alphabetic
        }
    }

    /** 按 `textAlign` 折算锚点 x。Canvas 语义：center/right 相对 x，不是相对盒宽。 */
    private fun alignX(st: St, x: Float, width: Float): Float = when (st.textAlign) {
        "center" -> x - width / 2f
        "right", "end" -> x - width
        else -> x
    }

    /**
     * Canvas `arcTo(x1,y1,x2,y2,r)`：两条切线之间的圆弧。
     *
     * 路径是 p0 →(切点 t1) 弧 →(切点 t2)→ (x2,y2)。
     * 三点共线时退化成直线——与 Canvas 一致（半径无穷大）。
     * Android 的 `Path` 读不出「当前点」，所以 p0 由调用方（[draw] 里的 curX/curY）记。
     */
    private fun arcTo(path: Path, p0x: Float, p0y: Float, x1: Float, y1: Float, x2: Float, y2: Float, r: Float) {
        val v1x = x1 - p0x; val v1y = y1 - p0y
        val v2x = x2 - x1; val v2y = y2 - y1
        val l1 = hypot(v1x, v1y); val l2 = hypot(v2x, v2y)
        if (l1 < 1e-4f || l2 < 1e-4f || r <= 0f) { path.lineTo(x1, y1); return }
        val u1x = v1x / l1; val u1y = v1y / l1
        val u2x = v2x / l2; val u2y = v2y / l2
        val cross = u1x * u2y - u1y * u2x
        val dot = (u1x * u2x + u1y * u2y).coerceIn(-1f, 1f)
        if (abs(cross) < 1e-4f) { path.lineTo(x1, y1); return }
        val theta = kotlin.math.acos(dot)
        val d = r / tan(theta / 2f)
        val t1x = x1 - u1x * d; val t1y = y1 - u1y * d
        val t2x = x1 + u2x * d; val t2y = y1 + u2y * d
        // 圆心在切点的垂线上，垂向由转向决定
        val nx = if (cross > 0f) -u1y else u1y
        val ny = if (cross > 0f) u1x else -u1x
        val cx = t1x + nx * r; val cy = t1y + ny * r
        path.lineTo(t1x, t1y)
        val a0 = atan2(t1y - cy, t1x - cx) * 180f / PI.toFloat()
        val a1 = atan2(t2y - cy, t2x - cx) * 180f / PI.toFloat()
        var sweep = a1 - a0
        if (cross > 0f) { if (sweep < 0f) sweep += 360f } else { if (sweep > 0f) sweep -= 360f }
        path.arcTo(RectF(cx - r, cy - r, cx + r, cy + r), a0, sweep, false)
    }

    /**
     * 【预览页换色】按「原色 → 主题色」映射重写一份指令表的全部颜色字段
     * （fillStyle / strokeStyle / grad / bg），返回新 spec——**不改原对象**。
     *
     * 【为什么在宿主做】换色只发生在画布预览页：点色块 → 同一份绘制指令表
     * 换调色板重画。这条路不回插件（回插件 = ACTION 重渲染 = 整链重新抓取），
     * 不发任何请求、不进发送流程，所以插件算好的版式直接在本地换色即可。
     *
     * 【为什么解析得出才换】8 位 #RRGGBBAA、HSB 记法、calc() 这些宿主画布
     * 本来就不支持（Color.parseColor 也会抛）——原样画出来是黑的（parseColor
     * 失败时回退 Color.BLACK）。拿「解析不出的原色」去映射，结果画出来和
     * 映射表对不上，色块行就成了摆设；所以这类颜色所在的主题直接作废，
     * 预览页不列它的色块。black 基准是原始指令表，永远可用。
     *
     * @return 换色后的 spec；colorMap 里任何原色解析不出时返回 null（该主题作废）
     */
    fun recolorForPreview(spec: JSONObject, colorMap: JSONObject): JSONObject? {
        return runCatching {
            val out = JSONObject(spec.toString())
            val map = HashMap<Int, Int>()
            val keys = colorMap.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = parseColor(k) ?: return@runCatching null
                val c = parseColor(colorMap.optString(k, "")) ?: return@runCatching null
                map[v] = c
            }
            out.optJSONArray("bgGradient")?.let { g ->
                for (i in 0 until g.length()) {
                    parseColor(g.optString(i, ""))?.let { old -> map[old]?.let { g.put(i, colorHex(it)) } }
                }
            }
            val bg = parseColor(out.optString("bg", ""))
            if (bg != null && map.containsKey(bg)) out.put("bg", colorHex(map[bg]!!))
            out.optJSONArray("cmds")?.let { cmds ->
                for (i in 0 until cmds.length()) {
                    val o = cmds.optJSONObject(i) ?: continue
                    when (o.optString("c")) {
                        "fillStyle", "strokeStyle" -> recolorStyleField(o, "v", map)
                        "shadow" -> recolorStyleField(o, "color", map)
                    }
                    o.optJSONArray("grad")?.let { g ->
                        for (j in 0 until g.length()) {
                            parseColor(g.optString(j, ""))?.let { old -> map[old]?.let { g.put(j, colorHex(it)) } }
                        }
                    }
                }
            }
            out
        }.getOrNull()
    }

    /** 把 colorMap 里解析得出的原色换成 #RRGGBBAA 十六进制（透明度不丢）。 */
    private fun colorHex(c: Int): String {
        val a = (c ushr 24) and 0xFF
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return "#" + listOf(a, r, g, b).joinToString("") {
            Integer.toString(it, 16).padStart(2, '0')
        }
    }

    /** 样式色字段（v / color）换色：非字符串值或解析不出就原样保留。 */
    private fun recolorStyleField(o: JSONObject, field: String, map: Map<Int, Int>) {
        val raw = o.optString(field, "")
        if (raw.isEmpty()) return
        val old = parseColor(raw) ?: return
        map[old]?.let { o.put(field, colorHex(it)) }
    }

    /**
     * 画一张画布。
     *
     * @param images 已解码的图片，key = 命令里的 url；缺哪个就在那个格子里留空
     */
    fun draw(spec: JSONObject, images: Map<String, Bitmap>): Bitmap? {
        val W = spec.optInt("width", 1200).coerceIn(64, 2160)
        val H = spec.optInt("height", 630).coerceIn(64, 4000)
        /* 【建位图容错】ARGB_8888 的 2160×4000 就是 34MB，OOM 直接抛 OutOfMemoryError
         * （不是 Exception，外层 runCatching 接得住但拿不到图——用户看到的就是「图没出来」）。
         * 这里先兜住并回落小一号再试，实在不行返回 null。 */
        val bmp = try {
            Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        } catch (e: Throwable) {
            android.util.Log.w("PluginCanvasDrawer", "createBitmap ${W}x$H failed: $e")
            try {
                Bitmap.createBitmap(
                    (W * 0.75f).toInt().coerceAtLeast(64),
                    (H * 0.75f).toInt().coerceAtLeast(64),
                    Bitmap.Config.ARGB_8888
                )
            } catch (e2: Throwable) {
                android.util.Log.w("PluginCanvasDrawer", "createBitmap fallback failed: $e2")
                return null
            }
        } ?: return null
        val canvas = Canvas(bmp)
        // 兼容老字段名 ops（老插件发的指令表），新协议叫 cmds
        val cmds = spec.optJSONArray("cmds") ?: spec.optJSONArray("ops") ?: return bmp

        // ---- 背景（画布底色，不属于绘图状态）----
        val grad = spec.optJSONArray("bgGradient")
        if (grad != null && grad.length() >= 2) {
            val cols = (0 until grad.length()).mapNotNull { parseColor(grad.optString(it, "")) }
            if (cols.size >= 2) {
                val gd = spec.optString("bgGradDir", "diag")
                val gx1 = if (gd == "v") 0f else W.toFloat()
                val gy1 = if (gd == "h") 0f else H.toFloat()
                val ip = Paint(Paint.ANTI_ALIAS_FLAG)
                ip.shader = LinearGradient(
                    0f, 0f, gx1, gy1,
                    IntArray(cols.size) { cols[it] },
                    if (cols.size == 2) null else FloatArray(cols.size) { it.toFloat() / (cols.size - 1) },
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, W.toFloat(), H.toFloat(), ip)
            } else canvas.drawColor(parseColor(spec.optString("bg", "")) ?: Color.BLACK)
        } else canvas.drawColor(parseColor(spec.optString("bg", "")) ?: Color.BLACK)

        var st = St()
        var path = Path()
        val vars = HashMap<String, Float>()
        val stk = ArrayList<St>()
        var curX = 0f
        var curY = 0f

        /** 一条命令一个分支 —— 名字、参数都对齐 Canvas 2D。 */
        fun exec(o: JSONObject) {
            val c = o.optString("c")
            when (c) {
                // ===== 状态 =====
                "save" -> { canvas.save(); stk.add(st) }
                "restore" -> { if (stk.isNotEmpty()) { canvas.restore(); st = stk.removeAt(stk.size - 1) } }
                "fillStyle" -> {
                    val sh = makeShader(o, vars)
                    st = if (sh != null) st.copy(fillShader = sh)
                    else st.copy(fillStyle = parseColor(o.optString("v", "")) ?: st.fillStyle, fillShader = null)
                }
                "strokeStyle" -> {
                    val sh = makeShader(o, vars)
                    st = if (sh != null) st.copy(strokeShader = sh)
                    else st.copy(strokeStyle = parseColor(o.optString("v", "")) ?: st.strokeStyle, strokeShader = null)
                }
                "lineWidth" -> st = st.copy(lineWidth = num(o, "v", vars, 1f))
                "lineCap" -> st = st.copy(lineCap = when (o.optString("v")) {
                    "round" -> Paint.Cap.ROUND
                    "square" -> Paint.Cap.SQUARE
                    else -> Paint.Cap.BUTT
                })
                "lineJoin" -> st = st.copy(lineJoin = when (o.optString("v")) {
                    "round" -> Paint.Join.ROUND
                    "bevel" -> Paint.Join.BEVEL
                    else -> Paint.Join.MITER
                })
                "globalAlpha", "alpha" -> st = st.copy(alpha = num(o, "v", vars, 1f))
                "font" -> st = st.copy(
                    fontSize = num(o, "size", vars, st.fontSize),
                    bold = o.optBoolean("bold", st.bold),
                )
                "textAlign" -> st = st.copy(textAlign = o.optString("v", "left"))
                "textBaseline" -> st = st.copy(textBaseline = o.optString("v", "alphabetic"))
                "fillRule" -> st = st.copy(
                    fillRule = if (o.optString("v") == "evenodd") Path.FillType.EVEN_ODD else Path.FillType.WINDING
                )
                "shadow" -> st = if (!o.has("color")) st.copy(shadowColor = 0, shadowBlur = 0f)
                else st.copy(
                    shadowColor = parseColor(o.optString("color", "")) ?: 0,
                    shadowBlur = num(o, "blur", vars, 0f),
                    shadowDx = num(o, "dx", vars, 0f),
                    shadowDy = num(o, "dy", vars, 0f),
                )

                // ===== 变换 =====
                "translate" -> canvas.translate(num(o, "x", vars), num(o, "y", vars))
                "scale" -> canvas.scale(num(o, "x", vars, 1f), num(o, "y", vars, 1f))
                "rotate" -> canvas.rotate(
                    if (o.has("deg")) num(o, "deg", vars) else (num(o, "rad", vars) * 180f / PI.toFloat())
                )
                "transform" -> canvas.concat(Matrix().apply {
                    setValues(floatArrayOf(
                        num(o, "a", vars, 1f), num(o, "c", vars), num(o, "e", vars),
                        num(o, "b", vars), num(o, "d", vars, 1f), num(o, "f", vars),
                        0f, 0f, 1f,
                    ))
                })
                "setTransform" -> canvas.setMatrix(Matrix())
                "resetTransform" -> canvas.setMatrix(Matrix())

                // ===== 路径构造 =====
                "beginPath" -> { path = Path(); curX = 0f; curY = 0f }
                "moveTo" -> {
                    curX = num(o, "x", vars); curY = num(o, "y", vars)
                    path.moveTo(curX, curY)
                }
                "lineTo" -> {
                    curX = num(o, "x", vars); curY = num(o, "y", vars)
                    path.lineTo(curX, curY)
                }
                "closePath" -> path.close()
                "rect" -> {
                    val x = num(o, "x", vars); val y = num(o, "y", vars)
                    curX = x; curY = y
                    path.addRect(x, y, x + num(o, "w", vars), y + num(o, "h", vars), Path.Direction.CW)
                }
                "roundRect" -> {
                    val x = num(o, "x", vars); val y = num(o, "y", vars)
                    val w = num(o, "w", vars); val h = num(o, "h", vars)
                    var rx = num(o, "r", vars, 0f)
                    var ry = rx
                    val ra = o.optJSONArray("r")
                    if (ra != null && ra.length() >= 1) {
                        rx = ra.optDouble(0, 0.0).toFloat()
                        ry = if (ra.length() >= 2) ra.optDouble(1, rx.toDouble()).toFloat() else rx
                    }
                    rx = min(rx, w / 2f); ry = min(ry, h / 2f)
                    curX = x; curY = y
                    path.addRoundRect(RectF(x, y, x + w, y + h), rx, ry, Path.Direction.CW)
                }
                "arc" -> {
                    val cx = num(o, "x", vars); val cy = num(o, "y", vars)
                    val r = num(o, "r", vars)
                    val a0 = num(o, "a0", vars)
                    val a1 = num(o, "a1", vars, (2 * PI).toFloat())
                    val ccw = o.optBoolean("ccw", false)
                    val full = (2 * PI).toFloat()
                    // Canvas 语义：a1-a0 的正负决定方向，跨 2π 就是整圆
                    val gap = if (ccw) a0 - a1 else a1 - a0
                    val sweep = if (gap >= full) (if (ccw) -full else full)
                    else if (ccw) -(((gap % full) + full) % full)
                    else (((gap % full) + full) % full)
                    // Canvas 语义：空路径上 arc() 等价 moveTo（从弧起点起笔）。
                    // Android Path.arcTo 的 forceMoveTo=false 在空路径时会从 (0,0)
                    // 连一条直线到弧起点——评论图标因此多出一条左上角的歪线。
                    // 【满圆必须走 addOval】Skia 的 Path.arcTo 对 sweep=±360° 的整弧
                    // 什么都不加（既不报错也不留痕迹）。插件里所有「画圆点/圆形头像/
                    // 装饰圆」都是 arc(a0=0, a1=2π) —— 结果圆点全没了：互动行最右
                    // 「分享」图标三个圆点消失只剩两条斜线，作者行「···」也一并消失。
                    // Canvas 2D 的 arc 满圆就是画整圆，这里按 gap>=full 走 addOval 对齐。
                    if (gap >= full) {
                        path.addOval(RectF(cx - r, cy - r, cx + r, cy + r), Path.Direction.CW)
                    } else {
                        path.arcTo(RectF(cx - r, cy - r, cx + r, cy + r), a0 * 180f / PI.toFloat(), sweep * 180f / PI.toFloat(), path.isEmpty)
                    }
                    curX = cx + r * kotlin.math.cos(a0); curY = cy + r * kotlin.math.sin(a0)
                }
                "arcTo" -> {
                    val x1 = num(o, "x1", vars); val y1 = num(o, "y1", vars)
                    val x2 = num(o, "x2", vars); val y2 = num(o, "y2", vars)
                    arcTo(path, curX, curY, x1, y1, x2, y2, num(o, "r", vars))
                    curX = x2; curY = y2
                }
                "ellipse" -> {
                    val cx = num(o, "x", vars); val cy = num(o, "y", vars)
                    val rx = num(o, "rx", vars); val ry = num(o, "ry", vars)
                    val rot = num(o, "rot", vars, 0f)
                    val a0 = num(o, "a0", vars)
                    val a1 = num(o, "a1", vars, (2 * PI).toFloat())
                    val ccw = o.optBoolean("ccw", false)
                    val full = (2 * PI).toFloat()
                    val gap = if (ccw) a0 - a1 else a1 - a0
                    val sweep = if (gap >= full) (if (ccw) -full else full)
                    else if (ccw) -(((gap % full) + full) % full)
                    else (((gap % full) + full) % full)
                    val tmp = Path()
                    // 同 arc：满圆的 addArc 会被 Skia 吞掉（地球图标的椭圆就没了），走 addOval
                    if (gap >= full) tmp.addOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), Path.Direction.CW)
                    else tmp.addArc(RectF(cx - rx, cy - ry, cx + rx, cy + ry), a0 * 180f / PI.toFloat(), sweep * 180f / PI.toFloat())
                    if (rot != 0f) tmp.transform(Matrix().apply { postRotate(rot, cx, cy) })
                    path.addPath(tmp)
                    curX = cx + rx * kotlin.math.cos(a0); curY = cy + ry * kotlin.math.sin(a0)
                }
                "quadraticCurveTo" -> {
                    val cpx = num(o, "cpx", vars); val cpy = num(o, "cpy", vars)
                    curX = num(o, "x", vars); curY = num(o, "y", vars)
                    path.quadTo(cpx, cpy, curX, curY)
                }
                "bezierCurveTo" -> {
                    val c1x = num(o, "c1x", vars); val c1y = num(o, "c1y", vars)
                    val c2x = num(o, "c2x", vars); val c2y = num(o, "c2y", vars)
                    curX = num(o, "x", vars); curY = num(o, "y", vars)
                    path.cubicTo(c1x, c1y, c2x, c2y, curX, curY)
                }

                // ===== 填充 / 描边 / 裁剪 =====
                "fill" -> {
                    path.fillType = st.fillRule
                    canvas.drawPath(path, paintOf(st, false))
                }
                "stroke" -> canvas.drawPath(path, paintOf(st, true))
                "clip" -> { path.fillType = st.fillRule; canvas.clipPath(path) }
                "fillRect" -> canvas.drawPath(rectPath(o, vars), paintOf(st, false))
                "strokeRect" -> canvas.drawPath(rectPath(o, vars), paintOf(st, true))
                "clearRect" -> {
                    val x = num(o, "x", vars); val y = num(o, "y", vars)
                    val p = Paint().apply { xfermode = android.graphics.PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
                    canvas.drawRect(x, y, x + num(o, "w", vars), y + num(o, "h", vars), p)
                }

                // ===== 文字 =====
                "fillText", "strokeText" -> {
                    // 【maxW = 截断加省略号】模板的 truncate(text,maxW) 就靠它：
                    // 「删到加省略号也不超宽」。插件量不到字宽，只能在宿主这头做。
                    var text = o.optString("text", "")
                    val p = paintOf(st, c == "strokeText")
                    if (o.has("maxW")) {
                        val lim = num(o, "maxW", vars, 1e6f)
                        if (p.measureText(text) > lim) {
                            var cut = text
                            while (cut.isNotEmpty() && p.measureText("$cut…") > lim) cut = cut.drop(1)
                            text = "$cut…"
                        }
                    }
                    val w = p.measureText(text)
                    // id 记的是**右边缘的绝对 x**（= 锚点 + 宽），不是宽度本身。
                    // 模板那句 `vx = tx + measureText(name).width + 21*u` 就是在算右边缘，
                    // 插件写成 "@uname+21" 才对得上；只存宽度的话会缺掉左边的 tx。
                    val id = o.optString("id", "")
                    if (id.isNotEmpty()) vars[id] = alignX(st, num(o, "x", vars), w) + w
                    if (text.isNotEmpty()) {
                        canvas.drawText(
                            text,
                            alignX(st, num(o, "x", vars), w),
                            baselineOf(st, num(o, "y", vars), p),
                            p,
                        )
                    }
                }
                // 【扩展，Canvas 没有】按插件已经折好的行数组逐行画。
                // 模板是「先 wrap() 得到行数 → 用行数算画布高 → 再逐行 fillText」。
                // 行数必须和画布高对得上，所以折行结果由插件交过来，宿主不再重算——
                // 重算就成了两套规则，差一行就露馅（画布高了一行或矮了一行）。
                "fillTextLines" -> {
                    val arr = o.optJSONArray("lines") ?: return
                    val p = paintOf(st, false)
                    val lh = num(o, "lineHeight", vars, 0f).let {
                        if (it > 0f) it else st.fontSize * 1.32f
                    }
                    val id = o.optString("id", "")
                    var widest = 0f
                    if (id.isNotEmpty()) {
                        for (k in 0 until arr.length()) {
                            widest = max(widest, p.measureText(arr.optString(k, "")))
                        }
                    }
                    val x0 = num(o, "x", vars)
                    var ty = baselineOf(st, num(o, "y", vars), p)
                    for (k in 0 until arr.length()) {
                        val line = arr.optString(k, "")
                        if (line.isNotEmpty()) {
                            canvas.drawText(line, alignX(st, x0, p.measureText(line)), ty, p)
                        }
                        ty += lh
                    }
                    if (id.isNotEmpty()) vars[id] = x0 + widest
                }
                // 【扩展，Canvas 没有】多行自动缩字号 + 折行 + 截断。
                // Canvas 自身没有排版能力，而这段逻辑要用字宽（插件量不到），只能放宿主。
                "fillTextWrap" -> {
                    val text = o.optString("text", "")
                    val maxW = num(o, "w", vars, 1e6f)
                    val maxH = num(o, "h", vars, 1e6f)
                    val size = num(o, "size", vars, st.fontSize)
                    val minSize = num(o, "minSize", vars, size)
                    val lineHeight = num(o, "lineHeight", vars, 1.42f)
                    val fit = fitText(text, maxW, maxH, size, minSize, lineHeight, st.bold)
                    val p = paintOf(st, false)
                    p.textSize = fit.size
                    val id = o.optString("id", "")
                    if (id.isNotEmpty()) vars[id] = fit.width
                    var ty = baselineOf(st, num(o, "y", vars), p)
                    val x = num(o, "x", vars)
                    for (line in fit.lines) {
                        if (line.isNotEmpty()) {
                            canvas.drawText(line, alignX(st, x, p.measureText(line)), ty, p)
                        }
                        ty += fit.lineHeight
                    }
                }

                // ===== 图片 =====
                "drawImage" -> drawImage(canvas, o, vars, images, st)
            }
        }

        for (i in 0 until cmds.length()) {
            val o = cmds.optJSONObject(i) ?: continue
            /* 【单条命令容错】以前一条命令抛异常，整个 draw() 直接炸出去，
             * 外层 runCatching 拿到 null → 整张图不显示（用户看到的就是
             * 「canvas 崩了，图没出来」，而且日志里什么都没有，无从查起）。
             * 现在逐条兜住并打日志：坏的那条跳过，其余照画，至少能出一张
             * 缺一块的图，同时 logcat 留下「第几条、哪个 c、什么异常」。 */
            try {
                exec(o)
            } catch (e: Throwable) {
                android.util.Log.w(
                    "PluginCanvasDrawer",
                    "cmd[$i] c=" + o.optString("c", "?") + " failed: " + e
                )
            }
        }
        while (stk.isNotEmpty()) { canvas.restore(); stk.removeAt(stk.size - 1) }
        return bmp
    }

    /** `fillRect`/`strokeRect` 的 Path（支持 `r` 圆角，Canvas 的 `roundRect` 语义）。 */
    private fun rectPath(o: JSONObject, vars: Map<String, Float>): Path {
        val p = Path()
        val x = num(o, "x", vars); val y = num(o, "y", vars)
        val w = num(o, "w", vars); val h = num(o, "h", vars)
        val r = num(o, "r", vars, 0f)
        if (r > 0f) {
            val rad = min(r, min(w / 2f, h / 2f))
            p.addRoundRect(RectF(x, y, x + w, y + h), rad, rad, Path.Direction.CW)
        } else p.addRect(x, y, x + w, y + h, Path.Direction.CW)
        return p
    }

    /**
     * `drawImage`：参数照 Canvas 的 5 参数版（`sx,sy,sw,sh` 可选），
     * 另加两条 Canvas 没有的扩展：`r`（圆角裁切）、`fit`（cover/contain）。
     *
     * 【为什么加 `fit`】Canvas 的 `drawImage` 是拉伸（会变形）。模板要的是
     * `sc = max(w/iw, h/ih)` 然后居中裁切 —— 在插件里写要读 `img.width/height`，
     * 而插件没有 Image 对象。所以把这段算数搬到宿主：`fit:"cover"` 就是模板那句话。
     */
    private fun drawImage(
        canvas: Canvas, o: JSONObject, vars: Map<String, Float>,
        images: Map<String, Bitmap>, st: St,
    ) {
        val url = o.optString("url", "")
        val img = images[url]
        val x = num(o, "x", vars); val y = num(o, "y", vars)
        val w = num(o, "w", vars); val h = num(o, "h", vars)
        if (w <= 0f || h <= 0f) return
        val r = num(o, "r", vars, 0f)
        val save = canvas.save()
        if (r > 0f) {
            val rad = min(r, min(w / 2f, h / 2f))
            canvas.clipPath(Path().apply {
                addRoundRect(RectF(x, y, x + w, y + h), rad, rad, Path.Direction.CW)
            })
        } else canvas.clipRect(x, y, x + w, y + h)
        if (img != null && img.width > 0 && img.height > 0) {
            // drawBitmap(Bitmap, Rect src, Rect dst, Paint) 的 src 必须是整数 Rect
            val src = if (o.has("sw") && o.has("sh")) {
                val sx = num(o, "sx", vars).toInt(); val sy = num(o, "sy", vars).toInt()
                android.graphics.Rect(sx, sy, sx + num(o, "sw", vars).toInt(), sy + num(o, "sh", vars).toInt())
            } else android.graphics.Rect(0, 0, img.width, img.height)
            val dw: Float; val dh: Float; val dx: Float; val dy: Float
            when (o.optString("fit", "")) {
                "cover" -> {
                    val sc = max(w / src.width(), h / src.height())
                    dw = src.width() * sc; dh = src.height() * sc
                    dx = x + (w - dw) / 2f; dy = y + (h - dh) / 2f
                }
                "contain" -> {
                    val sc = min(w / src.width(), h / src.height())
                    dw = src.width() * sc; dh = src.height() * sc
                    dx = x + (w - dw) / 2f; dy = y + (h - dh) / 2f
                }
                else -> { dx = x; dy = y; dw = w; dh = h }
            }
            val p = Paint(Paint.FILTER_BITMAP_FLAG)
            p.alpha = (st.alpha.coerceIn(0f, 1f) * 255f).toInt()
            canvas.drawBitmap(img, src, RectF(dx, dy, dx + dw, dy + dh), p)
        }
        canvas.restoreToCount(save)
    }
}