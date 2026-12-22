/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 *
 * mtts HTTP 合成客户端：把文字发给 mtts 调试网关，拿回音频字节流写成本地文件。
 *
 * 服务端契约（参考工程 apktoolm/mtts/debug_server.py）：
 *   GET {base}/api/v1/synthesize
 *       ?engine=<code>&text=<urlencoded>[&voice=..][&speed=..][&volume=..][&pitch=..]
 *   成功 → 200 + 音频字节流（Content-Type: audio/mpeg）
 *   失败 → 500 + JSON {"error": "..."}
 *   鉴权 → 请求头 X-Auth-Token（服务端 --token / MTTS_TOKEN 设置时才校验）
 *
 * 参数语义与服务端一致：
 *   speed  倍速（1.0 正常，0.7 较慢）→ 服务端转成 Edge 的 "+N%" / "-N%"
 *   pitch  以 1.0 为基准的音调比例 → 本客户端折算成 Hz 偏移（0.8→-10Hz，1.2→+10Hz）
 *   volume 固定 1.0（响度由手机音量键控制，避免两处叠加）
 */
package org.fcitx.fcitx5.android.input

import org.fcitx.fcitx5.android.plugin.PluginHost
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

object MttsTtsClient {

    private const val TAG = "MengTts"
    /** 设置来源插件：语音参数 */
    private const val PLUGIN_ID = "tts-voice"


    /** 连接超时：本机/局域网服务，握手应当很快 */
    private const val CONNECT_TIMEOUT_MS = 6_000

    /** 读取超时：在线引擎整段合成可能要几十秒（长文已由调用方截断到 800 字） */
    private const val READ_TIMEOUT_MS = 60_000

    /** 音频体积上限：异常响应不该把内存/磁盘写爆（40MB ≈ 40 分钟语音） */
    private const val MAX_AUDIO_BYTES = 40L * 1024 * 1024

    /** 错误体截断长度：Toast 只放得下一行，细节留给 logcat */
    private const val MAX_ERROR_CHARS = 120

    /** 单线程串行合成：mtts 引擎多实例并发容易互相抢资源 */
    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "meng-mtts-tts").apply { isDaemon = true }
    }

    /** mtts 连接参数（全部来自 tts-voice 插件设置） */
    data class Config(
        val baseUrl: String,
        val engine: String,
        val voice: String,
        val token: String,
    ) {
        /** 缺地址或缺引擎就没法发请求 */
        val usable: Boolean get() = baseUrl.isNotBlank() && engine.isNotBlank()
    }

    fun configOf(): Config = Config(
        // 默认值一律向 manifest 要，宿主不再自带一份。
        //
        // 之前这里写死 DEFAULT_URL = "http://127.0.0.1:8000"、DEFAULT_ENGINE = "edgetts"，
        // 而 manifest 声明的是 8080 与 gtts：两边的默认值各说各话。用户没碰过设置时，
        // 取到的是宿主那份 8000，请求打到一个没人监听的端口，面板里的「拉取发音人」
        // 于是永远拉不到——看上去像插件坏了，其实是两个默认值在打架。
        // settingDefaultOf 读的就是插件自己声明的 defaultValue，插件改默认值宿主跟着变。
        baseUrl = PluginHost.settingOf(PLUGIN_ID, "mttsUrl", PluginHost.settingDefaultOf(PLUGIN_ID, "mttsUrl", "")).trim(),
        engine = PluginHost.settingOf(PLUGIN_ID, "mttsEngine", PluginHost.settingDefaultOf(PLUGIN_ID, "mttsEngine", "")).trim(),
        voice = PluginHost.settingOf(PLUGIN_ID, "mttsVoice", "").trim(),
        token = PluginHost.settingOf(PLUGIN_ID, "mttsToken", "").trim(),
    )

    /**
     * 异步合成到 [dir] 下的文件（内置 mtts 通道）。
     *
     * 回调在线程池线程触发（不是主线程），调用方负责切回 UI 线程。
     * 成功 [onResult] 给 (file, null)，失败给 (null, 原因)。
     */
    fun synthesize(
        text: String,
        speed: Float,
        pitchRatio: Float,
        dir: File,
        onResult: (File?, String?) -> Unit,
    ) {
        val cfg = configOf()
        if (!cfg.usable) {
            onResult(null, "服务地址或引擎为空")
            return
        }
        // 文件主名先算好：合成用的是截断后的原文，文件名也要跟着同一份，
        // 否则「说的」和「文件叫的」会不一致（正文里 800 字截断后差别不小）。
        val base = TtsAudioName.core(text, "mtts_${System.currentTimeMillis()}")
        val headers = if (cfg.token.isNotEmpty()) mapOf("X-Auth-Token" to cfg.token) else emptyMap()
        // pluginId 传 null：mtts 是宿主内置通道，没有插件身份，只听代理总开关
        pool.execute { download(urlOf(cfg, text, speed, pitchRatio), headers, base, dir, null, onResult) }
    }

    /**
     * 通知服务端结束当前会话（合成完成/失败后都要发）。
     *
     * 服务端契约：GET {base}/api/v1/stop，鉴权同 synthesize（X-Auth-Token）。
     * 服务端靠它把这一单标记为结束、释放合成会话；客户端从不发的话，服务端
     * 会话一直挂着——这就是「客户端没发 stop」的现象。失败只记日志：
     * stop 是收尾动作，不应影响音频的交付与提示。
     */
    fun stop() {
        val cfg = configOf()
        if (!cfg.usable) return
        val endpoint = cfg.baseUrl.trimEnd('/') + "/api/v1/stop"
        pool.execute {
            var conn: HttpURLConnection? = null
            try {
                android.util.Log.i(TAG, "tts GET ${endpoint.take(240)} (stop)")
                conn = (org.fcitx.fcitx5.android.plugin.NetProxySettings.open(
                    org.fcitx.fcitx5.android.utils.appContext, null, URL(endpoint)
                ) as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    if (cfg.token.isNotEmpty()) setRequestProperty("X-Auth-Token", cfg.token)
                }
                val code = conn.responseCode
                android.util.Log.i(TAG, "tts stop HTTP $code")
            } catch (e: Exception) {
                android.util.Log.w(TAG, "tts stop failed", e)
            } finally {
                conn?.disconnect()
            }
        }
    }

    /**
     * 插件通道：先问插件「这段文字的音频地址」，再由宿主下载。
     *
     * 【为什么下载仍在宿主】插件只产出一个几百字节的地址；下载的体积封顶、
     * 扩展名识别、错误体解析、代理与审计，全部复用 [download] 那一份实现——
     * 第二份实现迟早与 mtts 那份分叉，症状是「内置的能发、插件的发不出去」。
     *
     * 【为什么 token/头由插件给】X-Auth-Token 是 mtts 的私有约定，别的服务不认。
     * 插件自己决定带什么头（它可以把自己的 api key 拼进 query 或 headers）。
     */
    fun synthesizeFromPlugin(
        pluginId: String,
        text: String,
        speed: Float,
        pitchRatio: Float,
        dir: File,
        onResult: (File?, String?) -> Unit,
    ) {
        val base = TtsAudioName.core(text, "tts_${System.currentTimeMillis()}")
        pool.execute {
            val r = PluginHost.ttsUrlOf(pluginId, text, speed, pitchRatio)
            val url = r.url
            if (url == null) {
                android.util.Log.w(TAG, "plugin TTS no url: ${r.reason}")
                onResult(null, r.reason ?: "插件没有给出音频地址")
                return@execute
            }
            download(url, r.headers, base, dir, pluginId, onResult)
        }
    }

    /**
     * 下载一段音频并落盘（两条通道共用）。
     *
     * 【为什么共用而不是各写一份】mtts 与插件通道只在「URL 和头怎么来」上不同，
     * 之后的下载、体积封顶、扩展名识别、错误体解析完全一致。复制一份就会分叉——
     * 改一处忘一处时，症状是「内置的能发、插件的发不出去」，而两份代码看着都正常。
     *
     * @param auditPluginId 请求记在哪个插件名下：null = 宿主自身（mtts，只听代理
     *   总开关）；非 null = 插件通道，走该插件的联网开关与审计日志。
     */
    private fun download(
        url: String,
        headers: Map<String, String>,
        base: String,
        dir: File,
        auditPluginId: String?,
        onResult: (File?, String?) -> Unit,
    ) {
        var conn: HttpURLConnection? = null
        var tmp: File? = null
        try {
            android.util.Log.i(TAG, "tts GET ${url.take(240)} plugin=${auditPluginId ?: "mtts"}")
            conn = (org.fcitx.fcitx5.android.plugin.NetProxySettings.open(
                org.fcitx.fcitx5.android.utils.appContext, auditPluginId, URL(url)
            ) as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "audio/*, application/json")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val body = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }
                }.getOrNull().orEmpty()
                android.util.Log.w(TAG, "tts HTTP $code body=${body.take(500)}")
                onResult(null, "HTTP $code ${errorOf(body)}".trim())
                return
            }
            dir.mkdirs()
            tmp = File(dir, "$base.part")
            val total = copyCapped(conn, tmp)
            if (total <= 0L) {
                tmp.delete()
                onResult(null, "服务返回了空音频")
                return
            }
            val target = withRealExtension(tmp, dir)
            android.util.Log.i(TAG, "tts ok bytes=$total file=${target.name}")
            onResult(target, null)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "tts failed", e)
            tmp?.delete()
            onResult(null, e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    /** 按扩展名给 MIME（commitContent 与分享兜底都要用） */
    fun mimeOf(file: File): String = when (file.extension.lowercase(Locale.US)) {
        "wav" -> "audio/wav"
        "mp3" -> "audio/mpeg"
        "aac", "m4a" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "amr" -> "audio/amr"
        else -> "audio/mpeg"
    }

    // ===== 内部 =====

    /**
     * 拼请求地址。
     *
     * 用户可能填「http://host:8000」也可能直接贴「http://host:8000/api/v1/synthesize」，
     * 两种都接住——已经带路径就不再重复拼。
     */
    private fun urlOf(cfg: Config, text: String, speed: Float, pitchRatio: Float): String {
        val base = cfg.baseUrl.trimEnd('/')
        val endpoint = if (base.contains("/api/v1/synthesize")) base else "$base/api/v1/synthesize"
        val hz = ((pitchRatio - 1.0f) * 50f).toInt()
        val query = buildString {
            append("engine=").append(enc(cfg.engine))
            append("&text=").append(enc(text))
            if (cfg.voice.isNotEmpty()) append("&voice=").append(enc(cfg.voice))
            append("&speed=").append(String.format(Locale.US, "%.2f", speed))
            append("&volume=1.00")
            append("&pitch=").append(hz)
        }
        val sep = if (endpoint.contains('?')) '&' else '?'
        return "$endpoint$sep$query"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** 把响应流写进 [dst]，超上限直接抛错（避免半截文件被当成音频发出去） */
    private fun copyCapped(conn: HttpURLConnection, dst: File): Long {
        var total = 0L
        conn.inputStream.use { ins ->
            dst.outputStream().use { outs ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_AUDIO_BYTES) {
                        throw IOException("音频超过 ${MAX_AUDIO_BYTES / 1024 / 1024}MB 上限")
                    }
                    outs.write(buf, 0, n)
                }
            }
        }
        return total
    }

    /**
     * 服务端一律用 `audio/mpeg` 作为 Content-Type，但规则引擎/离线路由可能吐别的容器，
     * 所以按文件头判定真实格式再改扩展名——扩展名错了，commitContent 的 MIME 就跟着错。
     */
    private fun withRealExtension(src: File, dir: File): File {
        val head = ByteArray(12)
        val n = runCatching { src.inputStream().use { it.read(head) } }.getOrDefault(0)
        val ext = when {
            n >= 12 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" -> "wav"
            n >= 12 && String(head, 0, 4, Charsets.US_ASCII) == "OggS" -> "ogg"
            n >= 12 && String(head, 0, 4, Charsets.US_ASCII) == "fLaC" -> "flac"
            n >= 12 && String(head, 4, 4, Charsets.US_ASCII) == "ftyp" -> "m4a"
            n >= 4 && String(head, 0, 3, Charsets.US_ASCII) == "ID3" -> "mp3"
            n >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0 -> "mp3"
            else -> "mp3"
        }
        val target = File(dir, src.nameWithoutExtension + ".$ext")
        // 同名文件已存在：加序号而不是覆盖。
        // 同一句话连发两次很常见（用户重试、或给两个人各发一次），而第一次的文件
        // 可能还被上一条消息的发送队列读着——覆盖会让「已经发出去的那条」突然变成
        // 第二段音频。这里只挪名字，不动已有文件。
        val unique = if (!target.exists()) target else uniqueIn(dir, src.nameWithoutExtension, ext)
        val moved = runCatching { src.renameTo(unique) }.getOrDefault(false)
        return if (moved && unique.exists()) unique else src
    }

    /** 在 [dir] 里找一个不冲突的 `base (2).ext` / `base (3).ext` … */
    private fun uniqueIn(dir: File, base: String, ext: String): File {
        var i = 2
        while (i < 1000) {
            val f = File(dir, "$base ($i).$ext")
            if (!f.exists()) return f
            i++
        }
        return File(dir, "$base ${System.currentTimeMillis()}.$ext")
    }

    /**
     * 从错误体里抠出可读原因。
     *
     * 服务端错误格式是 `{"error": "..."}`，但也可能返回一坨 HTML（比如反向代理 502），
     * 所以 JSON 解析失败就退化成截断原文。
     */
    private fun errorOf(body: String): String {
        if (body.isBlank()) return ""
        val fromJson = runCatching {
            org.json.JSONObject(body).optString("error").takeIf { it.isNotBlank() }
        }.getOrNull()
        return (fromJson ?: body).replace(Regex("\\s+"), " ").trim().take(MAX_ERROR_CHARS)
    }
}
