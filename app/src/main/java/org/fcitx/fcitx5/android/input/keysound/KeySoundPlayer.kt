/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keysound

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import timber.log.Timber
import java.io.File

/**
 * 按键发声的**播放**层。
 *
 * 【为什么用 SoundPool 而不是 MediaPlayer】
 * 面板里的 SOUND 通道用 MediaPlayer（点一下加载一次文件），几十毫秒的启动延迟
 * 对「点面板格子」无所谓。但按键是连续动作，一秒能敲十几个键：
 *  - MediaPlayer 每次 prepare 要读文件头、申请解码器，敲快时前面的还没响完后面就排队；
 *  - SoundPool 在初始化时把音频**整段解码进内存**，按键时只是一次 play() 调用，
 *    延迟在十几毫秒量级，且天然支持同一采样叠播（快速连击不会互相掐断）。
 *
 * 【为什么变速要自己算】
 * SoundPool 的 rate 参数同时改变速度和音高——这正好是音乐键盘需要的
 * （半音 = 下方自然音 × 2^(1/12)），与 MediaPlayer 的 playbackParams 行为一致。
 * 所以插件算好的 rate 原样传进来即可。
 *
 * 【内存】每种音色 21 个采样 × 约 8K = 不到 1MB 解压后，可接受；
 * 换音色时整批释放重载，不累积。
 */
object KeySoundPlayer {

    /** 同时最多几个发声流（快速连击时旧流被新流顶掉，而不是无限建流） */
    private const val MAX_STREAMS = 12

    /** SoundPool 与它已加载的 sampleId 表；null = 还没加载 */
    private var pool: SoundPool? = null
    /** 文件名 → sampleId */
    private val sampleIds = HashMap<String, Int>()
    /**
     * 上一条流的 id。
     *
     * 【为什么只需要记住一条】「不延音」的语义是「同一时刻只响一个音」，
     * 所以只有最近起的这条流需要被下一次按键停掉。记一整张表反而危险——
     * SoundPool 的 streamId 会复用，表里那些「早已响完」的 id 可能已经被
     * 分配给了新流，逐个 stop 会把新音一起掐掉（曾经的快速打字丢音、长按退格
     * 死音的故障就是这么来的）。
     */
    private var lastStreamId = 0

    /**
     * 上一条流「该响到什么时候」（uptimeMillis）。0 = 没有正在响的流。
     *
     * 【为什么需要它】不延音时每次按键都会停掉上一条流。如此快速的连击
     * （比如长按退格 50ms 一次、或打字手速 10 次/秒）里，每一下都在上一声
     * 刚起头时就掐断它——用户听到的是碎成一片的残响，而不是一个个音。
     *
     * 【冷却从哪来】采样时长由插件给的 rate 决定（rate 越大播得越快），
     * 这里记住「这条流按当前 rate 还能响多久」，冷却期内直接拒绝新音。
     * 冷却上限另有 [MAX_COOLDOWN_MS] 兜底：实际冷却取
     * `min(采样时长 / rate, 500ms)`。
     */
    private var lastStreamUntil = 0L

    /**
     * 冷却兜底值（毫秒）：插件没声明 `cooldownMs` 时用它。
     *
     * 【为什么还要兜底】冷却语义由插件决定（它知道自己给的采样多长），
     * 但旧插件可能不声明这个字段。没有兜底的话冷却会变成 0，
     * 等于「每一下都掐断上一个」——那正是这个功能要解决的问题。
     *
     * 500 是个安全的中间值：正常打字 8～10 次/秒（间隔 100～130ms），
     * 一按就有反馈；同时让每个音留出半秒尾巴，听感不碎。
     */
    private const val FALLBACK_COOLDOWN_MS = 500L

    /**
     * 已经真正加载完成（onLoadComplete 回调过）的 sampleId 集合。
     *
     * 【为什么需要这一层】SoundPool.load() 返回的 id 是**立即**拿到的，但解码是异步的：
     * 在 onLoadComplete 之前调用 play(id) 会静默失败（返回 0，不报错）。
     * 旧实现只看「sampleIds 是否非空」就允许播放，于是键盘刚弹起那几下手按了没声音，
     * 用户会认为「这插件根本不响」。现在只让真正就绪的采样参与播放。
     */
    private val readyIds = java.util.Collections.synchronizedSet(HashSet<Int>())
    /** 当前已加载的是哪个插件、哪批文件（换插件/换音色要重载） */
    private var loadedPluginId: String? = null
    private var loadedSignature: String? = null
    /** 诊断：记录最近一次加载结果，便于排查「为什么没声音」（可由设置页/日志查看） */
    @Volatile
    var lastLoadReport: String = ""
        private set

    /** 加载中：避免键盘弹起与按键同时触发两次 load */
    @Volatile
    private var loading = false

    /**
     * 确保 [pluginId] 目录下这批文件已加载进 SoundPool。
     *
     * 【不阻塞按键】加载在调用线程上异步推进（SoundPool.load 本身就是异步的），
     * 按键路径只会在加载完成后才查到 sampleId；加载期间按键静音，但不卡顿。
     *
     * @param files 需要加载的文件名集合（由映射表决定，不是目录全量扫描——
     *              目录里可能有几十个音色的几百个文件，只加载当前音色那批）
     */
    fun ensureLoaded(context: Context, pluginId: String, files: Collection<String>) {
        if (files.isEmpty()) return
        val signature = pluginId + "|" + files.sorted().joinToString(",")
        if (signature == loadedSignature && pool != null) return
        if (loading) return
        loading = true
        try {
            // 换音色：旧 pool 里的采样已无意义，整体丢弃
            release()
            val p = SoundPool.Builder()
                .setMaxStreams(MAX_STREAMS)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        // USAGE_MEDIA 而非 ASSISTANCE_SONIFICATION：
                        // SONIFICATION 走「辅助提示音」通道，音量跟系统提示音走，
                        // 很多机型在静音/低提示音量下会被压到听不见，也会被
                        // 「触摸音效」开关一起关掉。音乐键盘是用户在弹奏，
                        // 属于媒体内容，走 MEDIA 通道才能按媒体音量出声。
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .build()
            // 加载完成回调：只有回调过的 sampleId 才是真正可播的
            p.setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0) readyIds.add(sampleId)
            }
            val dir = pluginDir(context, pluginId)
            var found = 0
            var loaded = 0
            for (name in files) {
                // 与 IMAGE/SOUND 通道同一套解析：裸名走根目录（老契约），
                // 相对路径走 assets/ 子目录。越界返回 null 就跳过这一条，
                // 不能因为配置里写了个坏名字就让整池音频都加载不了。
                val f = org.fcitx.fcitx5.android.plugin.PluginFs.resolveUnder(dir, name)
                    ?: continue
                if (!f.isFile) continue
                found++
                // load 的第三个参数是优先级，1 = 普通
                val id = runCatching { p.load(f.absolutePath, 1) }.getOrDefault(0)
                if (id != 0) {
                    sampleIds[name] = id
                    loaded++
                }
            }
            pool = p
            loadedPluginId = pluginId
            loadedSignature = signature
            lastLoadReport = "files=${files.size} found=$found loaded=$loaded dir=$dir"
        } catch (e: Throwable) {
            Timber.w(e, "key-sound: load failed")
            lastLoadReport = "load failed: ${e.message}"
            release()
        } finally {
            loading = false
        }
    }

    /**
     * 播一次。按键路径调用，**不阻塞**（SoundPool.play 是即时投递）。
     *
     * 只播 [readyIds] 里的采样：load() 返回的 id 在 onLoadComplete 之前不可播，
     * 强行 play 会静默失败。加载期间按键静音，但不卡顿。
     *
     * @param sustain 多个音能否同时衰减到自然结束
     * @param waitFull 不延音时，是否「等上一个音响完再发新音」。
     *   true（默认）= 用户真的关掉了延音，每个音要听得完整，冷却期内直接不出声；
     *   false = 连发场景（按住退格之类），要的是高频替换，不等冷却、直接顶掉上一个。
     *   两者是不同诉求：「打字每个音都完整」与「连发有连续反馈」不能用一个策略。
     */
    fun play(sound: KeySoundConfig.Sound, sustain: Boolean = true, waitFull: Boolean = true) {
        val p = pool ?: return
        val id = sampleIds[sound.file] ?: return
        // 未就绪：静默跳过（加载只在预热时发生，几百毫秒后自然恢复）
        if (!readyIds.contains(id)) return

        // 【不延音 + 要播完整：冷却期内直接不出声】
        //
        // 旧实现是「新音起来后停掉上一个」，所以每一下都在上一声刚起头时把它掐断。
        // 采样有 1400ms，手速快时 100ms 一次——听到的永远是起音和一截残响，
        // 不是完整的音。用户要的是「关掉延音后，每个音响完整」，
        // 而「响完整」与「新音立刻压掉旧音」本来就不相容，只能二选一：
        //   · 要完整 → 旧音还在响时不发新音（本实现，waitFull=true）；
        //   · 要即时反馈 → 继续掐断（连发场景，waitFull=false）。
        val now = SystemClock.uptimeMillis()
        if (!sustain && waitFull && now < lastStreamUntil) return
        runCatching {
            val streamId = p.play(id, sound.volume, sound.volume, 1, 0, sound.rate)
            // 【不延音：还要把上一条清掉】
            // 冷却已过时上一条按理已响完；但量不出时长（非 WAV）时冷却退化成
            // 固定上限，可能比实际采样短，所以仍然 stop 一次，
            // 保证「同一时刻只有一个音」这条语义不被破。
            //
            // 【为什么还要比对 lastStreamId != streamId】
            // SoundPool 的 streamId 是在 1..MAX_STREAMS 里**复用**的：
            // 12 条流用满后，下一次 play 会拿回某个已经不再活动的旧 id。
            // 若此时无条件 stop(lastStreamId)，停掉的很可能就是刚 play 的这条新流
            // ——声音凭空消失，而且只在手快时出现，极难复现。
            // 相等就说明 id 已被复用、旧流本身就已被新流顶替，不需要也不能再 stop。
            if (!sustain) {
                val prev = lastStreamId
                if (prev != 0 && prev != streamId) runCatching { p.stop(prev) }
                // 只有「等它响完」的模式才记冷却；连发模式下一按就该立刻顶掉
                lastStreamUntil = if (waitFull) now + cooldownOf() else 0L
            }
            if (streamId != 0) lastStreamId = streamId
        }.onFailure { Timber.w(it, "key-sound: play failed") }
    }
/**
     * 这个音「该冷却多久」——用于不延音时保证它响得完整。
     *
     * 【插件的声明优先】插件通过 `cooldownMs` 说多长时间合适，宿主照办；
     * 旧插件没这个字段时退回 [FALLBACK_COOLDOWN_MS]。
     *
     * 【为什么不再按采样时长算】1400ms 的采样按实际长度冷却，打字就变成
     * 一秒一下，反馈全没了。实测下来冷却该由「手速」决定而不是「采样长度」：
     * 让每个音留半秒尾巴，听感连续，比强行播完整更符合打字场景。
     * 用户想听完整就在插件设置里把冷却填到 1400。
     *
     * @return 0 = 不冷却（插件显式要求），每次按键都立刻发声
     */
    private fun cooldownOf(): Long {
        val declared = KeySoundConfig.cooldownMs()
        if (declared >= 0L) return declared
        return FALLBACK_COOLDOWN_MS
    }

    /**
     * 释放全部采样（插件关掉/换音色时调用）
     */
    fun release() {
        runCatching { pool?.release() }
        pool = null
        sampleIds.clear()
        lastStreamId = 0
        lastStreamUntil = 0L
        readyIds.clear()
        loadedPluginId = null
        loadedSignature = null
    }

    /** 当前已加载的插件 id（诊断用） */
    fun loadedPlugin(): String? = loadedPluginId

    /** 插件音频目录：与 SOUND / IMAGE 通道同一路径规则 */
    private fun pluginDir(context: Context, pluginId: String) =
        File(File(context.filesDir, "plugins/$pluginId"), "")

    /**
     * 按键字符 → 是否需要发声的快速判定（供监听器在热路径上少走一层）。
     *
     * 与 [KeySoundConfig.soundOf] 的区别：这里不返回播放参数，只回答「响不响」，
     * 让调用方可以在拿不到参数时立刻返回，避免多余的对象分配。
     *
     * 【为什么看 readyIds 而不是 sampleIds】load() 返回 id 只是「已排队」，
     * 解码完成前 play 无效。用 readyIds 判定才不会「看起来该响却不出声」。
     */
    fun enabled(): Boolean = pool != null && readyIds.isNotEmpty()
}