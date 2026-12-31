/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import org.fcitx.fcitx5.android.data.theme.EnhanceSfx
import timber.log.Timber
import java.io.File

/**
 * 增强主题的**声效**处理器：主题包自带 `sfx` 时，按键发声改走这里。
 *
 * ## 与音乐键盘（[org.fcitx.fcitx5.android.input.keysound.KeySoundBridge]）的关系
 *
 * 两者互不相干、可以并存：
 *  - 音乐键盘是**插件**，按字符查音高表，能叠延迟（sustain）；
 *  - 主题声效是**主题自带**的四个动作（click / delete / hold / send），
 *    就是一段段固定采样，没有音高概念。
 *
 * 【为什么主题声效优先】用户换到这个主题就是想听它的声音；若同时装着音乐键盘，
 * 两套声音叠在一起只会糊。所以「有主题声效」时委托对方**不要**再响（见
 * [EnhanceSfxBridge.play] 的返回值与调用点的判断）。
 *
 * ## 参数全来自主题包
 *
 * `minIntervalMs` 是主题给的连按最小间隔（默认 110ms，与旧 RANDOM_MIN_INTERVAL_MS
 * 同一量级）；`files` 是动作名 → 包内文件名。
 */
object EnhanceSfxBridge {

    /** 同时最多几条流 */
    private const val MAX_STREAMS = 8

    private var pool: SoundPool? = null
    /** 动作名 → sampleId */
    private val ids = HashMap<String, Int>()
    private val ready = java.util.Collections.synchronizedSet(HashSet<Int>())
    private var loadedSig: String? = null
    private var lastPlayAt = 0L
    private var minInterval = 110L

    /** 动作名 → 该动作对应的主题包文件绝对路径（由 Theme 落盘后给出） */
    @Volatile
    private var files: Map<String, String> = emptyMap()

    /**
     * 按主题配置装/换一批声效。
     *
     * @param files 动作名 → 文件绝对路径（已从 enhanceFiles 解析出来）；空表 + profile>0 = 合成模式
     * @param minIntervalMs 连按最小间隔
     */
    fun attach(context: Context, files: Map<String, String>, minIntervalMs: Int) {
        this.files = files
        minInterval = minIntervalMs.toLong().coerceAtLeast(0L)
        val sig = files.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
        if (sig == loadedSig && pool != null) {
            // 同一批文件重装（例如换了主题但文件一样）：留在原地，不重置正在响的流
            return
        }
        load(context, sig)
    }

    /**
     * 合成模式：配好一套由 [org.fcitx.fcitx5.android.input.keysound.SfxSynth]
     * 现场渲染的四动作 PCM（AudioTrack 直播，不经 SoundPool 文件加载）。
     *
     * @param set 渲染好的四动作（click/hold/delete/send）
     */
    fun attachSynth(set: org.fcitx.fcitx5.android.input.keysound.SfxSynth.Set, minIntervalMs: Int) {
        detach()
        files = emptyMap()
        minInterval = minIntervalMs.toLong().coerceAtLeast(0L)
        synth = set
        synthMode = true
    }

    /** 当前是否合成模式 */
    @Volatile
    private var synthMode = false

    /** 合成模式的四动作 PCM */
    @Volatile
    private var synth: org.fcitx.fcitx5.android.input.keysound.SfxSynth.Set? = null

    /** AudioTrack（合成模式每次 play 建一条静态轨，播完释放） */
    private var track: android.media.AudioTrack? = null

    private fun load(context: Context, sig: String) {
        runCatching {
            release()
            if (files.isEmpty()) {
                loadedSig = sig
                return
            }
            val p = SoundPool.Builder()
                .setMaxStreams(MAX_STREAMS)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        // USAGE_MEDIA：键盘声效属于「播放内容」，走媒体通道才不会被
                        // 系统提示音音量压到听不见（与音乐键盘同一判断）
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .build()
            p.setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0) ready.add(sampleId)
            }
            for ((action, path) in files) {
                val f = File(path)
                if (!f.isFile) continue
                val id = runCatching { p.load(f.absolutePath, 1) }.getOrDefault(0)
                if (id != 0) ids[action] = id
            }
            pool = p
            loadedSig = sig
        }.onFailure {
            Timber.w(it, "enhance-sfx: load failed")
            loadedSig = sig
        }
    }

    fun enabled(): Boolean = (pool != null && ready.isNotEmpty()) || (synthMode && synth != null)
    /**
     * 为某个动作发声。
     *
     * @return true = 这次按键的声音归主题声效管了（调用方别再让音乐键盘响）；
     *         false = 没有主题声效 / 该动作没配文件 / 正在节流 → 交回原路径。
     */
    fun play(action: String): Boolean {
        val now = SystemClock.uptimeMillis()
        val throttled = now - lastPlayAt < minInterval
        // 合成模式：AudioTrack 直播预渲染的 PCM
        if (synthMode) {
            val set = synth ?: return false
            if (throttled) return true
            lastPlayAt = now
            playSynth(when (action) {
                "click" -> set.click; "hold" -> set.hold
                "delete" -> set.delete; "send" -> set.send
                else -> return true
            })
            return true
        }
        val p = pool ?: return false
        val id = ids[action] ?: return false
        if (!ready.contains(id)) return false
        if (throttled) return true
        lastPlayAt = now
        // 音量：主题设置页「音效音量」（0.1–2.0 倍，默认 1.0），每次现读，拖滑块即生效
        val vol = org.fcitx.fcitx5.android.input.keysound.KeySfx.volume()
        runCatching { p.play(id, vol, vol, 1, 0, 1f) }
            .onFailure { Timber.w(it, "enhance-sfx: play failed") }
        return true
    }
    /** 合成模式播放：静态 AudioTrack，一条播完自然结束，新播放顶掉旧的 */
    private fun playSynth(r: org.fcitx.fcitx5.android.input.keysound.SfxSynth.Rendered) {
        runCatching {
            track?.let { runCatching { it.stop() }; runCatching { it.release() } }
            val t = android.media.AudioTrack.Builder()
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(48000)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(r.pcm.size * 2)
                .build()
            t.write(r.pcm, 0, r.pcm.size)
            // 音量同 SoundPool 分支：读「音效音量」倍率（AudioTrack 的 setVolume 也可 >1）
            t.setVolume(org.fcitx.fcitx5.android.input.keysound.KeySfx.volume())
            t.play()
            track = t
        }.onFailure { Timber.w(it, "enhance-sfx: synth play failed") }
    }
    /** 是否「这个主题带声效」（哪怕此刻节流/未就绪，只要配了就算，让调用方别再走音乐键盘） */
    fun hasSfx(): Boolean = files.isNotEmpty() || (synthMode && synth != null)
    fun detach() {
        files = emptyMap()
        loadedSig = null
        synth = null
        synthMode = false
        release()
    }
private fun release() {
        track?.let { runCatching { it.stop() }; runCatching { it.release() } }
        track = null
        runCatching { pool?.release() }
        pool = null
        ids.clear()
        ready.clear()
        lastPlayAt = 0L
    }
}