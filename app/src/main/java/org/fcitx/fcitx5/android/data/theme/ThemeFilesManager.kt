package org.fcitx.fcitx5.android.data.theme

import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.input.keyboard.config.KeyboardLayoutLoader
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.errorRuntime
import org.fcitx.fcitx5.android.utils.extract
import org.fcitx.fcitx5.android.utils.withTempDir
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FileFilter
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object ThemeFilesManager {
    /** 主题包解码用：忽略未知字段。今后 .meng 里加新字段（如新的特效参数）不会让旧包/新包解不开。 */
    private val json = Json { ignoreUnknownKeys = true }

    /** 主题包可携带的键盘布局文件 → 布局名。名字与 KeyboardLayoutLoader 认的布局名一致。 */
    val KEYBOARD_LAYOUT_FILES = mapOf(
        "Text-layout.json" to "Text",
        "English-layout.json" to "English",
        "Number-layout.json" to "Number",
    )

    private val dir = File(appContext.getExternalFilesDir(null), "theme").also { it.mkdirs() }

    private fun themeFile(theme: Theme.Custom) = File(dir, theme.name + ".json")

    /**
     * 新建主题默认名：不用 UUID（用户看到一串 8-4-4-4-12 的乱码），
     * 用「基名（改）」「基名（改2）」… 与内置家族/已导入主题都不撞名。
     */
    fun nextCustomThemeName(base: String = "自定义主题"): String {
        if (ThemeManager.getTheme(base) == null) return base
        var n = 2
        while (true) {
            val candidate = if (n == 2) "$base（改）" else "$base（改$n）"
            if (ThemeManager.getTheme(candidate) == null) return candidate
            n++
        }
    }

    fun newCustomBackgroundImages(themeName: String? = null): Triple<String, File, File> {
        // 文件基名仍用 UUID（只用做文件名，不露给用户）；主题名走可读派生名
        val fileBase = UUID.randomUUID().toString()
        val name = themeName ?: nextCustomThemeName()
        // 主题图片统一用 WebP（jpg/png 在部分机型上解码异常）
        val croppedImageFile = File(dir, "$fileBase-cropped.webp")
        val srcImageFile = File(dir, "$fileBase-src")
        return Triple(name, croppedImageFile, srcImageFile)
    }

    fun saveThemeFiles(theme: Theme.Custom) {
        themeFile(theme).writeText(Json.encodeToString(CustomThemeSerializer, theme))
    }

    fun deleteThemeFiles(theme: Theme.Custom) {
        themeFile(theme).delete()
        theme.backgroundImage?.let {
            File(it.croppedFilePath).delete()
            File(it.srcFilePath).delete()
        }
        theme.keyboardLayouts.values.forEach { File(it).delete() }
        theme.keycaps.values.forEach { File(it).delete() }
        // 名字记忆跟着主题一起走：同名新主题不该继承旧显示名
        ThemeDisplayNames.forget(theme.name)
    }

    fun listThemes(): MutableList<Theme.Custom> {
        val files = dir.listFiles(FileFilter { it.extension == "json" }) ?: return mutableListOf()
        return files
            .sortedByDescending { it.lastModified() } // newest first
            .mapNotNull decode@{
                val (theme, migrated) = runCatching {
                    json.decodeFromString(CustomThemeSerializer.WithMigrationStatus, it.readText())
                }.getOrElse { e ->
                    Timber.w("Failed to decode theme file ${it.absolutePath}: ${e.message}")
                    return@decode null
                }
                if (theme.backgroundImage != null) {
                    if (!File(theme.backgroundImage.croppedFilePath).exists() ||
                        !File(theme.backgroundImage.srcFilePath).exists()
                    ) {
                        Timber.w("Cannot find background image file for theme ${theme.name}")
                        return@decode null
                    }
                }
                // 多背景：候选里的每一张也要在，缺一张就丢那一张（不整个主题作废）
                theme.backgrounds.forEach { bg ->
                    if (!File(bg.croppedFilePath).exists() || !File(bg.srcFilePath).exists()) {
                        Timber.w("Missing multi-background file for theme ${theme.name}: ${bg.label}")
                    }
                }
                // Update the saved file if migration happens
                if (migrated) {
                    saveThemeFiles(theme)
                }
                return@decode theme
            }.toMutableList()
    }

    /**
     * [dest] will be closed on finished
     */
    fun exportTheme(theme: Theme.Custom, dest: OutputStream) =
        runCatching {
            ZipOutputStream(dest.buffered()).use { zipStream ->
                // we don't export the internal path of images / layouts
                val tweakedTheme = theme.backgroundImage?.let {
                    theme.copy(
                        backgroundImage = theme.backgroundImage.copy(
                            croppedFilePath = theme.backgroundImage.croppedFilePath
                                .substringAfterLast('/'),
                            srcFilePath = theme.backgroundImage.srcFilePath
                                .substringAfterLast('/'),
                        ),
                        // 多背景里的绝对路径同理：导出时只留文件名
                        backgrounds = theme.backgrounds.map { b ->
                            b.copy(
                                croppedFilePath = b.croppedFilePath.substringAfterLast('/'),
                                srcFilePath = b.srcFilePath.substringAfterLast('/'),
                            )
                        }
                    )
                } ?: theme
                // 多背景：每张都要写进 zip（与主背景同一个写法）
                // 同一张图若已经作为主背景写过（同名），zip 不允许重名条目 → 跳过
                val written = HashSet<String>()
                written.add(theme.backgroundImage?.croppedFilePath?.substringAfterLast('/') ?: "")
                written.add(theme.backgroundImage?.srcFilePath?.substringAfterLast('/') ?: "")
                theme.backgrounds.forEach { bg ->
                    for (p in listOf(bg.croppedFilePath, bg.srcFilePath)) {
                        val f = File(p)
                        if (!f.isFile) continue
                        val entry = p.substringAfterLast('/')
                        if (!written.add(entry)) continue
                        zipStream.putNextEntry(ZipEntry(entry))
                        f.inputStream().use { it.copyTo(zipStream) }
                        zipStream.closeEntry()
                    }
                }
                if (tweakedTheme.backgroundImage != null) {
                    requireNotNull(theme.backgroundImage)
                    // write cropped image
                    zipStream.putNextEntry(ZipEntry(tweakedTheme.backgroundImage.croppedFilePath))
                    File(theme.backgroundImage.croppedFilePath).inputStream()
                        .use { it.copyTo(zipStream) }
                    // write src image
                    zipStream.putNextEntry(ZipEntry(tweakedTheme.backgroundImage.srcFilePath))
                    File(theme.backgroundImage.srcFilePath).inputStream()
                        .use { it.copyTo(zipStream) }
                }
                // 主题自带的键盘布局：按约定文件名平铺写回（`Text-layout.json` 等）
                theme.keyboardLayouts.forEach { (layoutName, path) ->
                    val entryName = KEYBOARD_LAYOUT_FILES.entries
                        .firstOrNull { it.value == layoutName }?.key ?: "$layoutName-layout.json"
                    val file = File(path)
                    if (!file.isFile) return@forEach
                    zipStream.putNextEntry(ZipEntry(entryName))
                    file.inputStream().use { it.copyTo(zipStream) }
                    zipStream.closeEntry()
                }
                // 高级主题的图片键帽：按文件名平铺写回 zip
                theme.keycaps.forEach { (fileName, path) ->
                    val file = File(path)
                    if (!file.isFile) return@forEach
                    zipStream.putNextEntry(ZipEntry(fileName))
                    file.inputStream().use { it.copyTo(zipStream) }
                    zipStream.closeEntry()
                }
                // write json：keyboardLayouts / keycaps 的绝对路径是本机路径，导出时必须清空，
                // 否则换机导入时 json 里带的是别人机器的路径（导入时会按包内文件重建）。
                val jsonTheme = tweakedTheme.copy(
                    keyboardLayouts = emptyMap(),
                    keycaps = emptyMap()
                )
                zipStream.putNextEntry(ZipEntry("${tweakedTheme.name}.json"))
                zipStream.write(
                    Json.encodeToString(CustomThemeSerializer, jsonTheme)
                        .encodeToByteArray()
                )
                // done
                zipStream.closeEntry()
            }
        }

    /**
     * 撞名自动改名：把 [decoded] 的 name 换成未占用的「名称（2）」「名称（3）」…，
     * 并同步唯一化**背景**资源文件名（主背景 + 多背景），避免覆盖已存在主题的资源。
     *
     * 【为什么只改背景文件名，不动键帽】
     * - 背景：`backgroundImage.srcFilePath` 是 json 里写死的相对文件名，落盘到扁平
     *   主题目录 `theme/`。renameOnClash 路径下同名主题**不覆盖**（oldTheme=null），
     *   若沿用原名 `copyTo(overwrite=false)` 会因目标已存在抛「文件已存在」——更晚、
     *   更难懂。所以必须把背景换成一套全新文件名，并同步更新 json 里的路径。
     * - 键帽：`advanced.keycapImage` 存的是 style 名（flame / qinghua / muse…），渲染端
     *   用 `KeycapImages.fileNameFor(style, kind)` 拼出 `keycap-<style>.webp` 再查
     *   `theme.keycaps[文件名]`。**键帽文件名必须与 style 对应**，改了名渲染端就查不到，
     *   键帽会整体消失。而键帽本就按 style 家族组织、同名内容一致，保持原名覆盖即可。
     *
     * @return (改名后的主题, 背景已唯一化的 zip 解压文件列表)
     */
    private fun renameForClash(
        decoded: Theme.Custom,
        extracted: List<File>,
    ): Pair<Theme.Custom, List<File>> {
        // 挑一个未占用的「名称（2）」「名称（3）」…
        // 【为什么用全角括号】主题名是用户可见的显示名（中文界面），
        // 全角「（2）」与中文显示一致，也符合「自动重命名为（2）」的表述。
        var n = 2
        var newName: String
        do {
            newName = "${decoded.name}（$n）"
            n++
        } while (ThemeManager.getTheme(newName) != null)

        // 背景文件名唯一化的基名：去掉会让文件名非法的字符，保留可读性。
        val safeBase = newName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        // 旧相对名 → 新相对名 的映射（json 路径 + 解压文件同步用）
        val bgRename = LinkedHashMap<String, String>()

        fun renameBg(oldRel: String): String {
            if (oldRel.isEmpty()) return oldRel
            val oldName = oldRel.substringAfterLast('/')
            val newName = "$safeBase-$oldName"
            bgRename[oldRel] = newName
            return oldRel.substringBeforeLast('/', "").let { p ->
                if (p.isEmpty()) newName else "$p/$newName"
            }
        }

        val newDecoded = decoded.copy(name = newName)
        // 主背景
        val newTheme = if (decoded.backgroundImage != null) {
            val old = decoded.backgroundImage
            newDecoded.copy(
                backgroundImage = old.copy(
                    croppedFilePath = renameBg(old.croppedFilePath),
                    srcFilePath = renameBg(old.srcFilePath),
                )
            )
        } else newDecoded
        // 多背景
        val newBgList = decoded.backgrounds.map { bg ->
            bg.copy(
                croppedFilePath = renameBg(bg.croppedFilePath),
                srcFilePath = renameBg(bg.srcFilePath),
            )
        }
        val themeFinal = if (newBgList.isEmpty()) newTheme
        else newTheme.copy(backgrounds = newBgList)

        // 背景资源文件在解压临时目录里重命名（让后面 extracted.find 能命中新名）。
        // 键帽保持原名（见函数头注释）；json 在解码后已不再使用，无需处理。
        val newExtracted = ArrayList<File>(extracted.size)
        for (file in extracted) {
            val fname = file.name
            val pair = bgRename.entries.firstOrNull { it.key.substringAfterLast('/') == fname }
            if (pair != null) {
                val dest = File(file.parentFile, pair.value.substringAfterLast('/'))
                file.renameTo(dest)
                newExtracted.add(dest)
                continue
            }
            newExtracted.add(file)
        }
        return themeFinal to newExtracted
    }

    /**
     * @return (newCreated, theme, migrated)
     */
    fun importTheme(
        src: InputStream,
        /**
         * 撞名处理策略：
         * - false（默认，内置主题重落盘走这条）：只判 [ThemeManager.BuiltinThemes]（纯色预设），
         *   撞上预设名抛「名称冲突」，其余同名 Custom 走覆盖——这是 `ThemeMarket.installFromAsset`
         *   在 APK 升级时重落盘内置主题的既有行为，不能改成重命名，否则每次升级都会把
         *   `MengQinghua` 变 `MengQinghua（2）`。
         * - true（用户导入 `.meng` / 批量导入走这条）：撞**任何**可能存在的主题（内置预设 +
         *   商店内置 Custom + 自定义）都自动重命名为「名称（2）」「名称（3）」…，不再报错，
         *   也不覆盖。资源文件（背景/键帽）同步唯一化，避免覆盖已存在主题的资源。
         */
        renameOnClash: Boolean = false,
    ): Result<Triple<Boolean, Theme.Custom, Boolean>> =
        runCatching {
            ZipInputStream(src).use { zipStream ->
                withTempDir { tempDir ->
                    var extracted = zipStream.extract(tempDir)
                    // 键盘布局 json（`Text-layout.json` 等）与主题定义同住 zip 根目录，
                    // 必须在「找第一个 json」之前挑出去，否则会抢走主题 json 的那次查找。
                    val layoutFiles = extracted.filter { it.name in KEYBOARD_LAYOUT_FILES }
                    // `.meng` 主题包根目录里的 pack.json 是容器清单，不是主题定义，跳过它。
                    val jsonFile = extracted.find {
                        it.extension == "json" && it !in layoutFiles && it.name != "pack.json"
                    } ?: errorRuntime(R.string.exception_theme_json)
                    val (decoded0, migrated) = json.decodeFromString(
                        CustomThemeSerializer.WithMigrationStatus,
                        jsonFile.readText()
                    )
                    var decoded = decoded0
                    // —— 撞名处理 ——
                    // 判定范围：renameOnClash=true 时看**所有**可能存在的主题（getTheme 涵盖
                    // 内置预设 + 商店内置 Custom + 自定义），不只 BuiltinThemes。
                    val clash = if (renameOnClash) {
                        ThemeManager.getTheme(decoded.name) != null
                    } else {
                        ThemeManager.BuiltinThemes.any { it.name == decoded.name }
                    }
                    if (clash) {
                        if (renameOnClash) {
                            val (renamed, renamedExtracted) = renameForClash(decoded, extracted)
                            decoded = renamed
                            extracted = renamedExtracted
                        } else {
                            errorRuntime(R.string.exception_theme_name_clash)
                        }
                    }
                    val oldTheme = ThemeManager.getTheme(decoded.name) as? Theme.Custom
                    val newCreated = oldTheme == null

                    // `.meng` 主题包的 pack.json 带中文显示名（"雷姆" / "洛天依"）：
                    // 装进去后记住它，UI 就不必再猜内部名（MengRem）对应什么中文。
                    // 撞名改了名（"雷姆（2）"）也照记——显示名跟着这个实例走。
                    extracted.find { it.name == "pack.json" }?.let { packFile ->
                        runCatching {
                            val packName = JSONObject(packFile.readText())
                                .optString("name", "").trim()
                            if (packName.isNotEmpty()) {
                                ThemeDisplayNames.remember(decoded.name, packName)
                            }
                        }
                    }
                    val newTheme = if (decoded.backgroundImage != null) {
                        val srcFile = File(dir, decoded.backgroundImage.srcFilePath)
                        val oldSrcFile = oldTheme?.backgroundImage?.srcFilePath?.let { File(it) }
                        val srcFileNameMatches = oldSrcFile?.name == srcFile.name
                        extracted.find { it.name == srcFile.name }
                            // allow overwriting background image files when theme and file names all are same
                            ?.copyTo(srcFile, overwrite = srcFileNameMatches)
                            ?: errorRuntime(R.string.exception_theme_src_image)
                        val croppedFile = File(dir, decoded.backgroundImage.croppedFilePath)
                        val oldCroppedFile =
                            oldTheme?.backgroundImage?.croppedFilePath?.let { File(it) }
                        val croppedFileNameMatches = oldCroppedFile?.name == croppedFile.name
                        extracted.find { it.name == croppedFile.name }
                            ?.copyTo(croppedFile, overwrite = croppedFileNameMatches)
                            ?: errorRuntime(R.string.exception_theme_cropped_image)
                        if (!srcFileNameMatches) {
                            oldSrcFile?.delete()
                        }
                        if (!croppedFileNameMatches) {
                            oldCroppedFile?.delete()
                        }
                        decoded.copy(
                            backgroundImage = decoded.backgroundImage.copy(
                                croppedFilePath = croppedFile.path,
                                srcFilePath = srcFile.path
                            )
                        )
                    } else {
                        decoded
                    }
                    // 多背景：把 zip 里的每一张候选背景落进主题目录，并把 json 里的
                    // 相对文件名换成绝对路径（与主背景同一口径）。
                    val newBackgrounds = decoded.backgrounds.mapNotNull { bg ->
                        val srcName = bg.srcFilePath.substringAfterLast('/')
                        val cropName = bg.croppedFilePath.substringAfterLast('/')
                        val srcEntry = extracted.find { it.name == srcName }
                        val cropEntry = extracted.find { it.name == cropName }
                        if (srcEntry == null || cropEntry == null) {
                            Timber.w("Multi-background ${bg.label} missing in package: $srcName / $cropName")
                            return@mapNotNull null
                        }
                        val srcDest = File(dir, srcName)
                        val cropDest = File(dir, cropName)
                        srcEntry.copyTo(srcDest, overwrite = true)
                        cropEntry.copyTo(cropDest, overwrite = true)
                        bg.copy(croppedFilePath = cropDest.path, srcFilePath = srcDest.path)
                    }
                    val themeWithBackgrounds =
                        if (newBackgrounds.isEmpty()) newTheme
                        else newTheme.copy(backgrounds = newBackgrounds)
                    // 主题自带键盘布局：把 zip 里的 `Text-layout.json` 等落进主题目录，
                    // 并把绝对路径写进主题 json 的 keyboardLayouts（解码器与真装一致）。
                    val newLayouts = LinkedHashMap<String, String>()
                    layoutFiles.forEach { file ->
                        val layoutName = KEYBOARD_LAYOUT_FILES.getValue(file.name)
                        // 先校验再落盘：布局非法就整个拒装，不留半套主题。
                        KeyboardLayoutLoader.decodeConfig(file.readText())
                        val dest = File(dir, file.name)
                        file.copyTo(dest, overwrite = true)
                        newLayouts[layoutName] = dest.path
                    }
                    // 高级主题的图片键帽：zip 根目录的 `keycap-*.webp` 落进主题目录
                    // 键帽家族不止内置 7 个：资源包的 21 套主题各有独立家族
                    // （keycap-rem.webp / keycap-tianyi.webp …），所以按命名规则收，
                    // 不能只认 KeycapImages.ALL_FILES 那 7 家。
                    val newKeycaps = LinkedHashMap<String, String>()
                    extracted.filter {
                        it.name.startsWith("keycap-") && it.extension.lowercase() == "webp"
                    }.forEach { file ->
                        val dest = File(dir, file.name)
                        file.copyTo(dest, overwrite = true)
                        newKeycaps[file.name] = dest.path
                    }
                    val themeWithKeycaps = if (newKeycaps.isEmpty()) themeWithBackgrounds
                    else themeWithBackgrounds.copy(keycaps = newKeycaps)
                    if (newKeycaps.isNotEmpty()) {
                        oldTheme?.keycaps?.forEach { (name, path) ->
                            if (name !in newKeycaps) File(path).delete()
                        }
                    }
                    val finalTheme = if (newLayouts.isEmpty()) themeWithKeycaps
                    else themeWithKeycaps.copy(keyboardLayouts = newLayouts)
                    if (newLayouts.isNotEmpty()) {
                        // 旧主题用过别的同名布局文件时，路径相同会被覆盖；名字不同则清掉旧的
                        oldTheme?.keyboardLayouts?.forEach { (k, path) ->
                            if (k !in newLayouts) File(path).delete()
                        }
                    }
                    saveThemeFiles(finalTheme)
                    Triple(newCreated, finalTheme, migrated)
                }
            }
        }

}
