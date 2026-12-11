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

    /** 当前已加载的是哪个插件、哪批文件（换插件/换音色要重载） */
    private var loadedPluginId: String? = null
    private var loadedSignature: String? = null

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
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .build()
            val dir = pluginDir(context, pluginId)
            for (name in files) {
                val f = File(dir, name)
                if (!f.isFile) continue
                // load 的第三个参数是优先级，1 = 普通
                val id = runCatching { p.load(f.absolutePath, 1) }.getOrDefault(0)
                if (id != 0) sampleIds[name] = id
            }
            pool = p
            loadedPluginId = pluginId
            loadedSignature = signature
        } catch (e: Throwable) {
            Timber.w(e, "key-sound: load failed")
            release()
        } finally {
            loading = false
        }
    }

    /**
     * 播一次。按键路径调用，**不阻塞**（SoundPool.play 是即时投递）。
     *
     * sampleId 还没加载完（load 异步返回 0 之前）时静默跳过——
     * 表现为「键盘刚弹起的那一下不响」，比卡顿好得多。
     */
    fun play(sound: KeySoundConfig.Sound) {
        val p = pool ?: return
        val id = sampleIds[sound.file] ?: return
        runCatching {
            p.play(id, sound.volume, sound.volume, 1, 0, sound.rate)
        }.onFailure { Timber.w(it, "key-sound: play failed") }
    }

    /** 释放全部采样（插件关掉/换音色时调用） */
    fun release() {
        runCatching { pool?.release() }
        pool = null
        sampleIds.clear()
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
     */
    fun enabled(): Boolean = pool != null && sampleIds.isNotEmpty()
}