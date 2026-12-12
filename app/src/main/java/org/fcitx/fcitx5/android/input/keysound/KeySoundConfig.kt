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

    /**
     * 随机音池：没被固定映射的键按下时，从这里现抽一个。
     *
     * 【为什么池子在宿主侧】插件只在预热时被调用一次，它抽出来的表是写死的，
     * 那不叫随机——那只是给每个键永久分了一个音。真随机得每次按键重抽，
     * 而按键路径不能跨沙箱（会卡输入）。所以插件交候选列表，宿主按键时抽。
     *
     * 【空池 = 不随机】插件没声明 random、或用户把随机区关掉，这里就是空的，
     * 未映射的键保持静默——「纯打字不出声」是合法状态。
     */
    @Volatile
    private var randomPool: List<Sound> = emptyList()

    /**
     * 延音：多个音能否同时衰减。
     *
     * 【为什么这是插件说了算的】它描述的是「这个音色该怎么被演奏」，
     * 而不是宿主的偏好——钢琴连按要留余韵，打字音效则希望一次只响一个。
     * 插件通过 `sustain` 字段声明，宿主照办；没声明时按 true 处理
     * （音乐键盘的默认语义就是「能弹曲子」）。
     */
    @Volatile
    private var sustainFlag: Boolean = true

    /**
     * 不延音时的冷却（毫秒），由插件声明。
     *
     * 【为什么上限是插件给的】采样长度、音色特性都不一样：音乐键盘要留半秒
     * 尾巴才像打击音，换一个 200ms 的短促点击音则根本不需要冷却。
     * 只有插件知道自己给了什么样的采样，所以冷却由它说，宿主只做夹取。
     *
     * 【0 是合法值】0 = 不冷却，每一下都立刻发声并掐断上一个。
     * 所以这里用 -1 表示「插件没声明」，与 0 区分开。
     */
    @Volatile
    private var cooldownFlag: Long = -1L

    /**
     * 随机数发生器。
     *
     * 【为什么不在字段里缓存 ThreadLocalRandom.current()】它返回的是**当前线程**的
     * 那一份实例；把实例存进 object 字段，就意味着之后所有线程都用首个调用者的
     * 那份 PRNG，多线程并发时会退化成共享状态、且在已结束的线程上取数。
     * 必须每次调用 current()，它本身只是个廉价的 getter。
     */
    private fun pickIndex(size: Int): Int = java.util.concurrent.ThreadLocalRandom.current().nextInt(size)

    /** 缓存的音频文件所在目录（播放时要拼路径）；null 表示无音源 */
    @Volatile
    private var cachedPluginId: String? = null

    /** 正在预热中，避免连打多个键时重复发起 */
    @Volatile
    private var loading = false

    /** 失效缓存：下次 [preload] 重新向插件取表 */
    fun invalidate() {
        cached = null
        randomPool = emptyList()
        cachedPluginId = null
        loading = false
        sustainFlag = true
        cooldownFlag = -1L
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
            // 多个插件可能都声明了 KeySound：取优先级最高且启用的那个。
            // 宿主不遍历所有插件发声——那会变成噪音叠加，不是用户想要的。
            val candidate = PluginHost.snapshot()
                .filter { org.fcitx.fcitx5.android.plugin.PluginHook.KeySound in it.manifest.hooks }
                .filter { it.state == org.fcitx.fcitx5.android.plugin.PluginState.Enabled }
                .maxByOrNull { it.manifest.priority }
            var pluginId: String? = null
            var map: Map<String, Sound> = emptyMap()
            var pool: List<Sound> = emptyList()
            var sustain = true
            var warm = -1L
            try {
                if (candidate != null) {
                    val json = PluginHost.keySoundsOf(candidate.manifest.id)
                    pluginId = candidate.manifest.id
                    if (json != null) {
                        parseFull(json).let { p ->
                            map = p.map
                            pool = p.pool
                            sustain = p.sustain
                            warm = p.cooldownMs
                        }
                    }
                }
            } catch (e: Throwable) {
                Timber.w(e, "key-sound: map load failed")
                pluginId = null
                map = emptyMap()
                pool = emptyList()
            }
            // 【关键】取不到映射时**不要缓存空表**。
            //
            // 旧实现无条件 cached = map，空表也被当成「已经查过了」：
            // 插件刚装好/刚启用/沙箱首次编译脚本的那一次预热往往拿不到映射
            // （脚本还在编译、或门口状态尚未就绪），于是缓存被钉死成空表，
            // 之后键盘弹起 reload() 看到 cached != null 直接返回，永远不再重试。
            // 症状就是「彻底没声音，除非重启输入法」。
            // 现在空结果不缓存，下一次预热/按键会重新尝试。
            //
            // 【随机池非空也算「有音源」】只开了随机、26 键关掉时 map 是空的，
            // 但按键照样该响。所以这里以「固定表 + 随机池」合计判断。
            if (map.isEmpty() && pool.isEmpty()) {
                Timber.w("key-sound: empty map (plugin=%s) - will retry", pluginId ?: "none")
                cachedPluginId = null
                org.fcitx.fcitx5.android.input.keysound.KeySoundPlayer.release()
                return
            }
            cachedPluginId = pluginId
            cached = map
            randomPool = pool
            sustainFlag = sustain
            cooldownFlag = warm
            // 映射与采样必须同时就位：只缓存映射而不加载音频的话，
            // 按键会查到参数却播不出声（sampleId 表是空的）。
            // 放在同一处做完，任何失效路径都不会漏掉加载。
            //
            // 随机池的采样也要一起加载：否则随机抽到一个没 load 过的音，
            // play 会静默失败——表现成「随机时有时没声音」。
            if (pluginId != null) {
                org.fcitx.fcitx5.android.input.keysound.KeySoundPlayer.ensureLoaded(
                    org.fcitx.fcitx5.android.utils.appContext,
                    pluginId,
                    (map.values.map { it.file } + pool.map { it.file }).distinct(),
                )
            }
        } finally {
            loading = false
        }
    }

    /**
     * 取某个按键的播放参数。按键路径调用，**不阻塞、不挂起**。
     *
     * 【固定表优先，随机池兜底】
     * 26 个字母键在 map 里有固定音高，永远走第一条分支——这就是用户要的
     * 「不破坏 26 区域」。其余键（数字/符号/空格…）map 里查不到，落到随机池。
     *
     * 每次调用都重抽，所以同一个键连按会有不同音高——这才是随机。
     *
     * @param key 用户按下的字符（多字符/空 → 直接 null，比如候选词上屏不是敲键）
     * @return null = 不发声（还没预热 / 插件没装 / 关掉 / 固定键关掉且随机池空）
     */
    fun soundOf(key: String): Sound? {
        if (key.length != 1) return null
        val fixed = cached?.get(key.lowercase())
        if (fixed != null) return fixed
        val pool = randomPool
        if (pool.isEmpty()) return null
        return pool[pickIndex(pool.size)]
    }

    /**
     * 只从随机池抽一个音（不给固定表机会）。
     *
     * 【给谁用】退格、回车、Tab 这类「没有字符」的键。它们在固定表里永远查不到，
     * 但用户要的是「所有点击都出声」，所以需要一个不经过字符查表的入口。
     * 走 [soundOf] 也行（查不到自然落到随机池），但那样要伪造一个假字符去查，
     * 读代码的人会误以为真的存在这个键。
     *
     * @return null = 随机区没开 / 还没预热
     */
    fun randomSound(): Sound? {
        val pool = randomPool
        if (pool.isEmpty()) return null
        return pool[pickIndex(pool.size)]
    }

    /** 当前音源插件 id（播放时拼文件路径用） */
    fun pluginId(): String? = cachedPluginId

    /**
     * 延音语义：多个音能否同时衰减到自然结束。
     *
     * 由插件声明（见 [Parsed.sustain]），宿主只读取。false 时播放层会在
     * 每次新音之前停掉上一个流，保证「一次只响一个音」。
     */
    fun sustain(): Boolean = sustainFlag

    /**
     * 不延音时的冷却（毫秒）。
     *
     * @return ≥0 = 插件声明的冷却；<0 = 插件没声明，播放层退回自己的兜底值。
     *   0 是合法值（不冷却），不能当缺失标志用。
     */
    fun cooldownMs(): Long = cooldownFlag

    /**
     * 按键路径专用：确认采样已在 SoundPool 里排队（映射已有、只是还没就绪时调用）。
     *
     * 【为什么单独给一个入口】[reload] 是 suspend 且带「已缓存就返回」的短路；
     * 按键路径既不能挂起，也不该因为 cached 已存在就跳过加载。
     * 这里只做幂等的 ensureLoaded（同签名会内部直接返回），主线程开销可忽略。
     */
    fun ensureSamplesLoaded() {
        val id = cachedPluginId ?: return
        val map = cached ?: return
        // 随机池也要算进来：它可能包含固定表里没有的采样（升号音）。
        // 只加载 map 的文件名，会让随机抽到的升号音落在「未 load」状态，
        // play 直接静默失败——听感是「随机时有时没声音」。
        val files = (map.values.map { it.file } + randomPool.map { it.file }).distinct()
        if (files.isEmpty()) return
        org.fcitx.fcitx5.android.input.keysound.KeySoundPlayer.ensureLoaded(
            org.fcitx.fcitx5.android.utils.appContext,
            id,
            files,
        )
    }

    /**
     * 当前映射要用到的全部音频文件名（固定表 + 随机池）。
     *
     * 去重：多个键可能共用一个采样（比如升号音用下方自然音变速播放，
     * 或超范围音用八度折叠回同一个文件），重复 load 同一文件会白占内存。
     */
    fun filesToLoad(): List<String> =
        ((cached?.values?.map { it.file } ?: emptyList()) + randomPool.map { it.file }).distinct()

    /** 是否已有可用音源（固定表或随机池非空、预热已完成） */
    fun ready(): Boolean = !cached.isNullOrEmpty() || randomPool.isNotEmpty()

    /**
     * 预热：向插件要一次映射表并缓存。
     *
     * 调用点：键盘弹起、设置变更、插件加载完成。
     * 并发安全：已缓存或正在加载时直接返回。
     */
    suspend fun preload() {
        reload()
    }

    /** 解析结果：固定表 + 随机池 + 延音语义 + 冷却。四者都来自插件同一次返回。 */
    internal data class Parsed(
        val map: Map<String, Sound>,
        val pool: List<Sound>,
        val sustain: Boolean,
        /** 不延音时的冷却毫秒；<0 表示插件没声明，退回宿主兜底值 */
        val cooldownMs: Long = -1L,
    )

    /**
     * 解析插件返回的完整表：固定映射 + 随机池 + 延音标志。
     *
     * 内部可见是为了单测：坏数据不能崩、未知字段要忽略、越界参数要夹取。
     * 文件名一律拒绝带路径分隔符的值——与 IMAGE/SOUND 通道同一套穿越防护，
     * 避免插件用 `../../shared_prefs/x.xml` 读到别人的数据。
     *
     * 【为什么拆成两半】`map` 是「这个键永久对应这个音」，`random.pool` 是
     * 「候选音列表，按键时由宿主现抽」。混在一起会让宿主分不清某个键是
     * 固定音还是随机结果——那样 26 键就会被随机覆盖，用户就弹不出曲子了。
     *
     * @return 解析结果；任何一部分缺失都算作空
     */
    internal fun parseFull(json: String): Parsed {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return Parsed(emptyMap(), emptyList(), true)
        // 允许两种形状：{"map":{...}} 或直接 {...}（后者更省事，插件两种都能写）
        val mapObj = root.optJSONObject("map") ?: root
        val out = HashMap<String, Sound>(mapObj.length() * 2)
        val it = mapObj.keys()
        while (it.hasNext()) {
            val rawKey = it.next()
            // 键必须是单个字符：多字符键永远不会被按键路径命中，留着只是白占内存
            if (rawKey.length != 1) continue
            val o = mapObj.optJSONObject(rawKey) ?: continue
            val s = soundOf(o) ?: continue
            out[rawKey.lowercase()] = s
        }
        val pool = ArrayList<Sound>()
        val rnd = root.optJSONObject("random")
        if (rnd != null && rnd.optBoolean("enabled", false)) {
            val arr = rnd.optJSONArray("pool")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    pool.add(soundOf(o) ?: continue)
                }
            }
        }
        // 冷却：插件没声明时给 -1（负数），调用方据此退回宿主兜底值。
        // optLong 的默认值必须是「不可能的值」而不是 0——0 是合法设置（不冷却），
        // 用它当缺失标志就分不出「插件要求不冷却」和「插件没说」。
        val warm = root.optLong("cooldownMs", -1L).coerceIn(-1L, 10_000L)
        return Parsed(out, pool, root.optBoolean("sustain", true), warm)
    }

    /** 解析单个 {file, rate, volume} 对象；文件名非法或字段缺失返回 null。 */
    private fun soundOf(o: JSONObject): Sound? {
        val file = o.optString("file", "")
        if (!safeFileName(file)) return null
        return Sound(
            file = file,
            rate = o.optDouble("rate", 1.0).toFloat().coerceIn(0.5f, 2.0f),
            volume = o.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f),
        )
    }

    /**
     * 只取固定映射（不含随机池）。保留给单测与旧调用点。
     *
     * 生产路径用 [parseFull]：只取 map 会让随机池丢失，随机区就不出声了。
     */
    internal fun parse(json: String): Map<String, Sound> = parseFull(json).map

    /** 音频文件名合法性：非空、无路径分隔符、无 `..`、不像绝对路径 */
    private fun safeFileName(name: String): Boolean {
        if (name.isEmpty()) return false
        if (name.contains('/') || name.contains('\\')) return false
        if (name.contains("..")) return false
        if (name.startsWith(".")) return false
        return true
    }
}
