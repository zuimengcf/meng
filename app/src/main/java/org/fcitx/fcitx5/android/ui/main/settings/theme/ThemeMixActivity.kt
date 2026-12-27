/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.IconGradients
import org.fcitx.fcitx5.android.data.theme.KeycapImages
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeAdvanced
import org.fcitx.fcitx5.android.data.theme.ThemeDisplayNames
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemeMarket
import org.fcitx.fcitx5.android.data.theme.ThemeSeasonal
import org.fcitx.fcitx5.android.data.theme.ThemeVariant
import org.fcitx.fcitx5.android.data.theme.ThemeVariants
import org.fcitx.fcitx5.android.data.theme.advanced
import splitties.dimensions.dp

/**
 * 主题混搭器：把当前主题拆开逐项调——背景素材 / 键帽风格 / 图标样式 / 圆角间距 / 各种颜色。
 * 选项都用真实缩略图展示（不是文件名），顶部实时预览键盘效果。
 */
class ThemeMixActivity : AppCompatActivity() {

    private lateinit var theme: Theme.Custom
    private lateinit var rows: LinearLayout
    private lateinit var previewHolder: FrameLayout
    private var preview: KeyboardPreviewUi? = null

    /** 图标风格名（渲染端内置的三种图标画法，不是主题数据） */
    private val iconLabels = mapOf(
        "filled" to "描边", "bold" to "粗描边", "flame" to "火焰",
    )

    /** 主题包里的 keycap-<style>*.webp → style 名集合（动态，不内置） */
    private fun themeKeycapStyles(): List<String> =
        theme.keycaps.keys
            .filter { it.startsWith("keycap-") && it.endsWith(".webp") }
            .map { it.removePrefix("keycap-").removeSuffix(".webp") }
            .map { it.removeSuffix("-wide").removeSuffix("-accent").removeSuffix("-space") }
            .distinct()
            .filter { it.isNotEmpty() }
            .sorted()

    /** 把 #RRGGBB / #AARRGGBB 解成 ARGB；解析不了返回null。 */
    private fun parseHex(s: String?): Int? = runCatching {
        if (s.isNullOrBlank()) null
        else Color.parseColor(if (s.startsWith("#") && s.length == 7) s else s)
    }.getOrNull()

    /** 特效家族缩略图：取包里 palette.main / mid 的颜色画一块。 */
    private fun fxThumb(family: String): Bitmap? {
        val def = adv().effects[family] ?: return null
        val c = parseHex(def.palette["main"] ?: def.mid)
        val size = dp2(48)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.color = c ?: Color.parseColor("#888888")
        val r = size / 2f
        canvas.drawCircle(r, r, r * 0.8f, paint)
        paint.color = parseHex(def.palette["sub"] ?: def.stroke) ?: Color.WHITE
        canvas.drawCircle(r, r, r * 0.35f, paint)
        return bmp
    }

    /** 主题包里的特效家族名（advanced.effects 的 key），动态。 */
    private fun themeEffectFamilies(): List<String> =
        adv().effects.keys.sorted()

    /** 家族渐变图标缩略图（64dp 位图，给 imageStrip 用）。 */
    private fun iconGradientThumb(style: String): Bitmap? {
        val d = IconGradients.gradientDrawable(
            this, R.drawable.ic_baseline_backspace_24, style, dp2(48)
        ) ?: return null
        val bmp = Bitmap.createBitmap(dp2(48), dp2(48), Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        d.setBounds(0, 0, dp2(48), dp2(48))
        d.draw(c)
        return bmp
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra(EXTRA_THEME_NAME)
        val t = (name?.let { ThemeManager.getTheme(it) } ?: ThemeManager.activeTheme)
        if (t !is Theme.Custom) {
            Toast.makeText(this, "只有自定义主题支持混搭", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        theme = t
        setContentView(R.layout.activity_theme_mix)
        // targetSdk 35 起系统强制 edge-to-edge：给根布局补上状态栏/导航栏内边距，
        // 否则顶部标题和预览区会被系统状态栏压住。
        val root = findViewById<View>(R.id.theme_mix_root)
        val baseTop = root.paddingTop
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                v.paddingLeft,
                baseTop + bars.top,
                v.paddingRight,
                baseBottom + bars.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
        rows = findViewById(R.id.theme_mix_rows)
        previewHolder = findViewById(R.id.theme_mix_preview)
        findViewById<TextView>(R.id.theme_mix_title).text =
            "主题混搭 · ${ThemeDisplayNames.of(theme.name)}"
        findViewById<View>(R.id.theme_mix_save).setOnClickListener { save() }
        findViewById<View>(R.id.theme_mix_share).setOnClickListener {
            preview?.let { ThemePreviewShare.share(this, it, theme.name) }
        }

        preview = KeyboardPreviewUi(this, theme).also { ui ->
            previewHolder.addView(ui.root, FrameLayout.LayoutParams(0, 0))
            // 键盘自身尺寸算出来了（onAttachedToWindow 里 recalculateSize）再缩一次
            ui.onSizeMeasured = { _, _ -> previewHolder.post { scalePreview() } }
            previewHolder.post { scalePreview() }
        }
        // 第一次布局完成后 holder 才有真实宽度，再算一次
        previewHolder.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scalePreview() }
        buildRows()
    }

    /** 把预览缩到预览框宽度里（按比例缩放，保持完整可见，不被下面的按钮盖住）。 */
    private fun scalePreview() {
        val ui = preview ?: return
        val root = ui.root
        val holderW = previewHolder.width
        if (holderW <= 0) return
        // 用键盘自身的原始尺寸（intrinsic），不要用 root.width —— root 是 match_parent，
        // 宽度等于 holderW，算出来的 factor 永远是 1，键盘就被裁掉一截
        val srcW = if (ui.intrinsicWidth > 0) ui.intrinsicWidth else root.width
        val srcH = if (ui.intrinsicHeight > 0) ui.intrinsicHeight else root.height
        if (srcW <= 0 || srcH <= 0) return
        var factor = holderW.toFloat() / srcW
        // 预览最多占屏幕高度的一小半，长键盘也不会把「应用并保存」挤出屏幕
        val maxH = (resources.displayMetrics.heightPixels * 0.40f).toInt().coerceAtLeast(dp(120))
        if (srcH * factor > maxH) factor = maxH.toFloat() / srcH
        root.scaleX = factor
        root.scaleY = factor
        root.pivotX = 0f
        root.pivotY = 0f
        // 高度受限时 factor 会小于宽度因子，缩放后的键盘比 holder 窄：
        // 以前贴左对齐（pivot=0 + gravity START），右边就露一条白条。居中平移。
        root.translationX = ((holderW - srcW * factor) / 2f).coerceAtLeast(0f)
        // 给 root 原始尺寸的布局框（缩放前），让它按原始比例排版；缩放后正好填进 holder
        val lp = (root.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(srcW, srcH)
        if (lp.width != srcW || lp.height != srcH) {
            lp.width = srcW
            lp.height = srcH
            lp.gravity = Gravity.TOP or Gravity.START
            root.layoutParams = lp
        }
        // holder 高度 = 缩放后的实际高度（不再原地撑大，按钮不会被顶走/盖住）
        val newH = (srcH * factor).toInt().coerceAtLeast(dp(120))
        val hlp = previewHolder.layoutParams
        if (hlp.height != newH) {
            hlp.height = newH
            previewHolder.layoutParams = hlp
        }
    }

    private fun adv(): ThemeAdvanced = theme.advanced ?: ThemeAdvanced.EMPTY

    private fun updateTheme(block: (Theme.Custom, ThemeAdvanced) -> Theme.Custom) {
        theme = block(theme, adv())
        preview?.setTheme(theme)
        preview?.root?.post { scalePreview() }
    }

    private fun dp2(v: Int) = v * resources.displayMetrics.density.toInt()

    // ── 通用控件 ──────────────────────────────────────────────

    private fun sectionTitle(text: String) {
        rows.addView(TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.parseColor("#888888"))
            setPadding(dp2(16), dp2(18), dp2(16), dp2(4))
        })
    }

    private fun switchRow(label: String, pref: org.fcitx.fcitx5.android.data.prefs.ManagedPreference.PBool) {
        val sw = android.widget.Switch(this).apply {
            isChecked = pref.getValue()
            setOnCheckedChangeListener { _, checked ->
                pref.setValue(checked)
                // 层级开关改了，预览要重画（背景/键帽/特效现读开关）
                preview?.setTheme(theme)
                preview?.root?.post { scalePreview() }
            }
        }
        rows.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp2(16), dp2(10), dp2(16), dp2(10))
            addView(TextView(this@ThemeMixActivity).apply {
                text = label
                textSize = 15f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(sw, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        })
    }

    private fun valueRow(label: String, valueText: String, onClick: () -> Unit) {
        rows.addView(TextView(this).apply {
            text = "$label：$valueText"
            textSize = 15f
            setPadding(dp2(16), dp2(14), dp2(16), dp2(14))
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { onClick() }
        })
    }

    private fun addSeek(label: String, min: Int, max: Int, value: Int, onChange: (Int) -> Unit) {
        val tv = TextView(this).apply {
            text = "$label：$value"
            textSize = 15f
            setPadding(dp2(16), dp2(12), dp2(16), 0)
        }
        val sb = SeekBar(this).apply {
            this.max = max - min
            progress = (value - min).coerceIn(0, max - min)
        }
        rows.addView(tv)
        rows.addView(sb)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                val v = p + min
                tv.text = "$label：$v"
                if (fromUser) onChange(v)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    /** 缩略图横向选择条：每格一张真实图片 / 图标 + 文字。 */
    private fun imageStrip(
        items: List<Triple<String?, Bitmap?, String>>,
        current: String?,
        onPick: (String?) -> Unit
    ) {
        val cell = dp2(64)
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp2(12), dp2(8), dp2(12), dp2(8))
        }
        for ((id, bmp, label) in items) {
            val selected = id == current
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp2(4), dp2(4), dp2(4), dp2(4))
                setBackgroundResource(
                    if (selected) android.R.drawable.btn_default_small
                    else android.R.drawable.list_selector_background
                )
                setOnClickListener { onPick(id) }
            }
            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(cell, cell)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp2(4), dp2(4), dp2(4), dp2(4))
                if (bmp != null) setImageBitmap(bmp)
                else setBackgroundColor(Color.parseColor("#44888888"))
            }
            column.addView(iv)
            column.addView(TextView(this).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding(0, dp2(2), 0, 0)
            })
            strip.addView(column)
        }
        rows.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        })
    }

    // ── 颜色选择 ──────────────────────────────────────────────

    private fun pickColor(title: String, current: Int?, onPick: (Int?) -> Unit) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2(20), dp2(16), dp2(20), dp2(8))
        }
        val base = current ?: 0xFFFFFFFF.toInt()
        val sb = arrayOf(SeekBar(this), SeekBar(this), SeekBar(this))
        val colors = intArrayOf(Color.alpha(base), Color.red(base), Color.green(base), Color.blue(base))
        val preview = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp2(40)
            )
            setBackgroundColor(base)
        }
        layout.addView(preview)
        val names = arrayOf("R", "G", "B")
        for (i in 0..2) {
            val label = TextView(this).apply { text = "${names[i]}: ${colors[i + 1]}" }
            sb[i].max = 255
            sb[i].progress = colors[i + 1]
            layout.addView(label)
            layout.addView(sb[i])
            sb[i].setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    colors[i + 1] = progress
                    label.text = "${names[i]}: $progress"
                    preview.setBackgroundColor(
                        Color.argb(255, colors[1], colors[2], colors[3])
                    )
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(layout)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onPick(Color.argb(255, colors[1], colors[2], colors[3]))
            }
            .setNeutralButton("跟随主题") { _, _ -> onPick(null) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun colorText(c: Int?): String =
        if (c == null) "跟随主题" else String.format("#%08X", c)

    // ── 页面 ────────────────────────────────────────────────

    private fun buildRows() {
        rows.removeAllViews()
        val currentBg = adv().backgroundAsset

        // 层级开关：背景 / 键帽 / 特效 三层各自可单独关掉（全局设置，跟着主题走）
        sectionTitle("显示层级（可单独开关）")
        switchRow("背景层", ThemeManager.prefs.layerBackground)
        switchRow("键帽层", ThemeManager.prefs.layerKeycap)
        switchRow("特效层", ThemeManager.prefs.layerEffect)

        // 背景
        sectionTitle("背景")
        // 背景选项：主题包自带的背景图（首选）+ APK 内置素材库（文件名作标签，不内置中文名）
        val themeBgItems = theme.backgrounds.map { bg ->
            val bmp = runCatching { BitmapFactory.decodeFile(bg.croppedFilePath) }.getOrNull()
            Triple(bg.croppedFilePath, bmp, bg.label.ifEmpty { bg.croppedFilePath.substringAfterLast('/') })
        }
        val assetBgItems = KeycapImages.BACKGROUND_FILES.map { f ->
            Triple(f, KeycapImages.decodeBackgroundAsset(f), f.substringAfter("bg-").substringBeforeLast(".webp"))
        }
        val bgItems = listOf<Triple<String?, Bitmap?, String>>(
            Triple(null, null, "主题自带")
        ) + themeBgItems + assetBgItems
        // 当前选中：混搭素材优先；没选素材则是主题此刻生效的那张背景
        val currentBgPick = currentBg
            ?: ThemeSeasonal.userBackgroundName(theme.name)
            ?: ThemeSeasonal.pickBackground(theme)?.croppedFilePath
        imageStrip(bgItems, currentBgPick) { picked ->
            val isThemeBg = picked != null && theme.backgrounds.any { it.croppedFilePath == picked }
            if (isThemeBg) {
                // 选的是主题包自带背景：用 ThemeSeasonal 手动指定，清掉内置素材
                theme.backgrounds.firstOrNull { it.croppedFilePath == picked }?.let { bg ->
                    ThemeSeasonal.setUserBackground(theme.name, bg)
                }
                updateTheme { t, a ->
                    val resetAuto = a.copy(backgroundAsset = null)
                    t.copy(
                        advanced = resetAuto,
                        backgroundImage = ThemeSeasonal.pickBackground(t) ?: t.backgroundImage,
                    )
                }
            } else {
                updateTheme { t, a ->
                    // 换背景后「文字跟随背景」重新生效：清掉自动派的字色，让新背景重新决定
                    // （用户自己指定的 textColor 不动）
                    val resetAuto = a.copy(backgroundAsset = picked)
                    t.copy(advanced = resetAuto)
                }
            }
            buildRows()
        }
        // 多背景（主题自带的多张背景，如「星夜缪斯」主图 + 「圣诞限定」第二张）：
        // 用户可在此手动指定用哪一张，或回到「跟随节令自动」。
        if (theme.backgrounds.any { it.season.isNotEmpty() }) {
            sectionTitle("多背景（主题自带 ${theme.backgrounds.size} 张，可手动指定）")
            val currentUserBg = ThemeSeasonal.userBackgroundName(theme.name)
            val currentEffective = ThemeSeasonal.pickBackground(theme)?.croppedFilePath
            val bg2Items = listOf<Triple<String?, Bitmap?, String>>(
                Triple(null, null, "跟随节令自动")
            ) + theme.backgrounds.map { bg ->
                val bmp = runCatching {
                    BitmapFactory.decodeFile(bg.croppedFilePath)
                }.getOrNull()
                Triple(bg.croppedFilePath, bmp, bg.label.ifEmpty { bg.croppedFilePath.substringAfterLast('/') })
            }
            imageStrip(bg2Items, currentUserBg ?: currentEffective) { picked ->
                if (picked == null) {
                    ThemeSeasonal.clearUserBackground(theme.name)
                    Toast.makeText(this, "已切回跟随节令自动", Toast.LENGTH_SHORT).show()
                } else {
                    theme.backgrounds.firstOrNull { it.croppedFilePath == picked }?.let { bg ->
                        ThemeSeasonal.setUserBackground(theme.name, bg)
                        Toast.makeText(this, "已手动指定：${bg.label.ifEmpty { picked.substringAfterLast('/') }}", Toast.LENGTH_SHORT).show()
                    }
                }
                updateTheme { t, a -> t.copy(backgroundImage = ThemeSeasonal.pickBackground(t) ?: t.backgroundImage) }
                buildRows()
            }
        }
        addSeek("背景亮度", 20, 100, adv().backgroundBrightness ?: 70) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(backgroundBrightness = v)) }
        }

        // 键帽（动态：主题包自带的键帽家族 + APK 内置素材库）
        sectionTitle("键帽（可与背景任意混搭）")
        val keycapStyles = (themeKeycapStyles() + KeycapImages.STYLES).distinct()
        val keycapItems = (listOf("none") + keycapStyles).map { style ->
            val bmp = if (style == "none") null else {
                // 优先解包内键帽，包内没带再回退到 APK 内置素材
                KeycapImages.fileNameFor(style, "letter")
                    .let { theme.keycaps[it]?.let(KeycapImages::decode) }
                    ?: KeycapImages.decodeAsset(KeycapImages.fileNameFor(style, "letter"))
            }
            Triple(style, bmp, if (style == "none") "无键帽" else style)
        }
        imageStrip(keycapItems, adv().keycapImage) { picked ->
            updateTheme { t, a -> t.copy(advanced = a.copy(keycapImage = picked ?: "none")) }
            buildRows()
        }
        // 特效（动态：主题包 advanced.effects 里的家族名）
        sectionTitle("按键特效（主题包自带的 ${adv().effects.size} 个家族）")
        val fxFamilies = themeEffectFamilies()
        val fxItems = (listOf("none") + fxFamilies).map { fam ->
            Triple(fam, if (fam == "none") null else fxThumb(fam), if (fam == "none") "无特效" else fam)
        }
        // 只改按下特效；长按特效不跟着动（主题包自己定的长按家族保留）
        imageStrip(fxItems, adv().pressEffect) { picked ->
            val v = picked ?: "none"
            updateTheme { t, a -> t.copy(advanced = a.copy(pressEffect = v)) }
            buildRows()
        }
        // 多形态：一个家族可能带好几个按压形态（如 "flame ember"），只能选一套播
        val curFx = adv().effects[adv().pressEffect]
        val shapes = curFx?.pressShape
            ?.split(' ', ',', '	')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        if (shapes.size > 1) {
            sectionTitle("按压形态（这个家族带 ${shapes.size} 套，选一套播）")
            val shapeItems = shapes.map { sh ->
                Triple(sh, null as Bitmap?, if (sh == adv().pressShapePick) "● $sh" else sh)
            }
            imageStrip(shapeItems, adv().pressShapePick.ifEmpty { shapes.first() }) { picked ->
                updateTheme { t, a -> t.copy(advanced = a.copy(pressShapePick = picked ?: "")) }
                buildRows()
            }
        }
        addSeek("键帽不透明度", 30, 100, adv().keycapOpacity) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(keycapOpacity = v)) }
        }
        addSeek("按键圆角", 0, 32, adv().radius ?: 8) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(radius = v)) }
        }
        addSeek("键间距", 0, 16, adv().gap ?: 4) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(gap = v)) }
        }

        // 图标
        sectionTitle("图标")
        val iconItems = (listOf("filled", "bold", "flame") + IconGradients.FAMILIES)
            .filter { it != "flame" }
            .map { style ->
                val bmp = if (IconGradients.hasGradient(style)) {
                    iconGradientThumb(style)
                } else {
                    KeycapImages.decodeIconAsset("backspace", style)
                }
                Triple(style, bmp, iconLabels[style] ?: style)
            }
        imageStrip(iconItems, adv().iconStyle) { picked ->
            updateTheme { t, a -> t.copy(advanced = a.copy(iconStyle = picked ?: "filled")) }
            buildRows()
        }
        addSeek("图标大小", 14, 34, adv().iconSize) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(iconSize = v)) }
        }
        valueRow("图标颜色", colorText(adv().iconColor)) {
            pickColor("图标颜色", adv().iconColor) { c ->
                updateTheme { t, a ->
                    t.copy(advanced = a.copy(
                        iconColor = c,
                        iconColorMode = if (c == null) "follow" else "custom"
                    ))
                }
                buildRows()
            }
        }

        // 颜色
        sectionTitle("颜色")
        valueRow("键面底色", colorText(adv().faceColor)) {
            pickColor("键面底色", adv().faceColor) { c ->
                updateTheme { t, a -> t.copy(advanced = a.copy(faceColor = c)) }
                buildRows()
            }
        }
        valueRow("文字颜色", colorText(adv().textColor)) {
            pickColor("文字颜色", adv().textColor) { c ->
                updateTheme { t, a -> t.copy(advanced = a.copy(textColor = c)) }
                buildRows()
            }
        }
        valueRow("强调键底色", colorText(theme.accentKeyBackgroundColor)) {
            pickColor("强调键底色", theme.accentKeyBackgroundColor) { c ->
                updateTheme { t, _ -> t.copy(accentKeyBackgroundColor = c ?: 0xFFFFFFFF.toInt()) }
                buildRows()
            }
        }
        valueRow("强调键文字色", colorText(theme.accentKeyTextColor)) {
            pickColor("强调键文字色", theme.accentKeyTextColor) { c ->
                updateTheme { t, _ -> t.copy(accentKeyTextColor = c ?: 0xFFFFFFFF.toInt()) }
                buildRows()
            }
        }
        valueRow("候选文字色", colorText(theme.candidateTextColor)) {
            pickColor("候选文字色", theme.candidateTextColor) { c ->
                updateTheme { t, _ -> t.copy(candidateTextColor = c ?: 0xFF000000.toInt()) }
                buildRows()
            }
        }
        valueRow("键盘底色", colorText(theme.keyboardColor)) {
            pickColor("键盘底色", theme.keyboardColor) { c ->
                updateTheme { t, _ -> t.copy(keyboardColor = c ?: 0x00000000) }
                buildRows()
            }
        }

        // 多套搭配 + 自动切换
        sectionTitle("多套搭配（同一主题存多套键帽/背景/特效，可自动切换）")
        val switchLabels = mapOf(
            "off" to "手动", "dayNight" to "跟随系统日夜",
            "hour" to "按时段", "rotate" to "每30分钟轮换",
        )
        valueRow("自动切换", switchLabels[adv().autoSwitch] ?: adv().autoSwitch) {
            val keys = listOf("off", "dayNight", "hour", "rotate")
            AlertDialog.Builder(this)
                .setTitle("自动切换方式")
                .setItems(keys.map { switchLabels[it] }.toTypedArray()) { _, which ->
                    updateTheme { t, a -> t.copy(advanced = a.copy(autoSwitch = keys[which])) }
                    buildRows()
                }
                .show()
        }
        adv().variants.forEachIndexed { idx, v ->
            val label = "${v.name.ifEmpty { "第${idx + 1}套" }}（${triggerLabel(v.trigger)}）"
            valueRow(label, "点按处理") {
                AlertDialog.Builder(this)
                    .setTitle(label)
                    .setItems(arrayOf("应用这一套", "删除这一套")) { _, which ->
                        updateTheme { t, a ->
                            if (which == 0) {
                                // 把这一套的键帽/背景/特效/颜色写回主题本身
                                ThemeVariants.apply(t, v)
                            } else {
                                t.copy(advanced = a.copy(variants = a.variants.filterIndexed { i, _ -> i != idx }))
                            }
                        }
                        buildRows()
                    }
                    .show()
            }
        }
        valueRow("＋ 把当前设置存为一套", "点按命名") { addVariantDialog() }
    }

    private fun triggerLabel(trigger: String): String = when {
        trigger == "light" -> "亮色时"
        trigger == "dark" -> "暗色时"
        trigger.startsWith("hour:") -> "时段 ${trigger.removePrefix("hour:")} 点"
        else -> "随时"
    }

    private val variantTriggers =
        listOf("any", "light", "dark", "hour:6-12", "hour:12-18", "hour:18-22", "hour:22-6")
    private val variantTriggerNames =
        listOf("随时", "亮色时", "暗色时", "6-12点", "12-18点", "18-22点", "22-6点")

    private fun addVariantDialog() {
        val a = adv()
        val edit = android.widget.EditText(this).apply {
            hint = "这一套的名字（如 夜间星云）"
            setText("搭配 ${a.variants.size + 1}")
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2(20), dp2(12), dp2(20), dp2(4))
        }
        box.addView(edit)
        var picked = 0
        val triggerTv = TextView(this).apply {
            text = "启用条件：${variantTriggerNames[picked]}（点按切换）"
            textSize = 15f
            setPadding(0, dp2(12), 0, dp2(8))
            setOnClickListener {
                AlertDialog.Builder(this@ThemeMixActivity)
                    .setTitle("什么时候用这一套")
                    .setItems(variantTriggerNames.toTypedArray()) { _, which ->
                        picked = which
                        text = "启用条件：${variantTriggerNames[picked]}（点按切换）"
                    }.show()
            }
        }
        box.addView(triggerTv)
        AlertDialog.Builder(this)
            .setTitle("存为一套搭配")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val name = edit.text.toString().ifBlank { "搭配 ${a.variants.size + 1}" }
                val variant = ThemeVariant(
                    name = name,
                    trigger = variantTriggers[picked],
                    keycapImage = a.keycapImage,
                    keycapOpacity = a.keycapOpacity,
                    backgroundAsset = a.backgroundAsset ?: "",
                    backgroundBrightness = a.backgroundBrightness,
                    pressedGlow = a.pressedGlow,
                    glowColor = a.glowColor,
                    faceColor = a.faceColor,
                    textColor = a.textColor,
                    accentKeyBackgroundColor = theme.accentKeyBackgroundColor,
                )
                updateTheme { t, adv2 ->
                    t.copy(advanced = adv2.copy(variants = adv2.variants + variant))
                }
                buildRows()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun save() {
        ThemeManager.saveTheme(theme)
        // 用户手动改过：标记一下，APK 升级时不再用资产覆盖这套主题
        ThemeMarket.markUserModified(theme.name)
        ThemeMarket.applyTheme(theme)
        Toast.makeText(this, "已应用并保存", Toast.LENGTH_SHORT).show()
        finish()
    }

    companion object {
        const val EXTRA_THEME_NAME = "theme_name"
    }
}