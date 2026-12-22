/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

/**
 * 剪贴板插件契约层 v1。
 *
 * 设计约定（改动前必读）：
 * - 只加字段（带默认值）/ 只加新接口，不改已有签名与字段语义；
 * - 契约类型一律纯 Kotlin（零 Android 依赖），保证可 JVM 单测、可 JSON 序列化给脚本层；
 * - hook = 小接口；插件按 manifest.hooks 声明能力，管线路由 filterIsInstance；
 * - 任何新 hook（PanelRender/CommitObserve）在此补小接口即可，老插件零改动。
 */

/** 插件唯一根接口：manifest 必须实现，能力按 hook 分接口实现 */
interface Plugin {
    val manifest: PluginManifest
}

/** 一期实现的能力接口：粘贴管线（Dispatchers.Default 上调用） */
interface PasteTransformHook {
    /** 返回 NotHandled 则原文传递；抛异常/超时由管线兜底，插件无需自我防御超时 */
    suspend fun onPaste(ctx: PasteContext, text: String): PasteResult
}

/** 二期预留：采集入库前改写（与 AIDL IClipboardEntryTransformer 同位，进程内版） */
interface CaptureTransformHook {
    suspend fun onCapture(ctx: CaptureContext, text: String): PasteResult
}

/** 三期预留：面板条目渲染定制 */
interface PanelRenderHook

/** 三期预留：上屏观察（只读，给统计类插件） */
interface CommitObserveHook

/**
 * 上屏前询问：插件提供「成对规则表」，宿主按表执行（成对输入用）。
 *
 * 【为什么归还则是数据而不是每次按键回调】
 * 按键路径对延迟极敏感（每次敲键都要走一遍），跨沙箱调一次脚本要毫秒级开销，
 * 打字会明显发涩。但规则本身是**静态数据**——用户改了设置才变。
 * 所以由插件在设置变更时产出规则表，宿主缓存，按键时只做内存查表。
 *
 * 【为什么不是宿主内置规则表】
 * 什么算成对是插件的业务知识（`**` 要不要去重、`⟨⟩` 算不算括号），
 * 宿主一旦写死，插件加符号就得等宿主发版，且规则会两处打架。
 * 宿主只做「照表执行」。
 */
interface KeyCommitHook {
    /**
     * 产出当前生效的成对规则（JSON 数组），宿主缓存后按键时查表。
     *
     * 元素形状（字段全部可选，未知字段忽略）：
     * ```
     * {"open":"（","close":"）","caret":1,"wrap":true,"skip":true,"noRepeatAfter":"（（"}
     * ```
     *  - open/close：左右符号（可以相同，如 `"**"`）
     *  - caret：补右后光标停在距开头几个单元（缺省 = open 长度）
     *  - wrap：有选区时是否包住选中（缺省 true）
     *  - skip：右边已是 close 时是否跳过（缺省 true）
     *  - noRepeatAfter：左侧紧邻以这些前缀结尾时不再补右（如 `**` 避免变 `****`）
     *
     * @return 规则数组 JSON；null/空/`[]` 表示不介入（宿主一个字符都不改）。
     */
    suspend fun pairRules(): String?
}

/**
 * 按键发声：插件提供「按键 → 音频」映射表，宿主按表在每次敲键时播放。
 *
 * 【为什么也归还数据而不是逐键回调】
 * 与 [KeyCommitHook] 同因：按键路径对延迟极敏感，跨沙箱调一次脚本是毫秒级开销，
 * 敲字会明显发涩。映射表本身是静态数据（换音色/音量才变），
 * 所以由插件产出表、宿主缓存，按键时只做一次内存查表 + 本地音频播放。
 *
 * 【为什么宿主不认识音符】
 * 「哪个字母对应哪个音」是插件的业务知识（可以是钢琴、可以是鼓、可以念数字），
 * 宿主只负责「这个键要播这个文件、这个速率、这个音量」。
 * 因此表里的键是**用户按下的字符**，值是要播的**包内文件名**。
 */
interface KeySoundHook {
    /**
     * 产出「按键 → 音频」映射（JSON 对象），宿主缓存后按键时查表。
     *
     * 形状（全部字段可选，未知字段忽略）：
     * ```
     * {"map":{"q":{"file":"piano_C3.mp3","rate":1.0,"volume":0.7},"w":{...}}}
     * ```
     *  - 键：单个字符（字母大小写由宿主统一按小写查，插件按小写给即可）
     *  - file：插件自己目录下的音频文件名（不允许带路径分隔符）
     *  - rate：播放速率 0.5~2.0（≠1 会同时改变音高，半音/八度靠它实现）
     *  - volume：0~1
     *
     * @return 映射表 JSON；null/空对象表示不发声（宿主不播任何东西）。
     */
    suspend fun keySounds(): String?
}

/**
 * 语音合成源：插件把「这段文字该怎么念」变成一个**音频地址**，交回宿主去下载与发送。
 *
 * ===== 为什么插件只给 URL，不直接给音频字节 =====
 *
 * 脚本层没有文件写权限，也不该有——它做出来的字节只能经 ctx 的 base64 字段
 * 搬运回宿主，而一段 30 秒的语音是几百 KB，跨沙箱搬一遍要额外耗一倍内存
 * 与一次字符串编码。URL 是一个几百字节的字符串，宿主自己下载，
 * 既能沿用现成的体积封顶、扩展名识别、错误体解析，也顺带让这份流量
 * 正常经过联网审计（下载者是宿主，账记在插件 id 上）。
 *
 * ===== 参数里为什么有 speed/pitch 而没有 token =====
 *
 * 语速与音调是**用户在这台手机上**调的旋钮，插件无法自己知道；
 * 而 token/api key 是插件自己的设置项，宿主已经通过 ctx.settings 注入，
 * 再由插件自己拼进 URL 的 query——宿主不碰别人的鉴权约定
 * （X-Auth-Token 是 mtts 的私有约定，别家服务不认这个头）。
 *
 * ===== 为什么不是 suspend =====
 * 与 [org.fcitx.fcitx5.android.plugin.native.NativeProbeHook] 同因：
 * 脚本版的调用本身是阻塞的（跑完整个 QuickJS 往返才返回），
 * 两侧签名相同，宿主调用点才能用一个返回类型把两个分支并列起来。
 * 线程由调用方保证（TTS 合成本来就在后台线程池里）。
 */
interface TtsSourceHook {
    /**
     * 产出一段音频的地址。
     *
     * @param text  要念的文字（已由宿主截断到上限长度）
     * @param speed 语速倍率（1.0 正常）
     * @param pitch 音调比例（1.0 为基准）
     * @return 插件原样返回的载荷，由宿主解析：
     *   - 一段纯 URL 字符串；
     *   - `{"url":"...","headers":{"X-Key":"..."}}`（需要额外请求头时）；
     *   - `{"error":"..."}` 表示这次合成不了，宿主原样展示这句话。
     *   null / 空串 / `"null"` 表示插件拒绝或没有产出。
     */
    fun ttsUrl(text: String, speed: Float, pitch: Float): String?
}

/** Hook 枚举：minApiVersion 表示承载该 hook 需要的最低插件 API 版本 */
enum class PluginHook(val minApiVersion: Int) {
    PasteTransform(1),
    CaptureTransform(1),
    PanelRender(2),
    CommitObserve(2),
    /** 上屏前询问（成对输入等）：apiVersion 3 起提供，老宿主不认识则插件自然不被询问 */
    KeyCommit(3),
    /** 按键发声（音乐键盘等）：apiVersion 4 起提供 */
    KeySound(4),
    /**
     * 语音合成源（第三方 TTS）：apiVersion 5 起提供。
     *
     * 【为什么也要一个 hook 枚举】与 [shortLink] 那种「实现全在宿主」的能力不同，
     * 这里**插件真的要被调用**（每次朗读都要问它「这段文字换成哪个地址」）。
     * 所以它必须有 hook 身份：[org.fcitx.fcitx5.android.plugin.PluginHost.compatible]
     * 才能校验「声明了 Tts 却没实现 [TtsSourceHook]」并拒载。
     */
    Tts(5),
}
