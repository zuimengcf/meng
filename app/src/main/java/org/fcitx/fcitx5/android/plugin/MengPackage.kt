/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * .meng 插件包：zip 容器，用于独立更新插件（不需重装主程序）。
 *
 * 包内结构（v1）：
 *   manifest.json  {"id","name","version","apiVersion","priority","hooks","type"}
 *   rules.json     插件数据（type="data" 时必备；当前仅剪贴板净化使用）
 *
 * 安装位置：files/plugins/<id>/（应用私有目录）
 * 安装语义：- 版本号必须 >= 已装版本（拒绝降级）
 *           - apiVersion 不能高于宿主支持版本（PLUGIN_API_VERSION）
 *           - 包内条目白名单校验（防路径穿越）
 */
object MengPackage {
    const val ENTRY_MANIFEST = "manifest.json"
    /**
     * 插件自绘图标的固定条目名（包根目录）。
     *
     * 【为什么固定名而不是让 manifest 指定路径】固定名让「有没有图标」变成一句话
     * 就能答的问题，也把攻击面收到一个文件：宿主只解析这一份 XML。
     */
    const val ENTRY_ICON = "icon.xml"
    /** icon.xml 的体积上限（与 PluginIcons 的加载上限一致） */
    private const val MAX_ICON_XML = 1024L * 1024L
    /** commands.json 的体积上限。200 条命令 × 每条几百字节，256KB 极宽松 */
    private const val MAX_COMMANDS_JSON = 256L * 1024L
    private val ALLOWED_ENTRIES = setOf(
        "manifest.json", "rules.json", "pinyin.json", "plugin.js",
        "data.json", "dict.txt", "README.txt", "README.md", "LICENSE", "LICENSE.txt",
        // 命令表：一条命令一个对象，别名是同对象的字段（不另建文件、不建子目录）。
        // 见 PluginCommands。允许随包分发，所以必须在白名单里，否则整包被判 bad entry。
        PluginCommands.FILE,
        // 插件自绘图标：Android vector XML，固定名 icon.xml（平铺在包根目录）。
        // 与宿主内置图标同一种格式（vector），由 PluginIcons.loadOwn 解析；
        // 只认这一个固定名 —— 允许任意 xml 等于把插件的 XML 解析器交给包作者，
        // 那是一次不必要的攻击面扩张。
        ENTRY_ICON,
    )
    // 词典分类文件：dict.txt / dict_cn.txt / dict_en.txt / dict_hot.txt / dict_acg.txt ...
    // 宿主支持多个分类词典文件（用户「分类储存，不单文件」需求），全部并入统一索引。
    private val DICT_ENTRY = Regex("^dict[^/]*\\.txt$")
    // 贴纸等图片资产（贴纸包插件用）：png/jpg/jpeg/webp/gif，平铺在包根目录
    private val IMAGE_ENTRY = Regex("^[A-Za-z0-9_-]+\\.(png|jpg|jpeg|webp|gif)$")
    // Telegram 动画贴纸（Lottie 矢量动画，gzip 压缩的 JSON）：面板里由 Lottie 解码播放，
    // 点按发送原文件（Telegram/支持 tgs 的对端直接识别为动画贴纸，不转码不丢帧）
    private val STICKER_ENTRY = Regex("^[A-Za-z0-9_-]+\\.tgs$")
    // 音效资产（音乐键盘插件用）：mp3/wav/ogg/m4a，平铺在包根目录。
    // 与图片资产同一套命名规则（只允许字母数字下划线短横），不带路径。
    // 音频走 SOUND 通道由宿主 SoundPool/MediaPlayer 播放，不参与 commit 内容。
    private val AUDIO_ENTRY = Regex("^[A-Za-z0-9_-]+\\.(mp3|wav|ogg|m4a)$")
    private val SAFE_ID = Regex("^[A-Za-z0-9_-]+$")

    // ===== 多级目录（包内唯一允许的「带路径」写法）=====
    //
    // 【为什么只开三个顶层目录，而不是任意路径】开放任意子目录等于把
    // 「包内文件树」交给包作者，宿主就再也说不出「这是什么」。只认三个**有
    // 语义**的顶层目录，宿主才能分别对待：assets 进 UI 素材列表、data 进
    // 数据页与升级保值、dict 进词典扫描。语义清楚，才能把「升级不丢数据」
    // 与「素材能列」两件事同时做对——而这正是多级目录存在的理由。
    //
    // 【为什么根目录平铺规则一个不动】17 个已发布包全是平铺的。新规则必须是
    // 旧规则的**超集**，老包一行不改照装，才不用碰 apiVersion 门禁。
    private val NESTED_TOP = setOf("assets", "data", "dict")

    /** 每个顶层目录允许的扩展名。不在表内 → 拒装（不是跳过） */
    private val NESTED_EXT = mapOf(
        "assets" to setOf("png", "jpg", "jpeg", "webp", "gif", "tgs", "mp3", "wav", "ogg", "m4a"),
        "data" to setOf("json", "txt", "csv", "tsv", "md", "lua", "yaml", "yml"),
        "dict" to setOf("txt"),
    )

    /** 全路径长度上限。200 字够表达「assets/表情/分类/名字.png」四层 */
    private const val MAX_NESTED_PATH = 200

    /** 单包条目总数上限：防「几万个空文件」型的解包炸弹 */
    private const val MAX_ENTRIES = 5000

    /** assets/ 下按扩展名分流用的图片集合（含 .tgs 动画贴纸，与根目录口径一致） */
    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "gif")

    /**
     * 一段合法路径名：首字符字母数字下划线短横，其后可含点。
     *
     * 【为什么首字符要单独约束】`..` 与 `.hidden` 都靠它挡下：
     * `..` 首字符是点，直接不匹配。这比「事后查是否含两个点」严密——
     * 后者只能挡写在中间的，`a/../b` 这类要展开后才知道。
     */
    private val PATH_SEGMENT = Regex("^[A-Za-z0-9_-][A-Za-z0-9_.-]*$")

    // 解压体积上限（防 zip 炸弹：压缩比可虚标 entry.size，实际按声明值累计拦截；
    // 大词典插件 53MB 需放行，故上限取宽松值）
    private const val MAX_ENTRY_SIZE = 256L * 1024 * 1024
    private const val MAX_TOTAL_SIZE = 512L * 1024 * 1024

    /**
     * 多级条目判定：合法则返回顶层目录名（assets/data/dict），否则 null。
     *
     * 硬约束（任一不符即 null）：
     *  - 至少 2 段（第一段顶层目录，最后一段文件名），总段数不超过 4；
     *  - 顶层目录在白名单内，扩展名属于该目录允许的集合；
     *  - 每一段都满足 [PATH_SEGMENT]（因此不含两个点、不以点开头、空段也不匹配）；
     *  - 全路径长度不超过 [MAX_NESTED_PATH]。
     *
     * 【为什么不复用根目录那几条正则】`^dict[^/]*\.txt$` 这类是**平铺**语义：
     * 它明确要求名字里没有斜杠。多级条目天然带斜杠，必须另有一套；而且这套
     * 只按扩展名归类、不认业务含义（宿主不知道 assets/表情 是什么）。
     */
    internal fun nestedKind(name: String): String? {
        if (name.length > MAX_NESTED_PATH) return null
        val parts = name.split('/')
        if (parts.size < 2 || parts.size > 4) return null
        val top = parts[0]
        if (top !in NESTED_TOP) return null
        if (parts.any { !PATH_SEGMENT.matches(it) }) return null
        val ext = parts.last().substringAfterLast('.').lowercase()
        if (ext !in (NESTED_EXT[top] ?: return null)) return null
        return top
    }

    /**
     * 多级目录**自身**的条目（zip 里常带 `assets/` 这种目录项）是否放行。
     *
     * 【为什么要单独判】目录项末尾带斜杠，按文件名那套正则会把它当非法条目，
     * 于是「用命令行工具打包」生成的正规 zip 反而装不上。目录项只校验段名
     * 与顶层目录，不校验扩展名（它本来就没有名字尾）。
     */
    internal fun nestedDirAllowed(name: String): Boolean {
        val t = name.trimEnd('/')
        if (t.isEmpty() || t.length > MAX_NESTED_PATH) return false
        val parts = t.split('/')
        if (parts.size > 3) return false
        if (parts[0] !in NESTED_TOP) return false
        return parts.all { PATH_SEGMENT.matches(it) }
    }

    /**
     * 相对路径 → 目标文件，越界即抛，并顺手建好父目录。
     *
     * 【为什么在写盘处再判一次 canonicalPath】正则已经挡过一轮，但正则与
     * 文件系统语义之间的缝（符号链接、大小写折叠）不该靠肉眼保证。落盘是
     * 最后一道，代价只是每个条目一次系统调用。
     */
    internal fun dstOf(root: File, rel: String): File {
        val f = File(root, rel)
        val base = root.canonicalFile.path + File.separator
        require(f.canonicalFile.path.startsWith(base)) { "unsafe path: " + rel }
        f.parentFile?.mkdirs()
        return f
    }

    /**
     * 判断一个 .meng 的三类归属，**只读一个条目**。
     *
     * 【为什么要单独探一次而不是在解压循环里顺便判】解压循环遇到第一个
     * 不认识的条目就会 return「bad entry」——而数据包/主题包的条目本来就
     * 不在白名单里。必须先在外面知道「这是哪一类」，循环里才有依据决定
     * 用哪套规则。只读 pack.json 一个条目，代价可以忽略。
     *
     * 【为什么没有 pack.json 就一律当插件】存量 17 个包一张 pack.json 都没有，
     * 它们必须原封不动照装。这条兜底是整次改造「新规则是旧规则超集」的落点。
     */
    fun peekPackType(file: File): MengPackType = runCatching {
        ZipFile(file).use { zip ->
            val e = zip.getEntry(MENG_PACK_MANIFEST)
            if (e == null) {
                MengPackType.Plugin
            } else {
                val o = JSONObject(zip.getInputStream(e).bufferedReader().use { it.readText() })
                MengPackType.of(o.optString("type", ""))
            }
        }
    }.getOrDefault(MengPackType.Plugin)

    /** 数据包安装分支 */
    private fun installDataPack(file: File, context: Context): InstallResult {
        val meta = runCatching {
            ZipFile(file).use { zip ->
                val e = zip.getEntry(MENG_PACK_MANIFEST) ?: return@use null
                JSONObject(zip.getInputStream(e).bufferedReader().use { it.readText() })
            }
        }.getOrNull() ?: return InstallResult(false, error = "数据包缺少 $MENG_PACK_MANIFEST")
        val id = meta.optString("id", "").trim()
        val parent = meta.optString("parent", "").trim()
        if (id.isEmpty()) return InstallResult(false, error = "数据包 pack.json 缺少 id")
        // 【为什么 parent 必填】数据包的意义就是「给某个插件补数据」，没有归属
        // 它就没有读者。允许空 parent 等于允许在 files/ 里堆一坨没人读的文件。
        if (parent.isEmpty()) {
            return InstallResult(
                false,
                error = "数据包 pack.json 缺少 parent（要挂到哪个插件上）",
            )
        }
        val fmt = meta.optInt("format", 1)
        if (fmt > MENG_PACK_FORMAT) {
            return InstallResult(false, error = "数据包格式 $fmt 高于本机支持的 $MENG_PACK_FORMAT")
        }
        val r = MengDataPack.install(file, context, parent, id, meta.optString("version", ""))
        // 装成功后要让插件列表/面板知道「多了个数据根」：数据包的清单进的是
        // ctx.assets / ctx.files，插件面板下次渲染就会读到，不需要额外刷新钩子。
        return r.copy(pluginName = meta.optString("name", id))
    }

    /** 主题包安装分支 */
    private fun installThemePack(file: File, context: Context): InstallResult {
        val r = MengThemePack.install(file, context)
        return if (r.success) {
            InstallResult(
                success = true,
                pluginId = r.themeName,
                pluginName = r.displayName,
                firstInstall = r.firstInstall,
                newVersionText = r.versionText,
            )
        } else {
            InstallResult(false, error = r.error)
        }
    }

    data class InstallResult(
        val success: Boolean,
        val pluginId: String? = null,
        val version: Int? = null,
        val error: String? = null,
        /** 内容指纹校验结果：命中官方表 → true（包未被修改） */
        val official: Boolean = false,
        /** true = 首次安装（此前无此插件目录）；false = 升级已有插件。用于 UI 区分文案 */
        val firstInstall: Boolean = false,
        /** 插件显示名（manifest.name），安装成功时带出，供导入清单展示 */
        val pluginName: String? = null,
        /** 升级前的旧版本文本（如 "1.3"）；新装为 null。导入清单的 A→B 之 A */
        val oldVersionText: String? = null,
        /** 新版本文本（如 "1.4"）。导入清单的 A→B 之 B */
        val newVersionText: String? = null,
    )

    /** 从文件选择器 Uri 安装 .meng 包（先拷临时文件再解析，避免流式 zip 兼容问题） */
    fun install(uri: Uri, context: Context): InstallResult {
        val tmp = File(context.cacheDir, "meng_${System.currentTimeMillis()}.meng")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return InstallResult(false, error = "unreadable")
            input.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            return installFromFile(tmp, context)
        } catch (e: Exception) {
            return InstallResult(false, error = e.message)
        } finally {
            tmp.delete()
        }
    }

    /** 从本地文件安装（解析 + 校验 + 原子替换） */
    fun installFromFile(file: File, context: Context): InstallResult {
        // ===== 先分流：这个 .meng 是插件、数据包，还是主题包 =====
        //
        // 【为什么分流必须放在最前面】下面那段校验是按**插件**的条目白名单走的：
        // 只认 manifest.json / plugin.js / dict*.txt / assets|data|dict 三类子目录。
        // 数据包的内容是任意格式（插件作者自己定的 .csv/.lua/.db），主题包是
        // `<name>.json` + 两张图——两者都过不了那份白名单，会得到一句
        // "bad entry: xxx" 然后整包被拒。分流做在判定之前，两种新类型才可能装进来。
        val kind = peekPackType(file)
        if (kind == MengPackType.DataPack) return installDataPack(file, context)
        if (kind == MengPackType.Theme) return installThemePack(file, context)

        val manifestJson: String
        val rulesJson: String?
        val pinyinJson: String?
        val pluginJs: String?
        val dataJson: String?
        /** 命令表原文本（可选）。安装期只校验 + 落盘，解析结果由扫描期读回 */
        val commandsJson: String?
        /**
         * 插件自绘图标（包根目录 icon.xml，Android vector）。
         *
         * 【为什么整份读进内存而不是流式落盘】矢量图是几 KB 级的文本，
         * 装进字符串既不占内存，也让「包内到底有没有图」这件事在写入前
         * 就能确证（下面的 if (iconXml != null) 才写文件）。
         * 大块资产（词典、音频、贴纸）才需要 copyBounded 那套流式路径。
         */
        val iconXml: String?
        // 词典分类文件（dict.txt / dict_*.txt）：只标记条目名，不整读进堆（流式拷贝落盘）
        val dictEntries = mutableListOf<String>()
        // 图片资产（贴纸包插件）：png/jpg/webp/gif，流式拷贝落盘
        val imageEntries = mutableListOf<String>()
        // 音频资产（音乐键盘等）：{音色}_{音名}.mp3 平铺在包根目录。
        //
        // 【为什么必须单独收集】以前只收了 dict / image 两类，音频过了白名单校验
        // 却**从来没有写进插件目录**——包安装成功、版本号对、面板也在，但
        // plugin.js 去读 epiano_C4.mp3 时文件不存在，表现就是「提示需要重新导入」。
        val audioEntries = mutableListOf<String>()
        // data/ 下的插件自带数据文件（json/txt/csv/tsv/md/lua/yaml/yml）。
        //
        // 【为什么宿主不归类却要单独收集】这些文件的**内容**宿主一概不解析
        // （是插件的业务数据），但**落盘**必须由宿主负责——插件没有写包内
        // 文件的能力，它只能读。若这里不收，多级目录里的 data/ 会被准入
        // 判定放过、然后静默丢掉，插件读不到自己的模板文件，症状是
        // 「配置项全空」而没有任何报错。
        val dataEntries = mutableListOf<String>()
        try {
            ZipFile(file).use { zip ->
                val e = zip.entries()
                var totalSize = 0L
                // 条目总数：防「几万个空文件」把解包阶段拖死（体积判据对空文件无效）
                var entryCount = 0
                while (e.hasMoreElements()) {
                    val entry = e.nextElement()
                    val name = entry.name
                    if (++entryCount > MAX_ENTRIES) {
                        return InstallResult(false, error = "too many entries (>$MAX_ENTRIES)")
                    }
                    // 三类放行来源，任一命中即过：
                    //   ① 根目录平铺白名单（固定名 + 四条正则）—— 存量 17 个包全靠它；
                    //   ② 多级目录条目（assets/ data/ dict/ 下，见 [nestedKind]）；
                    //   ③ 多级目录自身的目录项（`assets/` 这种，见 [nestedDirAllowed]）。
                    val nested = if (entry.isDirectory) null else nestedKind(name)
                    val allowed = name in ALLOWED_ENTRIES || DICT_ENTRY.matches(name) ||
                        IMAGE_ENTRY.matches(name) || STICKER_ENTRY.matches(name) ||
                        AUDIO_ENTRY.matches(name) ||
                        nested != null || (entry.isDirectory && nestedDirAllowed(name))
                    if (!allowed || name.contains("..") || name.startsWith("/")) {
                        return InstallResult(false, error = "bad entry: $name")
                    }
                    if (!entry.isDirectory) {
                        // zip 炸弹防护：单条目与累计声明体积超限拒装
                        if (entry.size > MAX_ENTRY_SIZE) {
                            return InstallResult(false, error = "entry too large: $name")
                        }
                        totalSize += entry.size
                        if (totalSize > MAX_TOTAL_SIZE) {
                            return InstallResult(false, error = "package too large")
                        }
                    }
                    // 分类收集一律存**相对路径**（根目录条目本身就是名字，两者等价）。
                    // 【为什么统一存路径】落盘时走同一个 [dstOf]，若这里还存裸名字，
                    // 多级条目就会丢掉所在目录、被摊平到根——「资产能分类存放」这件事
                    // 会在最后一步静默失效，且装包过程不报任何错。
                    if (nested != null) {
                        when (nested) {
                            "dict" -> dictEntries.add(name)
                            "assets" -> {
                                val ext = name.substringAfterLast('.').lowercase()
                                if (ext == "tgs" || ext in IMAGE_EXTS) imageEntries.add(name)
                                else audioEntries.add(name)
                            }
                            "data" -> dataEntries.add(name)
                            // nestedKind 只返回这三个值和 null；读到 null 的条目
                            // 不可能进到这个分支，写 else 只为让 when 穷尽。
                            else -> Unit
                        }
                    } else {
                        if (DICT_ENTRY.matches(name)) dictEntries.add(name)
                        if (IMAGE_ENTRY.matches(name) || STICKER_ENTRY.matches(name)) imageEntries.add(name)
                        if (AUDIO_ENTRY.matches(name)) audioEntries.add(name)
                    }
                }
                val mEntry = zip.getEntry(ENTRY_MANIFEST)
                    ?: return InstallResult(false, error = "missing manifest.json")
                manifestJson = zip.getInputStream(mEntry).bufferedReader().use { it.readText() }
                val rEntry = zip.getEntry("rules.json")
                rulesJson = rEntry?.let { zip.getInputStream(it).bufferedReader().use { it.readText() } }
                val pEntry = zip.getEntry("pinyin.json")
                pinyinJson = pEntry?.let { zip.getInputStream(it).bufferedReader().use { it.readText() } }
                val jsEntry = zip.getEntry("plugin.js")
                pluginJs = jsEntry?.let { zip.getInputStream(it).bufferedReader().use { it.readText() } }
                val dEntry = zip.getEntry("data.json")
                dataJson = dEntry?.let { zip.getInputStream(it).bufferedReader().use { it.readText() } }
                // 命令表：整份读进内存（几 KB 的 JSON），安装期就要校验它写得对不对，
                // 否则坏文件会被原样落盘，等到加载时才炸。
                val cEntry = zip.getEntry(PluginCommands.FILE)
                commandsJson = cEntry?.let { e2 ->
                    if (e2.size > MAX_COMMANDS_JSON) null
                    else zip.getInputStream(e2).bufferedReader().use { it.readText() }
                }
                // 自绘图标：同 manifest 一样整份读进来（体积在校验时已按白名单通过，
                // 这里再兜一道 1MB 上限，避免有人把白名单项塞成几 MB 的「图标」）
                val iEntry = zip.getEntry(ENTRY_ICON)
                iconXml = iEntry?.let { e2 ->
                    if (e2.size > MAX_ICON_XML) null
                    else zip.getInputStream(e2).bufferedReader().use { it.readText() }
                }
            }
        } catch (e: Exception) {
            return InstallResult(false, error = "not a valid .meng package")
        }
        val manifest = parseManifest(manifestJson)
            ?: return InstallResult(false, error = "invalid manifest.json")
        // 官方指纹校验：重算包内容指纹比对内置表，命中=官方（未被修改）。
        // 版本号规范：x.x=正式版（查表）；x.x.x=每夜版（不查表，显示第三方，
        // 新版本随发随装、无需更新 APK 的指纹表）。
        val fingerprint = fingerprintOf(file)
        val official = fingerprint != null &&
            OfficialFingerprints.isOfficial(manifest.id, manifest.version, manifest.versionText, fingerprint)
        if (manifest.version < 1) return InstallResult(false, error = "bad version")
        if (manifest.apiVersion > PLUGIN_API_VERSION) {
            return InstallResult(false, error = "apiVersion ${manifest.apiVersion} > host ${PLUGIN_API_VERSION}")
        }
        // 下界：低于 PLUGIN_API_MIN 的包一律拒装。
        //
        // 【为什么下界要等于上界】v5 删掉了旧入口（renderPanel / transform / probe /
        // keySounds / pairRules 不再被调用，也没有回退）。一个 apiVersion=1 的旧包
        // 能装进来，跑起来却必然失效——装载期那道人话校验虽然会拒用，但对用户
        // 来说「装上去了但用不了」比「装不上，理由是版本太旧」难理解得多。
        // 所以这里直接把旧包挡在门外，错误信息说清该怎么办。
        //
        // 【为什么不再接受 0 或负数】那本来就是个错字（作者想写最小的兼容版本，
        // 结果写成 0）。以前只拦上界，`"apiVersion": 0` 能一路装进来并跑起来，
        // 看起来像「最老的版本」，实际是个无效声明。现在归入同一条下界规则。
        if (manifest.apiVersion < PLUGIN_API_MIN) {
            return InstallResult(
                false,
                error = "插件接口版本过旧（apiVersion=${manifest.apiVersion}，" +
                    "本机宿主要求 >= $PLUGIN_API_MIN）。请更新插件包：v$PLUGIN_API_MIN 起" +
                    "插件统一入口改为 meng.invoke(payload)。",
            )
        }
        // 按 type 校验数据文件
        if (manifest.type == "script") {
            if (pluginJs == null || pluginJs.isBlank()) {
                return InstallResult(false, error = "missing plugin.js")
            }
        } else if (manifest.type == "data") {
            when (manifest.action) {
                "annotate" -> if (pinyinJson == null) return InstallResult(false, error = "missing pinyin.json")
                "extract" -> Unit
                else -> if (rulesJson == null) return InstallResult(false, error = "missing rules.json")
            }
        }
        // 拒绝降级
        val dir = File(context.filesDir, "plugins/${manifest.id}")
        // 【内置保护】原生插件随 APK 编译进来，磁盘上那份外部包不得覆盖它。
        // 否则任何人打个同名包就能顶掉内置那份——用户在列表里看到的到底是哪一个
        // 就说不清了。想让位给第三方版本，正确做法是停用内置那个（它仍在列表里，
        // 状态显示为已停用），而不是覆盖它的实现。
        if (PluginHost.isNative(manifest.id)) {
            return InstallResult(
                false,
                pluginId = manifest.id,
                error = "该 id 由宿主内置插件占用，不可被外部包覆盖（如需使用第三方版本请先停用内置插件并更换 id）",
            )
        }
        val existingMf = File(dir, ENTRY_MANIFEST)
        if (existingMf.exists()) {
            val old = parseManifest(existingMf.readText())
            if (old != null && manifest.version < old.version) {
                return InstallResult(false, error = "downgrade blocked: ${old.version} -> ${manifest.version}")
            }
        }
        // 首次安装（目录不存在）→ 默认关闭，用户在插件列表手动开启后才参与管线。
        // 官方/第三方一视同仁：插件能力包括读输入框全文等，首次装机不静默生效。
        val firstInstall = !dir.exists()
        // 旧版本文本：升级时读旧 manifest 带出（导入清单 A→B 的 A）；读不到就退数字版
        val oldVerText = if (!firstInstall) {
            runCatching {
                parseManifest(File(dir, ENTRY_MANIFEST).readText())?.versionText
            }.getOrNull()
        } else null
        // 原子安装：先写临时目录再整体替换
        val tmpDir = File(context.cacheDir, "meng_install_${manifest.id}_${System.currentTimeMillis()}")
        // 【升级保值】整体替换会删掉插件目录里的一切。要搬回的东西分两类：
        //
        //   ① 运行时产物：dict.db（由 dict_*.txt 现建，几万词条要跑十几秒）、
        //      store.json、码图缓存。
        //   ② **用户资产**：logo.png / bgImage.png / 存档位图片。这些是用户
        //      自己从相册选进来、由 ASSET 通道落盘的，包里根本没有，
        //      删了就真的没了——重装一次插件等于把用户配好的外观清零。
        //
        // 【为什么不能只扩白名单字符串】用户资产的文件名由设置项决定
        // （slot1Logo 可能是任意合法图片名），清单里写不全。这里按
        // 「图片扩展名 + 不是本次包内资产」判断：包内资产下面会重新写进去，
        // 不需要搬；其余图片一律当作要保住的东西。
        //
        // 【为什么不能搬清单内资产】manifest.json/plugin.js/rules.json/
        // pinyin.json/data.json/dict*.txt 是包的内容，旧版搬回来会盖掉新版。
        val carryDir = File(context.cacheDir, "meng_carry_${manifest.id}_${System.currentTimeMillis()}")
        //
        // 【为什么同一份产物要列两个路径】运行时产物落在哪，取决于插件把数据
        // 写在根目录还是 data/ 下。老插件（全平铺）在根，新插件可能写进 data/。
        // 两个都列，搬的时候「存在才搬」，不存在的路径自然跳过——这比「先读
        // manifest 判断布局」稳，因为布局是运行期写出来的，manifest 里没有。
        val runtimeArtifacts = listOf(
            "dict.db", "dict.db-wal", "dict.db-shm", "store.json",
            "data/dict.db", "data/dict.db-wal", "data/dict.db-shm", "data/store.json",
            // 同步指纹（RimeLuaDict.FINGERPRINT_FILE）。
            // 【为什么必须一起搬】它记录「上次转换时源文件的内容哈希」，
            // 是「App 升级重写同一份资源 ≠ 数据变了」这一判定的唯一依据。
            // 若不搬，升级后指纹消失 → 所有声明退回「首次同步」→ 重转四份
            // dict_*.txt → dict.db 全量重建。那正是本次要修的病。
            "dictsync.json",
            "data/dictsync.json",
        )
        // dict_*.txt 也算运行时产物，必须和 dict.db / dictsync.json 同生共死。
        //
        // 【为什么不能只搬 db】三者是一套：dict_*.txt 是源文件转换的产物，
        // dict.db 是 txt 建出来的索引，dictsync.json 记录「这份 txt 对应哪个源版本」。
        // 只搬其一就会被另一处的前提判据卡死：
        //   · 只搬 db 不搬 txt → ensureDictDb 第一句 `if (dictFiles.isEmpty()) return null`，
        //     名单来自 refreshDictFiles 扫目录，txt 没了直接返回 null，满库的 db 轮不到打开；
        //   · 指纹还在、源文件又没变 → syncDeclared 的快路径判定「不用转」，产物永不重建。
        // 两条撞在一起就是「面板永远没有取到数据，重开也没用」。
        //
        // 按正则收而不写死名字：文件名由插件自己声明（dict_car / dict_person …），
        // 枚举不全会漏。包里自带的 dict*.txt 会在解压时覆盖同名文件，搬回来不会盖掉新版。
        // dict_*.txt 分两类，升级保值语义完全不同：
        //
        //  ① 转换产物（RimeLuaDict 从 rime 资源转出的 dict_car.txt 等）：
        //     包里没有，不搬回就永久丢失——必须保值。判据是 dictsync.json
        //     里登记了它（键 = 产物文件名），登记即「本机生成过」的事实。
        //  ② 包内容（smart-dict 这类插件，词库本身就是包的一部分）：
        //     新包刚写进目录，旧文件搬回会以 copyTo(overwrite=true)
        //     【覆盖掉新版的干净词库】。曾经只按文件名 regex 判「是 dict_*.txt
        //     就搬」，用户装了修好词库的新插件包，装完仍是坏数据——
        //     「装了没生效」最难排查：包是干净的、代码是对的、机器上是旧的。
        //     判据收紧为「指纹登记过才算产物」，未登记的 dict_*.txt 视为包内容，
        //     让新包覆盖，不保值。
        val syncFile = File(dir, "dictsync.json")
        val registeredOutputs = runCatching {
            if (syncFile.isFile) {
                val o = org.json.JSONObject(syncFile.readText(Charsets.UTF_8))
                val keys = HashSet<String>()
                val it = o.keys()
                while (it.hasNext()) keys.add(it.next())
                keys
            } else emptySet()
        }.getOrDefault(emptySet())
        // 词典产物在两个位置扫：包根目录（老布局）与 dict/ 子目录（新布局）。
        //
        // 【为什么保值名单要存相对路径】dictsync.json 里登记的键是**产物文件名**
        // （RimeLuaDict 写入时用的 name）。若产物落在 dict/ 下，只按名字拼
        // File(dir, name) 会找不到文件 → 不保值 → 升级后指纹还在、txt 没了，
        // 表现为「面板永远空白且重建不了」，就是这条链最怕的那种状态。
        // 这里把「目录 + 文件名」拼成相对路径登记，搬回时再按路径还原。
        val runtimeDictFiles = ArrayList<String>()
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && DICT_ENTRY.matches(f.name) && f.name in registeredOutputs) {
                    runtimeDictFiles.add(f.name)
                }
            }
            val dictSub = File(dir, "dict")
            dictSub.listFiles()?.forEach { f ->
                if (f.isFile && f.name in registeredOutputs) {
                    runtimeDictFiles.add("dict/" + f.name)
                }
            }
        }
        // 包内图片资产（贴纸包）：这些属于包内容，不搬
        val packagedImages = imageEntries.toSet()
        val carried = ArrayList<String>()
        if (!firstInstall) {
            runCatching {
                // 运行时产物：固定白名单 + 插件声明的 dict_*.txt
                for (name in runtimeArtifacts + runtimeDictFiles) {
                    val src = File(dir, name)
                    if (!src.isFile) continue
                    // 原名里可能带 `data/` 前缀：carryDir 要还原同一层次，
                    // 否则三份同名产物（根 store.json 与 data/store.json）会互相覆盖，
                    // 升级后只剩一份，另一份消失得毫无痕迹。
                    val dst = dstOf(carryDir, name)
                    if (src.renameTo(dst)) {
                        carried.add(name)
                    } else {
                        // 跨分区/文件被占用时退化为拷贝
                        runCatching {
                            src.copyTo(dst, overwrite = true)
                            carried.add(name)
                        }
                    }
                }
                // 用户资产：由 ASSET 通道导入的图片（logo / 背景 / 存档位）。
                //
                // 【不搬 code_*.png】码图是「派生缓存」：内容与样式一变就重画，
                // 哈希里也不含宿主版本号。搬回旧图反而危险——新版渲染改了
                // （比如刚加的码下文字），旧文件名却可能撞上，面板上就会看到
                // 一张「没印字」的旧图，像是改动没生效。宁可让它重画一次。
                dir.listFiles()?.forEach { f ->
                    if (!f.isFile) return@forEach
                    val n = f.name
                    if (n in packagedImages) return@forEach
                    // code_*.png 虽然是合法图片名，但它是派生缓存，单独排掉。
                    // 不能指望 IMAGE_ENTRY 拦它：这个名字（code_ + hex + _ + 高度）
                    // 完全符合该正则，只按扩展名判会把它当用户资产搬回去。
                    if (n.startsWith("code_")) return@forEach
                    if (!IMAGE_ENTRY.matches(n)) return@forEach
                    carryDir.mkdirs()
                    if (f.renameTo(File(carryDir, n))) {
                        carried.add(n)
                    } else {
                        runCatching {
                            f.copyTo(File(carryDir, n), overwrite = true)
                            carried.add(n)
                        }
                    }
                }
            }
        }
        // 搬迁失败不影响升级本身：大不了缓存重建一次，比升级失败好。
        try {
            tmpDir.mkdirs()
            File(tmpDir, ENTRY_MANIFEST).writeText(manifestJson)
            if (rulesJson != null) File(tmpDir, "rules.json").writeText(rulesJson)
            if (pinyinJson != null) File(tmpDir, "pinyin.json").writeText(pinyinJson)
            if (pluginJs != null) File(tmpDir, "plugin.js").writeText(pluginJs)
            if (dataJson != null) File(tmpDir, "data.json").writeText(dataJson)
            // 命令表属包内容：新包不带就随目录替换一起消失（正确的，包内容即真相）
            if (commandsJson != null) File(tmpDir, PluginCommands.FILE).writeText(commandsJson)
            // 自绘图标（可选）：与 manifest 一起进临时目录。
            // 【升级语义】新包不带 icon.xml → 旧图随目录整体替换一起消失，
            // 插件自动退回 manifest.icon 的内置图。这是对的：包内容即真相，
            // 否则「撤掉自绘图」反而需要用户手动清理文件。
            if (iconXml != null) File(tmpDir, ENTRY_ICON).writeText(iconXml)
            // 三张清单合并成一次 zip 遍历。
            //
            // 【为什么合并】原来是三个独立的 ZipFile(file).use 块，各扫一遍。
            // 词库类插件有几十个条目，三次打开同一个 zip 只是浪费；更重要的是
            // 现在清单里存的是**相对路径**（可能带 assets/ 前缀），三段代码要
            // 完全一致地走 dstOf，分开写迟早有一处漏掉 mkdirs。
            //
            // 【为什么走 dstOf 而不是 File(tmpDir, name)】`File(root, "assets/a/b.png")`
            // 本身能拼出正确路径，但不会建父目录 —— 父目录不存在时 outputStream()
            // 直接抛 FileNotFoundException，表现出来是「装包失败」而错误信息只有
            // 一个文件名，完全看不出多级目录才是原因。dstOf 顺手 mkdirs 并做越界校验。
            val allAssets = dictEntries + imageEntries + audioEntries
            if (allAssets.isNotEmpty()) {
                ZipFile(file).use { zip ->
                    for (name in allAssets) {
                        val zipEntry = zip.getEntry(name) ?: continue
                        zip.getInputStream(zipEntry).use { input ->
                            dstOf(tmpDir, name).outputStream().use { output ->
                                copyBounded(input, output)
                            }
                        }
                    }
                }
            }
            // data/ 下插件自带的数据文件（json/txt/csv/lua…）也要落盘。
            // 【为什么要单独一段】上面三张清单只收「宿主认得的资产」（图片/音频/词典），
            // data/ 的内容宿主不解析、也不归类，但**必须原样写进插件目录**，
            // 否则插件按相对路径读 data/xxx.json 时文件不存在——而宿主这边
            // 一句错都不报（它只是「不认识这个文件」，不是「这个文件有问题」）。
            if (dataEntries.isNotEmpty()) {
                ZipFile(file).use { zip ->
                    for (name in dataEntries) {
                        val dEntry = zip.getEntry(name) ?: continue
                        zip.getInputStream(dEntry).use { input ->
                            dstOf(tmpDir, name).outputStream().use { output ->
                                copyBounded(input, output)
                            }
                        }
                    }
                }
            }
            dir.parentFile?.mkdirs()
            dir.deleteRecursively()
            if (!tmpDir.renameTo(dir)) {
                dir.mkdirs()
                File(tmpDir, ENTRY_MANIFEST).copyTo(File(dir, ENTRY_MANIFEST), overwrite = true)
                if (rulesJson != null) {
                    File(tmpDir, "rules.json").copyTo(File(dir, "rules.json"), overwrite = true)
                }
                if (pinyinJson != null) {
                    File(tmpDir, "pinyin.json").copyTo(File(dir, "pinyin.json"), overwrite = true)
                }
                if (pluginJs != null) {
                    File(tmpDir, "plugin.js").copyTo(File(dir, "plugin.js"), overwrite = true)
                }
                if (dataJson != null) {
                    File(tmpDir, "data.json").copyTo(File(dir, "data.json"), overwrite = true)
                }
                if (commandsJson != null) {
                    File(tmpDir, PluginCommands.FILE)
                        .copyTo(File(dir, PluginCommands.FILE), overwrite = true)
                }
                if (iconXml != null) {
                    File(tmpDir, ENTRY_ICON).copyTo(File(dir, ENTRY_ICON), overwrite = true)
                }
                // 资产与 data/ 同样按相对路径搬（父目录由 dstOf 建好）。
                // 这一段是 renameTo 失败时的兜底（跨分区/被占用），漏掉任何一个清单
                // 都会让那条路径下的文件凭空消失，且只在「rename 恰好失败」时才复现。
                for (name in dictEntries + imageEntries + audioEntries + dataEntries) {
                    val srcF = File(tmpDir, name)
                    if (!srcF.isFile) continue
                    srcF.copyTo(dstOf(dir, name), overwrite = true)
                }
            }
        } catch (e: Exception) {
            return InstallResult(false, error = e.message)
        } finally {
            // 搬回运行时产物（dict.db 及 SQLite 的 -wal/-shm）。
            // 目录此时已是新版，搬回的只是缓存文件——若其内容比新词条旧，
            // ScriptPlugin.ensureDictDb 里的 lastModified 比较会让它自动失效重建，
            // 所以这里不需要判断版本。
            runCatching {
                if (carried.isNotEmpty()) {
                    for (name in carried) {
                        val src = File(carryDir, name)
                        if (!src.isFile) continue
                        // 目标目录此时是**新版**包刚解出来的，data/ 可能根本不存在
                        // （新版去掉了那个子目录）。dstOf 顺手 mkdirs，否则 renameTo
                        // 会因父目录缺失而失败，接着 copyTo 抛 FileNotFoundException
                        // ——整段被 runCatching 吞掉，用户看到的是「升级成功但数据没了」。
                        val dst = dstOf(dir, name)
                        if (!src.renameTo(dst)) {
                            runCatching { src.copyTo(dst, overwrite = true) }
                        }
                    }
                }
                carryDir.deleteRecursively()
            }
            tmpDir.deleteRecursively()
        }
        if (firstInstall) {
            // 首次安装：写 enabled=false，管线/面板在用户手动开启前不生效
            PluginHost.markNewInstall(manifest.id)
        }
        return InstallResult(
            true,
            pluginId = manifest.id,
            version = manifest.version,
            official = official,
            firstInstall = firstInstall,
            pluginName = manifest.name,
            oldVersionText = oldVerText?.takeIf { it.isNotEmpty() },
            newVersionText = manifest.versionText.takeIf { it.isNotEmpty() }
                ?: manifest.version.toString(),
        )
    }

    /**
     * 流式拷贝并按实际字节数封顶（防 zip 炸弹虚报：中央目录的 entry.size 可伪造，
     * 此处以真实读到的字节计数，超上限即抛异常终止安装，已写的临时目录由调用方清理）。
     */
    private fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream) {
        val buf = ByteArray(64 * 1024)
        var written = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            written += n
            if (written > MAX_ENTRY_SIZE) throw java.io.IOException("entry too large (actual)")
            output.write(buf, 0, n)
        }
    }

    /**
     * 包内容指纹（与 scripts/meng_pack.py 完全一致）：
     * zip 条目按名字典序，每条 "name:sha256hex(content)\n" 拼接成字符串，
     * 整体字符串 UTF-8 字节的 sha256（hex）。与压缩参数/时间戳无关；读包失败返回 null。
     */
    fun fingerprintOf(file: File): String? = runCatching {
        val sb = StringBuilder()
        ZipFile(file).use { zip ->
            val names = zip.entries().asSequence()
                .filter { !it.isDirectory }
                .map { it.name }
                .sorted()
                .toList()
            for (name in names) {
                val entryMd = java.security.MessageDigest.getInstance("SHA-256")
                val entry = zip.getEntry(name) ?: continue
                zip.getInputStream(entry).use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        entryMd.update(buf, 0, n)
                    }
                }
                sb.append(name).append(':')
                    .append(entryMd.digest().joinToString("") { "%02x".format(it) })
                    .append('\n')
            }
        }
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.digest(sb.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /**
     * 解析插件版本号：支持整数（7）与多段点分字符串（"1.1.111"）两种写法。
     * 多段版本编码为 int：每段最多 3 位十进制，不足 3 段左对齐补零（权重递减）：
     *   "1.1.111" → 1*10^6 + 1*10^3 + 111 = 1001111
     *   "1.2"     → 1*10^6 + 2*10^3 + 0   = 1002000
     *   纯整数 → 原值。
     * 段数超 3、段值超 999、负数或解析失败 → null（调用方拒绝安装）。
     * 比较规则：编码值大小即版本新旧（高位段权重高）。
     */
    fun parsePluginVersion(raw: String?): Int? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty()) return null
        s.toIntOrNull()?.let { return it.takeIf { v -> v >= 1 } }
        val segs = s.split('.', '-', '+')
            .map { it.trim() }
        if (segs.isEmpty() || segs.size > 3 || segs.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
        val nums = segs.map { it.toInt() }
        if (nums.any { it > 999 } || nums[0] == 0 && nums.size > 1) return null
        var code = 0
        for (i in 0 until 3) {
            code = code * 1000 + nums.getOrElse(i) { 0 }
        }
        return code.takeIf { it >= 1 }
    }

    fun parseManifest(json: String): PluginManifest? = runCatching {
        val o = JSONObject(json)
        val id = o.getString("id")
        if (!SAFE_ID.matches(id)) return null
        // version 支持整数（7）或多段字符串（"1.1.111"）；解析失败视为非法 manifest
        val rawVer = if (o.has("version")) {
            val v = o.get("version")
            if (v is Number) v.toString() else v.toString()
        } else null
        val verInt = parsePluginVersion(rawVer) ?: return null
        val verText = rawVer?.trim().orEmpty()
        PluginManifest(
            id = id,
            name = o.optString("name", id),
            version = verInt,
            versionText = verText,
            apiVersion = o.optInt("apiVersion", 1),
            priority = o.optInt("priority", 100),
            type = o.optString("type", "data"),
            hooks = if (o.has("hooks")) {
                o.optJSONArray("hooks")?.let { arr ->
                    buildList {
                        for (i in 0 until arr.length()) {
                            PluginHook.entries.firstOrNull { it.name.equals(arr.getString(i), true) }
                                ?.let { add(it) }
                        }
                    }
                } ?: listOf(PluginHook.PasteTransform)
            } else {
                // 未显式声明 hooks 时保持向后兼容：默认粘贴变换
                listOf(PluginHook.PasteTransform)
            },
            action = o.optString("action", "clean"),
            ui = o.optString("ui", "frame"),
            menus = o.optJSONArray("menus")?.let { arr ->
                buildList {
                    for (i in 0 until arr.length()) {
                        val mo = arr.optJSONObject(i) ?: continue
                        val mid = mo.optString("id")
                        if (mid.isEmpty()) continue
                        add(
                            PluginMenu(
                                id = mid,
                                title = mo.optString("title", mid),
                                type = mo.optString("type", "text"),
                                // ⚠️ optString(key, null) 在键缺失时返回 null，再调 .ifEmpty{} 会 NPE。
                                // 因此 fallback 用 ""，空串交给 ifEmpty 归一为 null（可选字段）。
                                editType = mo.optString("editType", "").ifEmpty { null },
                                editorTitle = mo.optString("editorTitle", "").ifEmpty { null },
                                hint = mo.optString("hint", "").ifEmpty { null },
                                defaultValue = mo.optBoolean("defaultValue", false),
                            )
                        )
                    }
                }
            } ?: emptyList(),
            settings = o.optJSONArray("settings")?.let { arr ->
                buildList {
                    for (i in 0 until arr.length()) {
                        val so = arr.optJSONObject(i) ?: continue
                        val key = so.optString("key")
                        if (key.isEmpty()) continue
                        add(
                            PluginSetting(
                                key = key,
                                label = so.optString("label", key),
                                type = so.optString("type", "switch"),
                                // number 型的区间：缺省为 null（不限制）。
                                // 用 has() 判断而不是 optDouble 默认值，才能区分「没写」和「写了 0」。
                                min = if (so.has("min")) so.optDouble("min") else null,
                                max = if (so.has("max")) so.optDouble("max") else null,
                                step = if (so.has("step")) so.optDouble("step") else null,
                                float = so.optBoolean("float", false),
                                options = so.optJSONArray("options")?.let { oa ->
                                    buildList {
                                        for (j in 0 until oa.length()) add(oa.getString(j))
                                    }
                                } ?: emptyList(),
                                defaultValue = so.optString("defaultValue", "false"),
                                quick = so.optBoolean("quick", false),
                                // 分组：留空 → 设置页归入「基础设置」
                                group = so.optString("group", ""),
                                // 说明：label 说是什么，hint 说什么时候该改
                                hint = so.optString("hint", ""),
                                // 密钥类：摘要遮罩、编辑框密文
                                secret = so.optBoolean("secret", false),
                                // 提示词类：多行编辑
                                multiline = so.optBoolean("multiline", false),
                                // 多条目配置的字段构成（type="profiles" 时用）
                                fields = so.optJSONArray("fields")?.let { fa ->
                                    buildList {
                                        for (j in 0 until fa.length()) {
                                            val fo = fa.optJSONObject(j) ?: continue
                                            val fk = fo.optString("key")
                                            if (fk.isEmpty()) continue
                                            add(
                                                PluginSettingField(
                                                    key = fk,
                                                    label = fo.optString("label", fk),
                                                    type = fo.optString("type", "text"),
                                                    options = fo.optJSONArray("options")?.let { oa ->
                                                        buildList {
                                                            for (m in 0 until oa.length()) add(oa.getString(m))
                                                        }
                                                    } ?: emptyList(),
                                                    defaultValue = fo.optString("defaultValue", ""),
                                                )
                                            )
                                        }
                                    }
                                } ?: emptyList(),
                                // 动态选项来源（type="dynamic" 时用）：点开设置项现拉列表
                                optionsFrom = so.optJSONObject("optionsFrom")?.let { oo ->
                                    val u = oo.optString("url", "")
                                    if (u.isEmpty()) null else PluginOptionSource(
                                        // 归属插件：联网权限与审计日志都以它为准
                                        pluginId = id,
                                        url = u,
                                        headers = oo.optJSONObject("headers")?.let { ho ->
                                            buildMap {
                                                val it = ho.keys()
                                                while (it.hasNext()) {
                                                    val k = it.next()
                                                    put(k, ho.optString(k, ""))
                                                }
                                            }
                                        } ?: emptyMap(),
                                        list = oo.optString("list", ""),
                                        valueField = oo.optString("valueField", ""),
                                        labelField = oo.optString("labelField", ""),
                                        labelFallbackField = oo.optString("labelFallbackField", ""),
                                        timeoutMs = oo.optLong("timeoutMs", 10_000L)
                                            .coerceIn(1_000L, 60_000L),
                                    )
                                },
                                // type="action" 的动作名（宿主定义的白名单）
                                doAction = so.optString("action", ""),
                            )
                        )
                    }
                }
            } ?: emptyList(),
            icon = o.optString("icon").ifEmpty { null },
            // 图标是否跟随主题上色（默认 true）。插件自绘多色图标要关掉，
            // 否则会被 setTint 抹成单色剪影。
            iconTint = o.optBoolean("iconTint", true),
            // 接管的引擎条目：statusAreaHide:["context_reorder","abbrev"] →
            // 「更多」面板里这些 fcitx action 隐去（插件面板已收纳同一批开关）。
            // 只收字符串，去掉空白与空项；通配规则由 StatusAreaOrder 解释，宿主这里不校验。
            statusAreaHide = o.optJSONArray("statusAreaHide")?.let { arr ->
                buildList {
                    for (i in 0 until arr.length()) {
                        val pat = arr.optString(i, "").trim()
                        if (pat.isNotEmpty()) add(pat)
                    }
                }
            } ?: emptyList(),
            // ⚠️ commands 不再从 manifest 读：命令已独立成插件目录下的 commands.json。
            // 见 [PluginCommands.parse]（文件名 [PluginCommands.FILE]）。
            // 这里固定给空列表，由 PluginHost 扫描时用 parse 的结果覆盖（copy）。
            // 【为什么不在 parseManifest 里塞文件 IO】parseManifest 的入参是一段 JSON
            // 字符串，它不知道插件目录在哪；安装期（zip 还没解开）与运行期（已落盘）
            // 两种情况都调它，塞 IO 进去会让「解析声明」和「读文件」两件事耦在一起。
            commands = emptyList(),
            // 词典能力声明：dict:{"defSearch":true} → 释义列纳入宿主搜索（通用能力，插件自声明）
            dictDefSearch = o.optJSONObject("dict")?.optBoolean("defSearch", false) ?: false,
            // 面板一次查询条数上限：dict:{"panelMax":200} → 覆盖默认 60（夹在 1..500）
            dictPanelMax = o.optJSONObject("dict")?.let { d ->
                if (d.has("panelMax")) d.optInt("panelMax", 60).coerceIn(1, 500) else 60
            } ?: 60,
            // 联网能力声明：net:{"enabled":true,"timeoutMs":15000} → 宿主转发 HTTP（插件全权配置）
            netEnabled = o.optJSONObject("net")?.optBoolean("enabled", true) ?: false,
            netTimeoutMs = o.optJSONObject("net")?.let { n ->
                if (n.has("timeoutMs")) n.optLong("timeoutMs", 0L) else null
            },
            // 短链展开声明：shortLink:true → 粘贴前把 t.cn/b23.tv 这类短链换成真实地址。
            // 【为什么要一个开关而不是发现短链就展开】展开要发一次 HTTP，属于「会对外
            // 发起网络请求」的行为。默认不做，只有插件明确声明时才做——用户的粘贴内容
            // 不该因为装了输入法就被静默地上报给某个短链服务。
            // 也接受 shortLink:{"enabled":true} 的对象写法，与 net/dict 的声明风格一致。
            shortLink = when (val sl = o.opt("shortLink")) {
                is Boolean -> sl
                is JSONObject -> sl.optBoolean("enabled", false)
                else -> false
            },
            // 语音合成源声明：tts:true → 宿主朗读时可把本插件列为「合成通道」候选。
            // 对象写法 {"enabled":true} 与 net/dict/shortLink 一致。
            // 【为什么插件只是「被列为候选」而不是自己注册】谁可选由宿主列举，
            // 插件只声明「我有这个能力」，不掌握「我是否正在被用」——那是用户的选择。
            tts = when (val tv = o.opt("tts")) {
                is Boolean -> tv
                is JSONObject -> tv.optBoolean("enabled", false)
                else -> false
            },
            // Lua 数据同步声明：rimeLua:[{from,prefix,out,...}] → 宿主开面板前自动搬运。
            // 缺失/空数组 = 不需要同步（普通插件不受影响）。
            rimeLua = o.optJSONArray("rimeLua")?.let { arr ->
                buildList {
                    for (i in 0 until arr.length()) {
                        val so = arr.optJSONObject(i) ?: continue
                        val from = so.optString("from").trim()
                        if (from.isEmpty()) continue
                        add(
                            RimeLuaDict.Spec(
                                from = from,
                                prefix = so.optString("prefix", ""),
                                out = so.optString("out", "dict_lua.txt").ifEmpty { "dict_lua.txt" },
                                reverse = so.optBoolean("reverse", true),
                                merge = so.optBoolean("merge", true),
                                autoOrient = so.optBoolean("autoOrient", false),
                                catalog = so.optString("catalog", ""),
                            )
                        )
                    }
                }
            } ?: emptyList(),
        )
    }.getOrNull()
}