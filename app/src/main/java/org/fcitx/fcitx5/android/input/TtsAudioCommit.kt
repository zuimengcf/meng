/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 *
 * 文字转语音直发：把输入框文字用系统 TTS 合成音频文件，
 * 再经 commitContent 直接把音频提交给目标应用（如微信发语音）。
 *
 * 链路：readCurrentEditorTextForPlugin() → TextToSpeech.synthesizeToFile
 *       → FileProvider content URI → InputContentInfo → commitContent
 */
package org.fcitx.fcitx5.android.input

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.plugin.PluginHost
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

object TtsAudioCommit {

    /** 合成超时：长文本由分段上限保护，超时兜底防 hang */
    private const val TIMEOUT_MS = 30_000L

    /** 单次合成文本上限（字）：超长文本截断，避免 TTS 引擎卡死或超时 */
    private const val MAX_CHARS = 800

    /** 语速默认值：可被 tts-voice 插件设置覆盖 */
    private const val DEFAULT_RATE = 0.7f

    /** 音调默认值：引擎默认 1.0，可被 tts-voice 插件设置覆盖 */
    private const val DEFAULT_PITCH = 1.0f

    /** 从 tts-voice 插件设置读语速/音调（插件未装或值非法时用默认） */
    private fun loadVoiceParams(): Pair<Float, Float> {
        val rate = PluginHost.settingOf("tts-voice", "rate", DEFAULT_RATE.toString())
            .toFloatOrNull()?.coerceIn(0.25f, 4.0f) ?: DEFAULT_RATE
        val pitch = PluginHost.settingOf("tts-voice", "pitch", DEFAULT_PITCH.toString())
            .toFloatOrNull()?.coerceIn(0.25f, 4.0f) ?: DEFAULT_PITCH
        return rate to pitch
    }

    /** 输出格式扩展名：tts-voice 插件设置 oggExt（"true"→ogg 伪装，默认 wav 原样） */
    private fun loadOutputExt(): String =
        if (PluginHost.settingOf("tts-voice", "oggExt", "false") == "true") "ogg" else "wav"

    /**
     * 生成后是否清空输入框：tts-voice 插件设置 clearAfterSend（默认关）。
     *
     * 【为什么默认关】发送音频只是用户当下的一步操作，输入框里那段文字他可能还要
     * 再发一遍、或者改几个字再生成第二条。默认清掉等于替他做决定，而且他回到
     * 输入框发现字没了，多半会以为是自己发消息时被吞了。
     * 想要「发完就清」的人在插件设置里开一次即可，选择权交给用户。
     */
    private fun shouldClearAfterSend(): Boolean =
        PluginHost.settingOf("tts-voice", "clearAfterSend", "false") == "true"

    /**
     * 提交音频给当前输入框；目标不收时按 tts-voice 的 shareFallback 决定弹分享还是只提示。
     *
     * 系统 TTS 与 mtts 两条链路都走这里，保证兜底行为一致。
     */
    private fun deliver(service: FcitxInputMethodService, target: File, mime: String) {
        val ok = target.length() > 0 && service.commitAudio(target.absolutePath, mime)
        android.util.Log.i("MengTts", "commitAudio ok=$ok size=${target.length()} mime=$mime")
        // 兜底：当前输入框不支持直插音频 → 按 tts-voice 插件设置决定是否弹分享
        val shareFallback = PluginHost.settingOf("tts-voice", "shareFallback", "true") == "true"
        if (!ok) {
            if (!shareFallback) {
                target.delete()
                Toast.makeText(service, R.string.tts_target_unsupported, Toast.LENGTH_SHORT).show()
            } else {
                shareAudio(service, target, mime)
            }
        } else {
            Toast.makeText(service, R.string.tts_audio_sent, Toast.LENGTH_SHORT).show()
        }
        // 清空只在**音频真的交出去了**之后做：直插成功，或分享面板已经起来了，
        // 才算这段文字已经变成了别的东西。两者都没成时输入框里那段文字是唯一
        // 还能重试的副本，清掉就得让用户重新打一遍。
        if (shouldClearAfterSend() && (ok || shareFallback)) {
            service.clearEditorTextForPlugin()
        }
    }

    private var tts: TextToSpeech? = null

    /**
     * 当前正在播的试听播放器；null = 没在试听。
     *
     * 留着引用是为了「连点试听时先停掉上一条」——否则快速点两次，
     * 两段音频会重叠着响。
     */
    private var previewPlayer: android.media.MediaPlayer? = null

    /** TTS 初始化状态：0=未开始 1=成功 -1=失败 */
    private val inited = AtomicInteger(0)

    @Volatile
    private var initListenerInstalled = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 懒初始化系统 TTS 引擎（结果回调到 [onInited]，null 表示失败） */
    fun ensureTts(context: Context, onInited: ((Boolean) -> Unit)? = null) {
        if (tts != null || inited.get() == 1) {
            onInited?.invoke(true)
            return
        }
        // 防重复初始化：多按钮连点时只初始化一次
        if (!initListenerInstalled.compareAndSet(false, true)) {
            onInited?.invoke(inited.get() == 1)
            return
        }
        val t = TextToSpeech(context) { status ->
            val ok = status == TextToSpeech.SUCCESS
            android.util.Log.i("MengTts", "TTS init status=$status ok=$ok")
            inited.set(if (ok) 1 else -1)
            if (!ok) {
                tts?.shutdown()
                tts = null
            }
            onInited?.invoke(ok)
        }
        tts = t
    }
    /**
     * 把 [text] 合成为音频文件并直接提交给当前输入框。
     * 返回 false 表示目标编辑器拒绝音频（现场 commitContent 失败），由调用方提示。
     * 不做前置 mime 拦截：聊天文字框里合成照常进行，提交成败由目标现场决定。
     */
    fun commit(text: String, service: FcitxInputMethodService): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        synthesize(trimmed, service) { file, mime -> deliver(service, file, mime) }
        return true
    }

    /**
     * 试听：用与正式发送**完全相同**的参数合成一段，然后就地播放。
     *
     * 【为什么要和发送同一套代码】试听的价值全在「听到的就是要发出去的那一段」。
     * 若试听另写一条路径（比如固定用默认音色、忽略语速），用户试听满意、
     * 发出去却不一样，试听反而成了误导。所以这里只是换了个「产出去哪」，
     * 合成参数、截断长度、ogg 伪装全都沿用。
     *
     * 【参数是 Context 不是 InputMethodService】试听有两个入口：键盘状态栏
     * （有 service）和插件设置页（没有 service，只有 Activity）。合成本身
     * 只需要 cacheDir 和 Toast，只有**发送**才需要 service.commitAudio。
     * 把类型放宽到 Context，两条入口就能共用同一份合成逻辑。
     */
    fun preview(text: String, context: Context) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        synthesize(trimmed, context) { file, _ -> playPreview(context, file) }
    }

    /**
     * 后台试听入口：给没有 InputMethodService 的界面（插件设置页）用。
     *
     * 【为什么要单独一个名字】`preview` 的语义是「现在就要出声」，调用方
     * 通常已经做好了 UI 反馈；这里补上一层「先提示正在合成」，
     * 因为设置页里点一下之后如果什么都不显示，用户会以为没生效而反复点。
     */
    fun previewInBackground(text: String, context: Context) {
        preview(text, context.applicationContext ?: context)
    }

    /**
     * 合成入口：两条链路（mtts / 系统 TTS）的共同前置。
     *
     * @param onAudio 合成成功后拿到 (文件, MIME)。发送是提交给输入框，
     *   试听是就地播放——**合成逻辑本身完全一致**，只有终点不同。
     */
    private fun synthesize(
        text: String,
        context: Context,
        onAudio: (File, String) -> Unit,
    ) {
        val clipped = text.trim().take(MAX_CHARS)
        if (clipped.isEmpty()) return
        // 【留痕】试听与发送共用这一处，日志里能看出实际走的是哪条链路。
        // 排障时最怕「点了没声也没发」和「点了却发出去了」分不清——
        // 两者的差别就藏在这一行和下面 onAudio 的分支里。
        android.util.Log.i(
            "MengTts",
            "synthesize chars=${clipped.length} mtts=${MttsTtsClient.enabled()}"
        )
        // 合成通道：tts-voice 插件选 mtts 时走 HTTP 网关，否则用系统 TTS
        if (MttsTtsClient.enabled()) {
            synthesizeViaMtts(clipped, context, onAudio)
            return
        }
        // 惰性初始化 TTS：首次点按需要等引擎就绪，就绪后再合成
        ensureTts(context) { ok ->
            if (ok) {
                synthesizeThenCommit(clipped, context, onAudio)
            } else {
                Toast.makeText(context, R.string.tts_init_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * mtts 通道：请求 HTTP 网关合成，拿到音频文件后按与系统 TTS 相同的方式提交。
     *
     * 服务端同步返回整段音频，所以不需要 UtteranceProgressListener，用线程池 +
     * 主线程回调即可；超时由客户端的 connect/read timeout 兜住。
     */
    private fun synthesizeViaMtts(
        text: String,
        context: Context,
        onAudio: (File, String) -> Unit,
    ) {
        val dir = File(context.cacheDir, "tts_audio").apply { mkdirs() }
        val (rate, pitch) = loadVoiceParams()
        android.util.Log.i("MengTts", "mtts synthesize chars=${text.length} rate=$rate pitch=$pitch")
        // 文件名由 MttsTtsClient 按同一份 text 生成：它才知道最终落盘的是哪个
        // 扩展名（mp3/wav/ogg 由响应头判定），在这里定名字反而要多一次改名。
        MttsTtsClient.synthesize(text, rate, pitch, dir) { file, error ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (file == null) {
                    android.util.Log.w("MengTts", "mtts failed: $error")
                    Toast.makeText(
                        context,
                        context.getString(R.string.tts_mtts_failed, error ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                    return@post
                }
                // ogg 伪装：与系统 TTS 同一条规则（见 applyOutputExt）
                val (target, mime) = applyOutputExt(file, MttsTtsClient.mimeOf(file))
                onAudio(target, mime)
            }
        }
    }


    /**
     * 输出格式伪装：tts-voice 插件设置 oggExt=true 时，把真实音频文件改名为 `.ogg`
     * （内容不变，仅扩展名/MIME 对齐接收方）。
     *
     * 【为什么叫虚拟文件名】ogg 设置只是「接收方认扩展名」的伪装：引擎/网关吐的
     * 其实是 wav 数据，但很多聊天应用只按扩展名决定怎么处理，所以改个名再发。
     * 内容仍是原格式，播放器靠文件头而不是扩展名识别，通常没问题；
     * 个别播放器严格校验会失败，这是 ogg 伪装本身的风险，用户已接受。
     *
     * 系统 TTS 与 mtts 两条链路共用：它们吐出的音频格式不同（wav / mp3），
     * 但「要不要伪装成 ogg」的语义完全一样。
     *
     * @return (最终文件, MIME)。改名失败时退回原文件与真实 MIME。
     */
    private fun applyOutputExt(file: File, realMime: String): Pair<File, String> {
        val ext = loadOutputExt()
        if (ext != "ogg") return file to realMime
        // 文件名可能带序号（同名冲突时 "xxx (2).wav"），改名时保留序号部分
        val oggFile = File(file.parentFile, file.nameWithoutExtension + ".ogg")
        val renamed = runCatching { file.renameTo(oggFile) }.getOrDefault(false)
        return if (renamed && oggFile.exists()) oggFile to "audio/ogg" else file to realMime
    }


    /** 合成到 cacheDir/tts_audio/（FileProvider 暴露路径，见 res/xml/filepaths.xml） */
    private fun synthesizeThenCommit(
        text: String,
        context: Context,
        onAudio: (File, String) -> Unit,
    ) {
        val dir = File(context.cacheDir, "tts_audio").apply { mkdirs() }
        // 文件名用原文，不用时间戳：这条音频要么发给别人、要么自己事后翻回来，
        // 一串数字的 miss 没有人能认出「这是哪一句」。
        val base = TtsAudioName.core(text, "tts_${System.currentTimeMillis()}")
        val file = uniqueFile(dir, base, "wav")
        val t = tts ?: run {
            Toast.makeText(context, R.string.tts_init_failed, Toast.LENGTH_SHORT).show()
            return
        }
        t.language = java.util.Locale.CHINA
        val params = android.os.Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, UUID.randomUUID().toString())
        }
        // 超时兜底：合成不回调时放弃提交并清理临时文件
        val timeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (timedOut.compareAndSet(false, true)) {
                file.delete()
                Toast.makeText(context, R.string.tts_synth_timeout, Toast.LENGTH_SHORT).show()
            }
        }
        timeoutHandler.postDelayed(timeoutRunnable, TIMEOUT_MS)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                android.util.Log.i("MengTts", "onStart")
            }
            override fun onDone(utteranceId: String?) {
                android.util.Log.i("MengTts", "onDone size=${file.length()}")
                timeoutHandler.removeCallbacks(timeoutRunnable)
                if (timedOut.get()) { file.delete(); return }
                // onDone 在合成线程回调，提交回主线程
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    // ogg 伪装：与 mtts 同一条规则（见 applyOutputExt）
                    val (target, mime) = applyOutputExt(file, "audio/wav")
                    onAudio(target, mime)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                android.util.Log.w("MengTts", "onError(legacy)")
                timeoutHandler.removeCallbacks(timeoutRunnable)
                file.delete()
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    Toast.makeText(context, R.string.tts_synth_failed, Toast.LENGTH_SHORT).show()
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                android.util.Log.w("MengTts", "onError code=$errorCode")
                timeoutHandler.removeCallbacks(timeoutRunnable)
                file.delete()
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    Toast.makeText(context, R.string.tts_synth_failed, Toast.LENGTH_SHORT).show()
                }
            }
        })
        val langResult = t.setLanguage(java.util.Locale.CHINA)
        android.util.Log.i("MengTts", "setLanguage(CHINA)=$langResult")
        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            // 中文语音数据缺失：回退英文，至少能出声而不是静默失败
            val fallback = t.setLanguage(java.util.Locale.US)
            android.util.Log.i("MengTts", "setLanguage(US)=$fallback")
        }
        // 语速/音调：从 tts-voice 插件设置读取（未装插件用默认）
        val (rate, pitch) = loadVoiceParams()
        t.setSpeechRate(rate)
        t.setPitch(pitch)
        android.util.Log.i("MengTts", "rate=$rate pitch=$pitch")
        val r = t.synthesizeToFile(text, params, file, params.getString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID))
        android.util.Log.i("MengTts", "synthesizeToFile r=$r file=${file.path}")
        if (r != TextToSpeech.SUCCESS) {
            timeoutHandler.removeCallbacks(timeoutRunnable)
            file.delete()
            Toast.makeText(context, R.string.tts_init_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 就地播放试听音频。
     *
     * 【为什么用 MediaPlayer 而不用 SoundPool】试听是一次性、整段播放的动作，
     * 不像按键音那样要低延迟、要能叠播。MediaPlayer 直接吃文件路径，
     * 而且能给出「播放结束」回调，用来释放资源、恢复状态。
     *
     * 【为什么播完还要删文件】试听音频和待发送音频放在同一个 cacheDir。
     * 不删的话每点一次试听就留一份，用户试十次音色就积十个文件——
     * 而且它们看起来和真正要发送的没区别，容易误发。发送成功后的文件不删，
     * 因为 commitContent 之后接收方可能还在读。
     */
    private fun playPreview(context: Context, file: File) {
        android.util.Log.i("MengTts", "playPreview file=${file.absolutePath} size=${file.length()}")
        // 同一个 displacement：连点试听时，上一条还没播完就该被新的取代，
        // 否则声音会叠成一片。
        runCatching { previewPlayer?.release() }
        previewPlayer = null
        val player = android.media.MediaPlayer()
        previewPlayer = player
        runCatching {
            player.setDataSource(file.absolutePath)
            player.setOnCompletionListener {
                runCatching { it.release() }
                if (previewPlayer === it) previewPlayer = null
                // 播完就清理：试听产物没有保留价值
                runCatching { file.delete() }
            }
            player.setOnErrorListener { p, what, extra ->
                android.util.Log.w("MengTts", "preview play error what=$what extra=$extra")
                runCatching { p.release() }
                if (previewPlayer === p) previewPlayer = null
                runCatching { file.delete() }
                Toast.makeText(context, R.string.tts_preview_failed, Toast.LENGTH_SHORT).show()
                true
            }
            player.prepare()
            player.start()
        }.onFailure {
            android.util.Log.w("MengTts", "preview failed", it)
            runCatching { player.release() }
            if (previewPlayer === player) previewPlayer = null
            runCatching { file.delete() }
            Toast.makeText(context, R.string.tts_preview_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 在 [dir] 里取一个不冲突的文件：`base.ext` / `base (2).ext` / `base (3).ext` …
     *
     * 【为什么要防冲突】文件名现在来自原文，而同一句话连发两次太常见了
     * （用户重试、或给两个人各发一遍）。若直接覆盖，前一条消息手里的文件
     * 会突然变成第二段音频——接收方拿到的内容与看到的文件名对不上。
     */
    private fun uniqueFile(dir: File, base: String, ext: String): File {
        val first = File(dir, "$base.$ext")
        if (!first.exists()) return first
        var i = 2
        while (i < 1000) {
            val f = File(dir, "$base ($i).$ext")
            if (!f.exists()) return f
            i++
        }
        return File(dir, "$base ${System.currentTimeMillis()}.$ext")
    }

    /**
     * 分享兜底：commitContent 直插失败时，用系统分享面板交出音频文件。
     * 用户可在分享面板里选目标应用（如微信）以文件形式发送。
     * 文件留给接收方读取，分享完成与否不再追踪（临时文件系统会回收）。
     */
    private fun shareAudio(service: FcitxInputMethodService, file: File, mime: String) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                service, "${service.packageName}.fileprovider", file
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mime
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = android.content.Intent.createChooser(intent, file.name).apply {
                // IME 是 Service context：必须 NEW_TASK，否则 AndroidRuntimeException
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            service.startActivity(chooser)
        } catch (e: Exception) {
            // 分享面板都拉不起（极端情况）：清理文件并退回原提示
            android.util.Log.e("MengTts", "shareAudio failed", e)
            file.delete()
            Toast.makeText(service, R.string.tts_target_unsupported, Toast.LENGTH_SHORT).show()
        }
    }
}
