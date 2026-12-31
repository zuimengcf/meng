/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keyboard.config

import android.util.AtomicFile
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.FcitxKeyMapping
import org.fcitx.fcitx5.android.input.keyboard.AlphabetKey
import org.fcitx.fcitx5.android.input.keyboard.KeyAction
import org.fcitx.fcitx5.android.input.keyboard.BackspaceKey
import org.fcitx.fcitx5.android.input.keyboard.CapsKey
import org.fcitx.fcitx5.android.input.keyboard.CommaKey
import org.fcitx.fcitx5.android.input.keyboard.KeyDef
import org.fcitx.fcitx5.android.input.keyboard.LanguageKey
import org.fcitx.fcitx5.android.input.keyboard.LayoutSwitchKey
import org.fcitx.fcitx5.android.input.keyboard.MiniSpaceKey
import org.fcitx.fcitx5.android.input.keyboard.NumPadKey
import org.fcitx.fcitx5.android.input.keyboard.ReturnKey
import org.fcitx.fcitx5.android.input.keyboard.SeparatorKey
import org.fcitx.fcitx5.android.input.keyboard.SpaceKey
import org.fcitx.fcitx5.android.input.keyboard.SymbolKey
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File


/** 当前用户JSON优先；无效文件只回退、不覆写。保存以AtomicFile避免半写入。 */
object KeyboardLayoutLoader {
    private const val CONFIG_SUBDIR = "usr/share/fcitx5/keyboard"
    @Volatile var revision: Long = 0L
        private set

    /** 主题切换可能换了键盘布局来源，让 KeyboardWindow 重建一次键盘。 */
    fun invalidate() {
        revision++
    }

    fun decodeConfig(text: String): KeyboardLayoutConfig = KeyboardLayoutCodec.decode(text)
    fun encodeConfig(config: KeyboardLayoutConfig): String = KeyboardLayoutCodec.encode(config)

    /**
     * 主题包里的布局条目名（`Text-layout.json` / `English-layout.json` / `Number-layout.json`）
     * → 布局名；不是布局条目返回 null。
     *
     * 为什么用文件名而不是 pack.json 里的字段声明目标布局：
     * ① 名字与 `configFile()` 落盘文件名、键盘布局编辑器导出名完全一致，
     *    作者从编辑器导出的文件可以直接丢进 zip，不用改名、不用另写字段；
     * ② 主题包 zip 里「恰好一个主题 json」的判据（`importTheme` 找第一个 .json）
     *    会被这种额外 .json 抢走，靠这个名字把它们排除掉。
     */
    fun layoutNameOfEntry(entryName: String): String? {
        val m = LAYOUT_ENTRY_PATTERN.matchEntire(entryName) ?: return null
        return m.groupValues[1].takeIf { it == "Text" || it == "English" || it == "Number" }
    }

    private val LAYOUT_ENTRY_PATTERN = Regex("^([A-Za-z]+)-layout\\.json$")

    fun defaultConfig(layoutName: String): KeyboardLayoutConfig? = runCatching {
        requireLayoutName(layoutName)
        appContext.assets.open("$CONFIG_SUBDIR/$layoutName-layout.json")
            .bufferedReader().use { decodeConfig(it.readText()) }
    }.onFailure { Timber.w(it, "Cannot load default keyboard layout: $layoutName") }.getOrNull()

    fun configFile(layoutName: String): File? {
        requireLayoutName(layoutName)
        val base = appContext.getExternalFilesDir(null) ?: return null
        return File(base, "$CONFIG_SUBDIR/$layoutName-layout.json")
    }

    fun configFilePath(layoutName: String): String? = configFile(layoutName)?.absolutePath

    fun loadOrNull(layoutName: String): List<List<KeyDef>>? = loadConfig(layoutName)?.let(::toKeyDefs)

    /**
     * 内存缓存：键是布局名，值是「来源签名 + 结果」。
     *
     * 重建键盘（换输入法、换主题、旋转屏幕）会反复走 loadConfig，
     * 每次都 open/read/decode 磁盘文件。签名由来源路径、文件 mtime/长度、
     * [revision] 组成，任何一方变了就失效重读 —— 缓存不需要显式清理。
     */
    private data class Cached(val signature: String, val config: KeyboardLayoutConfig?)
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Cached>()

    /** 主题自带布局的路径（没有则 null），供签名用。 */
    private fun themeLayoutPath(layoutName: String): String? {
        val theme = ThemeManager.activeTheme
        if (theme !is Theme.Custom) return null
        val path = theme.keyboardLayouts[layoutName] ?: return null
        return if (File(path).isFile) path else null
    }

    fun loadConfig(layoutName: String): KeyboardLayoutConfig? {
        val themePath = themeLayoutPath(layoutName)
        val file = configFile(layoutName)
        val signature = buildString {
            append(revision).append('|')
            append(themePath ?: "-").append('|')
            if (themePath == null && file != null) {
                append(file.path).append(':').append(file.length()).append(':').append(file.lastModified())
            }
        }
        cache[layoutName]?.let { if (it.signature == signature) return it.config }
        val loaded = loadConfigUncached(layoutName)
        cache[layoutName] = Cached(signature, loaded)
        return loaded
    }

    private fun loadConfigUncached(layoutName: String): KeyboardLayoutConfig? {
        // 主题自带布局优先：主题 json 里登记了该布局就用它，用户副本让位。
        // 主题被换掉/卸载后这条自然失效，落回用户副本或内置模板。
        ThemeManager.activeTheme.let {
            if (it is Theme.Custom) {
                it.keyboardLayouts[layoutName]?.let { path ->
                    val file = File(path)
                    if (file.isFile) {
                        runCatching { decodeConfig(file.readText()) }
                            .onSuccess { return it }
                            .onFailure { Timber.w(it, "Invalid theme keyboard layout: $path") }
                    }
                }
            }
        }
        val file = configFile(layoutName)
        if (file != null && (file.exists() || File(file.path + ".bak").exists())) {
            val custom = runCatching {
                AtomicFile(file).openRead().use { input ->
                    val buffer = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    while (buffer.size() <= KeyboardLayoutCodec.MAX_BYTES) {
                        val count = input.read(chunk, 0, minOf(chunk.size, KeyboardLayoutCodec.MAX_BYTES + 1 - buffer.size()))
                        if (count < 0) break
                        buffer.write(chunk, 0, count)
                    }
                    val bytes = buffer.toByteArray()
                    require(bytes.size <= KeyboardLayoutCodec.MAX_BYTES) { "布局文件过大" }
                    decodeConfig(bytes.toString(Charsets.UTF_8))
                }
            }.onFailure { Timber.w(it, "Invalid keyboard layout; keeping file untouched") }.getOrNull()
            if (custom != null) {
                // 只升级与旧出厂模板完全一致的副本，真正自定义的布局不改动。
                val defaults = defaultConfig(layoutName)
                val legacy = if (layoutName == "Text" && defaults != null)
                    ChineseKeyboardSymbols.legacyTextTemplate(defaults) else null
                return when {
                    custom == legacy -> defaults ?: custom
                    (layoutName == "Text" || layoutName == "English") && defaults != null -> ChineseKeyboardSymbols.upgradeTextTemplate(custom, defaults)
                    else -> custom
                }
            }
        }
        val builtin = defaultConfig(layoutName) ?: return null
        if (file != null && !file.exists()) saveConfig(layoutName, builtin)
        return builtin
    }

    fun saveConfig(layoutName: String, config: KeyboardLayoutConfig): Boolean {
        val file = configFile(layoutName) ?: return false
        return runCatching {
            val bytes = encodeConfig(config).toByteArray(Charsets.UTF_8)
            file.parentFile?.mkdirs()
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(bytes)
                atomic.finishWrite(output)
            } catch (error: Throwable) {
                atomic.failWrite(output)
                throw error
            }
            revision++
            true
        }.onFailure { Timber.w(it, "Cannot save keyboard layout: $layoutName") }.getOrDefault(false)
    }

    private fun requireLayoutName(name: String) {
        require(name == "Text" || name == "English" || name == "Number") { "未知布局名称" }
    }

    /** 把配置结构转换成 KeyDef 布局。 */
    fun toKeyDefs(config: KeyboardLayoutConfig): List<List<KeyDef>> {
        val defs = HashMap<String, KeyDef?>()
        config.keys.forEach { (id, spec) ->
            defs[id] = spec.toKeyDef()
        }
        return config.rows.map { row -> row.mapNotNull { defs[it] } }
    }

    private fun KeySpec.toKeyDef(): KeyDef? {
        return when (this) {
            is KeySpec.Letter -> {
                val items = ChineseKeyboardSymbols.resolve(char, alt, popup)
                AlphabetKey(
                    char, items.firstOrNull().orEmpty(), variant.variant(),
                    popup = buildList<KeyDef.Popup> {
                        add(KeyDef.Popup.AltPreview(char, items.firstOrNull().orEmpty(), rawAlternative = true))
                        add(
                            KeyDef.Popup.Keyboard.Explicit(
                                items.toTypedArray(),
                                letterOffset = popupLetterOffset,
                                shiftX = popupShiftX,
                            )
                        )
                    }.toTypedArray(),
                    literalSymbols = true
                )
            }
            is KeySpec.Symbol -> SymbolKey(char, width, variant.variant())
            is KeySpec.Comma -> CommaKey(width, variant.variant(), char)
            is KeySpec.NumPad -> NumPadKey(
                label,
                code.padSym(),
                textSize,
                width,
                variant.variant()
            )
            is KeySpec.Caps -> CapsKey()
            is KeySpec.Separator -> SeparatorKey(0.1f, KeyDef.Appearance.Variant.Alternative)
            is KeySpec.Backspace -> BackspaceKey(width, variant.variant())
            is KeySpec.Lang -> LanguageKey()
            is KeySpec.Space -> SpaceKey()
            is KeySpec.MiniSpace -> MiniSpaceKey()
            is KeySpec.Return -> ReturnKey(width)
            is KeySpec.LayoutSwitch -> LayoutSwitchKey(
                label, to, width, variant.variant(),
                // ?123 键（to 为空 = 符号/数字页）长按可切到原生笔画 / 九键键盘
                popup = if (to.isEmpty()) nativeAuxMenu() else null
            )
        }
    }

    /**
     * `?123` 键长按菜单：原生笔画键盘 / 九键拼音键盘入口。
     *
     * 这两个键盘是纯 Kotlin 引擎（不依赖 fcitx addon），放进菜单避免占用主键位。
     */
    private fun nativeAuxMenu(): Array<KeyDef.Popup> = arrayOf(
        KeyDef.Popup.Menu(
            arrayOf(
                KeyDef.Popup.Menu.Item(
                    "笔画", R.drawable.ic_meng_stroke_24,
                    KeyAction.LayoutSwitchAction(org.fcitx.fcitx5.android.input.nativeime.NativeImeKeyboards.STROKE)
                ),
                KeyDef.Popup.Menu.Item(
                    "九键", R.drawable.ic_meng_ninekey_24,
                    KeyAction.LayoutSwitchAction(org.fcitx.fcitx5.android.input.nativeime.NativeImeKeyboards.T9)
                )
            )
        )
    )

    /** 解析数字键盘按键的符号键码：接受十六进制串 `0xffb1` 或数字字符 `0`-`9`。 */
    private fun String.padSym(): Int {
        val s = trim()
        if (s.length == 1 && s[0] in '0'..'9') {
            return FcitxKeyMapping.FcitxKey_KP_0 + (s[0] - '0')
        }
        return s.removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: 0
    }

    private fun String.variant(): KeyDef.Appearance.Variant = when (lowercase()) {
        "alt" -> KeyDef.Appearance.Variant.AltForeground
        "alternative" -> KeyDef.Appearance.Variant.Alternative
        "accent" -> KeyDef.Appearance.Variant.Accent
        else -> KeyDef.Appearance.Variant.Normal
    }
}