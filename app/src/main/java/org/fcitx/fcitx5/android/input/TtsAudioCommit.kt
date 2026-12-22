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
     * 系统 TTS 指定音色：tts-voice 设置 systemVoice（空串 = 不指定，用引擎默认）。
     *
     * 【为什么留空是默认】系统引擎自己会按语言挑一个默认发音人，用户没选过就别替他选；
     * 值为空时直接跳过 setVoice，行为和加这个功能之前完全一致。
     */
    private fun loadSystemVoice(): String =
        PluginHost.settingOf("tts-voice", "systemVoice", "").trim()
    /**
     * 音色列表的短缓存给面板用。
     *
     * 【为什么面板要缓存】面板每点一格就整体重渲染一次，而枚举音色要新起一个
     * TextToSpeech 并等 300ms 让它回填音色表（见 listSystemVoices）。不缓存的话
     * 用户每点一下都要干等半秒多。给 60 秒 TTL：够覆盖一次「试听-换一个-再试听」
     * 的来回，用户真去系统里换了引擎/装了新语音包，一分钟内也会刷新到。
     */
    @Volatile
    private var voiceCache: List<String> = emptyList()
    @Volatile
    private var voiceCacheAt: Long = 0L
    private const val VOICE_CACHE_TTL_MS = 60_000L

    /** 面板用：带 60 秒缓存的系统音色列表（无缓存时现拉一次） */
    fun systemVoicesCached(context: Context): List<String> {
        val now = System.currentTimeMillis()
        val hit = voiceCache
        if (hit.isNotEmpty() && now - voiceCacheAt < VOICE_CACHE_TTL_MS) return hit
        val fresh = listSystemVoices(context)
        if (fresh.isNotEmpty()) {
            voiceCache = fresh
            voiceCacheAt = now
        }
        return fresh
    }

    /** 丢掉音色缓存（换引擎/手动刷新时用） */
    fun invalidateVoiceCache() {
        voiceCache = emptyList()
        voiceCacheAt = 0L
    }

    /**
     * 系统 TTS 的音色列表（给设置页的「系统音色」选择框用）。
     *
     * 【为什么要先 setLanguage】有些引擎在 setLanguage 之前 getVoices() 回的是
     * null / 空集，setLanguage(Locale.CHINA) 之后再查才是完整列表。
     * 不先切语言就去枚举，表现就是"设置里一个音色都看不到"。
     *
     * 【为什么要在主线程上等】TextToSpeech 的回调在主线程投递；调用方本来就在设置页的
     * 后台线程里，这里必须把初始化排队回主线程并等它完成，否则 getVoices() 永远 null。
     */
    fun listSystemVoices(context: Context, timeoutMs: Long = 8_000L): List<String> {
        val out = ArrayList<String>()
        val latch = java.util.concurrent.CountDownLatch(1)
        val appCtx = context.applicationContext ?: context
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var probe: TextToSpeech? = null
        main.post {
            try {
                lateinit var t: TextToSpeech
                t = TextToSpeech(appCtx) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        runCatching { t.setLanguage(java.util.Locale.CHINA) }
                        // 连接刚建立时音色表还没回填，等一小会儿再查
                        main.postDelayed({
                            runCatching {
                                val vs = t.voices
                                if (!vs.isNullOrEmpty()) for (v in vs) out.add(v.name)
                            }
                            latch.countDown()
                        }, 300)
                    } else {
                        latch.countDown()
                    }
                }
                probe = t
            } catch (_: Throwable) {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        main.post { runCatching { probe?.shutdown() } }
        return out
    }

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
    /** 上一次成功 setVoice 的音色名（空 = 当前是引擎默认）。用于改回默认时复位。 */
    @Volatile
    private var lastAppliedVoice: String = ""
    /** TTS 初始化状态：0=未开始 1=成功 -1=失败 */
    private val inited = AtomicInteger(0)
    /** 绑定是否正在进行（防多按钮连点重复 new TextToSpeech） */
    private val binding = java.util.concurrent.atomic.AtomicBoolean(false)
    /**
     * 绑定进行中时排队等结果的回调。
     *
     * 【为什么不能直接回 inited==1】老写法在「绑定还在进行」这一刻被问到，就
     * 直接 `onInited(inited.get()==1)` → 必然 false → 弹「初始化失败」。用户
     * 连点两下 / 刚换完引擎手快点一下，第一下刚把 binding 占上，第二下就被
     * 误报「系统 TTS 不可用」。现在排队，等真正的 init 回调统一通知。
     */
    private val pendingInits = java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()
    /** 本次绑定开始的时刻（0 = 没有绑定在进行）。给绑定加超时闸，见 ensureTts。 */
    @Volatile
    private var bindingStartedAt = 0L
    /** 绑定超时：引擎服务被替换/重启时 init 回调可能永远不来，不能让 binding 永久卡住 */
    private const val BIND_TIMEOUT_MS = 5_000L
    /** 通知所有排队中的回调，并清空队列 */
    private fun flushPendingInits(ok: Boolean) {
        val list = pendingInits.toList()
        pendingInits.clear()
        for (cb in list) runCatching { cb(ok) }
    }
    /**
     * 失败自动重绑的次数闸（0=这次还没重绑过）。
     * 合成报错时先丢掉坏绑定再原样重试一次，第二次还报错才提示用户。
     */
    private val errorRebind = AtomicInteger(0)

    /** 系统设置里「首选引擎」的包名；空 = 系统没设，此时不据此判失效 */
    private fun systemDefaultEngine(): String = runCatching {
        android.provider.Settings.Secure.getString(
            org.fcitx.fcitx5.android.utils.appContext.contentResolver,
            android.provider.Settings.Secure.TTS_DEFAULT_SYNTH,
        )
    }.getOrNull().orEmpty().trim()

    /**
     * 丢掉当前绑定：停掉引擎、清状态，下一次 ensureTts 会重新 new 一个。
     *
     * 【为什么必须能丢】TextToSpeech 绑的是「这一刻」的系统引擎。用户去系统设置
     * 换了默认 TTS、装了新语音包、或引擎服务自己崩了重启，本进程里那个实例就
     * 指向一个已经不在的 binder——之后每次合成都静默失败（onError 或永远不回调），
     * 而老实现把实例和「已初始化」标志一起永久缓存，只有杀进程才能恢复。
     */
    private fun dropBinding(reason: String) {
        android.util.Log.i("MengTts", "dropBinding: $reason")
        runCatching { tts?.shutdown() }
        tts = null
        inited.set(0)
        binding.set(false)
        // 旧绑定已作废：排在这里的等待者让它们立刻拿到 false，别悬着
        flushPendingInits(false)
        // 新实例从引擎默认起，旧实例上设过的音色不再存在
        lastAppliedVoice = ""
        // 换绑往往伴随「用户刚改了引擎/装了语音包」——音色表跟着变，缓存一起清
        invalidateVoiceCache()
    }

    /** 外部主动丢弃绑定（切引擎、改音色后想让下一次合成走新配置时调用） */
    fun rebindTts(reason: String) = dropBinding(reason)

    /** 懒初始化系统 TTS 引擎（结果回调到 [onInited]，null 表示失败） */
    fun ensureTts(context: Context, onInited: ((Boolean) -> Unit)? = null) {
        val bound = tts
        if (bound != null && inited.get() == 1) {
            // 【不能无条件复用】每次复用前对一下系统当前的默认引擎：
            // 用户在系统设置里换过引擎就丢掉旧绑定重来一次。
            val want = systemDefaultEngine()
            val have = runCatching { bound.defaultEngine }.getOrNull().orEmpty().trim()
            if (want.isEmpty() || have.isEmpty() || want == have) {
                onInited?.invoke(true)
                return
            }
            dropBinding("default engine changed: $have -> $want")
        }
        // 防重复初始化：多按钮连点时只初始化一次
        if (!binding.compareAndSet(false, true)) {
            /* 【绑定进行中：排队等结果，不要再回 inited==1】旧写法在这里直接
             * `onInited(inited.get()==1)` —— 绑定还在进行时 inited 必然是 0，于是
             * 第二下点击被回 false 并弹「初始化失败」。用户看到的就是「系统 TTS
             * 不可用」。现在排进 pendingInits，等 init 回调统一通知。 */
            val stuck = bindingStartedAt != 0L &&
                System.currentTimeMillis() - bindingStartedAt > BIND_TIMEOUT_MS
            if (!stuck) {
                if (onInited != null) pendingInits.add(onInited)
                return
            }
            /* 【超时闸】引擎服务被系统替换/重启时 init 回调可能永远不来，
             * binding 一旦卡在 true，之后所有 ensureTts 都只回 false ——
             * 也就是「系统 TTS 不可用」永远恢复不了。超时后强制把闸抢回来重绑。 */
            android.util.Log.w("MengTts", "ensureTts: binding stuck >${BIND_TIMEOUT_MS}ms, force rebind")
            runCatching { tts?.shutdown() }
            tts = null
            inited.set(0)
            lastAppliedVoice = ""
            binding.set(false)
            if (!binding.compareAndSet(false, true)) {
                if (onInited != null) pendingInits.add(onInited)
                return
            }
            flushPendingInits(false)   // 被这一步挤掉的旧等待者，别让它们悬着
        }
        inited.set(0)
        bindingStartedAt = System.currentTimeMillis()
        /* 【必须传 applicationContext】宿主是 InputMethodService，它是短命对象
         * （每次换输入框/换应用都可能被销毁重建）。拿它去 new TextToSpeech 会把
         * 引擎连接绑在一个随时可能死的 context 上——引擎服务一换，连接就静默断开，
         * 之后 synthesizeToFile 不回调也不报错，表现就是「系统 TTS 不可用」。 */
        val appCtx = context.applicationContext ?: context
        val t = TextToSpeech(appCtx) { status ->
            val ok = status == TextToSpeech.SUCCESS
            android.util.Log.i("MengTts", "TTS init status=$status ok=$ok")
            // 【必须放开闸】老代码这个原子量只 compareAndSet 一次就永不复位：
            // 只要初始化失败过一回，之后所有 ensureTts 都直接回失败，永远重试不了。
            binding.set(false)
            bindingStartedAt = 0L
            if (ok) {
                inited.set(1)
            } else {
                inited.set(-1)
                runCatching { tts?.shutdown() }
                tts = null
            }
            onInited?.invoke(ok)
            flushPendingInits(ok)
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
        // 发送前打断正在播的试听——不能让旧试听和即将发出的新音频叠声
        stopPreview()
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
        stopPreview()
        synthesize(trimmed, context) { file, _ -> playPreview(context, file) }
    }

    /**
     * 立即停掉正在播的试听音频。
     *
     * 【为什么需要显式 stop】旧实现里 `previewPlayer` 只在「下一次试听前」才被
     * release——用户试听到一半切走、或想直接发送，声音会一直播到底没法打断。
     * 这里先 stop 再 release（stop 让底层解码立刻终止，release 收资源），
     * 两个入口都调它：连点试听、以及发送前打断。
     */
    fun stopPreview() {
        previewPlayer?.let { p ->
            runCatching { if (p.isPlaying) p.stop() }
            runCatching { p.release() }
        }
        previewPlayer = null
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
        val engine = PluginHost.settingOf("tts-voice", "ttsEngine", "system").trim()
        android.util.Log.i("MengTts", "synthesize chars=${clipped.length} engine=$engine")
        // 合成通道三选一：第三方插件 > 内置 mtts > 系统 TTS。
        // 插件值是 plugin:<id>；ttsPluginOf 会顺带校验该插件当下可用
        // （停用/熔断/卸载都返回 null），不可用时落到 mtts/system 而不是静默失败。
        PluginHost.ttsPluginOf(engine)?.let { pluginId ->
            synthesizeViaPlugin(pluginId, clipped, context, onAudio)
            return
        }
        if (engine == "mtts") {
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
     * 插件通道：问插件要地址，宿主下载，之后的提交/伪装/兜底与 mtts 完全一致。
     *
     * 语速/音调照常从 tts-voice 读——那两个旋钮是用户对「这台手机上的朗读」的
     * 全局偏好，不随通道变；插件把它折算成自家参数是它自己的事（ctx 里已给）。
     */
    private fun synthesizeViaPlugin(
        pluginId: String,
        text: String,
        context: Context,
        onAudio: (File, String) -> Unit,
    ) {
        val dir = File(context.cacheDir, "tts_audio").apply { mkdirs() }
        val (rate, pitch) = loadVoiceParams()
        android.util.Log.i("MengTts", "plugin tts synthesize chars=${text.length} plugin=$pluginId")
        MttsTtsClient.synthesizeFromPlugin(pluginId, text, rate, pitch, dir) { file, error ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (file == null) {
                    android.util.Log.w("MengTts", "plugin tts failed: $error")
                    Toast.makeText(
                        context,
                        context.getString(R.string.tts_mtts_failed, error ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                    return@post
                }
                // ogg 伪装：与另外两条通道同一条规则（见 applyOutputExt）
                val (target, mime) = applyOutputExt(file, MttsTtsClient.mimeOf(file))
                onAudio(target, mime)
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
            /* 【合成结束必须通知服务端】无论成败，这一单都要向网关发 /api/v1/stop
             * 收尾，服务端才会释放合成会话；不发的话会话一直挂着。 */
            MttsTtsClient.stop()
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
        /* 【改名目标也必须防重名】uniqueFile 只保证 `.wav` 不撞名，而改名后的目标
         * `xxx.ogg` 可能正好是上一个同名条目（比如上一秒的试听产物还在播）。
         * renameTo 会静默覆盖它：一边把正在播/正要发的文件内容换掉，一边让那个
         * 文件的所有者在完成回调里去删同一条路径——结果是「发出去的文件没了」。
         * 所以目标已存在就换一个带序号的名字，和 uniqueFile 同一套规则。 */
        val base = file.nameWithoutExtension
        var oggFile = File(file.parentFile, "$base.ogg")
        if (oggFile.exists()) {
            var i = 2
            while (i < 1000 && oggFile.exists()) {
                oggFile = File(file.parentFile, "$base ($i).ogg")
                i++
            }
            if (oggFile.exists()) oggFile = File(file.parentFile, "$base ${System.currentTimeMillis()}.ogg")
        }
        val renamed = runCatching { file.renameTo(oggFile) }.getOrDefault(false)
        return if (renamed && oggFile.exists()) oggFile to "audio/ogg" else file to realMime
    }

    /**
     * 合成是否正在进行（全局互斥）。
     *
     * 【为什么必须互斥】系统 TTS 引擎同一时刻只认一条合成请求：上一次还没写完，
     * 再调一次 synthesizeToFile 会让引擎把上一条立刻 flush 掉。被 flush 的那条
     * 落盘的就是一个只有 WAV 头 + 20ms 全零静音的 1KB 文件，而且它照样会回调
     * onDone ——用户看到「有声音（试听过），发出去的文件却是 1KB」正是这个。
     * 连点按钮 / 从设置页试听后又点发送，都会撞上。
     */
    private val synthesizing = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 判断合成产物里到底有没有音频：只扫 `data` 块的负载，看有没有非零样本。
     *
     * 【为什么必须按块走、不能「跳过前 12 字节一路扫」】第一版就是这么写的，结论是
     * 永远为 true —— 因为 RIFF 头之后紧跟着的就是 fmt 块：`WAVE`、`fmt `、采样率
     * 24000、字节率 48000 这些字节**全非零**，随便扫到一个就 return true。于是
     * 「静音检测」形同虚设，1004 字节的全零音频照样被当成有声音发出去。
     * 正确做法是逐个 RIFF 块读：看到 `data` 才扫它的负载，其它块整块跳过。
     *
     * 【为什么不能只看文件大小】被静音占位的那份也有 1004 字节（44 字节头 + 960
     * 字节全零数据），大小检查照样通过。必须看负载里有没有非零样本。
     */
    private fun hasRealAudio(file: File): Boolean {
        if (!file.isFile || file.length() <= 44L) return false
        return runCatching {
            file.inputStream().use { ins ->
                val head = ByteArray(12)
                if (readFully(ins, head, 12) < 12) return false
                if (!String(head, 0, 4, Charsets.US_ASCII).equals("RIFF", ignoreCase = true)) {
                    // 不是 RIFF：引擎吐了别的格式（如 ogg），无法按 WAV 判，按「有内容」放行
                    return file.length() > 128L
                }
                while (true) {
                    val ch = ByteArray(8)
                    if (readFully(ins, ch, 8) < 8) return false
                    val id = String(ch, 0, 4, Charsets.US_ASCII)
                    val size = (ch[4].toLong() and 0xFF) or
                        ((ch[5].toLong() and 0xFF) shl 8) or
                        ((ch[6].toLong() and 0xFF) shl 16) or
                        ((ch[7].toLong() and 0xFF) shl 24)
                    if (id == "data") {
                        var left = size
                        val buf = ByteArray(8 * 1024)
                        while (left > 0) {
                            val want = minOf(buf.size.toLong(), left).toInt()
                            val n = ins.read(buf, 0, want)
                            if (n <= 0) break
                            for (i in 0 until n) if (buf[i].toInt() != 0) return true
                            left -= n
                        }
                        return false
                    }
                    // 跳过非 data 块（块长奇数时按 RIFF 规范补 1 字节对齐）
                    var toSkip = size + (size and 1L)
                    while (toSkip > 0) {
                        val n = ins.skip(toSkip)
                        if (n <= 0) return false
                        toSkip -= n
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                false
            }
        }.getOrDefault(false)
    }

    /** 从流里读满 [len] 字节；返回实际读到的字节数（到 EOF 时小于 len） */
    private fun readFully(ins: java.io.InputStream, buf: ByteArray, len: Int): Int {
        var got = 0
        while (got < len) {
            val n = ins.read(buf, got, len - got)
            if (n <= 0) break
            got += n
        }
        return got
    }

    /**
     * onDone 之后等引擎把波形真正写进文件，再决定交不交出去。
     *
     * 【为什么必须「等」】本机默认引擎是 com.mtts.app。实测它回调 onDone 的那一刻，
     * 文件里只有 44 字节 WAV 头 + 960 字节全零（总 1004 字节）——正好是用户报的
     * 「1KB」那个数字。真正的波形是之后几百毫秒才落盘的。原代码（以及上一版
     * 直接在 onDone 里判 hasRealAudio 的写法）都会在那一刻看到「全零」，要么把
     * 一份好音频扔掉，要么反过来一直把空壳发出去——现象都是 1KB。
     *
     * 【为什么是 4 秒】实测 mtts 引擎一般 200~600ms 写完；给到 4 秒是宽容上限，
     * 不短到误杀慢机器，也不会让用户对着「没反应」干等太久（正常路径几百毫秒就走）。
     *
     * 轮询跑在后台线程：hasRealAudio 要读文件，放主线程遇到大文件会卡帧。
     */
    private fun awaitRealAudio(
        text: String,
        context: Context,
        file: File,
        onAudio: (File, String) -> Unit,
        retry: Int,
        timeoutHandler: android.os.Handler,
        timedOut: java.util.concurrent.atomic.AtomicBoolean,
        waited: Int,
    ) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
            val deadline = System.currentTimeMillis() + 4_000L
            var real = hasRealAudio(file)
            while (!real && !timedOut.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(100L)
                real = hasRealAudio(file)
            }
            android.util.Log.i(
                "MengTts",
                "awaitRealAudio real=$real size=${file.length()} waited=${waited * 100}ms retry=$retry"
            )
            if (timedOut.get()) {
                runCatching { file.delete() }
                stopEngineAfterSynth("timeout")
                synthesizing.set(false)
                return@Thread
            }
            main.post {
                if (real) {
                    /* 【合成结束必须发 stop】onDone + 波形落盘之后引擎侧的合成会话
                     * 还挂着（尤其 com.mtts.app 这类自建引擎，要靠 stop 才算「收单」）。
                     * 不发的话引擎一直认为上一条没结束——下一次合成就可能被它拒掉
                     * 或把上一条 flush 成 1KB 静音。所以成品交出去之前先 stop 一次。 */
                    stopEngineAfterSynth("synth done")
                    synthesizing.set(false)
                    val (target, mime) = applyOutputExt(file, "audio/wav")
                    onAudio(target, mime)
                } else {
                    /* 等完 4 秒还是全零：这不是「写慢了」，是引擎这次没产出。
                     * 允许重试一次（首次合成时语音包/发音人刚加载，第二遍通常正常）。 */
                    runCatching { file.delete() }
                    if (retry < 1) {
                        stopEngineAfterSynth("empty, retry")
                        synthesizeThenCommitLocked(text, context, onAudio, retry + 1)
                    } else {
                        stopEngineAfterSynth("empty, give up")
                        synthesizing.set(false)
                        Toast.makeText(context, R.string.tts_synth_empty, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    /**
     * 向引擎发一次 stop，结束这一单合成会话。
     *
     * 【为什么合成结束后要显式 stop】Android 的 TextToSpeech 只给「开始/完成」回调，
     * 没有约定「这次合成已收尾」。对标准引擎无所谓，但对 com.mtts.app 这类自建
     * 引擎，它需要一个显式的 stop 才把上一单标记为结束；不发的话引擎侧会话一直
     * 挂着，轻则下次合成被拒/被 flush 成静音，重则引擎状态卡死只能重启进程。
     * 一律 runCatching：stop 只是收尾动作，失败不该影响音频的交付。
     */
    private fun stopEngineAfterSynth(why: String) {
        /* 【真发了才打 sent】老写法 tts?.stop() 后无条件打「engine stop sent」，
         * tts 为 null（刚 dropBinding）时其实一句都没发，日志却在说已发送——
         * 排障时正是被这行假日志带偏过。现在空引用单独一条 skip 日志。 */
        val t = tts
        if (t == null) {
            android.util.Log.w("MengTts", "engine stop skipped (tts null): $why")
            return
        }
        var sent = false
        runCatching {
            t.stop()
            sent = true
            android.util.Log.i("MengTts", "engine stop sent: $why")
        }.onFailure { android.util.Log.w("MengTts", "engine stop failed: $why", it) }
        /* 【不再补发】AOSP TextToSpeechService 源码证实：onSynthesizeText 返回
         * （即引擎 done）那一刻框架就 removeCurrentSpeechItem 了，而我们的 stop
         * 是 oneway binder 回调之后再发——十有八九落在 item 被摘除之后，
         * stopForApp 对「无活跃 item」无条件返回 SUCCESS，是静默 no-op。
         * 补发再多次也追不上一个已经结束的请求（实测 4 发全部落空）。
         * 真正的收单要靠引擎侧在 done 后自主收尾（宽限期方案）。 */
    }
    /** 合成到 cacheDir/tts_audio/（FileProvider 暴露路径，见 res/xml/filepaths.xml） */
    private fun synthesizeThenCommit(
        text: String,
        context: Context,
        onAudio: (File, String) -> Unit,
    ) {
        if (!synthesizing.compareAndSet(false, true)) {
            // 上一次合成还没结束：再来一条必然把它冲掉，成品会变成 1KB 静音。
            // 直接提示，让用户等这一条出完。
            Toast.makeText(context, R.string.tts_synth_busy, Toast.LENGTH_SHORT).show()
            return
        }
        errorRebind.set(0)
        synthesizeThenCommitLocked(text, context, onAudio, retry = 0)
    }

    /**
     * 引擎回调 onError 的统一处理：**先丢绑定再重试一次**，两次都失败才提示。
     *
     * 【为什么报错要先丢绑定】onError 最常见的成因不是「这句话合成不了」，而是
     * 「引擎不在了/被换掉了」：用户在系统设置里换了默认 TTS、卸了语音包、或引擎
     * 服务自己重启过。这种情况下旧实例绑的是一个死 binder，怎么重试都是立刻报错。
     * 老代码每次都直接 Toast「合成失败」，用户只有杀进程重建绑定才能恢复——
     * 这就是「TTS 绑定不能刷新、必须杀掉进程」那个现象。
     *
     * 丢掉绑定后走 ensureTts 重新绑定再原样重试一次（errorRebind 只放一次，
     * 防止真的「这段文本合成不了」时无限重试把用户困住）。
     */
    private fun onSynthError(
        why: String,
        text: String,
        context: Context,
        onAudio: (File, String) -> Unit,
        retry: Int,
        timeoutHandler: android.os.Handler,
        timeoutRunnable: Runnable,
        timedOut: java.util.concurrent.atomic.AtomicBoolean,
        file: File,
    ) {
        timeoutHandler.removeCallbacks(timeoutRunnable)
        runCatching { file.delete() }
        // 报错这一单也要收尾：引擎侧同样需要 stop 才释放会话
        stopEngineAfterSynth("synth error: $why")
        if (errorRebind.compareAndSet(0, 1)) {
            dropBinding("synth error: $why")
            android.util.Log.i("MengTts", "rebinding and retrying after $why")
            ensureTts(context) { ok ->
                if (ok) {
                    synthesizeThenCommitLocked(text, context, onAudio, retry)
                } else {
                    synthesizing.set(false)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        Toast.makeText(context, R.string.tts_init_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            return
        }
        synthesizing.set(false)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(context, R.string.tts_synth_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun synthesizeThenCommitLocked(
        text: String,
        context: Context,
        onAudio: (File, String) -> Unit,
retry: Int,
    ) {
        val dir = File(context.cacheDir, "tts_audio").apply { mkdirs() }
        // 文件名用原文，不用时间戳：这条音频要么发给别人、要么自己事后翻回来，
        // 一串数字的 miss 没有人能认出「这是哪一句」。
        val base = TtsAudioName.core(text, "tts_${System.currentTimeMillis()}")
        val file = uniqueFile(dir, base, "wav")
        val t = tts ?: run {
            synthesizing.set(false)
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
                /* 【超时也要收单】这条兜底路径以前只清状态不发 stop，引擎侧那一单
                 * 就一直挂着——下一单不是被拒就是被 flush 成静音。 */
                stopEngineAfterSynth("timeout")
                synthesizing.set(false)
                Toast.makeText(context, R.string.tts_synth_timeout, Toast.LENGTH_SHORT).show()
            }
        }
        timeoutHandler.postDelayed(timeoutRunnable, TIMEOUT_MS)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                android.util.Log.i("MengTts", "onStart")
            }
            override fun onDone(utteranceId: String?) {
                android.util.Log.i("MengTts", "onDone size=${file.length()} retry=$retry")
                /* 【onDone 第一时间发 stop】引擎（com.mtts.app）回调 onDone 只表示
                 * 这一单文字转完了，引擎侧会话还没收到「结束」指令。立刻 stop 一次，
                 * 让引擎走 onStop 收单；等到收尾路径再发可能因队列已空被引擎忽略。 */
                stopEngineAfterSynth("onDone")
                timeoutHandler.removeCallbacks(timeoutRunnable)
                // 【为什么不能在这里直接判死】设备上的默认 TTS 引擎是 com.mtts.app，
                // 它回调 onDone 的那一刻文件常常只有 RIFF 头 + 960 字节全零（1004 字节），
                // 真正的波形是随后才写进去的。立刻判 silence 会把一份正常音频当空文件
                // 扔掉/重试；所以改为轮询等一小会儿再决定，见 awaitRealAudio。
                awaitRealAudio(text, context, file, onAudio, retry, timeoutHandler, timedOut, 0)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                android.util.Log.w("MengTts", "onError(legacy)")
                onSynthError("onError(legacy)", text, context, onAudio, retry,
                    timeoutHandler, timeoutRunnable, timedOut, file)
            }
            override fun onError(utteranceId: String?, errorCode: Int) {
                android.util.Log.w("MengTts", "onError code=$errorCode")
                onSynthError("onError code=$errorCode", text, context, onAudio, retry,
                    timeoutHandler, timeoutRunnable, timedOut, file)
            }
        })
        val langResult = t.setLanguage(java.util.Locale.CHINA)
        android.util.Log.i("MengTts", "setLanguage(CHINA)=$langResult")
        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            // 中文语音数据缺失：回退英文，至少能出声而不是静默失败
            val fallback = t.setLanguage(java.util.Locale.US)
            android.util.Log.i("MengTts", "setLanguage(US)=$fallback")
        }
        // 音色：从 tts-voice 插件设置读（空 = 不指定，沿用引擎默认发音人）
        val voiceName = loadSystemVoice()
        if (voiceName.isNotEmpty()) {
            val applied = runCatching {
                val vs = t.voices
                val v = vs?.firstOrNull { it.name == voiceName }
                if (v != null) t.setVoice(v) else TextToSpeech.ERROR
            }.getOrDefault(TextToSpeech.ERROR)
            android.util.Log.i("MengTts", "setVoice($voiceName) applied=$applied")
            // 只有真的设上了才记；设不上（列表里没这个名字）不能记成「已指定」，
            // 否则下次用户改回默认时我们会以为「本来就是默认」而不复位。
            if (applied == TextToSpeech.SUCCESS) lastAppliedVoice = voiceName
        } else if (lastAppliedVoice.isNotEmpty()) {
            /* 【改回默认必须复位】TextToSpeech 是长驻实例：上一次 setVoice 之后引擎
             * 一直用那个发音人。用户把设置改回「引擎默认」时，若这里什么都不做，
             * 下一次合成还是旧音色——看起来就像「换音色没生效」。
             * setLanguage 会把发音人重置为该语言的默认（Android 文档语义），
             * 顺手把它当成复位手段，不再另找 API。 */
            runCatching { t.setLanguage(java.util.Locale.CHINA) }
            android.util.Log.i("MengTts", "voice reset to engine default (was $lastAppliedVoice)")
            lastAppliedVoice = ""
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
            synthesizing.set(false)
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
