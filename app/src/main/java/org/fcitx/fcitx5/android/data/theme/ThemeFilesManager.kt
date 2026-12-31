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

    /**
     * 增强包在 zip 里引用的资源文件名（平铺在包根）。
     *
     * 【为什么集中在这里算】装包（落盘）与替换旧资源（删过期文件）要的是同一份名单。
     * 两处各写一遍 `atlas` / `manifest` / `speech` / `growth` / `sfx.files` 的枚举，
     * 以后加字段就会漏一处。所有名字都是**包内文件名**（不含 `/`）。
     */
    fun enhanceReferencedFiles(enhance: ThemeEnhance?): List<String> {
        if (enhance == null) return emptyList()
        val out = LinkedHashSet<String>()
        fun add(name: String?) {
            val n = name?.trim().orEmpty()
            if (n.isNotEmpty()) out.add(n)
        }
        enhance.anim?.let {
            add(it.atlas)
            add(it.manifest)
        }
        enhance.interact?.let {
            add(it.atlas)
            add(it.manifest)
            add(it.speech)
            add(it.growth)
            // 互动背景：每张都要落盘，否则「换背景」拿不到文件（缺哪张就是单纯没得切）
            it.backgrounds.forEach { bg -> add(bg.file) }
        }
        enhance.sfx?.let { sfx -> sfx.files.values.forEach { add(it) } }
        return out.toList()
    }

    private val dir = File(appContext.getExternalFilesDir(null), "theme").also { it.mkdirs() }

    /** 文件名里不能有的字符（Windows/Android 通吃）。 */
    private fun sanitizeFolder(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\s]"), "_").trim('_').take(48).ifEmpty { "theme" }

    /**
     * 主题专属文件夹名：`编号-包id`，如 `01-meng_rem`。
     *
     * 编号取主题包 info.themeId（站点编号），包 id 取 pack.json 的 id 去掉 `theme_` 前缀
     * （`theme_meng_rem` → `meng_rem`）——这样文件夹名与站点的 `.meng` 文件名一致，
     * 用户在文件管理器里也能认出来。两者都没有就退回主题名。
     */
    fun folderNameFor(themeName: String, themeId: String, packId: String): String {
        val slug = sanitizeFolder(packId.removePrefix("theme_").ifEmpty { themeName })
        val num = themeId.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?.toIntOrNull()?.let { "%02d".format(it) }
        return if (num != null) "$num-$slug" else slug
    }

    /** 取一个尚未被占用的文件夹名（撞了加 -2、-3…）。 */
    private fun uniqueFolderName(base: String): String {
        if (!File(dir, base).exists()) return base
        var n = 2
        while (File(dir, "$base-$n").exists()) n++
        return "$base-$n"
    }

    /** 主题的专属资源目录（folder 为空时就是平铺的主题根目录，旧数据兼容）。 */
    private fun themeDir(theme: Theme.Custom): File =
        if (theme.folder.isEmpty()) dir else File(dir, theme.folder)

    /**
     * 这个文件是不是**本主题自己的**（就放在它自己的资源目录里）。
     *
     * 【为什么必须判】混搭借来的增强模块只登记「文件名 → 源主题文件夹里的绝对路径」，
     * 不复制文件。于是 `enhanceFiles` 里会出现**别人文件夹**的路径：删主题 / 重装时
     * 若照旧把这些路径全删一遍，等于把提供方主题的文件也删了（它立刻变成空壳）。
     * 所以「删」与「搬」一律只对自己目录里的文件生效。
     */
    private fun isOwnFile(theme: Theme.Custom, path: String): Boolean {
        if (path.isEmpty()) return false
        return File(path).parentFile?.absolutePath == themeDir(theme).absolutePath
    }

    private fun themeFile(theme: Theme.Custom) =
        File(themeDir(theme), theme.name + ".json")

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
        val f = themeFile(theme)
        f.parentFile?.mkdirs()
        f.writeText(Json.encodeToString(CustomThemeSerializer, theme))
    }

    /**
     * 给还没有专属文件夹的主题分一个（新建自定义主题用）。
     *
     * 导入路径在 `importTheme` 里已经建好文件夹；用户「新建自定义主题」这条
     * 没有包 id / 编号，用主题名派生。
     */
    fun ensureFolder(theme: Theme.Custom): Theme.Custom {
        if (theme.folder.isNotEmpty()) return theme
        val folder = uniqueFolderName(folderNameFor(theme.name, theme.info?.themeId.orEmpty(), ""))
        File(dir, folder).mkdirs()
        return theme.copy(folder = folder)
    }

    /**
     * 主题还有资源在 theme/ 根下（folder 为空）时，收进它的专属文件夹并改写所有路径。
     *
     * 供新建自定义主题（不是从 `.meng` 导入的，没走过 importTheme 的建文件夹分支）使用。
     * @return 归拢后的主题（folder 已填、路径已指向新位置）
     */
    fun adoptIntoFolder(theme: Theme.Custom): Theme.Custom {
        if (theme.folder.isNotEmpty()) return theme
        val folder = uniqueFolderName(
            folderNameFor(theme.name, theme.info?.themeId.orEmpty(), "")
        )
        return moveIntoFolder(theme, folder)
    }

    /**
     * 混搭：把 [srcName] 主题的增强模块（[kind] = "sfx" / "anim" / "interact"）挂到 [theme] 上。
     *
     * 【不复制、不移动，直接指对方的文件】
     * 源主题的资源就在它自己的专属文件夹里（`theme/<folder>/`）。拷贝一份进借用方的
     * 文件夹是多余的第二份副本：占空间、换主题后两边不同步、源主题删了借用方还留着
     * 半套文件。所以这里只把「文件名 → 源主题里的绝对路径」登记进借用方的
     * `enhanceFiles`，借用方原样读源文件。
     *
     * 这也意味着：删主题/换资源时必须只清**自己文件夹里**的文件（见
     * [deleteThemeFiles] / `importTheme` 的删除段），绝不能按 enhanceFiles 里的路径乱删
     * ——那可能是别人的文件。
     *
     * 返回 null 表示源主题没有该模块。
     */
    fun borrowEnhance(theme: Theme.Custom, srcName: String, kind: String): Theme.Custom? {
        val src = ThemeManager.getTheme(srcName) as? Theme.Custom ?: return null
        val e = src.enhance ?: return null
        if (kind != "sfx" && kind != "anim" && kind != "interact") return null
        // 该模块引用的所有文件名：走同一份名单（含 sfx 合成配方的母版），不在两处各写一遍
        val only = when (kind) {
            "sfx" -> ThemeEnhance(sfx = e.sfx)
            "anim" -> ThemeEnhance(anim = e.anim)
            else -> ThemeEnhance(interact = e.interact)
        }
        val names = enhanceReferencedFiles(only)
        // 文件名 → 源主题里的绝对路径（不碰对方的文件夹）
        val newFiles = LinkedHashMap(theme.enhanceFiles)
        names.forEach { name ->
            val from = src.enhanceFiles[name]?.let { File(it) } ?: File(themeDir(src), name)
            if (from.isFile) newFiles[name] = from.path
        }
        // 出处：借来的模块记下「从谁那儿借的」。混搭列表只列自带的（没记出处的），
        // 否则借用者会被当成提供方多出一项（用户看到的「梦」莫名多了个互动）。
        val mark = { e2: ThemeEnhance -> e2.copy(borrowed = e2.borrowed + (kind to srcName)) }
        val newEnhance = when (kind) {
            "sfx" -> {
                val s = e.sfx ?: return null
                mark(theme.enhance?.copy(sfx = s) ?: ThemeEnhance(sfx = s))
            }
            "anim" -> {
                val a = e.anim ?: return null
                mark(theme.enhance?.copy(anim = a) ?: ThemeEnhance(anim = a))
            }
            "interact" -> {
                val i = e.interact ?: return null
                mark(theme.enhance?.copy(interact = i) ?: ThemeEnhance(interact = i))
            }
            else -> return null
        }
        return theme.copy(enhance = newEnhance, enhanceFiles = newFiles)
    }
    /** 清掉某个增强模块（混搭器选「无」）。 */
    fun clearEnhance(theme: Theme.Custom, kind: String): Theme.Custom {
        var e = theme.enhance ?: return theme
        e = when (kind) {
            "sfx" -> e.copy(sfx = null)
            "anim" -> e.copy(anim = null)
            "interact" -> e.copy(interact = null)
            else -> e
        }
        // 模块没了，出处也跟着没（不然「无」之后还留着一条借自谁家的记录）
        return theme.copy(enhance = e.copy(borrowed = e.borrowed - kind))
    }

    /** 把 [theme] 名下所有资源搬进 `theme/<folder>/`，路径全部改写。 */
    private fun moveIntoFolder(theme: Theme.Custom, folder: String): Theme.Custom {
        val target = File(dir, folder).also { it.mkdirs() }
        val oldDir = themeDir(theme)
        fun move(path: String?): String? {
            if (path.isNullOrEmpty()) return path
            val f = File(path)
            if (!f.isFile) return path
            if (f.parentFile == target) return path
            // 只搬「本主题原来目录里的」文件。借来的增强文件（在提供方主题的文件夹里）
            // 绝不能搬走——搬走就是偷，提供方立刻变空壳。原样留着指过去即可。
            if (f.parentFile?.absolutePath != oldDir.absolutePath) return path
            val dest = File(target, f.name)
            f.copyTo(dest, overwrite = true)
            f.delete()
            return dest.path
        }
        return theme.copy(
            folder = folder,
            backgroundImage = theme.backgroundImage?.let {
                it.copy(
                    croppedFilePath = move(it.croppedFilePath)!!,
                    srcFilePath = move(it.srcFilePath)!!,
                )
            },
            backgrounds = theme.backgrounds.map {
                it.copy(
                    croppedFilePath = move(it.croppedFilePath)!!,
                    srcFilePath = move(it.srcFilePath)!!,
                )
            },
            keyboardLayouts = theme.keyboardLayouts.mapValues { move(it.value)!! },
            keycaps = theme.keycaps.mapValues { move(it.value)!! },
            enhanceFiles = theme.enhanceFiles.mapValues { move(it.value)!! },
            backgroundVideo = move(theme.backgroundVideo) ?: "",
        )
    }

    fun deleteThemeFiles(theme: Theme.Custom) {
        themeFile(theme).delete()
        theme.backgroundImage?.let {
            File(it.croppedFilePath).delete()
            File(it.srcFilePath).delete()
        }
        theme.keyboardLayouts.values.forEach { File(it).delete() }
        theme.keycaps.values.forEach { File(it).delete() }
        // 增强资源只删「本主题文件夹里的」：混搭借来的文件指向提供方主题的文件夹，
        // 删了它提供方就变空壳了（见 isOwnFile）
        theme.enhanceFiles.values.forEach { if (isOwnFile(theme, it)) File(it).delete() }
        theme.backgroundVideo.takeIf { it.isNotEmpty() }?.let { File(it).delete() }
        // 专属文件夹随主题一起删掉（只剩空目录就整目录删）
        if (theme.folder.isNotEmpty()) {
            val d = File(dir, theme.folder)
            d.listFiles()?.forEach { it.delete() }
            d.delete()
        }
        // 名字记忆跟着主题一起走：同名新主题不该继承旧显示名
        ThemeDisplayNames.forget(theme.name)
    }

    fun listThemes(): MutableList<Theme.Custom> {
        // 主题 json 可能在根目录（旧版平铺）也可能在专属文件夹里（新版）
        val files = (dir.listFiles(FileFilter { it.extension == "json" }) ?: emptyArray()) +
            (dir.listFiles(FileFilter { it.isDirectory }) ?: emptyArray())
                .flatMap { d ->
                    d.listFiles(FileFilter { it.extension == "json" })?.toList() ?: emptyList()
                }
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
                var result = theme
                if (migrated) {
                    saveThemeFiles(result)
                }
                // 旧版把每个主题的资源平铺在 theme/ 根下，不同主题的图混在一起。
                // 读到 folder 为空的主题就把它名下的资源收进专属文件夹，并删掉根部的旧 json。
                val jsonFile = it
                if (result.folder.isEmpty()) {
                    result = runCatching { adoptLegacyTheme(result, jsonFile) }
                        .onFailure { e -> Timber.w("adoptIntoFolder failed: ${e.message}") }
                        .getOrDefault(result)
                }
                return@decode result
            }.toMutableList()
    }

    /**
     * 读到 folder 为空的旧主题（平铺在 theme/ 根下）时归拢进专属文件夹。
     *
     * 顺带删掉根部的旧 json —— 归拢后会按新路径在文件夹里重写一份，
     * 不删就会在根下留一份指向旧路径的副本，下次扫描又把根下那堆新图的路径读回来。
     */
    private fun adoptLegacyTheme(theme: Theme.Custom, jsonFile: File): Theme.Custom {
        val packId = runCatching {
            JSONObject(File(jsonFile.parentFile, "pack.json").readText()).optString("id", "")
        }.getOrDefault("")
        val folder = uniqueFolderName(
            folderNameFor(theme.name, theme.info?.themeId.orEmpty(), packId)
        )
        val adopted = moveIntoFolder(theme, folder)
        if (jsonFile.parentFile == dir) jsonFile.delete()
        saveThemeFiles(adopted)
        return adopted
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
                        },
                        // 视频背景同样：本机绝对路径 → 包内文件名
                        backgroundVideo = theme.backgroundVideo.substringAfterLast('/'),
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
                // 增强包资源：按文件名平铺写回 zip（与装包时同一口径）
                theme.enhanceFiles.forEach { (fileName, path) ->
                    val file = File(path)
                    if (!file.isFile) return@forEach
                    zipStream.putNextEntry(ZipEntry(fileName))
                    file.inputStream().use { it.copyTo(zipStream) }
                    zipStream.closeEntry()
                }
                // 视频背景：绝对路径 → 包内文件名写出（与背景图同一口径）
                theme.backgroundVideo.takeIf { it.isNotEmpty() }?.let { p ->
                    val f = File(p)
                    if (f.isFile) {
                        zipStream.putNextEntry(ZipEntry(f.name))
                        f.inputStream().use { it.copyTo(zipStream) }
                        zipStream.closeEntry()
                    }
                }
                // write json：keyboardLayouts / keycaps 的绝对路径是本机路径，导出时必须清空，
                // 否则换机导入时 json 里带的是别人机器的路径（导入时会按包内文件重建）。
                val jsonTheme = tweakedTheme.copy(
                    keyboardLayouts = emptyMap(),
                    keycaps = emptyMap(),
                    enhanceFiles = emptyMap(),
                    // 视频背景：万一 backgroundImage==null（未走上面那段剥离），这里兜一层
                    backgroundVideo = theme.backgroundVideo.substringAfterLast('/'),
                    // 文件夹名只是本机落盘布局，不进包；换机导入时重新算
                    folder = "",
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
        // 视频背景也要唯一化（撞名主题各自的 mp4 不能同名互覆盖）
        val newVideo = if (decoded.backgroundVideo.isNotEmpty()) renameBg(decoded.backgroundVideo) else ""
        val themeWithBg = if (newBgList.isEmpty()) newTheme
        else newTheme.copy(backgrounds = newBgList)
        val themeFinal = if (newVideo.isEmpty()) themeWithBg
        else themeWithBg.copy(backgroundVideo = newVideo)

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
         * - true（用户导入 `.meng` / 批量导入走这条）：先按身份 `info.themeId` 认主题——
         *   命中本机已装同 id 的主题（同一套）→ 原地更新，沿用旧名；否则撞**任何**可能
         *   存在的主题（内置预设 + 商店内置 Custom + 自定义）都自动重命名为「名称（2）」
         *   「名称（3）」…，不报错也不覆盖。资源文件（背景/键帽）同步唯一化。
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
                    // —— 同一主题判定（按身份 themeId，不是按名字）——
                    // 主题包里的 `info.themeId` 就是站点编号（内置/云主题都有，如 MengBeatrice = 99）。
                    // 再导入同一个主题时：themeId 对得上就是同一套 → 原地更新，沿用旧名，
                    // 不再落入下面的撞名改名分支（不然每次导入都多出一个「X（2）」）。
                    // 没写 themeId 的本地自制主题，退回「名字相同且双方都没身份」当同一套。
                    val incomingId = decoded.info?.themeId?.trim().orEmpty()
                    val existingCustoms = ThemeManager.getAllThemes().filterIsInstance<Theme.Custom>()
                    val sameIdentity: Theme.Custom? = if (incomingId.isNotEmpty())
                        existingCustoms.firstOrNull { it.info?.themeId?.trim() == incomingId }
                    else null
                    val existingByName = ThemeManager.getTheme(decoded.name)
                    val updateTarget: Theme.Custom? = sameIdentity
                        ?: (existingByName as? Theme.Custom)?.takeIf { incomingId.isEmpty() }
                    if (updateTarget != null) {
                        // 身份命中了：主题名用旧的那个，json 输出路径/显示名都对得上
                        decoded = decoded.copy(name = updateTarget.name)
                    }
                    val clash = if (renameOnClash) {
                        if (updateTarget != null) false
                        else ThemeManager.getTheme(decoded.name) != null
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
                    // —— 主题专属文件夹 ——
                    // 一个主题的所有资源放进 theme/<编号-包id>/（如 theme/01-meng_rem/），
                    // 不平铺在 theme/ 根下——否则几十套主题的图混在一起，分不清谁是谁。
                    // pack.json 也存一份进文件夹，rescan 时能重新推出同一个文件夹名。
                    val packId = extracted.find { it.name == "pack.json" }?.let { packFile ->
                        runCatching {
                            JSONObject(packFile.readText()).optString("id", "")
                        }.getOrDefault("")
                    }.orEmpty()
                    val targetFolder = oldTheme?.folder?.takeIf { it.isNotEmpty() }
                        ?: uniqueFolderName(
                            folderNameFor(decoded.name, incomingId, packId)
                        )
                    val targetDir = File(dir, targetFolder).also { it.mkdirs() }
                    extracted.find { it.name == "pack.json" }
                        ?.copyTo(File(targetDir, "pack.json"), overwrite = true)
                    val newTheme = if (decoded.backgroundImage != null) {
                        val srcFile = File(targetDir, decoded.backgroundImage.srcFilePath)
                        extracted.find { it.name == srcFile.name }
                            // 专属文件夹是本主题独占的：里面的旧文件只可能是它自己上次安装
                            // 残留（重装/半装失败），无条件覆盖是安全的；旧的 overwrite=false
                            // 守卫是平铺目录时代的遗产，重导时反而会炸「destination exists」。
                            ?.copyTo(srcFile, overwrite = true)
                            ?: errorRuntime(R.string.exception_theme_src_image)
                        val croppedFile = File(targetDir, decoded.backgroundImage.croppedFilePath)
                        extracted.find { it.name == croppedFile.name }
                            ?.copyTo(croppedFile, overwrite = true)
                            ?: errorRuntime(R.string.exception_theme_cropped_image)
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
                        val srcDest = File(targetDir, srcName)
                        val cropDest = File(targetDir, cropName)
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
                        val dest = File(targetDir, file.name)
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
                        val dest = File(targetDir, file.name)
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
                    // 增强包资源（enhance 引用的图集/帧表/台词/成长/声效）：
                    // 包内文件平铺在 zip 根，落进主题目录；主题 json 里仍按**文件名**引用，
                    // 真路径另存 enhanceFiles（与键盘布局/键帽同一口径，json 换机可复用）。
                    val newEnhanceFiles = LinkedHashMap<String, String>()
                    enhanceReferencedFiles(decoded.enhance).forEach { name ->
                        val entry = extracted.find { it.name == name } ?: return@forEach
                        val dest = File(targetDir, name)
                        entry.copyTo(dest, overwrite = true)
                        newEnhanceFiles[name] = dest.path
                    }
                    oldTheme?.enhanceFiles?.forEach { (name, path) ->
                        // 只删旧的、本主题自己的残留文件；借来的（指在别的主题文件夹里的）不碰
                        val old = oldTheme
                        if (name !in newEnhanceFiles && old != null && isOwnFile(old, path)) {
                            File(path).delete()
                        }
                    }
                    val themeWithEnhance = if (newEnhanceFiles.isEmpty()) themeWithKeycaps
                    else themeWithKeycaps.copy(enhanceFiles = newEnhanceFiles)
                    // 视频背景：json 里写的是包内文件名（如 meng-daily-loop.mp4），
                    // 把 zip 根里那个 mp4 拷进主题目录，绝对路径写回 backgroundVideo。
                    // 包里没有该文件（旧包 / 手写错名）→ 保持空，退回静态背景图，不报错。
                    val newVideo = decoded.backgroundVideo.trim()
                    val themeWithVideo = if (newVideo.isNotEmpty()) {
                        val videoName = newVideo.substringAfterLast('/')
                        val videoEntry = extracted.find { it.name == videoName }
                        if (videoEntry == null) {
                            Timber.w("Background video missing in package: $videoName")
                            themeWithEnhance.copy(backgroundVideo = "")
                        } else {
                            val videoDest = File(targetDir, videoName)
                            videoEntry.copyTo(videoDest, overwrite = true)
                            // 旧主题换过另一条视频：旧的删掉
                            oldTheme?.backgroundVideo?.takeIf { it.isNotEmpty() && it != videoDest.path }
                                ?.let { runCatching { File(it).delete() } }
                            themeWithEnhance.copy(backgroundVideo = videoDest.path)
                        }
                    } else themeWithEnhance.copy(backgroundVideo = "")
                    val themeWithFolder = themeWithVideo.copy(folder = targetFolder)
                    val finalTheme = if (newLayouts.isEmpty()) themeWithFolder
                    else themeWithFolder.copy(keyboardLayouts = newLayouts)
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
