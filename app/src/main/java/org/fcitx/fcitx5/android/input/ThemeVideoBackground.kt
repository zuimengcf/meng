/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.TextureView
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import timber.log.Timber
import java.io.File

/**
 * 主题的**视频背景层**（`Theme.Custom.backgroundVideo` 指向的 mp4）。
 *
 * ## 它在界面上的位置
 *
 * 垫在 [InputView] 的 customBackground（静态背景图/色底）**之上**、所有按键**之下**：
 * 视频能播就盖住静态图；播不了（解码失败/文件没了/不给用）本层保持透明，
 * 静态海报照常在后头——所以带视频的主题包里必须同时有一张静态图。
 *
 * ## 为什么用 MediaPlayer + TextureView
 *
 * - 不引新依赖：ExoPlayer(media3) 能离线拿到，但为一条 6 秒循环视频多拖 2MB
 *   依赖不划算；MediaPlayer 是系统自带的。
 * - 不用 VideoView/SurfaceView：SurfaceView 在输入法窗口里是与 View 树分离的
 *   Surface 层，z 序和截屏/圆角全靠系统，容易盖住按键或闪黑；TextureView 是
 *   普通 View，直接跟 View 树一起合成，INPUT 窗口里稳。
 *
 * ## 循环与静音
 *
 * `isLooping = true` + 音量设 0（`setVolume(0f, 0f)`）——素材本身就是无声循环
 * （有的带一条音轨，静音后等于忽略了）。
 *
 * 解码/渲染尺寸变化时按 **CENTER_CROP** 铺满（与 customBackground 的
 * `ScaleType.CENTER_CROP` 同口径）：算一个缩放+平移矩阵给 TextureView。
 */
class ThemeVideoBackground(context: android.content.Context) : TextureView(context),
    TextureView.SurfaceTextureListener, MediaPlayer.OnPreparedListener,
    MediaPlayer.OnErrorListener, MediaPlayer.OnCompletionListener {

    private var player: MediaPlayer? = null
    /** 当前用的 Surface 包装（与 surfaceTexture 成对，releasePlayer 时一起放） */
    private var surface: android.view.Surface? = null
    /** 当前这次播放要用的文件（空 = 无视频背景） */
    private var currentPath: String = ""

    /**
     * 视频背景要不要**循环**：接「动画循环播放」开关（[ThemeManager.prefs.enhanceAnimLoop]）。
     *
     * 【为什么复用增强动画的循环开关】视频背景也是「一直在动的东西」，
     * 端上把它和增强动画统一由「动画循环播放」控制：默认关（播一遍停在末帧），
     * 想让它一直动再自己打开。用户关掉后视频应停在最后一帧，不再绕回。
     */
    private fun loopEnabled(): Boolean =
        ThemeManager.prefs.enhanceAnimLoop.getValue()

    /**
     * 播放中途把循环开关拨了 → 立刻反映到正在播的播放器上。
     *
     * 【为什么需要】`isLooping` 只在 [startPlayer] 时设置一次；用户在键盘还开着时
     * 去设置页拨「动画循环播放」，若不推一次，正在播的视频还是旧状态。
     */
    fun applyLoop() {
        runCatching {
            player?.isLooping = loopEnabled()
        }
    }

    init {
        isOpaque = false
        surfaceTextureListener = this
    }

    /** 换成这个文件播放；空 = 停掉并隐藏 */
    fun setVideo(path: String) {
        val p = path.trim()
        if (p == currentPath) {
            // 同一个文件：已准备好了就补一次播放（键盘重建后 surface 是新的）
            return
        }
        currentPath = p
        releasePlayer()
        if (p.isEmpty()) {
            visibility = GONE
            return
        }
        visibility = VISIBLE
        // surface 已经就绪（attach 过又来换主题）→ 立刻起播
        if (isAvailable) startPlayer()
    }

    fun currentVideo(): String = currentPath

    /**
     * 键盘收起：暂停解码（视图还挂着，只是不可见了）。
     * 再弹起时 [resume] 接着播——比 release 再重建便宜，也不用重读文件。
     */
    fun pause() {
        runCatching { player?.takeIf { it.isPlaying }?.pause() }
    }

    fun resume() {
        runCatching {
            val mp = player
            if (mp != null) {
                if (!mp.isPlaying) mp.start()
            } else if (currentPath.isNotEmpty() && isAvailable) {
                startPlayer()
            }
        }
    }

    /** 释放播放器（键盘卸下 / 换主题 / 关背景层开关都要调，否则后台还在解码烧电） */
    fun releasePlayer() {
        runCatching {
            player?.let {
                it.setOnPreparedListener(null)
                it.setOnErrorListener(null)
                it.setOnCompletionListener(null)
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        player = null
        runCatching { surface?.release() }
        surface = null
    }

    private fun startPlayer() {
        val p = currentPath
        if (p.isEmpty()) return
        val f = File(p)
        if (!f.isFile) {
            Timber.w("Background video missing: $p")
            return
        }
        val st = surfaceTexture ?: return   // surface 还没好，等 onSurfaceTextureAvailable
        releasePlayer()
        runCatching {
            val mp = MediaPlayer()
            player = mp
            val sf = android.view.Surface(st)
            surface = sf
            mp.setOnPreparedListener(this)
            mp.setOnErrorListener(this)
            mp.setOnCompletionListener(this)
            mp.setSurface(sf)
            mp.setDataSource(f.path)
            mp.setVolume(0f, 0f)
            mp.isLooping = loopEnabled()
            mp.prepareAsync()
        }.onFailure {
            Timber.w(it, "Background video setup failed: $p")
            releasePlayer()
        }
    }

    override fun onPrepared(mp: MediaPlayer) {
        runCatching {
            mp.start()
            applyCenterCrop()
        }.onFailure { Timber.w(it, "Background video start failed") }
    }

    override fun onCompletion(mp: MediaPlayer) {
        // 循环开（isLooping 正常会自己绕回）→ 个别机型 completion 后不重播，这里兜一次；
        // 循环关 → 停在最后一帧，不再绕回（用户在设置里把「动画循环播放」关掉就是这样）。
        if (!loopEnabled()) return
        runCatching {
            if (currentPath.isNotEmpty() && player === mp) {
                mp.seekTo(0)
                mp.start()
            }
        }
    }

    override fun onError(mp: MediaPlayer, what: Int, extra: Int): Boolean {
        Timber.w("Background video error what=%d extra=%d (%s)", what, extra, currentPath)
        releasePlayer()
        // 这一层透明留白，静态背景图在下面照常显示
        return true
    }

    // ── SurfaceTextureListener ──

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        startPlayer()
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
        applyCenterCrop()
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        releasePlayer()
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
        // no-op：每帧回调，什么都不做
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyCenterCrop()
    }

    /** CENTER_CROP：取 max(宽比, 高比) 缩放，居中裁切（与 ImageView.CENTER_CROP 同解） */
    private fun applyCenterCrop() {
        val mp = player ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val mw = mp.videoWidth.toFloat()
        val mh = mp.videoHeight.toFloat()
        if (vw <= 0f || vh <= 0f || mw <= 0f || mh <= 0f) return
        val scale = maxOf(vw / mw, vh / mh)
        val scaledW = mw * scale
        val scaledH = mh * scale
        val dx = (vw - scaledW) * 0.5f
        val dy = (vh - scaledH) * 0.5f
        val m = Matrix()
        m.setScale(scaledW / vw, scaledH / vh)
        m.postTranslate(dx, dy)
        setTransform(m)
    }
}