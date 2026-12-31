/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.keysound

import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber

/**
 * App **自带**音效（000 标准通用）。
 *
 * 【它不是主题】四条件在 `assets/sfx/000_{click,hold,delete,send}.wav`，
 * 资源随 APK 走；主题包带 `enhance.sfx` 时优先用主题的，这里只是**兜底**：
 * 没主题声效、也没装音乐键盘插件时，按键还能有声音。
 *
 * 优先级（见 `CommonKeyActionListener.playKeySound`）：
 *   主题声效 > 音乐键盘插件 > 本自带音效
 *
 * 播放用 SoundPool（与 [KeySoundPlayer] 同因：按键要低延迟、可叠播）。
 */
object BuiltinSfx {

    private const val MAX_STREAMS = 8

    /** 连按最小间隔（毫秒），与主题 sfx 的默认值一致 */
    private const val MIN_INTERVAL_MS = 110L

    private val ACTIONS = arrayOf("click", "hold", "delete", "send")

    private var pool: SoundPool? = null
    private val ids = HashMap<String, Int>()
    private val ready = java.util.Collections.synchronizedSet(HashSet<Int>())
    @Volatile
    private var loading = false
    @Volatile
    private var loaded = false
    private var lastPlayAt = 0L

    /** 预热：把四个 wav 灌进 SoundPool（键盘弹起时调；幂等） */
    fun preload() {
        if (loaded || loading) return
        loading = true
        try {
            val ctx = appContext
            val p = SoundPool.Builder()
                .setMaxStreams(MAX_STREAMS)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        // 与音乐键盘/主题声效同一通道：USAGE_MEDIA
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .build()
            p.setOnLoadCompleteListener { _, sampleId, status ->
                if (status == 0) ready.add(sampleId)
            }
            for (a in ACTIONS) {
                val path = "sfx/000_$a.wav"
                // 首选 openFd（零拷贝，要求 wav 不压缩 —— 见 app/build.gradle.kts 的 noCompress）；
                // 万一被压了（老构建 / 其它渠道）就落到「拷到 cache 再 load」的兜底，
                // 不能因为一条路径不通就让自带音效整体哑掉。
                val id = runCatching {
                    ctx.assets.openFd(path).use { fd -> p.load(fd, 1) }
                }.getOrNull()?.takeIf { it != 0 } ?: runCatching {
                    val f = java.io.File(ctx.cacheDir, "sfx_000_$a.wav")
                    ctx.assets.open(path).use { ins -> f.outputStream().use { ins.copyTo(it) } }
                    p.load(f.absolutePath, 1)
                }.getOrDefault(0)
                if (id != 0) ids[a] = id
            }
            pool = p
            loaded = true
        } catch (e: Throwable) {
            Timber.w(e, "builtin-sfx: load failed")
            loading = false
            runCatching { pool?.release() }
            pool = null
            loaded = false
        } finally {
            loading = false
        }
    }

    /**
     * 播一个动作。
     *
     * @param action click / hold / delete / send
     * @return true = 已接下这次发声（调用方别再往下走别的通路）
     */
    fun play(action: String): Boolean {
        val p = pool ?: return false
        val id = ids[action] ?: return false
        if (!ready.contains(id)) return false
        val now = SystemClock.uptimeMillis()
        if (now - lastPlayAt < MIN_INTERVAL_MS) return true
        lastPlayAt = now
        // 音量：主题设置页「音效音量」（0.1–2.0 倍，默认 1.0）
        val vol = KeySfx.volume()
        runCatching { p.play(id, vol, vol, 1, 0, 1f) }
            .onFailure { Timber.w(it, "builtin-sfx: play failed") }
        return true
    }

    /** 是否已就绪（采样真加载完，能播） */
    fun ready(): Boolean = pool != null && ready.isNotEmpty()

    /**
     * 是否已经接管（预热带过，四个 id 都拿到了）。
     * 与 [ready] 的区别：ready 要等 SoundPool 回调，prepared 只表示「这批采样在手上」，
     * 用来判断「这一下按键该不该压掉系统按键音」——只要装了自带音效，系统音就不该再响。
     */
    fun prepared(): Boolean = loaded && ids.isNotEmpty()

    /** 释放（应用退出时） */
    fun release() {
        runCatching { pool?.release() }
        pool = null
        ids.clear()
        ready.clear()
        loaded = false
        lastPlayAt = 0L
    }
}
