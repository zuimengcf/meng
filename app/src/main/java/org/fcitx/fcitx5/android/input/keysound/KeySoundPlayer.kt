/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keysound

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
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
                val f = File(dir, name)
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
     */
    fun play(sound: KeySoundConfig.Sound, sustain: Boolean = true) {
        val p = pool ?: return
        val id = sampleIds[sound.file] ?: return
        // 未就绪：静默跳过（加载只在预热时发生，几百毫秒后自然恢复）
        if (!readyIds.contains(id)) return
        runCatching {
            val streamId = p.play(id, sound.volume, sound.volume, 1, 0, sound.rate)
            // 【不延音：新音起来之后，再把上一个停掉】
            //
            // 顺序必须是「先 play 新的，再 stop 旧的」，不能反过来。
            // 反过来写（先 stop 再 play）曾经造成两个明显故障：
            //   ① 快速打字时只剩一个音——每次都在掐掉上一条流，听感是断的；
            //   ② 长按退格一直重复同一个音——每 50ms 一次的重复里，
            //      刚起的音立刻被下一轮 stop 掐成碎片，只剩起音的那一下。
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
            }
            if (streamId != 0) lastStreamId = streamId
        }.onFailure { Timber.w(it, "key-sound: play failed") }
    }

    /** 释放全部采样（插件关掉/换音色时调用） */
    fun release() {
        runCatching { pool?.release() }
        pool = null
        sampleIds.clear()
        lastStreamId = 0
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