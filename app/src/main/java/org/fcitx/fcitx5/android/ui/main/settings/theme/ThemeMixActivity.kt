/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.IconGradients
import org.fcitx.fcitx5.android.data.theme.KeycapImages
import org.fcitx.fcitx5.android.data.theme.MixCatalog
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeAdvanced
import org.fcitx.fcitx5.android.data.theme.ThemeDisplayNames
import org.fcitx.fcitx5.android.data.theme.ThemeFilesManager
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.ThemeMarket
import org.fcitx.fcitx5.android.data.theme.ThemeSeasonal
import org.fcitx.fcitx5.android.data.theme.ThemeVariant
import org.fcitx.fcitx5.android.data.theme.ThemeVariants
import org.fcitx.fcitx5.android.data.theme.advanced
import org.fcitx.fcitx5.android.ui.main.settings.theme.widget.ColorPickerDialog
import org.fcitx.fcitx5.android.ui.main.settings.theme.widget.MixStrip
import org.fcitx.fcitx5.android.ui.main.settings.theme.widget.SeekRow
import org.fcitx.fcitx5.android.ui.main.settings.theme.widget.SectionTitle
import org.fcitx.fcitx5.android.ui.main.settings.theme.widget.SwitchRow
import org.fcitx.fcitx5.android.ui.main.settings.theme.widget.ValueRow

/**
 * 主题混搭器：把当前主题拆开逐项调——背景素材 / 键帽风格 / 图标样式 / 圆角间距 / 各种颜色。
 * 选项都用真实缩略图展示（不是文件名），顶部实时预览键盘效果。
 *
 * 【重构】本类只做**编排**：数据组装 / 缩略图生成 / 归属判定全在 [MixCatalog]，
 * 可复用控件在 `widget/` 包。各分区统一 [buildSections]，记住/恢复滚动位置。
 */
class ThemeMixActivity : AppCompatActivity() {

    private lateinit var theme: Theme.Custom
    private lateinit var rows: LinearLayout
    private lateinit var previewHolder: FrameLayout
    private var preview: KeyboardPreviewUi? = null

    /** 有未保存改动：误退时提示。 */
    private var dirty = false

    /** 图标风格名（渲染端内置的三种图标画法，不是主题数据）。 */
    private val iconLabels = mapOf(
        "filled" to "描边", "bold" to "粗描边", "flame" to "火焰",
    )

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
            "主题混搭 · ${ThemeDisplayNames.of(theme)}"
        findViewById<View>(R.id.theme_mix_save).setOnClickListener { save() }
        findViewById<View>(R.id.theme_mix_share).setOnClickListener {
            preview?.let { ThemePreviewShare.share(this, it, theme.name) }
        }

        preview = KeyboardPreviewUi(this, theme, simulateEnhance = true).also { ui ->
            previewHolder.addView(ui.root, FrameLayout.LayoutParams(0, 0))
            ui.onSizeMeasured = { _, _ -> previewHolder.post { scalePreview() } }
            previewHolder.post { scalePreview() }
        }
        previewHolder.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scalePreview() }
        // 退出确认：有未保存改动时提示（工程惯例用 dispatcher，同 CustomThemeActivity）
        //
        // 【必须 isEnabled=false 再 onBackPressed】回调自己处理 onBackPressed 时若
        // 还处在启用状态，onBackPressedDispatcher.onBackPressed() 会**再次**分发到
        // 这个回调 → 无限递归 → StackOverflowError（实测崩溃）。
        // 所以先关掉自己（关掉后转发给下一个已注册的 handler，也就是 Fragment/AccessibleActivity
        // 的默认返回逻辑），再调 onBackPressed。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (dirty) {
                    AlertDialog.Builder(this@ThemeMixActivity)
                        .setTitle("未保存改动")
                        .setMessage("当前改动尚未「应用并保存」，退出将丢失。")
                        .setPositiveButton("退出") { _, _ ->
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                        .setNegativeButton("留下", null)
                        .setOnDismissListener {
                            // 关掉对话框（「留下」或点空白）→ 重新启用自己，下次返回还能再拦。
                            // 不退出的情况下 isActive 仍是 true，直接置回 true 即可；
                            // 若刚才是「退出」路径，Activity 正在 finish，置回也无害。
                            if (!isFinishing) isEnabled = true
                        }
                        .show()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        buildSections()
    }

    override fun onDestroy() {
        preview?.releaseEnhance()
        super.onDestroy()
    }

    /** 把预览缩到预览框宽度里（按比例缩放，保持完整可见，不被下面的按钮盖住）。 */
    private fun scalePreview() {
        val ui = preview ?: return
        val root = ui.root
        val holderW = previewHolder.width
        if (holderW <= 0) return
        val srcW = if (ui.intrinsicWidth > 0) ui.intrinsicWidth else root.width
        val srcH = if (ui.intrinsicHeight > 0) ui.intrinsicHeight else root.height
        if (srcW <= 0 || srcH <= 0) return
        var factor = holderW.toFloat() / srcW
        val maxH = (resources.displayMetrics.heightPixels * 0.40f).toInt().coerceAtLeast(dp(120))
        if (srcH * factor > maxH) factor = maxH.toFloat() / srcH
        root.scaleX = factor
        root.scaleY = factor
        root.pivotX = 0f
        root.pivotY = 0f
        root.translationX = ((holderW - srcW * factor) / 2f).coerceAtLeast(0f)
        val lp = (root.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(srcW, srcH)
        if (lp.width != srcW || lp.height != srcH) {
            lp.width = srcW
            lp.height = srcH
            lp.gravity = Gravity.TOP or Gravity.START
            root.layoutParams = lp
        }
        val newH = (srcH * factor).toInt().coerceAtLeast(dp(120))
        val hlp = previewHolder.layoutParams
        if (hlp.height != newH) {
            hlp.height = newH
            previewHolder.layoutParams = hlp
        }
    }

    private fun adv(): ThemeAdvanced = theme.advanced ?: ThemeAdvanced.EMPTY

    /** 统一改主题入口：更新内存 + 预览 + 缩放 + 标脏。 */
    private fun updateTheme(block: (Theme.Custom, ThemeAdvanced) -> Theme.Custom) {
        theme = block(theme, adv())
        dirty = true
        preview?.setTheme(theme)
        preview?.root?.post { scalePreview() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun colorText(c: Int?): String =
        if (c == null) "跟随主题" else String.format("#%08X", c)

    // ── 页面编排 ──────────────────────────────────────────────

    /** 只做编排：每个分区 = SectionTitle + 对应控件，不碰数据细节。 */
    private fun buildSections() {
        val scroller = rows.parent as? ScrollView
        val keepY = scroller?.scrollY ?: 0
        rows.removeAllViews()

        layerToggles()
        backgroundSection()
        keycapSection()
        effectSection()
        enhanceSection()
        iconSection()
        colorSection()
        variantSection()

        scroller?.post { scroller.scrollTo(0, keepY) }
    }

    /** 显示层级：背景 / 键帽 / 特效 三层各自可单独关掉（全局设置，跟着主题走）。 */
    private fun layerToggles() {
        rows.addView(SectionTitle(this, "显示层级（可单独开关）"))
        rows.addView(SwitchRow(this, "背景层", ThemeManager.prefs.layerBackground) {
            preview?.setTheme(theme); preview?.root?.post { scalePreview() }
        })
        rows.addView(SwitchRow(this, "键帽层", ThemeManager.prefs.layerKeycap) {
            preview?.setTheme(theme); preview?.root?.post { scalePreview() }
        })
        rows.addView(SwitchRow(this, "特效层", ThemeManager.prefs.layerEffect) {
            preview?.setTheme(theme); preview?.root?.post { scalePreview() }
        })
    }

    /** 背景：主题自带 / 全部已装主题 / 内置素材，加多背景与亮度。 */
    private fun backgroundSection() {
        rows.addView(SectionTitle(
            this,
            "背景（全部主题共 ${ThemeManager.mixBackgrounds.size} 张，可跨主题借）"
        ))
        val themeBgItems = ThemeManager.mixBackgrounds.map { e ->
            MixCatalog.Option(e.key, MixCatalog.backgroundThumb(e.key), e.label)
        }
        val assetBgItems = KeycapImages.BACKGROUND_FILES.map { f ->
            MixCatalog.Option(f, KeycapImages.decodeBackgroundAsset(f), f.removePrefix("bg-").removeSuffix(".webp"))
        }
        val ownBgPath = ThemeSeasonal.userBackgroundName(theme.name)
            ?: ThemeSeasonal.pickBackground(theme)?.croppedFilePath
            ?: theme.backgroundImage?.croppedFilePath
        val bgItems = listOf(
            MixCatalog.Option(null, MixCatalog.backgroundThumb(ownBgPath), "主题自带")
        ) + themeBgItems + assetBgItems
        val currentBgPick = adv().backgroundAsset
            ?: ThemeSeasonal.userBackgroundName(theme.name)
            ?: ThemeSeasonal.pickBackground(theme)?.croppedFilePath
        val strip = MixStrip(this, bgItems, currentBgPick) { picked ->
            val isThemeBg = picked != null && theme.backgrounds.any { it.croppedFilePath == picked }
            if (isThemeBg) {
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
                    t.copy(advanced = a.copy(backgroundAsset = picked))
                }
            }
        }
        rows.addView(strip)
        if (theme.backgrounds.any { it.season.isNotEmpty() }) {
            rows.addView(SectionTitle(
                this,
                "多背景（主题自带 ${theme.backgrounds.size} 张，可手动指定）"
            ))
            val currentUserBg = ThemeSeasonal.userBackgroundName(theme.name)
            val currentEffective = ThemeSeasonal.pickBackground(theme)?.croppedFilePath
            val bg2Items = listOf(
                MixCatalog.Option(null, null, "跟随节令自动")
            ) + theme.backgrounds.map { bg ->
                MixCatalog.Option(
                    bg.croppedFilePath,
                    MixCatalog.backgroundThumb(bg.croppedFilePath),
                    bg.label.ifEmpty { bg.croppedFilePath.substringAfterLast('/') }
                )
            }
            var strip2: MixStrip? = null
            strip2 = MixStrip(this, bg2Items, currentUserBg ?: currentEffective) { picked ->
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
                strip2?.setSelection(picked ?: ThemeSeasonal.pickBackground(theme)?.croppedFilePath)
            }
            rows.addView(strip2)
        }
        rows.addView(SeekRow(this, "背景亮度", 20, 100, adv().backgroundBrightness ?: 70) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(backgroundBrightness = v)) }
        })
    }

    /** 键帽：全部已装主题的键帽套，可跨主题借。 */
    private fun keycapSection() {
        rows.addView(SectionTitle(
            this,
            "键帽（全部主题共 ${ThemeManager.mixKeycaps.size} 套，可跨主题借）"
        ))
        val keycapItems = listOf(
            MixCatalog.Option("none", null, "无键帽")
        ) + ThemeManager.mixKeycaps.map { e ->
            MixCatalog.Option(e.key, MixCatalog.keycapThumb(theme, e.key), e.label)
        }
        rows.addView(MixStrip(this, keycapItems, adv().keycapImage) { picked ->
            updateTheme { t, a -> t.copy(advanced = a.copy(keycapImage = picked ?: "none")) }
        })
    }

    /** 按键特效：全部已装主题的特效家族，加按压形态。 */
    private fun effectSection() {
        rows.addView(SectionTitle(
            this,
            "按键特效（全部主题共 ${ThemeManager.mixEffects.size} 个，可跨主题借）"
        ))
        val fxItems = listOf(
            MixCatalog.Option("none", null, "无特效")
        ) + ThemeManager.mixEffects.map { e ->
            MixCatalog.Option(e.key, MixCatalog.effectThumb(e.key), e.label)
        }
        rows.addView(MixStrip(this, fxItems, adv().pressEffect) { picked ->
            val v = picked ?: "none"
            updateTheme { t, a -> t.copy(advanced = a.copy(pressEffect = v)) }
        })
        val curFx = adv().effects[adv().pressEffect]
        val shapes = curFx?.pressShape
            ?.split(' ', ',', '\t')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        if (shapes.size > 1) {
            rows.addView(SectionTitle(
                this,
                "按压形态（这个家族带 ${shapes.size} 套，选一套播）"
            ))
            val shapeItems = shapes.map { sh ->
                MixCatalog.Option(sh, null, if (sh == adv().pressShapePick) "● $sh" else sh)
            }
            val shapeStrip = MixStrip(this, shapeItems, adv().pressShapePick.ifEmpty { shapes.first() }) { picked ->
                updateTheme { t, a -> t.copy(advanced = a.copy(pressShapePick = picked ?: "")) }
                buildSections()
            }
            rows.addView(shapeStrip)
        }
        rows.addView(SeekRow(this, "键帽不透明度", 30, 100, adv().keycapOpacity) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(keycapOpacity = v)) }
        })
        rows.addView(SeekRow(this, "按键圆角", 0, 32, adv().radius ?: 8) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(radius = v)) }
        })
        rows.addView(SeekRow(this, "键间距", 0, 16, adv().gap ?: 4) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(gap = v)) }
        })
    }

    /** 增强模块三件：音效 / 动画 / 互动，可跨主题借。 */
    private fun enhanceSection() {
        enhancePart("音效", "sfx", ThemeManager.mixSfx, MixCatalog.enhCurrentSfx(theme))
        enhancePart("动画", "anim", ThemeManager.mixAnim, MixCatalog.enhCurrentAnim(theme))
        enhancePart("互动", "interact", ThemeManager.mixInteract, MixCatalog.enhCurrentInteract(theme))
    }

    /**
     * 一个增强模块的混搭分区：首项「无」，其余每项 = 一个提供该模块的已装主题。
     * 标签就是主题中文名（和特效/键帽一致）。选中即把整块 + 连带文件借过来。
     */
    private fun enhancePart(title: String, kind: String, entries: List<ThemeManager.MixEntry>, current: String?) {
        if (entries.isEmpty()) {
            rows.addView(SectionTitle(this, "$title（没有主题带这个模块）"))
            return
        }
        rows.addView(SectionTitle(
            this,
            "$title（全部主题共 ${entries.size} 套，可跨主题借）"
        ))
        val items = listOf(
            MixCatalog.Option(MixCatalog.noneKey(kind), null, "无$title")
        ) + entries.map { e ->
            MixCatalog.Option(
                e.key,
                if (kind == "interact") MixCatalog.interactThumb(e.key) else null,
                e.label
            )
        }
        rows.addView(MixStrip(this, items, current ?: MixCatalog.noneKey(kind)) { picked ->
            val newTheme = if (picked == null || picked == MixCatalog.noneKey(kind)) {
                ThemeFilesManager.clearEnhance(theme, kind)
            } else {
                ThemeFilesManager.borrowEnhance(theme, picked, kind) ?: theme
            }
            updateTheme { _, _ -> newTheme }
        })
    }

    /** 图标：风格画法 + 渐变家族 + 大小 + 颜色。 */
    private fun iconSection() {
        rows.addView(SectionTitle(this, "图标"))
        val iconItems = (listOf("filled", "bold", "flame") + IconGradients.FAMILIES)
            .filter { it != "flame" }
            .map { style ->
                MixCatalog.Option(style, MixCatalog.iconThumb(this, style), iconLabels[style] ?: style)
            }
        rows.addView(MixStrip(this, iconItems, adv().iconStyle) { picked ->
            updateTheme { t, a -> t.copy(advanced = a.copy(iconStyle = picked ?: "filled")) }
        })
        rows.addView(SeekRow(this, "图标大小", 14, 34, adv().iconSize) { v ->
            updateTheme { t, a -> t.copy(advanced = a.copy(iconSize = v)) }
        })
        rows.addView(ValueRow(this, "图标颜色", colorText(adv().iconColor)) {
            ColorPickerDialog.show(this, "图标颜色", adv().iconColor) { c ->
                updateTheme { t, a ->
                    t.copy(advanced = a.copy(
                        iconColor = c,
                        iconColorMode = if (c == null) "follow" else "custom"
                    ))
                }
                buildSections()
            }
        })
    }

    /** 颜色：键面 / 文字 / 强调键 / 候选 / 键盘底色。 */
    private fun colorSection() {
        rows.addView(SectionTitle(this, "颜色"))
        rows.addView(ValueRow(this, "键面底色", colorText(adv().faceColor)) {
            ColorPickerDialog.show(this, "键面底色", adv().faceColor) { c ->
                updateTheme { t, a -> t.copy(advanced = a.copy(faceColor = c)) }
                buildSections()
            }
        })
        rows.addView(ValueRow(this, "文字颜色", colorText(adv().textColor)) {
            ColorPickerDialog.show(this, "文字颜色", adv().textColor) { c ->
                updateTheme { t, a -> t.copy(advanced = a.copy(textColor = c)) }
                buildSections()
            }
        })
        rows.addView(ValueRow(this, "强调键底色", colorText(theme.accentKeyBackgroundColor)) {
            ColorPickerDialog.show(this, "强调键底色", theme.accentKeyBackgroundColor) { c ->
                updateTheme { t, _ -> t.copy(accentKeyBackgroundColor = c ?: 0xFFFFFFFF.toInt()) }
                buildSections()
            }
        })
        rows.addView(ValueRow(this, "强调键文字色", colorText(theme.accentKeyTextColor)) {
            ColorPickerDialog.show(this, "强调键文字色", theme.accentKeyTextColor) { c ->
                updateTheme { t, _ -> t.copy(accentKeyTextColor = c ?: 0xFFFFFFFF.toInt()) }
                buildSections()
            }
        })
        rows.addView(ValueRow(this, "候选文字色", colorText(theme.candidateTextColor)) {
            ColorPickerDialog.show(this, "候选文字色", theme.candidateTextColor) { c ->
                updateTheme { t, _ -> t.copy(candidateTextColor = c ?: 0xFF000000.toInt()) }
                buildSections()
            }
        })
        rows.addView(ValueRow(this, "键盘底色", colorText(theme.keyboardColor)) {
            ColorPickerDialog.show(this, "键盘底色", theme.keyboardColor) { c ->
                updateTheme { t, _ -> t.copy(keyboardColor = c ?: 0x00000000) }
                buildSections()
            }
        })
    }

    /** 多套搭配 + 自动切换。 */
    private fun variantSection() {
        rows.addView(SectionTitle(this, "多套搭配（同一主题存多套键帽/背景/特效，可自动切换）"))
        val switchLabels = mapOf(
            "off" to "手动", "dayNight" to "跟随系统日夜",
            "hour" to "按时段", "rotate" to "每30分钟轮换",
        )
        rows.addView(ValueRow(this, "自动切换", switchLabels[adv().autoSwitch] ?: adv().autoSwitch) {
            val keys = listOf("off", "dayNight", "hour", "rotate")
            AlertDialog.Builder(this)
                .setTitle("自动切换方式")
                .setItems(keys.map { switchLabels[it] }.toTypedArray()) { _, which ->
                    updateTheme { t, a -> t.copy(advanced = a.copy(autoSwitch = keys[which])) }
                    buildSections()
                }
                .show()
        })
        adv().variants.forEachIndexed { idx, v ->
            val label = "${v.name.ifEmpty { "第${idx + 1}套" }}（${triggerLabel(v.trigger)}）"
            rows.addView(ValueRow(this, label, "点按处理") {
                AlertDialog.Builder(this)
                    .setTitle(label)
                    .setItems(arrayOf("应用这一套", "删除这一套")) { _, which ->
                        updateTheme { t, a ->
                            if (which == 0) {
                                ThemeVariants.apply(t, v)
                            } else {
                                t.copy(advanced = a.copy(variants = a.variants.filterIndexed { i, _ -> i != idx }))
                            }
                        }
                        buildSections()
                    }
                    .show()
            })
        }
        rows.addView(ValueRow(this, "＋ 把当前设置存为一套", "点按命名") { addVariantDialog() })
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
        val edit = EditText(this).apply {
            hint = "这一套的名字（如 夜间星云）"
            setText("搭配 ${a.variants.size + 1}")
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        box.addView(edit)
        var picked = 0
        val triggerTv = TextView(this).apply {
            text = "启用条件：${variantTriggerNames[picked]}（点按切换）"
            textSize = 15f
            setPadding(0, dp(12), 0, dp(8))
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
                buildSections()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun save() {
        ThemeManager.saveTheme(theme)
        ThemeMarket.markUserModified(theme.name)
        ThemeMarket.applyTheme(theme)
        dirty = false
        Toast.makeText(this, "已应用并保存", Toast.LENGTH_SHORT).show()
        finish()
    }

    companion object {
        const val EXTRA_THEME_NAME = "theme_name"
    }
}