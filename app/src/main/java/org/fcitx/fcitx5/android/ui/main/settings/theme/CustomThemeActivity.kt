/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.theme

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeDisplayNames
import org.fcitx.fcitx5.android.data.theme.ThemeFilesManager
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.data.theme.KeycapImages
import org.fcitx.fcitx5.android.data.theme.ThemeAdvanced
import org.fcitx.fcitx5.android.data.theme.ThemeSeasonal
import org.fcitx.fcitx5.android.data.theme.advanced
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.fcitx.fcitx5.android.ui.common.withLoadingDialog
import org.fcitx.fcitx5.android.ui.main.CropImageActivity.CropContract
import org.fcitx.fcitx5.android.ui.main.CropImageActivity.CropOption
import org.fcitx.fcitx5.android.ui.main.CropImageActivity.CropResult
import org.fcitx.fcitx5.android.utils.DarkenColorFilter
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.parcelable
import splitties.dimensions.dp
import splitties.resources.color
import splitties.resources.styledColor
import splitties.views.backgroundColor
import splitties.views.topPadding
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.add
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import java.io.File

/**
 * 编辑主题页：背景（裁剪 / 亮度 / 亮暗按键模板）+ 全部 21 个颜色的可视化编辑。
 * 每个颜色点开 ARGB 滑杆对话框，改完预览区即时刷新，保存时整体落盘。
 */
class CustomThemeActivity : AppCompatActivity() {

    sealed interface BackgroundResult : Parcelable {
        @Parcelize
        data class Updated(val theme: Theme.Custom) : BackgroundResult

        @Parcelize
        data class Created(val theme: Theme.Custom) : BackgroundResult

        @Parcelize
        data class Deleted(val name: String) : BackgroundResult
    }

    class Contract : ActivityResultContract<Theme.Custom?, BackgroundResult?>() {
        override fun createIntent(context: Context, input: Theme.Custom?): Intent =
            Intent(context, CustomThemeActivity::class.java).apply {
                putExtra(ORIGIN_THEME, input)
            }

        override fun parseResult(resultCode: Int, intent: Intent?): BackgroundResult? =
            intent?.parcelable(RESULT)
    }

    private val toolbar by lazy {
        view(::Toolbar) {
            backgroundColor = styledColor(android.R.attr.colorPrimary)
            elevation = dp(4f)
        }
    }

    private lateinit var previewUi: KeyboardPreviewUi

    // ── 控件引用（无背景主题时按需隐藏）──────────────────────
    private lateinit var cropLabel: TextView
    private var variantSwitch: Switch? = null
    private var variantRow: View? = null
    private var brightnessRow: View? = null
    private var brightnessSeekBar: SeekBar? = null
    private var brightnessValue: TextView? = null

    /** 颜色行：字段 key → （色块, 十六进制值）刷新入口 */
    private val colorViews = mutableMapOf<String, Pair<View, TextView>>()

    private fun dp2(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ── 颜色字段清单（分组）──────────────────────────────────

    private class ColorField(val key: String, val label: String)

    private val colorSections = listOf(
        "面板" to listOf(
            ColorField("keyboardColor", "键盘底色"),
            ColorField("barColor", "顶栏底色"),
            ColorField("backgroundColor", "面板底色"),
        ),
        "按键" to listOf(
            ColorField("keyBackgroundColor", "键面底色"),
            ColorField("keyTextColor", "键文字色"),
            ColorField("altTextColor", "下标符号色"),
            ColorField("altKeyBackgroundColor", "功能键底色"),
            ColorField("altKeyTextColor", "功能键文字色"),
            ColorField("accentKeyBackgroundColor", "强调键底色"),
            ColorField("accentKeyTextColor", "强调键文字色"),
            ColorField("spaceBarColor", "空格键底色"),
        ),
        "候选栏" to listOf(
            ColorField("candidateTextColor", "候选文字色"),
            ColorField("candidateLabelColor", "候选标号色"),
            ColorField("candidateCommentColor", "候选注释色"),
        ),
        "弹窗" to listOf(
            ColorField("popupBackgroundColor", "弹窗底色"),
            ColorField("popupTextColor", "弹窗文字色"),
        ),
        "其他" to listOf(
            ColorField("keyPressHighlightColor", "按下高亮色"),
            ColorField("keyShadowColor", "键阴影色"),
            ColorField("dividerColor", "分隔线色"),
            ColorField("clipboardEntryColor", "剪贴板条目色"),
            ColorField("genericActiveBackgroundColor", "激活态底色"),
            ColorField("genericActiveForegroundColor", "激活态前景色"),
        ),
    )

    private fun colorOf(key: String): Int = with(theme) {
        when (key) {
            "keyboardColor" -> keyboardColor
            "barColor" -> barColor
            "backgroundColor" -> backgroundColor
            "keyBackgroundColor" -> keyBackgroundColor
            "keyTextColor" -> keyTextColor
            "altTextColor" -> altTextColor ?: keyTextColor
            "altKeyBackgroundColor" -> altKeyBackgroundColor
            "altKeyTextColor" -> altKeyTextColor
            "accentKeyBackgroundColor" -> accentKeyBackgroundColor
            "accentKeyTextColor" -> accentKeyTextColor
            "spaceBarColor" -> spaceBarColor
            "candidateTextColor" -> candidateTextColor
            "candidateLabelColor" -> candidateLabelColor
            "candidateCommentColor" -> candidateCommentColor
            "popupBackgroundColor" -> popupBackgroundColor
            "popupTextColor" -> popupTextColor
            "keyPressHighlightColor" -> keyPressHighlightColor
            "keyShadowColor" -> keyShadowColor
            "dividerColor" -> dividerColor
            "clipboardEntryColor" -> clipboardEntryColor
            "genericActiveBackgroundColor" -> genericActiveBackgroundColor
            "genericActiveForegroundColor" -> genericActiveForegroundColor
            else -> 0
        }
    }

    private fun withColor(key: String, c: Int): Theme.Custom = with(theme) {
        when (key) {
            "keyboardColor" -> copy(keyboardColor = c)
            "barColor" -> copy(barColor = c)
            "backgroundColor" -> copy(backgroundColor = c)
            "keyBackgroundColor" -> copy(keyBackgroundColor = c)
            "keyTextColor" -> copy(keyTextColor = c)
            "altTextColor" -> copy(altTextColor = c)
            "altKeyBackgroundColor" -> copy(altKeyBackgroundColor = c)
            "altKeyTextColor" -> copy(altKeyTextColor = c)
            "accentKeyBackgroundColor" -> copy(accentKeyBackgroundColor = c)
            "accentKeyTextColor" -> copy(accentKeyTextColor = c)
            "spaceBarColor" -> copy(spaceBarColor = c)
            "candidateTextColor" -> copy(candidateTextColor = c)
            "candidateLabelColor" -> copy(candidateLabelColor = c)
            "candidateCommentColor" -> copy(candidateCommentColor = c)
            "popupBackgroundColor" -> copy(popupBackgroundColor = c)
            "popupTextColor" -> copy(popupTextColor = c)
            "keyPressHighlightColor" -> copy(keyPressHighlightColor = c)
            "keyShadowColor" -> copy(keyShadowColor = c)
            "dividerColor" -> copy(dividerColor = c)
            "clipboardEntryColor" -> copy(clipboardEntryColor = c)
            "genericActiveBackgroundColor" -> copy(genericActiveBackgroundColor = c)
            "genericActiveForegroundColor" -> copy(genericActiveForegroundColor = c)
            else -> this
        }
    }

    // ── 页面结构 ─────────────────────────────────────────────

    /** 多套资源切换区的容器（主题包内容变了就重填）。 */
    private val choiceHost by lazy { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }

    /** 按当前主题包内容重建「第二背景 / 第二键帽 / 第二特效」三组选择条。 */
    private fun rebuildChoiceSections() {
        choiceHost.removeAllViews()
        val adv = theme.advanced
        // ① 第二背景：主题包带了多张背景才出现
        val bgs = theme.backgrounds
        if (bgs.size > 1) {
            choiceHost.addView(sectionTitle("背景（主题包带了 ${bgs.size} 张，点按切换）"))
            choiceHost.addView(choiceStrip(
                items = bgs.mapIndexed { i, bg ->
                    val bmp = runCatching { BitmapFactory.decodeFile(bg.croppedFilePath) }.getOrNull()
                    Triple(bg.croppedFilePath, bmp, bg.label.ifEmpty { "第${i + 1}张" })
                },
                current = theme.backgroundImage?.croppedFilePath,
            ) { picked ->
                bgs.firstOrNull { it.croppedFilePath == picked }?.let { bg ->
                    ThemeSeasonal.setUserBackground(theme.name, bg)
                    theme = theme.copy(backgroundImage = bg)
                    refreshPreview()
                    rebuildChoiceSections()
                }
            })
        }
        // ② 第二键帽：主题包里 keycap-<style>*.webp 的 style 家族
        val styles = theme.keycaps.keys
            .filter { it.startsWith("keycap-") && it.endsWith(".webp") }
            .map { it.removePrefix("keycap-").removeSuffix(".webp") }
            .map { it.removeSuffix("-wide").removeSuffix("-accent").removeSuffix("-space") }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
        if (styles.size > 1) {
            val cur = adv?.keycapImage ?: "none"
            choiceHost.addView(sectionTitle("键帽（主题包带了 ${styles.size} 套，点按切换）"))
            choiceHost.addView(choiceStrip(
                items = styles.map { st ->
                    val bmp = theme.keycaps[KeycapImages.fileNameFor(st, "letter")]
                        ?.let { KeycapImages.decode(it) }
                        ?: KeycapImages.decodeAsset(KeycapImages.fileNameFor(st, "letter"))
                    Triple(st, bmp, st)
                },
                current = cur,
            ) { picked ->
                val a = adv ?: ThemeAdvanced.EMPTY
                theme = theme.copy(advanced = a.copy(keycapImage = picked ?: "none"))
                refreshPreview()
                rebuildChoiceSections()
            })
        }
        // ③ 第二特效（形态）：当前特效家族 pressShape 带多套时可选
        val fxName = adv?.pressEffect ?: "none"
        val def = adv?.effects?.get(fxName)
        val shapes = def?.pressShape
            ?.split(' ', ',', '	')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        if (shapes.size > 1) {
            val curPick = adv?.pressShapePick?.ifEmpty { shapes.first() } ?: shapes.first()
            choiceHost.addView(sectionTitle("特效形态（这个家族带了 ${shapes.size} 套，选一套播）"))
            choiceHost.addView(choiceStrip(
                items = shapes.map { sh -> Triple(sh, null as Bitmap?, if (sh == curPick) "● $sh" else sh) },
                current = curPick,
            ) { picked ->
                val a = adv ?: ThemeAdvanced.EMPTY
                theme = theme.copy(advanced = a.copy(pressShapePick = picked ?: ""))
                refreshPreview()
                rebuildChoiceSections()
            })
        }
    }

    /** 缩略图横条：每格一张图 + 文字，点按选择；选中项加「●」并换底色。 */
    private fun choiceStrip(
        items: List<Triple<String?, Bitmap?, String>>,
        current: String?,
        onPick: (String?) -> Unit,
    ): View {
        val cell = dp2(64)
        val strip = LinearLayout(this@CustomThemeActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp2(12), dp2(8), dp2(12), dp2(8))
        }
        for ((id, bmp, label) in items) {
            val selected = id == current
            val col = LinearLayout(this@CustomThemeActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp2(4), dp2(4), dp2(4), dp2(4))
                setBackgroundResource(
                    if (selected) android.R.drawable.btn_default_small
                    else android.R.drawable.list_selector_background
                )
                setOnClickListener { onPick(id) }
            }
            col.addView(ImageView(this@CustomThemeActivity).apply {
                layoutParams = LinearLayout.LayoutParams(cell, cell)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp2(4), dp2(4), dp2(4), dp2(4))
                if (bmp != null) setImageBitmap(bmp)
                else setBackgroundColor(Color.parseColor("#44888888"))
            })
            col.addView(TextView(this@CustomThemeActivity).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding(0, dp2(2), 0, 0)
            })
            strip.addView(col)
        }
        return HorizontalScrollView(this@CustomThemeActivity).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        }
    }

    private val controls by lazy { buildControls() }

    private val scrollView by lazy {
        ScrollView(this).apply {
            isFillViewport = true
            addView(
                controls,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private val ui by lazy {
        constraintLayout {
            add(toolbar, lParams(matchParent, wrapContent) {
                topOfParent()
                centerHorizontally()
            })
            add(scrollView, lParams {
                below(toolbar)
                centerHorizontally()
                bottomOfParent()
            })
        }
    }

    /** 层级开关行（全局设置，改完即时刷新预览）。 */
    private fun layerRow(label: String, pref: org.fcitx.fcitx5.android.data.prefs.ManagedPreference.PBool): View {
        val sw = Switch(this@CustomThemeActivity).apply {
            isChecked = pref.getValue()
            setOnCheckedChangeListener { _, checked ->
                pref.setValue(checked)
                refreshPreview()
            }
        }
        return LinearLayout(this@CustomThemeActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp2(16), dp2(4), dp2(16), dp2(4))
            addView(TextView(this@CustomThemeActivity).apply {
                text = label
                textSize = 15f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(sw, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    /** 特效调节滑杆行：值写回 theme.advanced，即时刷新预览。 */
    private fun fxSliderRow(
        label: String,
        min: Int,
        max: Int,
        cur: Float,
        fmt: (Int) -> String,
        apply: (Float) -> Unit,
    ): View {
        val value = TextView(this@CustomThemeActivity).apply {
            text = fmt((cur * 100).toInt())
            textSize = 13f
        }
        val bar = SeekBar(this@CustomThemeActivity).apply {
            this.max = max - min
            progress = ((cur * 100).toInt() - min).coerceIn(0, max - min)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(b: SeekBar) {}
                override fun onStopTrackingTouch(b: SeekBar) {}
                override fun onProgressChanged(b: SeekBar, pg: Int, fromUser: Boolean) {
                    val v = (pg + min) / 100f
                    value.text = fmt(pg + min)
                    if (fromUser) {
                        apply(v)
                        refreshPreview()
                    }
                }
            })
        }
        return LinearLayout(this@CustomThemeActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2(16), dp2(4), dp2(16), dp2(4))
            addView(LinearLayout(this@CustomThemeActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@CustomThemeActivity).apply {
                    text = label
                    textSize = 15f
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(value)
            })
            addView(bar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.parseColor("#888888"))
        setPadding(dp2(16), dp2(18), dp2(16), dp2(4))
    }

    private fun buildControls(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp2(8), 0, dp2(24))

        // 预览
        addView(previewUi.root, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER_HORIZONTAL })

        // 重新裁剪
        cropLabel = TextView(this@CustomThemeActivity).apply {
            setText(R.string.recrop_image)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp2(16), dp2(14), dp2(16), dp2(14))
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener {
                backgroundStates.launchCrop(previewUi.intrinsicWidth, previewUi.intrinsicHeight)
            }
        }
        addView(cropLabel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // 暗色按键开关
        val vLabel = TextView(this@CustomThemeActivity).apply { setText(R.string.dark_keys) }
        val vSwitch = Switch(this@CustomThemeActivity)
        variantSwitch = vSwitch
        variantRow = LinearLayout(this@CustomThemeActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp2(16), dp2(8), dp2(16), dp2(8))
            addView(vLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(vSwitch, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            setOnClickListener { vSwitch.isChecked = !vSwitch.isChecked }
        }
        addView(variantRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // 亮度
        brightnessValue = TextView(this@CustomThemeActivity).apply { text = "70%" }
        brightnessSeekBar = SeekBar(this@CustomThemeActivity).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    brightnessValue?.text = "$progress%"
                    if (fromUser) backgroundStates.updateBrightness()
                }
            })
        }
        brightnessRow = LinearLayout(this@CustomThemeActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp2(16), dp2(8), dp2(16), 0)
            addView(TextView(this@CustomThemeActivity).apply {
                setText(R.string.brightness)
                textSize = 15f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(brightnessValue, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        addView(brightnessRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        addView(brightnessSeekBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(dp2(16), 0, dp2(16), 0) })

        // 层级开关：背景 / 键帽 / 特效 各自可单独关
        addView(sectionTitle("显示层级（可单独开关）"))
        addView(layerRow("背景层", ThemeManager.prefs.layerBackground))
        addView(layerRow("键帽层", ThemeManager.prefs.layerKeycap))
        addView(layerRow("特效层", ThemeManager.prefs.layerEffect))

        // 特效调节：尺寸 / 速度（写进主题 json，不再写死）
        val advCur = theme.advanced
        addView(sectionTitle("特效（缩放 / 速度，写进主题）"))
        addView(fxSliderRow(
            "按下特效缩放", 40, 160,
            advCur?.fxScale ?: ThemeAdvanced.DEFAULT_FX_SCALE,
            { "${it}%" },
        ) { v ->
            val a = theme.advanced ?: ThemeAdvanced.EMPTY
            theme = theme.copy(advanced = a.copy(fxScale = v))
        })
        addView(fxSliderRow(
            "长按特效缩放", 40, 160,
            advCur?.fxLongScale ?: ThemeAdvanced.DEFAULT_FX_LONG_SCALE,
            { "${it}%" },
        ) { v ->
            val a = theme.advanced ?: ThemeAdvanced.EMPTY
            theme = theme.copy(advanced = a.copy(fxLongScale = v))
        })
        addView(fxSliderRow(
            "特效速度", 50, 200,
            advCur?.fxSpeed ?: ThemeAdvanced.DEFAULT_FX_SPEED,
            { "${it}%" },
        ) { v ->
            val a = theme.advanced ?: ThemeAdvanced.EMPTY
            theme = theme.copy(advanced = a.copy(fxSpeed = v))
        })

        // 多套资源切换：第二背景 / 第二键帽 / 第二特效形态（随主题包动态）
        addView(choiceHost)

        // 颜色区
        addView(sectionTitle("颜色（点按修改，改完即时预览）"))
        for ((section, fields) in colorSections) {
            addView(sectionTitle("· $section"))
            for (f in fields) addColorRow(this, f)
        }
    }

    private fun addColorRow(container: LinearLayout, f: ColorField) {
        val chip = View(this)
        val label = TextView(this).apply {
            text = f.label
            textSize = 15f
        }
        val value = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#66888888"))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp2(16), dp2(10), dp2(16), dp2(10))
            setBackgroundResource(android.R.drawable.list_selector_background)
            addView(chip, LinearLayout.LayoutParams(dp2(28), dp2(28)))
            addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp2(12)
            })
            addView(value, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            setOnClickListener { showColorDialog(f) }
        }
        colorViews[f.key] = chip to value
        container.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    @SuppressLint("SetTextI18n")
    private fun refreshColorRow(key: String) {
        val (chip, value) = colorViews[key] ?: return
        val c = colorOf(key)
        chip.setBackgroundColor(c)
        value.text = String.format("#%08X", c)
    }

    private fun refreshAllColorRows() {
        for (k in colorViews.keys) refreshColorRow(k)
    }

    /** ARGB 滑杆取色对话框 */
    private fun showColorDialog(f: ColorField) {
        val base = colorOf(f.key)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2(20), dp2(16), dp2(20), dp2(8))
        }
        val preview = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp2(40)
            )
            setBackgroundColor(base)
        }
        layout.addView(preview)
        val names = arrayOf("A", "R", "G", "B")
        val vals = intArrayOf(Color.alpha(base), Color.red(base), Color.green(base), Color.blue(base))
        val labels = arrayOfNulls<TextView>(4)
        val bars = arrayOfNulls<SeekBar>(4)
        for (i in 0..3) {
            labels[i] = TextView(this).apply { text = "${names[i]}: ${vals[i]}" }
            bars[i] = SeekBar(this).apply {
                max = 255
                progress = vals[i]
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(bar: SeekBar) {}
                    override fun onStopTrackingTouch(bar: SeekBar) {}
                    override fun onProgressChanged(bar: SeekBar, p: Int, fromUser: Boolean) {
                        vals[i] = p
                        labels[i]?.text = "${names[i]}: $p"
                        preview.setBackgroundColor(Color.argb(vals[0], vals[1], vals[2], vals[3]))
                    }
                })
            }
            layout.addView(labels[i])
            layout.addView(bars[i])
        }
        AlertDialog.Builder(this)
            .setTitle(f.label)
            .setView(layout)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                theme = withColor(f.key, Color.argb(vals[0], vals[1], vals[2], vals[3]))
                refreshColorRow(f.key)
                refreshPreview()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ── 状态与保存 ───────────────────────────────────────────

    private var newCreated = true

    private lateinit var theme: Theme.Custom

    private class BackgroundStates {
        lateinit var launcher: ActivityResultLauncher<CropOption>
        var srcImageExtension: String? = null
        var srcImageBuffer: ByteArray? = null
        var cropRect: Rect? = null
        var cropRotation: Int = 0
        var croppedBitmap: Bitmap? = null
        var filteredDrawable: BitmapDrawable? = null
        lateinit var srcImageFile: File
        lateinit var croppedImageFile: File
    }

    private val backgroundStates by lazy { BackgroundStates() }

    private inline fun whenHasBackground(
        block: BackgroundStates.(Theme.Custom.CustomBackground) -> Unit,
    ) {
        if (theme.backgroundImage != null)
            block(backgroundStates, theme.backgroundImage!!)
    }

    /** 改颜色后刷新预览（有背景图且非素材混搭时，走裁剪图 + 亮度滤镜）。
     *
     * 【切背景不更新预览的真因】filteredDrawable 缓存的是进入页面时那张图；
     * 在「第二背景」切换条换了 theme.backgroundImage 后，这里仍把旧缓存
     * 塞给 previewUi，预览自然一动不动。改法：预览前先把当前生效那张重新
     * 解码进 BackgroundStates（带亮度滤镜），切换路径与裁剪路径同一口径。 */
    private fun refreshPreview() {
        theme.backgroundImage?.let { current ->
            if (backgroundStates.croppedImageFile.path != current.croppedFilePath ||
                backgroundStates.filteredDrawable == null
            ) {
                backgroundStates.croppedImageFile = File(current.croppedFilePath)
                backgroundStates.srcImageFile = File(current.srcFilePath)
                backgroundStates.cropRect = current.cropRect
                backgroundStates.cropRotation = current.cropRotation
                backgroundStates.croppedBitmap = runCatching {
                    BitmapFactory.decodeFile(current.croppedFilePath)
                }.getOrNull()
                backgroundStates.filteredDrawable = backgroundStates.croppedBitmap
                    ?.let { BitmapDrawable(resources, it) }?.apply {
                        colorFilter = DarkenColorFilter(100 - current.brightness)
                    }
            }
        }
        val bg = backgroundStates.filteredDrawable
        if (theme.backgroundImage != null && bg != null && theme.advanced?.backgroundAsset == null) {
            previewUi.setTheme(theme, bg)
        } else {
            previewUi.setTheme(theme)
        }
    }

    private fun BackgroundStates.setKeyVariant(
        background: Theme.Custom.CustomBackground,
        darkKeys: Boolean
    ) {
        val template = if (darkKeys) ThemePreset.TransparentLight else ThemePreset.TransparentDark
        // 保留用户已改过的颜色：变体模板只改「有背景时模板管的颜色」，
        // 但旧版是整套替换——保持行为一致但把 advanced/keycaps 带回去
        theme = template.deriveCustomBackground(
            theme.name,
            background.croppedFilePath,
            background.srcFilePath,
            brightnessSeekBar?.progress ?: 70,
            background.cropRect,
            background.cropRotation
        ).let { t -> t.copy(advanced = theme.advanced, keycaps = theme.keycaps) }
        refreshPreview()
        refreshAllColorRows()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // recover from bundle
        val originTheme = intent?.parcelable<Theme.Custom>(ORIGIN_THEME)?.also { t ->
            theme = t
            whenHasBackground {
                croppedImageFile = File(it.croppedFilePath)
                srcImageFile = File(it.srcFilePath)
                cropRect = it.cropRect
                cropRotation = it.cropRotation
                croppedBitmap = BitmapFactory.decodeFile(it.croppedFilePath)
                filteredDrawable = croppedBitmap?.let { bmp -> BitmapDrawable(resources, bmp) }
            }
            newCreated = false
        }
        // create new
        if (originTheme == null) {
            val (n, c, s) = ThemeFilesManager.newCustomBackgroundImages()
            backgroundStates.apply {
                croppedImageFile = c
                srcImageFile = s
            }
            // Use dark keys by default
            theme = ThemePreset.TransparentDark.deriveCustomBackground(n, c.path, s.path)
        }
        previewUi = KeyboardPreviewUi(this, theme)
        if (theme.backgroundImage == null) {
            // 纯色 / 高级主题：隐藏背景相关控件，只留预览 + 颜色编辑
            cropLabelVisibility(false)
        }
        enableEdgeToEdge()
        ViewCompat.setOnApplyWindowInsetsListener(ui) { _, windowInsets ->
            val statusBars = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            ui.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = navBars.left
                rightMargin = navBars.right
            }
            toolbar.topPadding = statusBars.top
            scrollView.setPadding(0, 0, 0, navBars.bottom)
            windowInsets
        }
        // show Activity label on toolbar
        setSupportActionBar(toolbar)
        // show back button
        supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        setContentView(ui)
        rebuildChoiceSections()
        whenHasBackground { background ->
            brightnessSeekBar?.progress = background.brightness
            brightnessValue?.text = "${background.brightness}%"
            variantSwitch?.isChecked = !theme.isDark
            backgroundStates.launcher = registerForActivityResult(CropContract()) {
                when (it) {
                    CropResult.Fail -> {
                        if (newCreated) {
                            cancel()
                        }
                    }
                    is CropResult.Success -> {
                        with(backgroundStates) {
                            if (newCreated) {
                                srcImageExtension = MimeTypeMap.getSingleton()
                                    .getExtensionFromMimeType(contentResolver.getType(it.srcUri))
                                srcImageBuffer =
                                    contentResolver.openInputStream(it.srcUri)!!
                                        .use { x -> x.readBytes() }
                            }
                            cropRect = it.rect
                            cropRotation = it.rotation
                            croppedBitmap = it.bitmap
                            filteredDrawable = BitmapDrawable(resources, it.bitmap)
                            updateBrightness()
                        }
                    }
                }
            }
            variantSwitch?.setOnCheckedChangeListener { _, isChecked ->
                backgroundStates.setKeyVariant(background, darkKeys = isChecked)
            }
        }

        if (newCreated) {
            cropLabelVisibility(false)
            whenHasBackground {
                previewUi.onSizeMeasured = { w, h ->
                    backgroundStates.launchCrop(w, h)
                }
            }
        } else {
            whenHasBackground {
                backgroundStates.updateBrightness()
            }
        }

        onBackPressedDispatcher.addCallback {
            cancel()
        }
    }

    private fun cropLabelVisibility(show: Boolean) {
        val v = if (show) View.VISIBLE else View.GONE
        cropLabel.visibility = v
        variantRow?.visibility = v
        brightnessRow?.visibility = v
        brightnessSeekBar?.visibility = v
    }

    private fun BackgroundStates.launchCrop(w: Int, h: Int) {
        if (newCreated) {
            launcher.launch(CropOption.New(w, h))
        } else {
            launcher.launch(
                CropOption.Edit(
                    width = w,
                    height = h,
                    Uri.fromFile(srcImageFile),
                    initialRect = cropRect,
                    initialRotation = cropRotation
                )
            )
        }
    }

    @SuppressLint("SetTextI18n")
    private fun BackgroundStates.updateBrightness() {
        val progress = brightnessSeekBar?.progress ?: 70
        brightnessValue?.text = "$progress%"
        filteredDrawable?.colorFilter = DarkenColorFilter(100 - progress)
        filteredDrawable?.let { previewUi.setBackground(it) }
    }

    private fun cancel() {
        setResult(
            RESULT_CANCELED,
            Intent().apply { putExtra(RESULT, null as BackgroundResult?) }
        )
        finish()
    }

    private fun done() {
        lifecycleScope.withLoadingDialog(this) {
            whenHasBackground {
                withContext(Dispatchers.IO) {
                    croppedImageFile.delete()
                    croppedImageFile.outputStream().use {
                        // minSdk=24：WEBP_LOSSY 要 API 30，统一用 WEBP（有损）
                        @Suppress("DEPRECATION")
                        croppedBitmap?.compress(Bitmap.CompressFormat.WEBP, 92, it)
                    }
                    if (newCreated) {
                        if (srcImageExtension != null) {
                            srcImageFile = File("${srcImageFile.absolutePath}.$srcImageExtension")
                            theme = theme.copy(
                                backgroundImage = it.copy(
                                    srcFilePath = srcImageFile.absolutePath
                                )
                            )
                        }
                        srcImageBuffer?.let { buf -> srcImageFile.writeBytes(buf) }
                    }
                }
            }
            setResult(
                RESULT_OK,
                Intent().apply {
                    var newTheme = theme
                    whenHasBackground {
                        newTheme = theme.copy(
                            backgroundImage = it.copy(
                                brightness = brightnessSeekBar?.progress ?: 70,
                                cropRect = cropRect,
                                cropRotation = cropRotation
                            )
                        )
                    }
                    putExtra(
                        RESULT,
                        if (newCreated)
                            BackgroundResult.Created(newTheme)
                        else
                            BackgroundResult.Updated(newTheme)
                    )
                })
            finish()
        }
    }

    private fun delete() {
        setResult(
            RESULT_OK,
            Intent().apply { putExtra(RESULT, BackgroundResult.Deleted(theme.name)) }
        )
        finish()
    }

    private fun promptDelete() {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_theme)
            .setMessage(getString(R.string.delete_theme_msg, ThemeDisplayNames.of(theme.name)))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                delete()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (!newCreated) {
            val iconTint = color(R.color.red_400)
            menu.item(R.string.save, R.drawable.ic_baseline_delete_24, iconTint, true) {
                promptDelete()
            }
        }
        val iconTint = styledColor(android.R.attr.colorControlNormal)
        menu.item("分享预览图", R.drawable.ic_baseline_share_24, iconTint, true) {
            ThemePreviewShare.share(this, previewUi, theme.name)
        }
        menu.item(R.string.save, R.drawable.ic_baseline_check_24, iconTint, true) {
            done()
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
        android.R.id.home -> {
            cancel()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    companion object {
        const val RESULT = "result"
        const val ORIGIN_THEME = "origin_theme"
    }
}