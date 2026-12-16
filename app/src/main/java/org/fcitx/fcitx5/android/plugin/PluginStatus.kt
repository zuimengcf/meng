/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

/**
 * 插件 Manifest 与状态机。
 */

data class PluginManifest(
    /** 全局唯一 id（"url-purifier"），冲突拒载 */
    val id: String,
    val name: String,
    val version: Int,
    /** 版本号原始字符串（插件 manifest 里写的，如 "1.1.111"）；纯数字时与 version 数值一致 */
    val versionText: String = "",
    /** 当前插件 API 版本；高于宿主支持版本 → Incompatible 拒载（不崩溃） */
    val apiVersion: Int = 1,
    /** 越大越先执行；相同按注册序。内建建议 100 档 */
    val priority: Int = 100,
    val hooks: List<PluginHook> = listOf(PluginHook.PasteTransform),
    /** 插件类型：data=规则/数据插件（.meng 包内 rules.json，一期）；script=脚本（二期 QuickJS）；code=原生（三期） */
    val type: String = "data",
    /** 粘贴变换动作：clean=URL净化（默认）；extract=链接提取；annotate=拼音标注；panel=自绘面板 */
    val action: String = "clean",
    /**
     * 面板渲染方式（仅 action=panel 有效）：
     * "frame" = 宿主统一基础组件（label/grid/tabs），默认，所有面板通用；
     * "free"  = 完全自由绘制，需另行申请许可（本轮不开放，宿主直接拒绝渲染）。
     *
     * ⚠️ panel 型插件应显式声明 hooks:[]（而非 PasteTransform），
     * 否则会被粘贴管线当成粘贴变换插件去执行 onPaste ——
     * 若坚持默认 PasteTransform，脚本实现必须实现 transform 并返回原文。
     */
    val ui: String = "frame",
    /** 插件注册的菜单项（详情页展示）：如自定义规则列表 */
    val menus: List<PluginMenu> = emptyList(),
    /** 插件自定义设置项（详情页展示+宿主存储，运行时注入插件逻辑） */
    val settings: List<PluginSetting> = emptyList(),
    /**
     * 插件图标（可选），两种来源，按优先级：
     *
     *   ① **插件自带**：包里放一个 `icon.xml`（Android vector，与宿主内置同格式），
     *      宿主装到 files/plugins/<id>/icon.xml，显示时优先用它。
     *      【为什么要有】图标是插件自己的表达，不该由宿主维护一张对照表——
     *      否则每个插件想换张图，都得等宿主发版。有这一条后，插件完全自给。
     *      ⚠️ 需要 apiVersion >= 5：apiVersion 4 的宿主包内白名单没有 icon.xml，
     *      会把整包判为 "bad entry" 拒装。声明 5 才能让旧宿主报出可读的原因。
     *   ② **宿主内置名**：宿主 res/drawable/ic_baseline_<名字>_24 的资源名片段
     *      （如 "translate"、"qr_code"）。未声明或名字不存在 → 回退默认扩展图标。
     *
     * 解析链路见 org.fcitx.fcitx5.android.ui.main.PluginIcons。
     */
    val icon: String? = null,
    /**
     * 是否允许宿主给插件图标上色（默认 true）。
     *
     * 【为什么需要这个开关】「更多」面板与插件列表都把图标 setTint 成当前主题色，
     * 这样深浅色主题下都看得见、启用状态也能靠颜色区分。但**插件自绘的图标
     * 往往是多色的**（品牌色、渐变、双色人脸……），一刀切成单色等于把它画的东西
     * 全抹掉——用户看到的是一坨纯色剪影，还以为自己画错了。
     * 声明 iconTint:false 后宿主原样显示自带图（仍会回退到内置名解析）；
     * 代价是这个插件在面板里不随主题变色，需要插件自己保证两种主题下都清楚。
     *
     * 【对内插图无效】没有自带图时，显示的仍是宿主内置单色矢量，
     * 那种图不上色在深色主题下就是一块黑，所以内置图永远按主题上色。
     */
    val iconTint: Boolean = true,
    /** 词典能力声明（仅带 dict_*.txt 的插件有效，如本地词典）：
     *   defSearch = true → 宿主搜索时把释义列也纳入匹配（输入释义关键词反查词条）。
     * 宿主只提供通用能力，具体搜索行为由各插件自行声明，避免宿主写死业务逻辑。
     */
    val dictDefSearch: Boolean = false,
    /**
     * 面板词典查询一次最多返回多少条（`ctx.results` 的上限），默认 60。
     *
     * 【为什么要有】60 是按「车牌一个省的号段 24 条、省列表 31 条」估的。
     * 但化学元素有 119 条、且元素名首字两两不同，没法像车牌那样按首字分层，
     * 只能一次列全 —— 60 会把 59 个元素直接砍掉，用户看不到还不会报错。
     * 由插件在 manifest 里按需声明（dict:{"panelMax":200}），宿主只夹取上限。
     */
    val dictPanelMax: Int = 60,
    /**
     * 联网能力声明：true = 该插件可经宿主转发 HTTP 请求（见 NetForwarder）。
     * 未声明（false）→ 插件面板返回的 net 指令一律忽略，按普通模型渲染（安全默认）。
     * 请求 URL/头/体完全由插件脚本与插件自己的 settings 构造，宿主只转发不解析。
     * net 对象可含 timeoutMs（单请求超时毫秒，默认 15s，上限 60s）。
     */
    val netEnabled: Boolean = false,
    /** 单请求超时（毫秒）；null/<=0 = 用 NetForwarder 默认值，超过上限则夹取 */
    val netTimeoutMs: Long? = null,
    /**
     * 插件在 manifest 里声明的「Lua 数据 → 词典」同步规则（键名 `rimeLua`）。
     *
     * 宿主侧格式（JSON 数组，每项一个对象）：
     *   [{"from":"data/tips_show.txt","prefix":"车牌：","out":"dict_car.txt",
     *     "autoOrient":true,"catalog":"__cat_"}]
     *
     * 【为什么放在 manifest 而不是插件脚本里】manifest 在安装时被解析成
     * [PluginManifest]，宿主在读插件之前就知道「这个插件要哪几份数据、怎么切」，
     * 于是能在**打开面板之前**把数据同步好（[RimeLuaDict.syncDeclared]）。
     * 插件脚本自己没法在渲染前做这件事：它没有文件系统 API，
     * 而 LUADICT 通道是「点一下才跑一次」——那就变成依赖用户手动点了。
     */
    val rimeLua: List<RimeLuaDict.Spec> = emptyList(),
    /**
     * 声明「粘贴前先把短链展开成真实地址」。
     *
     * 【为什么由插件声明，而实现放在宿主】短链展开必须发一次 HTTP 只读 Location，
     * 而 QuickJS 脚本层没有网络能力（联网只能靠 net 指令，只有面板/probe 两条路径
     * 会处理），粘贴管线是 100ms 级的同步链，塞不进一次往返。所以宿主做实现
     * （[ShortLinkResolver]），插件只声明「我要这个能力」——宿主不认识任何插件 id。
     *
     * 【开关语义】展开只在插件处于 Enabled 时生效：用户关掉插件，短链就不再被改写，
     * 与它其它能力一起停用。安全底线（只跟一跳、只改文本不访问目标、域名白名单）
     * 写在 [ShortLinkResolver] 里，插件无法绕过。
     */
    val shortLink: Boolean = false,
    /**
     * 「更多」面板里由本插件接管、要在外面隐去的引擎条目。
     *
     * 【为什么需要】万象这类方案会把 schema 的 switches（上下文重排、简码、
     * 注释三态、简繁、字符集……）交给 fcitx 注册成 status action，于是「更多」
     * 面板里凭空多出十几条引擎条目；而插件面板里的「方案开关」页列的正是
     * 同一批 action（ctx.actions 与「更多」面板同源）。两处都画 = 同一个开关
     * 出现在两个地方，用户无从判断该点哪个，也分不清哪一处才是当前状态。
     *
     * 【为什么由插件声明而不是宿主写死】宿主不认识 wanxiang / context_reorder
     * 这些名字——那属于万象的 schema。谁接管、接管哪些，只有插件自己知道；
     * 宿主只提供「按注册名匹配并隐藏」这一个通用能力。
     *
     * 匹配规则（对 action.name，即 registerAction 的注册名，例如
     * fcitx-rime-wanxiang-context_reorder），大小写不敏感：
     *   - 含 "*" → 通配（"*" 匹配任意长，"fcitx-rime-wanxiang*" 覆盖该方案全部条目）
     *   - 不含 "*" → 全等，或按 "-<pattern>" 后缀匹配（因此可直接写 "context_reorder"）
     * 只在插件处于 Enabled 状态时生效：插件被停用/不兼容时条目自动回到「更多」面板，
     * 不会出现「两处都找不到」的悬空状态。
     */
    val statusAreaHide: List<String> = emptyList(),

    /**
     * 本插件接管的命令名（`.calc` `/天气` `。dw` 里的那一段），如 `["calc","c"]`。
     *
     * 【为什么命令名由插件声明，而不是宿主内置一张表】宿主不认识 `calc` `weather` `dw`
     * ——那是插件自己的业务。插件换一套别名、加一个新命令，都不该等宿主发版。
     * 宿主只做三件通用的事：剥前缀、切参数、按声明匹配到插件
     * （[CommandRouter]），然后**把剥干净的参数交给插件**——插件拿到的
     * `ctx.cmd` / `ctx.arg` / `ctx.argv` 里不含 `.` 也不含命令名。
     *
     * 【为什么宿主剥而不是插件剥】沙箱里没有 `require`，公共切分函数没法共享，
     * 每个插件各写一遍的结果就是同一句 `.天气 北京` 在不同插件里行为不同
     * （`.天气北京` 支不支持、全角空格算不算分隔符）。这类差异对用户是纯粹的困惑，
     * 所以规则只能有一份，且在宿主。
     *
     * 匹配对整个词做大小写不敏感的全等比较，不做前缀匹配 —— `.calc2` 不该命中 `calc`。
     * 多个插件声明同一别名时按「声明了更长别名的优先」，同长按注册序先到先得。
     */
    val commands: List<String> = emptyList(),
)

/**
 * 插件注册的菜单项：详情页按此渲染入口
 *
 * 语言包全部由插件注册（title/editorTitle/hint），宿主只做通用渲染，不特判菜单 id。
 * 菜单 + 存储槽位（宿主为插件提供键值/行列表存储）：
 *   lines 行列表编辑器（每行一项，存 customRules）
 *   kv    键值编辑器（每行 key=value，存 customMirror）
 */
data class PluginMenu(
    /** 菜单唯一 id（插件内），如 "custom-rules" */
    val id: String,
    /** 菜单标题（插件注册的语言包） */
    val title: String,
    /**
     * text=点击打开编辑器（配合 editType）；
     * toggle=布尔开关项；
     * probe=连通性测试（点击后调插件 probe()，经宿主转发请求并展示结果）。
     * 检测逻辑完全由插件脚本实现，宿主不预设任何 API 形态。
     */
    val type: String = "text",
    /** 编辑语义：lines=行列表；kv=键值映射；null=不可编辑（仅 toggle/probe 或占位） */
    val editType: String? = null,
    /** 编辑器对话框标题（插件注册，缺省用 title） */
    val editorTitle: String? = null,
    /** 编辑器输入框提示 / probe 的副标题说明（插件注册的语言包） */
    val hint: String? = null,
    /** type=toggle 时的默认值 */
    val defaultValue: Boolean = false,
)

/** 插件自定义设置项：插件自带设置，宿主存储其值，运行时注入插件 */
/**
 * 多条目配置里的一项字段声明（type="profiles" 设置专用）。
 *
 * 【为什么宿主需要这个结构】像 AI 助手这种插件要存「多套提供商配置」，
 * 每套有名称/提供商/地址/密钥/模型四个字段，套数由用户决定（1~9）。
 * 宿主如果用扁平的 key→string 表达，就只能塞一个 JSON 字符串给用户手写——
 * 那是把数据库当 UI 用，用户不该看到花括号。
 *
 * 这里让插件声明「条目的字段构成」，宿主负责：
 *   - 用原生界面渲染列表（新建/编辑/删除/设为主力）；
 *   - 把用户填的值序列化成 JSON 存进设置项（用户永远看不到）；
 *   - 插件读到的仍是一个 JSON 字符串，格式由宿主保证。
 * 宿主不认识 provider/url/key/model 这些名字，只按 fields 声明原样存取，
 * 因此任何插件都能复用这套条目编辑器。
 */
data class PluginSettingField(
    /** 字段键，条目对象里的属性名 */
    val key: String,
    /** 字段显示名 */
    val label: String,
    /** text=单行 | secret=密文 | select=单选 | multiline=多行 */
    val type: String = "text",
    /** select 的候选项（支持 "值|标签"） */
    val options: List<String> = emptyList(),
    /** 新建条目时该字段的初始值 */
    val defaultValue: String = "",
)

data class PluginSetting(
    /** 设置键（插件内唯一），如 "tone" */
    val key: String,
    /** 显示名，如 "标注声调" */
    val label: String,
     /**
     * 设置类型：switch=布尔开关；select=单选；text=文本；number=数值输入；profiles=多条目。
     *
     * ## 为什么需要 number
     * 「图片宽度」这类参数原先只能用 select 给出 4 个固定档位，用户想填 900 就没路走。
     * 换成 text 后虽然能填任意值，但弹的是全键盘、也没有任何范围校验——
     * 填出 99999 只能等插件自己兜。number 用数字键盘 + 宿主侧夹取，两头都省事。
     *
     * ## 钳制在宿主侧的意义
     * 插件仍会自己再夹一次（它要独立可用），但宿主这层保证「存下来的一定合法」，
     * 插件读到的不会是一个越界值。两侧区间必须一致，否则摘要显示的与实际生效的不同。
     */
    val type: String = "switch",
    /** type="number" 的最小值（null = 不限制） */
    val min: Double? = null,
    /** type="number" 的最大值（null = 不限制） */
    val max: Double? = null,
    /** type="number" 的步长提示（仅用于显示，不强制） */
    val step: Double? = null,
    /** type="number" 是否允许小数（否则只收整数） */
    val float: Boolean = false,
    /** select 的候选项 */
    val options: List<String> = emptyList(),
    /** 默认值（字符串存储：switch 为 "true"/"false"；select/text 为字符串） */
    val defaultValue: String = "false",
    /** 是否出现在状态区「快速切换」菜单（仅 type=switch 有效） */
    val quick: Boolean = false,
    /**
     * 分组名：同一 group 的设置收进同一个折叠分类（如「模型」「搜索」「提示词」）。
     *
     * 【为什么需要】AI 助手这类插件有 20 项设置，全部平铺在一个分类里，
     * 用户找「最大 token」要滚十几行，且看不出哪些项相互关联。
     * 分组后设置页按 manifest 声明的语义分块，与插件面板里的分组一一对应。
     * 留空则归入「基础设置」。
     */
    val group: String = "",
    /**
     * 说明文字：显示在这条设置下方（Preference 的 summary），解释「这个开关会带来什么变化」。
     *
     * 与 label 分工：label 说「是什么」，hint 说「什么时候该改它」。
     * 默认值不明说，用户只能靠猜——这是设置页最容易被弃用的原因。
     */
    val hint: String = "",
    /**
     * 敏感值：密钥类。开启后摘要只显示末四位，编辑框默认遮罩，且**不写进日志**。
     *
     * 【为什么必须有】改造前密钥是明文写在 Preference 摘要里的——
     * 任何人拿到手机、或投屏演示时，API Key 一眼可见，等于泄漏。
     */
    val secret: Boolean = false,
    /**
     * 多行文本：提示词类。编辑框改成多行、可全屏、保留换行。
     *
     * 【为什么必须有】AI 助手的三个提示词都是几百字的长段落，
     * 单行 EditText 里编辑长文本是灾难（看不到全文、光标乱跳、改一个字要横向拖）。
     */
    val multiline: Boolean = false,
    /**
     * type="profiles" 时条目包含哪些字段（其余类型的设置忽略此项）。
     *
     * 有 fields 就说明这是一个**多条目配置**：值是一个 JSON 字符串，
     * 形如 `{"active":"0","items":[{..},{..}]}`，但用户永远不需要看到它——
     * 宿主用它自己的界面做增删改，序列化由宿主负责。
     */
    val fields: List<PluginSettingField> = emptyList(),
    /**
     * type="dynamic" 时的选项来源：选项不是写死的，而是点开时向服务现拉的。
     *
     * 【为什么需要】有些设置的可选值只有对端知道：mtts 的发音人列表由
     * `/api/v1/voices?engine=xx` 决定，不同引擎、不同版本都不一样。写成 select
     * 就必然过期，写成 text 就等于让用户背 API 参数——这里把「拉列表」交给宿主。
     */
    val optionsFrom: PluginOptionSource? = null,
    /**
     * type="action" 时执行什么动作。
     *
     * 【为什么需要 action 类型】「试听」不是可存储的配置，它是一个**动作**：
     * 点一下、听一下、没了。用 switch 或 text 都表达不了，只能每次新建一条
     * 「开关」让用户开了再关，语义完全是错的。
     *
     * 动作名由宿主定义（插件不能凭空要求宿主执行任意操作），插件只负责声明
     * 「我要那个叫 ttsPreview 的动作」，不认识的动作宿主直接禁用该行并提示。
     */
    val doAction: String = "",
)

/**
 * 动态选项来源（type="dynamic" 设置专用）。
 *
 * 语义：GET [url] → 从响应 JSON 里取 [list] 指到的数组 → 每项取 [valueField]
 * 作为存进设置的值、[labelField] 作为界面显示的文字。[headers] 里的 `{key}`
 * 会用**同插件其它设置的值**替换（例如 token 头引用 mttsToken），[url] 同理
 * （引擎列表要按当前选中的 engine 拉）。
 */
data class PluginOptionSource(
    /**
     * 归属插件 id——「这次请求记在谁名下」。
     *
     * 【为什么连纯数据类也要带它】拉选项是宿主代插件发出的网络请求，
     * 必须过 NetForwarder 的联网开关、落审计日志，两件事都离不开插件 id。
     * 以前不带，是因为宿主代发请求不经过任何权限检查——漏洞本身就是
     * 「数据里没有这个字段，代码想检查也无从查起」。
     */
    val pluginId: String,
    /** 请求地址，支持 `{设置键}` 占位 */
    val url: String,
    /** 附加请求头，值支持 `{设置键}` 占位 */
    val headers: Map<String, String> = emptyMap(),
    /** 响应里数组所在的键；留空表示响应本身就是数组 */
    val list: String = "",
    /** 数组每项中作为「值」的字段（如 ShortName）；留空用整项字符串 */
    val valueField: String = "",
    /** 数组每项中作为「显示文字」的字段（如 Name）；留空用值 */
    val labelField: String = "",
    /** labelField 为空时的退化字段（如 Locale），都没有就用值 */
    val labelFallbackField: String = "",
    /** 拉取超时（毫秒） */
    val timeoutMs: Long = 10_000L,
)

enum class PluginState {
    Enabled,          // 运行中
    Disabled,         // 用户关闭
    Tripped,          // 熔断：连续失败 ≥ 3，等手动重置
    Incompatible,     // apiVersion 不符，只读展示
}

/** 运行时统计：熔断依据 + 设置页展示 */
data class PluginRuntimeStats(
    val calls: Long = 0,
    val failures: Long = 0,
    val consecutiveFailures: Int = 0,
    val totalMillis: Long = 0,
    val lastError: String? = null,
)

/** UI 只读快照（不可变）：热更新安全，运行中启停不影响当次管线执行 */
data class PluginInfo(
    val manifest: PluginManifest,
    val state: PluginState,
    val stats: PluginRuntimeStats,
    val source: PluginSourceKind,
)
/**
 * 插件来源。
 *
 * 【为什么区分 External 与 Native】两者对用户是同一件事（都是插件、都能开关、
 * 都在「更多」面板里），但对宿主是两套实现：外部插件读磁盘上的 .meng 目录、
 * 由 QuickJS 执行；原生插件是编进 dex 的 Kotlin 类，随 APK 就存在。
 * 三条差异必须能表达出来（列表页标「内置」、拒绝被同名包覆盖、不允许卸载），
 * 所以来源是 [PluginInfo] 的一个字段，而不是各处散落的 if。
 */
enum class PluginSourceKind {
    /** 用户从外部 .meng 安装（files/plugins/<id>/），可卸载、可被新版覆盖 */
    External,
    /**
     * 随 APK 内置的原生插件（[org.fcitx.fcitx5.android.plugin.native.NativePlugins]）。
     *
     * 【为什么它不需要一个磁盘目录】实现是 Kotlin 类，代码在 dex 里。
     * 它可能带数据文件（素材/词库），那些走 assets 同步落到数据目录，
     * 但「插件本体」不是磁盘上的一份脚本——这正是它与 External 的本质区别。
     *
     * 【不可卸载、不可被覆盖】删掉它等于删掉宿主自己的一段功能，
     * 重装应用才会回来；外部同名包也不能顶掉它（否则内置版就成了摆设）。
     * 用户想让位给第三方版本，正确做法是停用内置那个，而不是覆盖。
     */
    Native,
    Script,
    Aidl,
}
/** 插件来源抽象：一期 ExternalSource（.meng 独立安装包）；二期 ScriptSource；三期 AidlSource */
interface PluginSource {
    val kind: PluginSourceKind
    /** 发现期（启动/重载时）调用；Host 校验 manifest 后纳管 */
    fun discover(): List<Plugin>
}
/** 当前宿主支持的插件 API 版本（与 PluginHook.minApiVersion 对齐递增） */
const val PLUGIN_API_VERSION = 4