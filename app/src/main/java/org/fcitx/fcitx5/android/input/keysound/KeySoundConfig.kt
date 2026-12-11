/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keysound

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.json.JSONObject
import timber.log.Timber

/**
 * 按键发声的**取数 + 缓存**层。
 *
 * 【为什么按键时必须同步拿到映射】
 * 与成对输入（[org.fcitx.fcitx5.android.input.pair.AutoPairConfig]）同一个理由：
 * 敲一下键必须立刻出声，不能挂起等协程。而取映射要跨 QuickJS 沙箱，是 suspend 调用。
 * 解法相同——把读取挪到按键**之外**（插件加载完、设置变更、键盘弹起时预热），
 * 按键时只读 [cached] 这个内存字段。
 *
 * 【缓存没预热时会怎样】
 * 返回空表，宿主一个音都不播。也就是「第一次敲键不响，之后正常」，
 * 比「第一击卡几百毫秒」或「崩掉」都好。实际使用时键盘弹起就会预热。
 *
 * 【为什么允许同时有多个插件发声】
 * 与成对输入不同：成对是「改文本」，两个插件都要改就会打架，必须只认一个来源；
 * 而发声是纯附加效果，多插件同时发声最多是声音叠加，不会破坏输入。
 * 但真叠加起来是噪音，所以这里仍然只取**优先级最高的一个**插件作为音源。
 */
object KeySoundConfig {

    /** 一个按键对应的播放参数 */
    data class Sound(
        /** 插件目录下的音频文件名（已校验不含路径分隔符） */
        val file: String,
        /** 播放速率 0.5~2.0；≠1 会同时改变音高 */
        val rate: Float = 1f,
        /** 音量 0~1 */
        val volume: Float = 1f,
    )

    /** 后台重取映射用；取数本体是 suspend，不能在按键/UI 线程调用 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 缓存：小写字符 → 播放参数；null 表示还没预热 */
    @Volatile
    private var cached: Map<String, Sound>? = null

    /** 缓存的音频文件所在目录（播放时要拼路径）；null 表示无音源 */
    @Volatile
    private var cachedPluginId: String? = null

    /** 正在预热中，避免连打多个键时重复发起 */
    @Volatile
    private var loading = false

    /** 失效缓存：下次 [preload] 重新向插件取表 */
    fun invalidate() {
        cached = null
        cachedPluginId = null
        loading = false
    }

    /**
     * 失效并立即后台重取。
     *
     * 为什么不能只 invalidate：按键路径读 [cached] 是即时的，失效后若不马上重取，
     * 在下一次键盘弹起之前缓存一直是空表——用户在设置页换了音色，
     * 回到输入框敲键却不响（面板浮在键盘上方时键盘不会重新弹起）。
     */
    fun invalidateAndReload() {
        invalidate()
        scope.launch { reload() }
    }

    private suspend fun reload() {
        if (cached != null || loading) return
        loading = true
        try {
            val (pluginId, map) = try {
                // 多个插件可能都声明了 KeySound：取优先级最高且启用的那个。
                // 宿主不遍历所有插件发声——那会变成噪音叠加，不是用户想要的。
                val candidate = PluginHost.snapshot()
                    .filter { org.fcitx.fcitx5.android.plugin.PluginHook.KeySound in it.manifest.hooks }
                    .filter { it.state == org.fcitx.fcitx5.android.plugin.PluginState.Enabled }
                    .maxByOrNull { it.manifest.priority }
                if (candidate == null) {
                    null to emptyMap()
                } else {
                    val json = PluginHost.keySoundsOf(candidate.manifest.id)
                    candidate.manifest.id to (if (json == null) emptyMap() else parse(json))
                }
            } catch (e: Throwable) {
                Timber.w(e, "key-sound: map load failed")
                null to emptyMap()
            }
            cachedPluginId = pluginId
            cached = map
            // 映射与采样必须同时就位：只缓存映射而不加载音频的话，
            // 按键会查到参数却播不出声（sampleId 表是空的）。
            // 放在同一处做完，任何失效路径都不会漏掉加载。
            if (pluginId != null && map.isNotEmpty()) {
                org.fcitx.fcitx5.android.input.keysound.KeySoundPlayer.ensureLoaded(
                    org.fcitx.fcitx5.android.utils.appContext,
                    pluginId,
                    map.values.map { it.file }.distinct(),
                )
            } else {
                org.fcitx.fcitx5.android.input.keysound.KeySoundPlayer.release()
            }
        } finally {
            loading = false
        }
    }

    /**
     * 取某个按键的播放参数。按键路径调用，**不阻塞、不挂起**。
     *
     * @param key 用户按下的字符（多字符/空 → 直接 null，比如候选词上屏不是敲键）
     * @return null = 不发声（还没预热 / 插件没装 / 关掉 / 这个键没映射）
     */
    fun soundOf(key: String): Sound? {
        if (key.length != 1) return null
        return cached?.get(key.lowercase())
    }

    /** 当前音源插件 id（播放时拼文件路径用） */
    fun pluginId(): String? = cachedPluginId

    /**
     * 当前映射要用到的全部音频文件名（供 [KeySoundPlayer] 精确加载，不扫全目录）。
     *
     * 去重：多个键可能共用一个采样（比如升号音用下方自然音变速播放，
     * 或超范围音用八度折叠回同一个文件），重复 load 同一文件会白占内存。
     */
    fun filesToLoad(): List<String> =
        cached?.values?.map { it.file }?.distinct() ?: emptyList()

    /** 是否已有可用映射（预热是否完成且非空） */
    fun ready(): Boolean = !cached.isNullOrEmpty()

    /**
     * 预热：向插件要一次映射表并缓存。
     *
     * 调用点：键盘弹起、设置变更、插件加载完成。
     * 并发安全：已缓存或正在加载时直接返回。
     */
    suspend fun preload() {
        reload()
    }

    /**
     * 解析插件返回的映射 JSON。
     *
     * 内部可见是为了单测：坏数据不能崩、未知字段要忽略、越界参数要夹取。
     * 文件名一律拒绝带路径分隔符的值——与 IMAGE/SOUND 通道同一套穿越防护，
     * 避免插件用 `../../shared_prefs/x.xml` 读到别人的数据。
     */
    internal fun parse(json: String): Map<String, Sound> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        // 允许两种形状：{"map":{...}} 或直接 {...}（后者更省事，插件两种都能写）
        val mapObj = root.optJSONObject("map") ?: root
        val out = HashMap<String, Sound>(mapObj.length() * 2)
        val it = mapObj.keys()
        while (it.hasNext()) {
            val rawKey = it.next()
            // 键必须是单个字符：多字符键永远不会被按键路径命中，留着只是白占内存
            if (rawKey.length != 1) continue
            val o = mapObj.optJSONObject(rawKey) ?: continue
            val file = o.optString("file", "")
            if (!safeFileName(file)) continue
            out[rawKey.lowercase()] = Sound(
                file = file,
                rate = o.optDouble("rate", 1.0).toFloat().coerceIn(0.5f, 2.0f),
                volume = o.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f),
            )
        }
        return out
    }

    /** 音频文件名合法性：非空、无路径分隔符、无 `..`、不像绝对路径 */
    private fun safeFileName(name: String): Boolean {
        if (name.isEmpty()) return false
        if (name.contains('/') || name.contains('\\')) return false
        if (name.contains("..")) return false
        if (name.startsWith(".")) return false
        return true
    }
}
