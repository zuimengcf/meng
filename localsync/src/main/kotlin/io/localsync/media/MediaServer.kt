package io.localsync.media

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MediaServer(
    private val roots: () -> List<Root>,
    private val token: () -> String,
    private val idleMinutes: () -> Int,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
    private val onIdleStop: () -> Unit = {},
    private val selfApp: () -> SelfApp? = { null },
    private val onUpload: ((UploadReq) -> UploadResult)? = null,
    private val sharedFiles: () -> List<SharedFile> = { emptyList() },
    private val onSharedDownloaded: ((SharedFile) -> Unit)? = null
) {
    private val downloadedShared = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    data class SharedFile(val name: String, val file: File, val origin: String = "")
    data class Root(val id: String, val dir: File)

    data class SelfApp(
        val apk: File,
        val appName: String,
        val version: String,
        val deviceName: String = "",
        val downloadName: String = "localsync.apk"
    )

    data class UploadReq(val name: String, val size: Long, val tmp: File)

    data class UploadResult(val ok: Boolean, val savedAs: String = "", val error: String = "") {
        companion object {
            fun fail(msg: String) = UploadResult(false, error = msg)
            fun ok(name: String) = UploadResult(true, savedAs = name)
        }
    }

    data class Item(val root: String, val rel: String, val size: Long, val modified: Long) {
        val name: String get() = rel.substringAfterLast('/')
        val ext: String get() = name.substringAfterLast('.', "").lowercase()
        val isVideo: Boolean get() = ext in VIDEO_EXT
        val isAudio: Boolean get() = ext in AUDIO_EXT
    }

    private var server: ServerSocket? = null
    private var pool: ThreadPoolExecutor? = null
    private var reaper: java.util.concurrent.ScheduledExecutorService? = null
    private val running = AtomicBoolean(false)

    private val active = java.util.concurrent.atomic.AtomicInteger()

    @Volatile
    var lastHit: Long = 0
        private set

    val port: Int get() = server?.localPort ?: -1

    @Volatile
    private var cache: List<Item> = emptyList()

    @Volatile
    private var cacheAt: Long = 0

    @Synchronized
    fun start(listenPort: Int, bind: String = "0.0.0.0") {
        if (running.get()) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(bind, listenPort))
        server = ss
        pool = ThreadPoolExecutor(0, 16, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
            Thread(r, "localsync-media").apply { isDaemon = true }
        }
        running.set(true)
        lastHit = System.currentTimeMillis()
        reaper = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "localsync-media-idle").apply { isDaemon = true }
        }.also { it.scheduleWithFixedDelay({ runCatching { checkHealth() }; runCatching { checkIdle() } }, 15, 15, TimeUnit.SECONDS) }
        acceptorGeneration++
        startAcceptor(ss, acceptorGeneration)
    }

    @Volatile
    private var acceptorGeneration: Int = 0

    /**
     * Runs the accept loop for one server socket.
     *
     * A transient accept failure must not kill the loop: previously any exception
     * exited silently while [running] stayed true and the socket stayed bound, which
     * left the UI reporting "running" and the URL copyable but no request answered.
     */
    private fun startAcceptor(ss: ServerSocket, generation: Int) {
        Thread({
            while (running.get() && generation == acceptorGeneration) {
                val s = try {
                    ss.accept()
                } catch (e: Exception) {
                    if (!running.get() || ss.isClosed) break
                    // Transient error (fd pressure, EMFILE, interrupted select): back off and retry.
                    logger("media accept failed, retrying", e)
                    try { Thread.sleep(50) } catch (ie: InterruptedException) { break }
                    continue
                }
                try {
                    pool?.execute { serve(s) }
                } catch (e: Exception) {
                    runCatching { s.close() }
                }
            }
        }, "localsync-media-accept").apply { isDaemon = true }.start()
    }

    /**
     * Watchdog: if the accept thread is gone (or the socket was closed behind our
     * back) while the server still claims to be running, start a fresh acceptor or
     * report death so callers can restart the service.
     */
    private fun checkHealth() {
        if (!running.get()) return
        val ss = server ?: return
        if (ss.isClosed) {
            logger("media server socket closed unexpectedly, stopping", null)
            runCatching { stop() }
            return
        }
        val alive = acceptThreadAlive()
        if (!alive) {
            logger("media accept loop died, restarting acceptor", null)
            acceptorGeneration++
            startAcceptor(ss, acceptorGeneration)
        }
    }

    @Volatile
    private var lastAcceptPing: Long = 0

    private fun acceptThreadAlive(): Boolean =
        Thread.getAllStackTraces().keys.any { it.name == "localsync-media-accept" && it.isAlive }

    /**
     * Cheap loopback probe used by callers to detect a frozen server.
     * Returns true when the listener answers an HTTP request within [timeoutMs].
     */
    fun selfCheck(timeoutMs: Int = 1_500): Boolean {
        if (!running.get()) return false
        val p = port
        if (p <= 0) return false
        return try {
            java.net.Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", p), timeoutMs)
                sock.soTimeout = timeoutMs
                val out = sock.getOutputStream()
                out.write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                val r = sock.getInputStream().read()
                r >= 0
            }
        } catch (e: Exception) {
            false
        }
    }

    @Synchronized
    fun stop() {
        acceptorGeneration++
        running.set(false)
        runCatching { server?.close() }
        server = null
        pool?.shutdownNow()
        pool = null
        reaper?.shutdownNow()
        reaper = null
    }

    val isRunning: Boolean get() = running.get()

    private fun checkIdle() {
        if (!running.get()) return
        val min = idleMinutes()
        if (min <= 0) return
        if (active.get() > 0) { lastHit = System.currentTimeMillis(); return }
        val idle = System.currentTimeMillis() - lastHit
        if (idle >= min * 60_000L) {
            logger("media server idle ${idle / 1000}s >= ${min}min, stopping", null)
            runCatching { onIdleStop() }
        }
    }

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------

    fun scan(force: Boolean = false): List<Item> {
        val now = System.currentTimeMillis()
        if (!force && now - cacheAt < 3_000 && cache.isNotEmpty()) return cache
        val rs = roots()
        val rootPaths = rs.map { it.dir.absolutePath }.toHashSet()
        val seen = HashSet<String>()
        val out = ArrayList<Item>()
        for (r in rs) {
            val dir = r.dir
            if (!dir.isDirectory) continue
            val stack = ArrayDeque<File>()
            stack.addLast(dir)
            var guard = 0
            while (stack.isNotEmpty() && guard < 50_000) {
                val cur = stack.removeLast()
                val children = runCatching { cur.listFiles() }.getOrNull() ?: continue
                for (f in children) {
                    guard++
                    if (f.name.startsWith(".")) continue
                    if (f.isDirectory) {
                        if (f.name in SKIP_DIRS) continue
                        if (f.absolutePath in rootPaths) continue
                        stack.addLast(f)
                    } else if (f.isFile && f.length() > 0) {
                        val ext = f.name.substringAfterLast('.', "").lowercase()
                        if (ext in VIDEO_EXT || ext in AUDIO_EXT) {
                            val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                            if (!seen.add(canon)) continue
                            val rel = f.absolutePath.removePrefix(dir.absolutePath).trimStart(File.separatorChar).replace(File.separatorChar, '/')
                            out += Item(r.id, rel, f.length(), f.lastModified())
                        }
                    }
                }
            }
        }
        out.sortWith(compareBy({ it.root }, { it.rel }))
        cache = out
        cacheAt = now
        return out
    }

    fun invalidateCache() {
        cacheAt = 0
        cache = emptyList()
    }

    fun cachedCount(): Int = cache.size

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------

    private fun serve(sock: Socket) {
        active.incrementAndGet()
        try {
            sock.use { s ->
                s.tcpNoDelay = true
                s.soTimeout = 20_000
                val input = BufferedInputStream(s.getInputStream(), 1 shl 13)
                val out = BufferedOutputStream(s.getOutputStream(), 1 shl 16)
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val target = parts[1]
                var rangeHeader: String? = null
                var ua = ""
                var host = ""
                var contentType = ""
                var contentLength = -1L
                var chunked = false
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    if (i <= 0) continue
                    val k = line.substring(0, i).trim().lowercase()
                    val v = line.substring(i + 1).trim()
                    when (k) {
                        "range" -> rangeHeader = v
                        "user-agent" -> ua = v
                        "host" -> host = v
                        "content-type" -> contentType = v
                        "content-length" -> contentLength = v.toLongOrNull() ?: -1L
                        "transfer-encoding" -> if (v.contains("chunked", true)) chunked = true
                    }
                }
                lastHit = System.currentTimeMillis()
                if (method == "POST" && pathOnly(target) == UPLOAD_PATH) {
                    val q = target.indexOf('?')
                    val qs = if (q >= 0) target.substring(q + 1) else ""
                    val nameHint = qs.split('&').firstOrNull { it.startsWith("name=") }
                        ?.substringAfter('=')?.let { urlDecode(it) }
                    handleUpload(s, out, input, contentType, contentLength, chunked, nameHint)
                } else {
                    route(s, out, method, target, rangeHeader, ua, host)
                }
                out.flush()
            }
        } catch (e: Exception) {
            if (running.get() && e !is java.net.SocketException) logger("media serve failed", e)
        } finally {
            active.decrementAndGet()
        }
    }

    private fun handleUpload(
        s: Socket, out: OutputStream, input: InputStream,
        contentType: String, contentLength: Long, chunked: Boolean,
        nameHint: String?
    ) {
        val handler = onUpload
        if (handler == null) return sendJson(out, 403, false, "", "upload disabled")

        if (!chunked && contentLength > MAX_UPLOAD) {
            return sendJson(out, 413, false, "", "file too large")
        }

        val tmpDir = File(System.getProperty("java.io.tmpdir") ?: ".", "localsync-upload").apply { mkdirs() }
        val tmp = File.createTempFile("up-", ".part", tmpDir)

        try {
            val written = if (chunked) {
                copyChunked(input, tmp)
            } else {
                if (contentLength <= 0) return sendJson(out, 411, false, "", "length required")
                copyFixed(input, tmp, contentLength)
            }
            if (written <= 0) return sendJson(out, 400, false, "", "empty body")
            if (written > MAX_UPLOAD) return sendJson(out, 413, false, "", "file too large")

            val picked = if (contentType.contains("multipart/form-data", true)) {
                extractMultipart(tmp, contentType)
            } else {
                FilePart(nameHint.orEmpty().ifEmpty { "upload-${System.currentTimeMillis()}.bin" }, tmp)
            }
            if (picked == null) return sendJson(out, 400, false, "", "no file in request")

            val res = handler(UploadReq(sanitizeName(picked.name), picked.data.length(), picked.data))
            if (res.ok) sendJson(out, 200, true, res.savedAs, "")
            else sendJson(out, 400, false, "", res.error.ifEmpty { "rejected" })
        } catch (e: Exception) {
            logger("upload failed", e)
            runCatching { sendJson(out, 500, false, "", e.message.orEmpty().take(200)) }
        } finally {
            runCatching { tmp.delete() }
        }
    }

    private fun copyFixed(input: InputStream, dst: File, len: Long): Long {
        val buf = ByteArray(64 * 1024)
        var left = len
        var total = 0L
        java.io.FileOutputStream(dst).use { fo ->
            while (left > 0) {
                val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (n <= 0) break
                fo.write(buf, 0, n)
                left -= n
                total += n
                if (total > MAX_UPLOAD) break
            }
        }
        return total
    }

    private fun copyChunked(input: InputStream, dst: File): Long {
        var total = 0L
        java.io.FileOutputStream(dst).use { fo ->
            while (true) {
                val line = readLine(input) ?: break
                val size = line.substringBefore(';').trim().toLongOrNull(16) ?: break
                if (size == 0L) {
                    while (true) { val t = readLine(input) ?: break; if (t.isEmpty()) break }
                    break
                }
                var left = size
                val buf = ByteArray(64 * 1024)
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (n <= 0) return total
                    fo.write(buf, 0, n)
                    left -= n
                    total += n
                    if (total > MAX_UPLOAD) return total
                }
                readLine(input)
            }
        }
        return total
    }

    private data class FilePart(val name: String, val data: File)

    private fun extractMultipart(body: File, contentType: String): FilePart? {
        val boundary = Regex("boundary=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)
            .find(contentType)?.groupValues?.get(1) ?: return null
        val delim = "--$boundary".toByteArray(Charsets.ISO_8859_1)

        val bytes = body.readBytes()
        var pos = 0
        while (true) {
            val b = indexOf(bytes, delim, pos)
            if (b < 0) return null
            var p = b + delim.size
            if (p + 1 < bytes.size && bytes[p] == '-'.code.toByte() && bytes[p + 1] == '-'.code.toByte()) return null
            if (p + 1 < bytes.size && bytes[p] == '\r'.code.toByte()) p++
            if (p < bytes.size && bytes[p] == '\n'.code.toByte()) p++

            val headEnd = indexOf(bytes, "\r\n\r\n".toByteArray(Charsets.ISO_8859_1), p)
            if (headEnd < 0) return null
            val head = String(bytes, p, headEnd - p, Charsets.UTF_8)
            val dataStart = headEnd + 4

            val nextB = indexOf(bytes, delim, dataStart)
            if (nextB < 0) return null
            var dataEnd = nextB
            if (dataEnd >= 2 && bytes[dataEnd - 1] == '\n'.code.toByte() && bytes[dataEnd - 2] == '\r'.code.toByte()) dataEnd -= 2

            val fn = Regex("filename\\*?=(?:\"[^\"]*\"|[^;\\r\\n]+)", RegexOption.IGNORE_CASE)
                .find(head)?.value?.substringAfter('=')?.trim()?.trim('"')
            if (fn != null) {
                val name = if (fn.startsWith("UTF-8''", true)) urlDecode(fn.substring(7)) else urlDecode(fn)
                val part = File.createTempFile("part-", ".bin", body.parentFile)
                java.io.FileOutputStream(part).use { fo -> fo.write(bytes, dataStart, dataEnd - dataStart) }
                return FilePart(name, part)
            }
            pos = nextB
        }
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty() || from < 0) return -1
        val last = hay.size - needle.size
        var i = from
        outer@ while (i <= last) {
            if (hay[i] == needle[0]) {
                for (j in needle.indices) if (hay[i + j] != needle[j]) { i++; continue@outer }
                return i
            }
            i++
        }
        return -1
    }

    private fun sanitizeName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[\\u0000-\\u001f]"), "").trim()
        val safe = cleaned.ifEmpty { "upload-${System.currentTimeMillis()}.bin" }
        val reserved = setOf("con", "prn", "aux", "nul")
        val stem = safe.substringBeforeLast('.', safe).lowercase()
        val out = if (stem in reserved) "_$safe" else safe
        return if (out.length > 180) out.takeLast(180) else out
    }

    private fun sendJson(out: OutputStream, code: Int, ok: Boolean, savedAs: String, error: String) {
        val body = ("{\"ok\":" + ok +
            ",\"savedAs\":\"" + jsonEsc(savedAs) + "\"" +
            ",\"error\":\"" + jsonEsc(error) + "\"}").toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1)); out.write(body); out.flush()
    }

    private fun pathOnly(target: String): String {
        val q = target.indexOf('?')
        return if (q >= 0) target.substring(0, q) else target
    }

    private fun route(s: Socket, out: OutputStream, method: String, rawTarget: String, rangeHeader: String?, ua: String, host: String = "") {
        val q = rawTarget.indexOf('?')
        var path = if (q >= 0) rawTarget.substring(0, q) else rawTarget
        val query = if (q >= 0) rawTarget.substring(q + 1) else ""
        val qToken = query.split('&').firstOrNull { it.startsWith("t=") }?.substringAfter('=')?.let { urlDecode(it) }

        var pathToken: String? = null
        if (path.startsWith("/t/")) {
            val rest = path.removePrefix("/t/")
            val slash = rest.indexOf('/')
            if (slash > 0) {
                pathToken = urlDecode(rest.substring(0, slash))
                path = rest.substring(slash)
            }
        }

        if (!checkToken(qToken ?: pathToken)) {
            return sendText(out, 401, "需要访问令牌 / Token required\n在 LocalSync 的「媒体共享」里可以查看完整地址。")
        }

        when {
            path == "/" || path == "/index.html" -> sendHtml(out, indexPage())
            path == PLAYLIST_PATH -> sendM3u(out, playlistPage(host))
            path == FILES_PATH || path == "$FILES_PATH/" -> sendHtml(out, filesPage(host))
            path == SHARE_PATH || path == "$SHARE_PATH/" -> sendHtml(out, sharePage(host))
            path == SHARE_APK_PATH -> serveSelfApk(s, out, method, rangeHeader)
            path.startsWith("/f/") -> serveFile(s, out, method, path.removePrefix("/f/"), rangeHeader, ua,
                asDownload = query.split('&').any { it == "dl=1" })
            path.startsWith("/s/") -> serveShared(s, out, method, path.removePrefix("/s/").substringBefore('/').toLongOrNull() ?: -1L, rangeHeader,
                asDownload = query.split('&').any { it == "dl=1" })
            else -> sendText(out, 404, "not found")
        }
    }

    private fun serveSelfApk(s: Socket, out: OutputStream, method: String, rangeHeader: String?) {
        val app = selfApp() ?: return sendText(out, 404, "本机安装包不可用 / apk unavailable")
        if (!app.apk.isFile || !app.apk.canRead()) return sendText(out, 404, "apk not readable")
        val total = app.apk.length()
        if (total <= 0) return sendText(out, 404, "apk empty")
        val range = parseRange(rangeHeader, total)
        val mime = "application/vnd.android.package-archive"
        val disp = "attachment; filename*=UTF-8''" + urlEncode(app.downloadName)

        if (range == null) {
            val head = StringBuilder()
            head.append("HTTP/1.1 200 OK\r\n")
            head.append("Content-Type: $mime\r\n")
            head.append("Content-Length: $total\r\n")
            head.append("Accept-Ranges: bytes\r\n")
            head.append("Content-Disposition: $disp\r\n")
            head.append("Cache-Control: no-store\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (method == "HEAD") { out.flush(); return }
            RandomAccessFile(app.apk, "r").use { raf -> copyRange(raf, out, 0, total, s) }
            return
        }

        val head = StringBuilder()
        head.append("HTTP/1.1 206 Partial Content\r\n")
        head.append("Content-Type: $mime\r\n")
        head.append("Content-Length: ${range.second}\r\n")
        head.append("Content-Range: bytes ${range.first}-${range.first + range.second - 1}/$total\r\n")
        head.append("Accept-Ranges: bytes\r\n")
        head.append("Content-Disposition: $disp\r\n")
        head.append("Cache-Control: no-store\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (method == "HEAD") { out.flush(); return }
        RandomAccessFile(app.apk, "r").use { raf -> copyRange(raf, out, range.first, range.second, s) }
    }

    private fun serveShared(s: Socket, out: OutputStream, method: String, id: Long, rangeHeader: String?, asDownload: Boolean) {
        val all = runCatching { sharedFiles() }.getOrDefault(emptyList())
        val sf = all.getOrNull((id - 1).toInt()) ?: return sendText(out, 404, "not found")
        val f = sf.file
        if (!f.isFile || !f.canRead()) return sendText(out, 404, "not found")
        val total = f.length()
        val range = parseRange(rangeHeader, total)
        val mime = mimeOf(f.name)
        val disp = (if (asDownload) "attachment" else "inline") + "; filename*=UTF-8''" + urlEncode(sf.name)
        val head = StringBuilder()
        if (range == null) {
            head.append("HTTP/1.1 200 OK\r\n")
            head.append("Content-Length: $total\r\n")
        } else {
            head.append("HTTP/1.1 206 Partial Content\r\n")
            head.append("Content-Range: bytes ${range.first}-${range.first + range.second - 1}/$total\r\n")
            head.append("Content-Length: ${range.second}\r\n")
        }
        head.append("Content-Type: $mime\r\n")
        head.append("Accept-Ranges: bytes\r\n")
        head.append("Content-Disposition: $disp\r\n")
        head.append("Cache-Control: no-store\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (method == "HEAD") { out.flush(); return }
        RandomAccessFile(f, "r").use { raf ->
            if (range == null) {
                copyRange(raf, out, 0, total, s)
                if (!s.isClosed && running.get() && downloadedShared.add(f.absolutePath)) onSharedDownloaded?.invoke(sf)
            } else {
                copyRange(raf, out, range.first, range.second, s)
                if (range.first == 0L && range.second == total && !s.isClosed && running.get() && downloadedShared.add(f.absolutePath)) onSharedDownloaded?.invoke(sf)
            }
        }
    }

    private fun checkToken(given: String?): Boolean {
        val want = token()
        if (want.isEmpty()) return true
        return given != null && given == want
    }

    private fun fileUrl(root: String, rel: String): String {
        val enc = rel.split('/').joinToString("/") { urlEncode(it) }
        val t = token()
        val suffix = if (t.isEmpty()) "" else "?t=" + urlEncode(t)
        return "/f/$root/$enc$suffix"
    }

    private fun serveFile(s: Socket, out: OutputStream, method: String, restRaw: String, rangeHeader: String?, ua: String,
                         asDownload: Boolean = false) {
        val slash = restRaw.indexOf('/')
        if (slash <= 0) return sendText(out, 404, "not found")
        val rootId = restRaw.substring(0, slash)
        val relEnc = restRaw.substring(slash + 1)
        val rel = relEnc.split('/').joinToString("/") { urlDecode(it) }

        val root = roots().firstOrNull { it.id == rootId } ?: return sendText(out, 404, "root not found")
        val file = File(root.dir, rel)
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return sendText(out, 404, "not found")
        val base = runCatching { root.dir.canonicalFile }.getOrNull() ?: return sendText(out, 404, "not found")
        if (!canonical.path.startsWith(base.path + File.separator) && canonical != base) {
            return sendText(out, 403, "denied")
        }
        if (!canonical.isFile) return sendText(out, 404, "not found")

        val total = canonical.length()
        val mime = mimeOf(canonical.name)
        val range = parseRange(rangeHeader, total)
        val disp = (if (asDownload) "attachment" else "inline") + "; filename*=UTF-8''" + urlEncode(canonical.name)

        if (range == null) {
            val head = StringBuilder()
            head.append("HTTP/1.1 200 OK\r\n")
            head.append("Content-Type: $mime\r\n")
            head.append("Content-Length: $total\r\n")
            head.append("Accept-Ranges: bytes\r\n")
            head.append("Content-Disposition: $disp\r\n")
            head.append("Cache-Control: no-store\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (method == "HEAD") { out.flush(); return }
            RandomAccessFile(canonical, "r").use { raf -> copyRange(raf, out, 0, total, s) }
            return
        }

        val head = StringBuilder()
        head.append("HTTP/1.1 206 Partial Content\r\n")
        head.append("Content-Type: $mime\r\n")
        head.append("Content-Length: ${range.second}\r\n")
        head.append("Content-Range: bytes ${range.first}-${range.first + range.second - 1}/$total\r\n")
        head.append("Accept-Ranges: bytes\r\n")
        head.append("Content-Disposition: $disp\r\n")
        head.append("Cache-Control: no-store\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (method == "HEAD") { out.flush(); return }
        RandomAccessFile(canonical, "r").use { raf -> copyRange(raf, out, range.first, range.second, s) }
    }

    private fun copyRange(raf: RandomAccessFile, out: OutputStream, start: Long, len: Long, s: Socket) {
        raf.seek(start)
        val buf = ByteArray(64 * 1024)
        var left = len
        while (left > 0 && running.get() && !s.isClosed) {
            val want = minOf(left, buf.size.toLong()).toInt()
            val n = raf.read(buf, 0, want)
            if (n <= 0) break
            out.write(buf, 0, n)
            left -= n
            if (left % (512 * 1024) == 0L || left < buf.size) out.flush()
        }
    }

    private fun parseRange(h: String?, total: Long): Pair<Long, Long>? {
        if (h == null || !h.startsWith("bytes=", true)) return null
        val spec = h.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        return try {
            when {
                a.isEmpty() && b.isNotEmpty() -> {
                    val n = b.toLong()
                    if (n <= 0) null else {
                        val start = (total - n).coerceAtLeast(0)
                        start to (total - start)
                    }
                }
                a.isNotEmpty() && b.isEmpty() -> {
                    val start = a.toLong()
                    if (start >= total) null else start to (total - start)
                }
                a.isNotEmpty() && b.isNotEmpty() -> {
                    val start = a.toLong()
                    val end = minOf(b.toLong(), total - 1)
                    if (start > end || start >= total) null else start to (end - start + 1)
                }
                else -> null
            }
        } catch (e: Exception) { null }
    }

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------

    private fun indexPage(): String {
        val items = scan()
        val t = token()
        val tokArg = if (t.isEmpty()) "" else "?t=" + urlEncode(t)
        val data = StringBuilder("[")
        items.forEachIndexed { i, it ->
            if (i > 0) data.append(',')
            data.append("{\"n\":\"").append(jsonEsc(it.rel.substringAfterLast('/')))
                .append("\",\"p\":\"").append(jsonEsc(it.rel))
                .append("\",\"d\":\"").append(jsonEsc(it.root))
                .append("\",\"u\":\"").append(jsonEsc(fileUrl(it.root, it.rel)))
                .append("\",\"s\":\"").append(jsonEsc(humanSize(it.size)))
                .append("\",\"v\":").append(if (it.isVideo) 1 else 0)
                .append('}')
        }
        data.append(']')
        val perRoot = items.groupingBy { it.root }.eachCount()
        val rj = StringBuilder("[")
        roots().forEachIndexed { i, r ->
            if (i > 0) rj.append(',')
            rj.append("{\"id\":\"").append(jsonEsc(r.id))
                .append("\",\"n\":\"").append(jsonEsc(r.dir.name.ifEmpty { r.id }))
                .append("\",\"c\":").append(perRoot[r.id] ?: 0)
                .append('}')
        }
        rj.append(']')
        return PLAYER_HTML
            .replace("__ITEMS__", data.toString())
            .replace("__ROOTS__", rj.toString())
            .replace("__TOK__", tokArg.replace("\\", "\\\\").replace("\"", "\\\""))
            .replace("__TOKSUFFIX__", tokArg)
    }

    private fun jsonEsc(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '<' -> sb.append("\\u003c")
                '>' -> sb.append("\\u003e")
                '&' -> sb.append("\\u0026")
                else -> if (c < ' ') sb.append(' ') else sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun playlistPage(host: String = ""): String {
        val items = scan()
        val base = host.trim().let { if (it.isEmpty()) "" else "http://$it" }
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#PLAYLIST:LocalSync\n")
        for (it in items) {
            sb.append("#EXTINF:-1,").append(it.rel).append('\n')
            sb.append(base).append(fileUrl(it.root, it.rel)).append('\n')
        }
        return sb.toString()
    }

    private fun sharePage(host: String = ""): String {
        val app = selfApp()
        val t = token()
        val tokSuffix = if (t.isEmpty()) "" else "?t=" + urlEncode(t)
        val base = host.trim().let { if (it.isEmpty()) "" else "http://$it" }

        val apkUrl = "$SHARE_APK_PATH$tokSuffix"
        val absApk = base + apkUrl
        val size = app?.let { runCatching { humanSize(it.apk.length()) }.getOrDefault("") } ?: ""
        val ready = app != null && runCatching { app.apk.isFile && app.apk.canRead() }.getOrDefault(false)

        return SHARE_HTML
            .replace("__APPNAME__", escapeHtml(app?.appName ?: "LocalSync"))
            .replace("__VER__", escapeHtml(app?.version ?: ""))
            .replace("__DEVICE__", escapeHtml(app?.deviceName ?: ""))
            .replace("__APKSIZE__", escapeHtml(size))
            .replace("__APKURL__", escapeHtml(apkUrl))
            .replace("__ABSAPK__", escapeHtml(absApk))
            .replace("__READY__", if (ready) "1" else "0")
            .replace("__TOKSUFFIX__", escapeHtml(tokSuffix))
            .replace("__TOKSUFFIX_RAW__", tokSuffix)
    }

    private fun rootsJson(rs: List<Root>): String {
        val sb = StringBuilder("[")
        rs.forEachIndexed { i, r ->
            if (i > 0) sb.append(',')
            if (!r.dir.isDirectory) {
                sb.append("{\"id\":\"").append(jsonEsc(r.id))
                    .append("\",\"n\":\"").append(jsonEsc(r.dir.name.ifEmpty { r.id }))
                    .append("\",\"c\":0,\"ok\":0}")
            } else {
                val cnt = runCatching {
                    var c = 0
                    val stack = ArrayDeque<File>().apply { addLast(r.dir) }
                    var guard = 0
                    while (stack.isNotEmpty() && guard < 50_000) {
                        val cur = stack.removeLast()
                        val kids = runCatching { cur.listFiles() }.getOrNull() ?: continue
                        for (k in kids) {
                            guard++
                            if (k.name.startsWith(".")) continue
                            if (k.isDirectory) { if (k.name !in SKIP_DIRS) stack.addLast(k) }
                            else if (k.isFile && k.length() > 0) c++
                        }
                    }
                    c
                }.getOrDefault(0)
                sb.append("{\"id\":\"").append(jsonEsc(r.id))
                    .append("\",\"n\":\"").append(jsonEsc(r.dir.name.ifEmpty { r.id }))
                    .append("\",\"c\":").append(cnt).append(",\"ok\":1}")
            }
        }
        return sb.append(']').toString()
    }

    private fun filesPage(host: String = ""): String {
        val t = token()
        val tokSuffix = if (t.isEmpty()) "" else "?t=" + urlEncode(t)

        val rs = roots()
        val rootPaths = rs.map { it.dir.absolutePath }.toHashSet()
        val seen = HashSet<String>()
        val data = StringBuilder("[")
        var first = true
        for (r in rs) {
            val dir = r.dir
            if (!dir.isDirectory) continue
            val stack = ArrayDeque<File>()
            stack.addLast(dir)
            var guard = 0
            while (stack.isNotEmpty() && guard < 50_000) {
                val cur = stack.removeLast()
                val children = runCatching { cur.listFiles() }.getOrNull() ?: continue
                for (f in children) {
                    guard++
                    if (f.name.startsWith(".")) continue
                    if (f.isDirectory) {
                        if (f.name in SKIP_DIRS) continue
                        if (f.absolutePath in rootPaths) continue
                        val drel = f.absolutePath.removePrefix(dir.absolutePath).trimStart(File.separatorChar).replace(File.separatorChar, '/')
                        if (!first) data.append(',')
                        first = false
                        data.append("{\"n\":\"").append(jsonEsc(f.name))
                            .append("\",\"d\":\"").append(jsonEsc(r.id))
                            .append("\",\"p\":\"").append(jsonEsc(drel))
                            .append("\",\"t\":\"d\"}")
                        stack.addLast(f)
                    } else if (f.isFile && f.length() > 0) {
                        val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                        if (!seen.add(canon)) continue
                        val rel = f.absolutePath.removePrefix(dir.absolutePath).trimStart(File.separatorChar).replace(File.separatorChar, '/')
                        if (!first) data.append(',')
                        first = false
                        data.append("{\"n\":\"").append(jsonEsc(f.name))
                            .append("\",\"d\":\"").append(jsonEsc(r.id))
                            .append("\",\"p\":\"").append(jsonEsc(rel))
                            .append("\",\"u\":\"").append(jsonEsc(fileUrl(r.id, rel)))
                            .append("\",\"s\":\"").append(jsonEsc(humanSize(f.length())))
                            .append("\",\"t\":\"f\"}")
                    }
                }
            }
        }
        data.append(']')

        val shared = runCatching { sharedFiles() }.getOrDefault(emptyList())
            .filter { it.file.isFile && it.file.canRead() }
        if (shared.isNotEmpty()) {
            data.setLength(data.length - 1)
            if (data.last() != '[') data.append(',')
            shared.forEachIndexed { i, sf ->
                if (i > 0) data.append(',')
                val done = sf.file.absolutePath in downloadedShared
                data.append("{\"n\":\"").append(jsonEsc(sf.name))
                    .append("\",\"p\":\"\"")
                    .append(",\"u\":\"").append(jsonEsc("/s/${i + 1}$tokSuffix"))
                    .append("\",\"s\":\"").append(jsonEsc(humanSize(sf.file.length())))
                    .append("\",\"sel\":").append(if (done) 2 else 1)
                    .append(",\"t\":\"f\"}")
            }
            data.append(']')
        }

        return FILES_HTML
            .replace("__ITEMS__", data.toString())
            .replace("__ROOTS__", rootsJson(rs))
            .replace("__TOKSUFFIX__", escapeHtml(tokSuffix))
            .replace("__TOKSUFFIX_RAW__", tokSuffix)
            .replace("__UPLOAD__", if (onUpload != null) "1" else "0")
    }

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------
    private fun sendHtml(out: OutputStream, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1)); out.write(body); out.flush()
    }

    private fun sendM3u(out: OutputStream, m3u: String) {
        val body = m3u.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: audio/x-mpegurl; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1)); out.write(body); out.flush()
    }

    private fun sendText(out: OutputStream, code: Int, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1)); out.write(body); out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 8192) return null
        }
        return buf.toString("ISO-8859-1")
    }

    companion object {
        const val PLAYLIST_PATH = "/playlist.m3u"

        const val SHARE_PATH = "/share"
        const val FILES_PATH = "/files"

        const val SHARE_APK_PATH = "/share/app.apk"

        const val UPLOAD_PATH = "/upload"

        const val MAX_UPLOAD = 2L * 1024 * 1024 * 1024
        val VIDEO_EXT = setOf("mp4", "mkv", "webm", "mov", "m4v", "avi", "ts", "flv", "3gp", "wmv", "mpg", "mpeg")
        val AUDIO_EXT = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma", "amr", "ape")

        val SKIP_DIRS = setOf(
            "Android", "LOST.DIR", ".thumbnails", "cache", "Cache", "node_modules", ".git",
            "tmp", "TMP", "temp", "Temp", "temp_", "temporary",
            "Trash", "trash", "Recycle", "recycle", "\$RECYCLE.BIN",
            "logs", "Logs", "log", "crash", "Crash", "ANR",
            "Telegram", "WeChat", "tencent", "MicroMsg", "QQ",
            "backup", "Backup", "备份"
        )

        fun urlEncode(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        fun urlDecode(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
        fun escapeHtml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


        fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "ts" -> "video/mp2t"
            "flv" -> "video/x-flv"
            "3gp" -> "video/3gpp"
            "wmv" -> "video/x-ms-wmv"
            "mpg", "mpeg" -> "video/mpeg"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg", "opus" -> "audio/ogg"
            "wma" -> "audio/x-ms-wma"
            "amr" -> "audio/amr"
            "ape" -> "audio/x-ape"
            else -> "application/octet-stream"
        }

        fun humanSize(b: Long): String = when {
            b >= 1L shl 30 -> String.format("%.1f GB", b.toDouble() / (1L shl 30))
            b >= 1L shl 20 -> String.format("%.0f MB", b.toDouble() / (1L shl 20))
            b >= 1L shl 10 -> String.format("%.0f KB", b.toDouble() / (1L shl 10))
            else -> "$b B"
        }

        private val SHARE_HTML: String = """
<!doctype html>
<html lang="zh">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#0b0e13">
<title>__APPNAME__ · 设备分享</title>
<style>
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
:root{
  --bg:#0b0e13;--panel:#12161d;--panel2:#1a202b;--line:#242c38;
  --txt:#e8edf5;--dim:#8b95a5;--dim2:#5e6878;
  --acc:#4c8dff;--acc2:#7c5cff;--ok:#2ecc71;
}
html,body{min-height:100%}
body{
  margin:0;color:var(--txt);
  background:
    radial-gradient(900px 480px at 12% -8%,#1b2742 0%,transparent 60%),
    radial-gradient(760px 420px at 92% 4%,#2a1d3d 0%,transparent 58%),
    var(--bg);
  background-attachment:fixed;
  font:15px/1.6 -apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Hiragino Sans GB","Microsoft YaHei",system-ui,sans-serif;
  display:flex;flex-direction:column;align-items:center;justify-content:center;
  padding:24px 16px;
}
.card{
  width:100%;max-width:520px;
  background:linear-gradient(180deg,var(--panel2),var(--panel));
  border:1px solid var(--line);border-radius:20px;
  padding:28px 24px 24px;
  box-shadow:0 24px 60px -24px rgba(0,0,0,.9),0 0 0 1px rgba(255,255,255,.02) inset;
}
.logo{
  width:64px;height:64px;border-radius:18px;display:flex;align-items:center;justify-content:center;
  font-size:32px;margin-bottom:16px;
  background:linear-gradient(135deg,var(--acc),var(--acc2));
  box-shadow:0 10px 28px -10px rgba(76,141,255,.7);
}
h1{margin:0 0 6px;font-size:22px;font-weight:700;letter-spacing:.2px}
.sub{color:var(--dim);font-size:13.5px;margin-bottom:20px;word-break:break-all}
.meta{
  display:flex;flex-wrap:wrap;gap:8px;margin-bottom:22px;
}
.chip{
  font-size:12px;color:#9fb4ff;background:rgba(76,141,255,.13);
  border:1px solid rgba(76,141,255,.28);border-radius:20px;padding:3px 11px;
}
.dl{
  display:flex;align-items:center;justify-content:center;gap:9px;
  width:100%;padding:15px 20px;border-radius:14px;
  background:linear-gradient(135deg,var(--acc),var(--acc2));color:#fff;
  font-size:16px;font-weight:700;text-decoration:none;letter-spacing:.3px;
  box-shadow:0 12px 30px -12px rgba(76,141,255,.85);
  transition:.16s;
}
.dl:hover{transform:translateY(-1px);box-shadow:0 16px 36px -12px rgba(76,141,255,.95)}
.dl:active{transform:translateY(0)}
.dl.off{
  background:var(--panel2);color:var(--dim2);box-shadow:none;pointer-events:none;
  border:1px dashed var(--line);
}
.hint{color:var(--dim2);font-size:12.5px;margin-top:14px;line-height:1.7}
.hint b{color:var(--dim)}
.divider{height:1px;background:var(--line);margin:20px 0}
.links{display:flex;gap:10px;flex-wrap:wrap}
.links a{
  flex:1 1 auto;text-align:center;padding:11px 14px;border-radius:12px;
  background:var(--panel2);border:1px solid var(--line);color:var(--txt);
  font-size:13.5px;text-decoration:none;transition:.15s;
}
.links a:hover{background:#232c3a;border-color:#334055}
code{
  font:12.5px/1.5 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;
  background:#0e131a;border:1px solid var(--line);border-radius:7px;
  padding:2px 7px;color:#a8b6ff;word-break:break-all;
}
.nav{
  display:flex;align-items:center;gap:6px;
  width:100%;max-width:520px;margin:0 auto 14px;
  padding:0 16px;
}
.nav a{
  flex:1;text-align:center;padding:9px 8px;border-radius:11px;
  background:rgba(18,22,29,.75);border:1px solid var(--line);
  color:var(--dim);text-decoration:none;font-size:13px;font-weight:600;
  backdrop-filter:blur(8px);transition:.15s;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;
}
.nav a.cur{color:#cfe0ff;background:rgba(76,141,255,.18);border-color:rgba(76,141,255,.45)}
.nav a:hover{background:#232c3a}
.up{
  margin-top:2px;border:1.5px dashed #334055;border-radius:14px;
  padding:22px 16px;text-align:center;color:var(--dim);
  background:rgba(18,22,29,.5);cursor:pointer;transition:.15s;
}
.up:hover{border-color:var(--acc);color:#cfe0ff;background:rgba(76,141,255,.07)}
.up.drag{border-color:var(--acc);color:#cfe0ff;background:rgba(76,141,255,.12)}
.up .big{font-size:30px;display:block;margin-bottom:8px;opacity:.75}
.upstat{margin-top:12px;font-size:13px;color:var(--dim)}
.upstat.err{color:#ff8a8a}
.upstat.ok{color:#7fe8a3}
.progress{
  margin-top:10px;height:6px;border-radius:3px;background:#1a202b;overflow:hidden;display:none;
}
.progress i{
  display:block;height:100%;width:0%;border-radius:3px;
  background:linear-gradient(90deg,var(--acc),var(--acc2));transition:width .12s;
}
</style>
</head>
<body>
<div class="nav">
  <a href="/__TOKSUFFIX__">🎬 媒体</a>
  <a href="/files__TOKSUFFIX_RAW__">📁 文件</a>
  <a href="/share__TOKSUFFIX_RAW__" class="cur">📡 分享</a>
</div>
<div class="card">
  <div class="logo">📡</div>
  <h1>__APPNAME__</h1>
  <div class="sub" id="sub">来自 __DEVICE__ 的局域网文件传输工具</div>

  <div class="meta">
    <span class="chip">版本 __VER__</span>
    <span class="chip">__APKSIZE__</span>
  </div>

  <a class="dl" id="dl" href="__APKURL__" download>⬇ 下载并安装</a>

  <div class="hint" id="hint">
    下载的是这台设备上正在运行的安装包，装好后就能和它互传文件、同步目录。<br>
    安装时系统可能提示「未知来源」，需要在设置里允许一次。
  </div>

  <div class="divider"></div>

  <div class="divider"></div>
  <div class="links">
    <a id="copy" href="#">⧉ 复制下载地址</a>
  </div>

  <div class="hint" style="margin-top:16px">
    直链：<code id="abs">__ABSAPK__</code>
  </div>
</div>

<script>
(function(){
  var READY = __READY__;
  var dl = document.getElementById('dl');
  var hint = document.getElementById('hint');
  var sub = document.getElementById('sub');
  if (!READY) {
    dl.className = 'dl off';
    dl.removeAttribute('href');
    dl.textContent = '安装包当前不可用';
    hint.innerHTML = '这台设备暂时无法读取自己的安装包（可能来自应用商店的分发方式）。<br>可以让对方直接用 LocalSync 传文件，或改用其他方式安装。';
  }
  var dev = sub.textContent.replace('来自 ', '').replace(' 的局域网文件传输工具', '');
  if (!dev || dev === '__DEVICE__') { sub.textContent = '局域网文件传输工具'; }

  document.getElementById('copy').addEventListener('click', function(e){
    e.preventDefault();
    var txt = document.getElementById('abs').textContent;
    var done = function(){
      var old = this.textContent;
      this.textContent = '✓ 已复制';
      var self = this;
      setTimeout(function(){ self.textContent = old; }, 1400);
    }.bind(this);
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(txt).then(done, function(){});
    } else {
      var ta = document.createElement('textarea');
      ta.value = txt; document.body.appendChild(ta); ta.select();
      try { document.execCommand('copy'); done(); } catch(_){}
      document.body.removeChild(ta);
    }
  });

})();
</script>
</body>
</html>
""".trimIndent()
        private val FILES_HTML: String = """
<!doctype html>
<html lang="zh">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#0b0e13">
<title>LocalSync 文件</title>
<style>
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
:root{
  --bg:#0b0e13;--panel:#12161d;--panel2:#1a202b;--line:#242c38;
  --txt:#e8edf5;--dim:#8b95a5;--dim2:#5e6878;
  --acc:#4c8dff;--acc2:#7c5cff;
}
html,body{min-height:100%}
body{
  margin:0;color:var(--txt);
  background:
    radial-gradient(900px 480px at 12% -8%,#1b2742 0%,transparent 60%),
    radial-gradient(760px 420px at 92% 4%,#2a1d3d 0%,transparent 58%),
    var(--bg);
  background-attachment:fixed;
  font:15px/1.55 -apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Hiragino Sans GB","Microsoft YaHei",system-ui,sans-serif;
}
.wrap{max-width:900px;margin:0 auto;padding:0 16px 28px}
.panel{
  background:linear-gradient(180deg,var(--panel2),var(--panel));
  border:1px solid var(--line);border-radius:18px;
  overflow:hidden;
}
.phead{
  display:flex;align-items:center;gap:10px;
  padding:14px 16px;border-bottom:1px solid var(--line);
}
.phead b{font-size:16px;flex:1}
.count{font-size:12.5px;color:var(--dim)}
.search{
  width:100%;padding:10px 13px;border-radius:11px;border:1px solid var(--line);
  background:#0e131a;color:var(--txt);font-size:14px;outline:none;
}
.search:focus{border-color:var(--acc)}
.srow{padding:12px 16px;border-bottom:1px solid var(--line)}
.crumb{
  display:flex;flex-wrap:wrap;align-items:center;gap:2px;
  padding:9px 16px;border-bottom:1px solid var(--line);
  font-size:12.5px;color:var(--dim);
}
.crumb a{color:#9fb4ff;text-decoration:none;cursor:pointer;padding:1px 3px;border-radius:5px}
.crumb a:hover{background:rgba(76,141,255,.14)}
.crumb a.cur{color:var(--txt);font-weight:600;cursor:default}
.crumb a.cur:hover{background:none}
.crumb .sep{color:var(--dim2);padding:0 1px}
.item.dir .ic{background:rgba(76,141,255,.13);border-color:rgba(76,141,255,.32)}
.item.dir .nm{font-weight:600}
.item .cnt{font-size:11.5px;color:var(--dim);flex-shrink:0;font-variant-numeric:tabular-nums}
.pendwrap{
  margin:8px 6px 12px;border:1.5px solid rgba(46,204,113,.6);border-radius:14px;
  background:linear-gradient(180deg,rgba(46,204,113,.16),rgba(46,204,113,.05));
  box-shadow:0 0 0 1px rgba(46,204,113,.12),0 6px 18px -8px rgba(46,204,113,.5);
  overflow:hidden;
}
.pendwrap .ph{
  display:flex;align-items:center;gap:9px;padding:12px 14px;
  border-bottom:1px solid rgba(46,204,113,.3);
}
.pendwrap .ph b{font-size:14.5px;color:#8ff0b6;letter-spacing:.3px}
.pendwrap .ph .pl{font-size:11.5px;color:#7fbf99;margin-left:auto}
.pendwrap .dot{
  width:9px;height:9px;border-radius:50%;background:#2ecc71;flex-shrink:0;
  animation:pls 1.7s ease-out infinite;
}
@keyframes pls{
  0%{box-shadow:0 0 0 0 rgba(46,204,113,.65)}
  70%{box-shadow:0 0 0 10px rgba(46,204,113,0)}
  100%{box-shadow:0 0 0 0 rgba(46,204,113,0)}
}
.item.pend{padding:12px 10px;border-radius:10px}
.item.pend:hover{background:rgba(46,204,113,.12)}
.item.pend .ic{background:rgba(46,204,113,.2);border-color:rgba(46,204,113,.45);font-size:19px}
.item.pend .nm{font-size:14.5px;font-weight:700;color:#e9fff2}
.item.pend .pth{color:#7fbf99}
.item.pend .sz{color:#8ff0b6;font-weight:600}
.item.pend .dlb{
  display:flex;width:38px;height:38px;font-size:17px;font-weight:700;
  background:rgba(46,204,113,.26);border-color:rgba(46,204,113,.65);color:#b9ffd4;
}
.item.pend:hover .dlb{background:rgba(46,204,113,.42)}
.item.pend.done{opacity:.62}
.item.pend.done .dlb{background:rgba(46,204,113,.12);border-color:rgba(46,204,113,.35);color:#7fe8a3}
#list{list-style:none;margin:0;padding:6px;max-height:70vh;overflow-y:auto;scrollbar-width:thin}
#list::-webkit-scrollbar{width:8px}
#list::-webkit-scrollbar-thumb{background:#2a3444;border-radius:4px}
.item{
  display:flex;align-items:center;gap:11px;padding:9px 10px;border-radius:11px;
  cursor:pointer;transition:.12s;
}
.item:hover{background:rgba(76,141,255,.08)}
.item .ic{
  width:34px;height:34px;flex-shrink:0;border-radius:9px;
  display:flex;align-items:center;justify-content:center;font-size:17px;
  background:var(--panel2);border:1px solid var(--line);
}
.item .txt{min-width:0;flex:1}
.item .nm{font-size:13.5px;color:var(--txt);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.item .pth{font-size:11.5px;color:var(--dim2);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;margin-top:1px}
.item .sz{font-size:11.5px;color:var(--dim);flex-shrink:0;font-variant-numeric:tabular-nums}
.dlb{
  width:30px;height:30px;flex-shrink:0;border-radius:8px;border:1px solid var(--line);
  display:none;align-items:center;justify-content:center;text-decoration:none;
  color:#9fb4ff;font-size:14px;background:var(--panel2);
}
.item:hover .dlb{display:flex}
.empty{padding:44px 16px;text-align:center;color:var(--dim2);font-size:13.5px}
.up{
  margin-top:16px;border:1.5px dashed #334055;border-radius:14px;
  padding:22px 16px;text-align:center;color:var(--dim);
  background:rgba(18,22,29,.5);cursor:pointer;transition:.15s;
}
.up:hover{border-color:var(--acc);color:#cfe0ff;background:rgba(76,141,255,.07)}
.up.drag{border-color:var(--acc);color:#cfe0ff;background:rgba(76,141,255,.12)}
.up .big{font-size:30px;display:block;margin-bottom:8px;opacity:.75}
.upstat{margin-top:12px;font-size:13px;color:var(--dim)}
.upstat.err{color:#ff8a8a}
.upstat.ok{color:#7fe8a3}
.progress{margin-top:10px;height:6px;border-radius:3px;background:#1a202b;overflow:hidden;display:none}
.progress i{display:block;height:100%;width:0%;border-radius:3px;background:linear-gradient(90deg,var(--acc),var(--acc2));transition:width .12s}
.nav{display:flex;align-items:center;gap:6px;max-width:900px;margin:0 auto 14px;padding:16px 16px 0}
.nav a{
  flex:1;text-align:center;padding:9px 8px;border-radius:11px;
  background:rgba(18,22,29,.75);border:1px solid var(--line);
  color:var(--dim);text-decoration:none;font-size:13px;font-weight:600;
  white-space:nowrap;overflow:hidden;text-overflow:ellipsis;transition:.15s;
}
.nav a.cur{color:#cfe0ff;background:rgba(76,141,255,.18);border-color:rgba(76,141,255,.45)}
.nav a:hover{background:#232c3a}
@media (max-width:520px){ .item .pth{display:none} }
</style>
</head>
<body>
<div class="nav">
  <a href="/__TOKSUFFIX__">🎬 媒体</a>
  <a href="/files__TOKSUFFIX_RAW__" class="cur">📁 文件</a>
  <a href="/share__TOKSUFFIX_RAW__">📡 分享</a>
</div>
<div class="wrap">
  <div class="panel">
    <div class="phead">
      <b>📁 文件</b>
      <span class="count" id="count"></span>
    </div>
    <div class="srow"><input class="search" id="q" type="search" placeholder="搜索全部文件…" autocomplete="off"></div>
    <div id="pend"></div>
    <div class="crumb" id="crumb"></div>
    <ul id="list"></ul>
  </div>
  <div class="up" id="up">
    <span class="big">📤</span>
    <b style="color:var(--txt)">把文件发到这台设备</b><br>
    <span style="font-size:12.5px">点击选择或拖拽文件到这里，直接进入它的接收目录</span>
    <div class="progress" id="prog"><i id="progbar"></i></div>
    <div class="upstat" id="upstat"></div>
  </div>
</div>
<script>
(function(){
  var ITEMS = __ITEMS__;
  var UPLOAD = __UPLOAD__;
  var list = document.getElementById('list');
  var q = document.getElementById('q');
  var count = document.getElementById('count');
  function iconFor(n){
    var e = (n.split('.').pop()||'').toLowerCase();
    if(['mp4','mkv','webm','mov','m4v','avi','ts','flv','3gp','wmv'].indexOf(e)>=0) return '🎞';
    if(['mp3','m4a','aac','flac','wav','ogg','opus','wma','amr','ape'].indexOf(e)>=0) return '🎵';
    if(['jpg','jpeg','png','gif','webp','bmp','heic'].indexOf(e)>=0) return '🖼';
    if(['apk'].indexOf(e)>=0) return '📦';
    if(['zip','7z','rar','tar','gz'].indexOf(e)>=0) return '🗜';
    if(['txt','md','log','json','csv','xml','yml','yaml','ini','srt','vtt','kt','py','js','html','css','sh'].indexOf(e)>=0) return '📄';
    if(['pdf','doc','docx','xls','xlsx','ppt','pptx'].indexOf(e)>=0) return '📘';
    return '📎';
  }
  var crumb = document.getElementById('crumb');
  var pend = document.getElementById('pend');
  var PEND = [], FILES = [];
  for (var i0=0;i0<ITEMS.length;i0++){
    if (ITEMS[i0].sel) PEND.push(ITEMS[i0]); else FILES.push(ITEMS[i0]);
  }
  var path = '';
  function joinPath(a, b){ return a ? (a + '/' + b) : b; }
  function splitP(p){
    if (!p || p.charAt(0) !== '@') return { root: '', inner: '' };
    var s = p.substring(1), i = s.indexOf('/');
    return i < 0 ? { root: s, inner: '' } : { root: s.substring(0, i), inner: s.substring(i + 1) };
  }
  function joinP(root, inner){ return '@' + root + (inner ? '/' + inner : ''); }
  var ROOTS = __ROOTS__;
  function rootName(id){
    for (var i=0;i<ROOTS.length;i++) if (ROOTS[i].id === id) return ROOTS[i].n;
    return id;
  }
  function rootCount(id){
    for (var i=0;i<ROOTS.length;i++) if (ROOTS[i].id === id) return ROOTS[i].c;
    return 0;
  }
  function kidsOf(p){
    var out = [], seen = {};
    if (!p){
      for (var r=0;r<ROOTS.length;r++){
        var ro = ROOTS[r];
        if (seen[ro.id]) continue;
        seen[ro.id] = 1;
        out.push({ n: ro.n, p: '@' + ro.id, t: 'd', d: ro.id, cnt: ro.c });
      }
      out.sort(function(a,b){ return a.n.localeCompare(b.n, undefined, {numeric:true}); });
      return out;
    }
    var sp = splitP(p), root = sp.root, inner = sp.inner;
    var pre = inner ? (inner + '/') : '';
    function addDir(name, src){
      var dp = inner ? (inner + '/' + name) : name;
      if (seen[dp]) return;
      seen[dp] = 1;
      out.push({ n: name, p: joinP(root, dp), t: 'd', d: root });
    }
    for (var i=0;i<FILES.length;i++){
      var it = FILES[i];
      if ((it.d || '') !== root) continue;
      if (pre && it.p.indexOf(pre) !== 0) continue;
      var rest = inner ? it.p.substring(pre.length) : it.p;
      if (!rest) continue;
      var j = rest.indexOf('/');
      if (j >= 0) addDir(rest.substring(0, j), it);
      else if (it.t === 'd') addDir(rest, it);
      else out.push(it);
    }
    out.sort(function(a,b){
      if ((a.t==='d') !== (b.t==='d')) return a.t==='d' ? -1 : 1;
      return a.n.localeCompare(b.n, undefined, {numeric:true});
    });
    return out;
  }
  function dirCount(p){
    if (!p) return FILES.length;
    var sp = splitP(p), root = sp.root, inner = sp.inner;
    if (!inner) return rootCount(root);
    var pre = inner + '/';
    var c = 0;
    for (var i=0;i<FILES.length;i++){
      var it = FILES[i];
      if (it.t !== 'f') continue;
      if ((it.d || '') !== root) continue;
      if (it.p.indexOf(pre) === 0) c++;
    }
    return c;
  }
  function renderCrumb(){
    crumb.innerHTML = '';
    var home = document.createElement('a');
    home.textContent = '🏠 全部';
    home.className = path ? '' : 'cur';
    home.onclick = function(){ if (path){ path=''; render(); } };
    crumb.appendChild(home);
    if (!path) return;
    var segs = path.substring(1).split('/'), acc = '';
    for (var i=0;i<segs.length;i++){
      acc = acc ? (acc + '/' + segs[i]) : segs[i];
      var sep = document.createElement('span');
      sep.className = 'sep'; sep.textContent = '›';
      crumb.appendChild(sep);
      var a = document.createElement('a');
      a.textContent = (i === 0) ? rootName(segs[i]) : segs[i];
      a.className = (i === segs.length - 1) ? 'cur' : '';
      (function(target){
        a.onclick = function(){ if (path !== target){ path = target; render(); } };
      })('@' + acc);
      crumb.appendChild(a);
    }
  }
  function rowFor(it){
    var li = document.createElement('li');
    li.className = 'item' + (it.t === 'd' ? ' dir' : '');
    li.innerHTML = '<span class="ic">'+(it.t === 'd' ? '📁' : iconFor(it.n))+'</span>'
      + '<span class="txt"><div class="nm"></div><div class="pth"></div></span>'
      + '<span class="sz"></span>'
      + (it.t === 'd' ? '' : '<a class="dlb" href="'+it.u+'?dl=1" download title="下载">⬇</a>');
    li.querySelector('.nm').textContent = it.n;
    li.querySelector('.pth').textContent = it.t === 'd' ? '' : it.p;
    if (it.t === 'd') {
      li.querySelector('.sz').textContent = dirCount(it.p) + ' 项';
      li.onclick = function(){ path = it.p; render(); };
    } else {
      li.querySelector('.sz').textContent = it.s;
    }
    return li;
  }
  function pendRow(it){
    var done = it.sel === 2;
    var li = document.createElement('li');
    li.className = 'item pend' + (done ? ' done' : '');
    li.innerHTML = '<span class="ic">'+(done ? '✅' : '📤')+'</span>'
      + '<span class="txt"><div class="nm"></div><div class="pth"></div></span>'
      + '<span class="sz"></span>'
      + '<a class="dlb" href="'+it.u+'?dl=1" download title="'+(done ? '已下载' : '下载')+'">'+(done ? '✓' : '⬇')+'</a>';
    li.querySelector('.nm').textContent = it.n;
    li.querySelector('.pth').textContent = done ? '对方已接收完成' : '对方选中 · 等待接收';
    li.querySelector('.sz').textContent = it.s;
    return li;
  }
  function renderPend(){
    pend.innerHTML = '';
    if (!PEND.length) return;
    var wrap = document.createElement('div');
    wrap.className = 'pendwrap';
    var head = document.createElement('div');
    head.className = 'ph';
    var left = PEND.filter(function(x){ return x.sel === 1; }).length;
    head.innerHTML = '<span class="dot"></span><b>📤 待接收</b>'
      + '<span class="pl">'+(left ? left + ' 个文件等你接收' : '全部已接收')+'</span>';
    wrap.appendChild(head);
    var ul = document.createElement('ul');
    ul.style.cssText = 'list-style:none;margin:0;padding:6px';
    for (var i=0;i<PEND.length;i++) ul.appendChild(pendRow(PEND[i]));
    wrap.appendChild(ul);
    pend.appendChild(wrap);
  }
  function render(){
    var kw = (q.value||'').trim().toLowerCase();
    list.innerHTML = '';
    var items, n = 0;
    renderPend();
    if (kw){
      items = [];
      for (var i=0;i<FILES.length;i++){
        var it = FILES[i];
        if (it.t === 'd') continue;
        if ((it.n + ' ' + it.p).toLowerCase().indexOf(kw) < 0) continue;
        items.push(it);
      }
      crumb.style.display = 'none';
      count.textContent = items.length + ' 个匹配';
    } else {
      items = kidsOf(path);
      crumb.style.display = '';
      renderCrumb();
      count.textContent = items.length + ' 项';
    }
    for (var k=0;k<items.length;k++){ list.appendChild(rowFor(items[k])); n++; }
    if (!n) list.innerHTML = '<li class="empty">'+(kw?'没有匹配的文件':(path?'这个文件夹是空的':'共享目录是空的'))+'</li>';
  }
  q.addEventListener('input', render);
  render();
  var up = document.getElementById('up');
  if (!UPLOAD) { up.style.display = 'none'; }
  else {
    var stat = document.getElementById('upstat');
    var prog = document.getElementById('prog');
    var bar = document.getElementById('progbar');
    var input = document.createElement('input');
    input.type = 'file'; input.style.display = 'none';
    document.body.appendChild(input);
    up.addEventListener('click', function(){ input.click(); });
    ['dragenter','dragover'].forEach(function(ev){
      up.addEventListener(ev, function(e){ e.preventDefault(); up.classList.add('drag'); });
    });
    ['dragleave','drop'].forEach(function(ev){
      up.addEventListener(ev, function(e){ e.preventDefault(); up.classList.remove('drag'); });
    });
    up.addEventListener('drop', function(e){
      if (e.dataTransfer && e.dataTransfer.files.length) send(e.dataTransfer.files[0]);
    });
    input.addEventListener('change', function(){
      if (input.files.length) send(input.files[0]);
      input.value = '';
    });
    function send(file){
      stat.className = 'upstat';
      stat.textContent = file.name + ' · ' + (file.size/1024/1024).toFixed(1) + ' MB';
      prog.style.display = 'block'; bar.style.width = '0%';
      var fd = new FormData();
      fd.append('file', file, file.name);
      var xhr = new XMLHttpRequest();
      xhr.open('POST', '/upload');
      xhr.upload.onprogress = function(e){
        if (e.lengthComputable) bar.style.width = Math.round(e.loaded/e.total*100) + '%';
      };
      xhr.onload = function(){
        var msg;
        try { msg = JSON.parse(xhr.responseText); } catch(_) { msg = null; }
        if (xhr.status === 200 && msg && msg.ok) {
          stat.className = 'upstat ok';
          stat.textContent = '✓ 已保存：' + msg.savedAs;
          bar.style.width = '100%';
          setTimeout(function(){ location.reload(); }, 900);
        } else {
          stat.className = 'upstat err';
          stat.textContent = '✗ ' + ((msg && msg.error) ? msg.error : ('HTTP ' + xhr.status));
        }
      };
      xhr.onerror = function(){
        stat.className = 'upstat err';
        stat.textContent = '✗ 网络错误';
      };
      xhr.send(fd);
    }
  }
})();
</script>
</body>
</html>
""".trimIndent()
        private val PLAYER_HTML: String = """
<!doctype html>
<html lang="zh">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#0b0e13">
<title>LocalSync 播放器</title>
<style>
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
:root{
  --bg:#0b0e13;--panel:#12161d;--panel2:#1a202b;--line:#242c38;
  --txt:#e8edf5;--dim:#8b95a5;--dim2:#5e6878;
  --acc:#4c8dff;--acc2:#7c5cff;--ok:#2ecc71;
}
html,body{height:100%}
body{
  margin:0;color:var(--txt);
  background:
    radial-gradient(900px 480px at 12% -8%,#1b2742 0%,transparent 60%),
    radial-gradient(760px 420px at 92% 4%,#2a1d3d 0%,transparent 58%),
    var(--bg);
  background-attachment:fixed;
  font:15px/1.55 -apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Hiragino Sans GB","Microsoft YaHei",system-ui,sans-serif;
}
.wrap{display:flex;gap:16px;padding:16px;max-width:1500px;margin:0 auto;align-items:flex-start}

.stage{flex:1 1 62%;min-width:0;display:flex;flex-direction:column;gap:12px}
.vbox{
  position:relative;width:100%;aspect-ratio:16/9;background:#000;
  border-radius:16px;overflow:hidden;
  border:1px solid var(--line);
  box-shadow:0 18px 50px -18px rgba(0,0,0,.9),0 0 0 1px rgba(255,255,255,.02) inset;
}
.vbox video{width:100%;height:100%;display:block;background:#000}
.empty{
  position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;
  gap:10px;color:var(--dim2);text-align:center;padding:20px;pointer-events:none;
  background:radial-gradient(circle at 50% 45%,#151a23 0%,#0b0e13 70%);
}
.empty .big{font-size:44px;opacity:.5}
.audioArt{
  position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:14px;
  pointer-events:none;
  background:
    radial-gradient(circle at 50% 40%,rgba(124,92,255,.28) 0%,transparent 62%),
    radial-gradient(circle at 50% 40%,#171d28 0%,#0b0e13 72%);
  font-size:56px;color:#a8b6ff;
  padding-bottom:56px;
}
.audioArt .nm{font-size:14px;color:var(--dim);max-width:80%;text-align:center;word-break:break-all}
.hidden{display:none!important}

.nowbar{
  display:flex;align-items:center;gap:12px;padding:12px 14px;
  background:linear-gradient(180deg,var(--panel2),var(--panel));
  border:1px solid var(--line);border-radius:14px;
}
.nowinfo{min-width:0;flex:1}
.nowName{font-weight:600;font-size:15px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.nowMeta{color:var(--dim);font-size:12.5px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;margin-top:2px}
.ctrls{display:flex;gap:8px;flex-shrink:0}
.ctrls button,.ctrls a{
  width:38px;height:38px;display:inline-flex;align-items:center;justify-content:center;
  background:var(--panel2);color:var(--txt);border:1px solid var(--line);border-radius:11px;
  font-size:15px;cursor:pointer;text-decoration:none;transition:.15s;
}
.ctrls button:hover,.ctrls a:hover{background:#232c3a;border-color:#334055;transform:translateY(-1px)}
.ctrls button:active,.ctrls a:active{transform:translateY(0);background:#2c3747}
.ctrls .m3u{width:auto;padding:0 13px;font-size:12.5px;font-weight:700;letter-spacing:.4px;color:#cdd8ea}

.side{
  flex:1 1 38%;min-width:0;display:flex;flex-direction:column;
  background:linear-gradient(180deg,var(--panel2),var(--panel));
  border:1px solid var(--line);border-radius:16px;overflow:hidden;
  max-height:calc(100vh - 32px);
}
.sideHead{padding:14px 16px 10px;border-bottom:1px solid var(--line)}
.titleRow{display:flex;align-items:baseline;gap:10px;justify-content:space-between}
.h1{font-size:16px;font-weight:700;letter-spacing:.2px}
.badge{
  font-size:11.5px;color:#9fb4ff;background:rgba(76,141,255,.14);
  border:1px solid rgba(76,141,255,.3);border-radius:20px;padding:2px 9px;white-space:nowrap;
}
.searchBox{position:relative;margin-top:11px}
.searchBox .ic{position:absolute;left:11px;top:50%;transform:translateY(-50%);color:var(--dim2);font-size:13px}
.crumb{display:flex;flex-wrap:wrap;align-items:center;gap:2px;margin-top:9px;font-size:12.5px;color:var(--dim)}
.crumb a{color:#9fb4ff;text-decoration:none;cursor:pointer;padding:1px 4px;border-radius:5px}
.crumb a:hover{background:rgba(76,141,255,.14)}
.crumb a.cur{color:var(--txt);font-weight:600;cursor:default}
.crumb a.cur:hover{background:none}
.crumb .sep{color:var(--dim2);padding:0 1px}
.item.dir .ico{background:rgba(76,141,255,.16);border-color:rgba(76,141,255,.34)}
.item.dir .nm{font-weight:600}
#q{
  width:100%;padding:9px 12px 9px 32px;border-radius:10px;
  background:#0e131a;border:1px solid var(--line);color:var(--txt);
  font-size:14px;outline:none;transition:.15s;
}
#q:focus{border-color:var(--acc);box-shadow:0 0 0 3px rgba(76,141,255,.16)}
#q::placeholder{color:var(--dim2)}
#list{list-style:none;margin:0;padding:6px;overflow-y:auto;flex:1;scrollbar-width:thin}
#list::-webkit-scrollbar{width:8px}
#list::-webkit-scrollbar-thumb{background:#2a3340;border-radius:8px}
#list::-webkit-scrollbar-track{background:transparent}
.item{
  display:flex;align-items:center;gap:11px;padding:9px 10px;border-radius:11px;
  cursor:pointer;transition:.13s;position:relative;
}
.item:hover{background:#202834}
.item.on{background:linear-gradient(90deg,rgba(76,141,255,.22),rgba(124,92,255,.1));box-shadow:0 0 0 1px rgba(76,141,255,.35) inset}
.item .ico{
  width:34px;height:34px;flex-shrink:0;display:flex;align-items:center;justify-content:center;
  border-radius:9px;background:#1c2632;font-size:15px;
}
.item.on .ico{background:rgba(76,141,255,.25)}
.item .txt{min-width:0;flex:1}
.item .nm{font-size:14px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.item.on .nm{color:#cfe0ff;font-weight:600}
.item .sub{font-size:11.5px;color:var(--dim2);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;margin-top:1px}
.item .sz{font-size:11.5px;color:var(--dim);flex-shrink:0;font-variant-numeric:tabular-nums}
.item .dlb{
  width:30px;height:30px;flex-shrink:0;display:none;align-items:center;justify-content:center;
  border-radius:8px;background:#1c2632;color:var(--dim);text-decoration:none;font-size:14px;
  border:1px solid var(--line);transition:.15s;
}
.item:hover .dlb,.item.on .dlb{display:flex}
.item .dlb:hover{background:#26313f;color:var(--acc);border-color:#33455f}
.bars{display:flex;align-items:flex-end;gap:2px;height:14px;margin-left:4px;flex-shrink:0}
.bars i{width:2.5px;background:var(--acc);border-radius:2px;animation:eq .9s ease-in-out infinite}
.bars i:nth-child(1){height:5px;animation-delay:0s}
.bars i:nth-child(2){height:11px;animation-delay:.22s}
.bars i:nth-child(3){height:7px;animation-delay:.44s}
@keyframes eq{0%,100%{transform:scaleY(.45)}50%{transform:scaleY(1.15)}}
.foot{padding:9px 14px;border-top:1px solid var(--line);color:var(--dim2);font-size:11.5px;display:flex;justify-content:space-between;gap:10px}
.foot a{color:var(--dim);text-decoration:none}
.foot a:hover{color:var(--acc)}
.noResult{padding:26px 14px;text-align:center;color:var(--dim2);font-size:13.5px}

.nav{
  display:flex;align-items:center;gap:6px;
  width:100%;max-width:1500px;margin:0 auto 14px;
  padding:0 16px;
}
.nav a{
  flex:1;text-align:center;padding:9px 8px;border-radius:11px;
  background:rgba(18,22,29,.75);border:1px solid var(--line);
  color:var(--dim);text-decoration:none;font-size:13px;font-weight:600;
  transition:.15s;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;
}
.nav a.cur{color:#cfe0ff;background:rgba(76,141,255,.18);border-color:rgba(76,141,255,.45)}
.nav a:hover{background:#232c3a}
@media (max-width:820px){ .nav{max-width:none;margin-bottom:10px} }

.ctl{
  position:absolute;left:0;right:0;bottom:0;z-index:6;
  padding:14px 12px 9px;
  display:flex;flex-direction:column;gap:7px;
  background:linear-gradient(to top,rgba(5,8,12,.95) 0%,rgba(5,8,12,.7) 52%,transparent 100%);
  opacity:0;transform:translateY(7px);
  transition:opacity .2s ease,transform .2s ease;
}
.vbox:hover .ctl,.vbox.touch .ctl,.ctl.pin{opacity:1;transform:none}
.vbox.idle .ctl{opacity:0;transform:translateY(7px)}
.seek{position:relative;height:16px;display:flex;align-items:center;cursor:pointer;touch-action:none}
.seek .track{position:relative;height:4px;width:100%;background:rgba(255,255,255,.18);border-radius:3px;overflow:hidden;transition:height .14s}
.seek:hover .track{height:6px}
.seek .buf{position:absolute;left:0;top:0;bottom:0;width:0;background:rgba(255,255,255,.24)}
.seek .fill{position:absolute;left:0;top:0;bottom:0;width:0;background:linear-gradient(90deg,var(--acc),var(--acc2))}
.seek .knob{
  position:absolute;top:50%;left:0;width:12px;height:12px;margin-left:-6px;border-radius:50%;
  background:#fff;box-shadow:0 0 0 3px rgba(76,141,255,.34);transform:translateY(-50%);
  transition:transform .12s;pointer-events:none;
}
.seek:hover .knob,.seek.drag .knob{transform:translateY(-50%) scale(1.2)}
.ctlRow{display:flex;align-items:center;gap:5px;flex-wrap:wrap}
   在 360px 宽的手机上直接被裁掉。改成 wrap + 让次要按钮可收缩：
   - 时间 .tm 允许被挤掉（信息在进度条上已有）
   - 音量区、倍速在极窄时隐藏（视频本来也不常调） */
.ctlRow > *{min-width:0}
.ctlRow button{
  background:rgba(255,255,255,.08);border:0;color:var(--txt);border-radius:9px;
  height:32px;min-width:32px;padding:0 8px;font-size:13.5px;line-height:1;cursor:pointer;
  display:inline-flex;align-items:center;justify-content:center;
  transition:background .15s,color .15s,transform .08s;
  font-variant-numeric:tabular-nums;font-family:inherit;
}
.ctlRow button:hover{background:rgba(76,141,255,.28);color:#fff}
.ctlRow button:active{transform:scale(.94)}
.ctlRow button.main{min-width:40px;font-size:15px;background:rgba(76,141,255,.34)}
.ctlRow button.main:hover{background:rgba(76,141,255,.5)}
.tm{font-size:12px;color:var(--dim);font-variant-numeric:tabular-nums;white-space:nowrap;padding:0 3px;flex-shrink:0}
.tm b{color:var(--txt);font-weight:600}
.spacer{flex:1;min-width:4px}
.vol{display:flex;align-items:center;gap:3px;flex-shrink:0}
.vol input{
  -webkit-appearance:none;appearance:none;width:74px;height:4px;border-radius:3px;
  background:rgba(255,255,255,.2);outline:0;cursor:pointer;margin:0;
}
.vol input::-webkit-slider-thumb{
  -webkit-appearance:none;width:11px;height:11px;border-radius:50%;background:#fff;
  box-shadow:0 0 0 3px rgba(76,141,255,.32);
}
.vol input::-moz-range-thumb{width:11px;height:11px;border:0;border-radius:50%;background:#fff}
.spd{position:relative;flex-shrink:0}
.spdMenu{
  position:absolute;right:0;bottom:40px;background:#161c26;border:1px solid var(--line);
  border-radius:12px;padding:5px;display:none;flex-direction:column;gap:2px;min-width:104px;
  box-shadow:0 18px 44px -12px #000;z-index:12;
}
.spdMenu.open{display:flex}
.spdMenu b{
  font-weight:500;font-size:13px;padding:7px 10px;border-radius:8px;color:var(--dim);
  cursor:pointer;white-space:nowrap;display:flex;justify-content:space-between;gap:10px;
}
.spdMenu b:hover{background:rgba(255,255,255,.07);color:var(--txt)}
.spdMenu b.on{background:rgba(76,141,255,.22);color:#cfe0ff;font-weight:600}
.spdMenu b i{font-style:normal;color:var(--acc);opacity:0}
.spdMenu b.on i{opacity:1}
@media (max-width:820px){
  .wrap{flex-direction:column;padding:10px;gap:12px}
  .stage,.side{flex:1 1 auto;width:100%}
  .vbox{border-radius:13px}
  .side{max-height:none}
  #list{max-height:58vh}
  .nowbar{padding:10px 11px;border-radius:12px}
  .ctrls .m3u{display:none}
  .ctl{padding:12px 8px 7px;gap:5px}
  .ctlRow{gap:3px}
  .ctlRow button{height:34px;min-width:34px;padding:0 6px;font-size:13px;border-radius:8px}
  .ctlRow button.main{min-width:42px;font-size:16px}
  .vol input{width:52px}
  .tm{font-size:11px;padding:0 2px}
}
@media (max-width:520px){
  .vol input{display:none}
  #back10,#fwd10{font-size:11px;min-width:30px;padding:0 4px}
  .ctlRow button{height:32px;min-width:32px}
}
@media (max-width:430px){
  .tm{display:none}
  .spd{display:none}
  .ctlRow{justify-content:space-between}
}
</style>
</head>
<body>
<!-- 5.0.3：站点导航（媒体 / 播放列表 / 分享），三页互通 -->
<div class="nav">
  <a href="/__TOKSUFFIX__" class="cur">🎬 媒体</a>
  <a href="/files__TOKSUFFIX__">📁 文件</a>
  <a href="/share__TOKSUFFIX__">📡 分享</a>
</div>
<div class="wrap">

  <section class="stage">
    <div class="vbox">
      <video id="p" playsinline preload="metadata"></video>
      <div class="empty" id="empty">
        <div class="big">▶</div>
        <div>从右侧列表选择文件开始播放</div>
      </div>
      <div class="audioArt hidden" id="art">
        <div>♪</div>
        <div class="nm" id="artName"></div>
      </div>
      <!-- 自绘控制条：原生 controls 在移动端无法定制倍速/样式，且会遮挡音频封面 -->
      <div class="ctl" id="ctl">
        <div class="seek" id="seek">
          <div class="track"><div class="buf" id="buf"></div><div class="fill" id="fill"></div></div>
          <div class="knob" id="knob"></div>
        </div>
        <div class="ctlRow">
          <button id="prevBtn" title="上一个 (P)">⏮</button>
          <button class="main" id="playBtn" title="播放/暂停 (空格)">▶</button>
          <button id="nextBtn" title="下一个 (N)">⏭</button>
          <button id="back10" title="后退 10 秒 (←)">«10</button>
          <button id="fwd10" title="前进 10 秒 (→)">10»</button>
          <span class="tm"><b id="tCur">0:00</b> / <span id="tDur">0:00</span></span>
          <span class="spacer"></span>
          <div class="vol">
            <button id="muteBtn" title="静音 (M)" style="min-width:28px;padding:0 6px">🔊</button>
            <input id="vol" type="range" min="0" max="100" value="100" title="音量 (↑↓)">
          </div>
          <div class="spd">
            <button id="spdBtn" title="播放速度">1.0×</button>
            <div class="spdMenu" id="spdMenu">
              <b data-r="0.5">0.5×<i>✓</i></b>
              <b data-r="0.75">0.75×<i>✓</i></b>
              <b data-r="1">1.0×<i>✓</i></b>
              <b data-r="1.25">1.25×<i>✓</i></b>
              <b data-r="1.5">1.5×<i>✓</i></b>
              <b data-r="2">2.0×<i>✓</i></b>
              <b data-r="3">3.0×<i>✓</i></b>
            </div>
          </div>
          <button id="fsBtn" title="全屏 (F)">⛶</button>
        </div>
      </div>
    </div>

    <div class="nowbar">
      <div class="nowinfo">
        <div class="nowName" id="nowName">未播放</div>
        <div class="nowMeta" id="nowMeta">LocalSync 局域网媒体流</div>
      </div>
      <div class="ctrls">
        <button id="prev" title="上一个">⏮</button>
        <button id="next" title="下一个">⏭</button>
        <button id="copy" title="复制当前文件地址">⧉</button>
        <a class="m3u" id="m3u" href="#" title="m3u 播放列表（可交给 VLC 等播放器）">m3u</a>
      </div>
    </div>
  </section>

  <section class="side">
    <div class="sideHead">
      <div class="titleRow">
        <div class="h1">媒体库</div>
        <div class="badge" id="cnt">0 个文件</div>
      </div>
      <div class="searchBox">
        <span class="ic">🔍</span>
        <input id="q" type="search" placeholder="搜索全部媒体…" autocomplete="off">
      </div>
      <div class="crumb" id="crumb"></div>
    </div>
    <ul id="list"></ul>
    <div class="foot">
      <span>点文件名即播放 · 空格暂停 · ←→ 快进 · ↑↓ 音量 · [ ] 倍速</span>
      <a id="m3u2" href="#" title="下载 m3u">播放列表</a>
    </div>
  </section>

</div>

<script>
(function(){
  var ITEMS = __ITEMS__;
  var ROOTS = __ROOTS__;
  var TOK = "__TOK__";
  var p = document.getElementById('p');
  var listEl = document.getElementById('list');
  var qEl = document.getElementById('q');
  var emptyEl = document.getElementById('empty');
  var artEl = document.getElementById('art');
  var artNameEl = document.getElementById('artName');
  var nowNameEl = document.getElementById('nowName');
  var nowMetaEl = document.getElementById('nowMeta');
  var cntEl = document.getElementById('cnt');
  var cur = -1;
  var shown = [];
  var path = '';
  var crumbEl = document.getElementById('crumb');

  document.getElementById('m3u').href = '/playlist.m3u' + TOK;
  document.getElementById('m3u2').href = '/playlist.m3u' + TOK;
  cntEl.textContent = ITEMS.length + ' 个文件';

  function build(){
    var q = (qEl.value || '').trim().toLowerCase();
    shown = [];
    listEl.innerHTML = '';
    if (q){
      for (var i = 0; i < ITEMS.length; i++){
        var it = ITEMS[i];
        if (it.n.toLowerCase().indexOf(q) >= 0 || it.p.toLowerCase().indexOf(q) >= 0) shown.push(i);
      }
      crumbEl.style.display = 'none';
      if (!shown.length){
        var d0 = document.createElement('div');
        d0.className = 'noResult';
        d0.textContent = ITEMS.length ? '没有匹配的文件' : '共享目录里还没有媒体文件';
        listEl.appendChild(d0);
        render();
        return;
      }
      for (var k0 = 0; k0 < shown.length; k0++) listEl.appendChild(row(shown[k0], false));
      render();
      return;
    }
    crumbEl.style.display = '';
    drawCrumb();
    var kids = kidsOf(path);
    shown = filesUnder(path);
    if (!kids.length && !shown.length){
      var d1 = document.createElement('div');
      d1.className = 'noResult';
      d1.textContent = ITEMS.length ? '这个文件夹里没有媒体文件' : '共享目录里还没有媒体文件';
      listEl.appendChild(d1);
      render();
      return;
    }
    for (var k1 = 0; k1 < kids.length; k1++) listEl.appendChild(row(k1, true, kids[k1]));
    render();
  }
  function splitP(sp){
    if (!sp || sp.charAt(0) !== '@') return { root: '', inner: '' };
    var s = sp.substring(1), i = s.indexOf('/');
    return i < 0 ? { root: s, inner: '' } : { root: s.substring(0, i), inner: s.substring(i + 1) };
  }
  function joinP(root, inner){ return '@' + root + (inner ? '/' + inner : ''); }
  function rootName(id){
    for (var i = 0; i < ROOTS.length; i++) if (ROOTS[i].id === id) return ROOTS[i].n;
    return id;
  }
  function rootCount(id){
    for (var i = 0; i < ROOTS.length; i++) if (ROOTS[i].id === id) return ROOTS[i].c;
    return 0;
  }
  function kidsOf(sp){
    var out = [], seen = {};
    if (!sp){
      for (var r = 0; r < ROOTS.length; r++){
        if (seen[ROOTS[r].id]) continue;
        seen[ROOTS[r].id] = 1;
        out.push({ dir: true, n: ROOTS[r].n, p: '@' + ROOTS[r].id, d: ROOTS[r].id, cnt: ROOTS[r].c });
      }
      return out;
    }
    var s2 = splitP(sp), root = s2.root, inner = s2.inner;
    var pre = inner ? (inner + '/') : '';
    function addDir(name, count){
      var dp = inner ? (inner + '/' + name) : name;
      if (seen[dp]) return;
      seen[dp] = 1;
      out.push({ dir: true, n: name, p: joinP(root, dp), d: root, cnt: count });
    }
    var dirFiles = {};
    for (var i = 0; i < ITEMS.length; i++){
      var it = ITEMS[i];
      if (it.d !== root) continue;
      if (pre && it.p.indexOf(pre) !== 0) continue;
      var rest = inner ? it.p.substring(pre.length) : it.p;
      if (!rest) continue;
      var j = rest.indexOf('/');
      if (j >= 0){
        var dn = rest.substring(0, j);
        dirFiles[dn] = (dirFiles[dn] || 0) + 1;
      } else {
        out.push({ dir: false, i: i });
      }
    }
    for (var dn2 in dirFiles) addDir(dn2, dirFiles[dn2]);
    out.sort(function(a, b){
      if (a.dir !== b.dir) return a.dir ? -1 : 1;
      var na = a.dir ? a.n : ITEMS[a.i].n;
      var nb = b.dir ? b.n : ITEMS[b.i].n;
      return na.localeCompare(nb, undefined, {numeric: true});
    });
    return out;
  }
  function filesUnder(sp){
    var res = [];
    if (!sp){
      for (var i0 = 0; i0 < ITEMS.length; i0++) res.push(i0);
      return res;
    }
    var s3 = splitP(sp), root = s3.root, inner = s3.inner;
    var pre = inner ? (inner + '/') : '';
    for (var i = 0; i < ITEMS.length; i++){
      var it = ITEMS[i];
      if (it.d !== root) continue;
      if (!pre || it.p.indexOf(pre) === 0) res.push(i);
    }
    return res;
  }
  function drawCrumb(){
    crumbEl.innerHTML = '';
    var home = document.createElement('a');
    home.textContent = '🏠 媒体库';
    home.className = path ? '' : 'cur';
    home.onclick = function(){ if (path){ path = ''; build(); } };
    crumbEl.appendChild(home);
    if (!path) return;
    var segs = path.substring(1).split('/'), acc = '';
    for (var i = 0; i < segs.length; i++){
      acc = acc ? (acc + '/' + segs[i]) : segs[i];
      var sep = document.createElement('span');
      sep.className = 'sep'; sep.textContent = '›';
      crumbEl.appendChild(sep);
      var a = document.createElement('a');
      a.textContent = (i === 0) ? rootName(segs[i]) : segs[i];
      a.className = (i === segs.length - 1) ? 'cur' : '';
      (function(target){
        a.onclick = function(){ if (path !== target){ path = target; build(); } };
      })('@' + acc);
      crumbEl.appendChild(a);
    }
  }
  function dirRow(o){
    var li = document.createElement('li');
    li.className = 'item dir';
    var ic = document.createElement('div');
    ic.className = 'ico';
    ic.textContent = '📁';
    var tx = document.createElement('div');
    tx.className = 'txt';
    var nm = document.createElement('div');
    nm.className = 'nm';
    nm.textContent = o.n;
    tx.appendChild(nm);
    var cnt = document.createElement('div');
    cnt.className = 'sz';
    cnt.textContent = o.cnt + ' 个';
    li.appendChild(ic); li.appendChild(tx); li.appendChild(cnt);
    li.onclick = function(){ path = o.p; build(); };
    return li;
  }
  function row(i, inLayer, o){
    if (inLayer && o && o.dir) return dirRow(o);
    var it = ITEMS[i];
    var li = document.createElement('li');
    li.className = 'item' + (i === cur ? ' on' : '');
    li.setAttribute('data-i', i);

    var ic = document.createElement('div');
    ic.className = 'ico';
    ic.textContent = it.v ? '🎬' : '🎵';

    var tx = document.createElement('div');
    tx.className = 'txt';
    var nm = document.createElement('div');
    nm.className = 'nm';
    nm.textContent = it.n;
    var sub = document.createElement('div');
    sub.className = 'sub';
    sub.textContent = it.d;
    tx.appendChild(nm); tx.appendChild(sub);

    var sz = document.createElement('div');
    sz.className = 'sz';
    sz.textContent = it.s;

    var dlb = document.createElement('a');
    dlb.className = 'dlb';
    dlb.href = it.u + (it.u.indexOf('?') >= 0 ? '&' : '?') + 'dl=1';
    dlb.setAttribute('download', it.n);
    dlb.title = '下载到本地';
    dlb.textContent = '⬇';
    dlb.onclick = function(e){ e.stopPropagation(); };

    li.appendChild(ic); li.appendChild(tx);
    if (i === cur){
      var b = document.createElement('div');
      b.className = 'bars';
      b.appendChild(document.createElement('i'));
      b.appendChild(document.createElement('i'));
      b.appendChild(document.createElement('i'));
      li.appendChild(b);
    }
    li.appendChild(sz);
    li.appendChild(dlb);

    li.onclick = function(){ play(i); };
    return li;
  }

  function render(){
    var kids = listEl.children;
    for (var i = 0; i < kids.length; i++){
      var li = kids[i];
      if (!li.getAttribute) continue;
      var idx = parseInt(li.getAttribute('data-i'), 10);
      if (isNaN(idx)) continue;
      var on = (idx === cur);
      li.classList.toggle('on', on);
      var bars = li.querySelector('.bars');
      if (on && !bars){
        var b = document.createElement('div');
        b.className = 'bars';
        b.appendChild(document.createElement('i'));
        b.appendChild(document.createElement('i'));
        b.appendChild(document.createElement('i'));
        li.insertBefore(b, li.lastChild);
      } else if (!on && bars){
        li.removeChild(bars);
      }
    }
  }

  function play(i){
    if (i < 0 || i >= ITEMS.length) return;
    var it = ITEMS[i];
    cur = i;
    emptyEl.classList.add('hidden');
    p.src = it.u;
    p.load();
    var pr = p.play();
    if (pr && pr.catch) pr.catch(function(){});
    nowNameEl.textContent = it.n;
    nowMetaEl.textContent = it.d + ' · ' + it.s;
    document.title = it.n + ' · LocalSync';
    var isAudio = !it.v;
    artEl.classList.toggle('hidden', !isAudio);
    artNameEl.textContent = isAudio ? it.n : '';
    render();
    var on = listEl.querySelector('.item.on');
    if (on && on.scrollIntoView) on.scrollIntoView({block:'nearest'});
  }

  function step(d){
    if (!shown.length) return;
    if (cur < 0) { play(shown[0]); return; }
    var pos = shown.indexOf(cur);
    if (pos < 0){ play(shown[0]); return; }
    var n = pos + d;
    if (n < 0 || n >= shown.length) return;
    play(shown[n]);
  }

  p.addEventListener('ended', function(){ step(1); });
  p.addEventListener('play', function(){ render(); });
  p.addEventListener('pause', function(){ render(); });

  document.getElementById('prev').onclick = function(){ step(-1); };
  document.getElementById('next').onclick = function(){ step(1); };

  document.getElementById('copy').onclick = function(){
    if (cur < 0) return;
    var url = location.origin + ITEMS[cur].u;
    var btn = this;
    function done(){ var o = btn.textContent; btn.textContent = '✓'; setTimeout(function(){ btn.textContent = o; }, 1100); }
    if (navigator.clipboard && navigator.clipboard.writeText){
      navigator.clipboard.writeText(url).then(done, function(){ fallback(url, done); });
    } else fallback(url, done);
  };

  function fallback(text, cb){
    var ta = document.createElement('textarea');
    ta.value = text; ta.style.position = 'fixed'; ta.style.opacity = '0';
    document.body.appendChild(ta); ta.select();
    try { document.execCommand('copy'); cb(); } catch(e) {}
    document.body.removeChild(ta);
  }

  qEl.addEventListener('input', build);

  var vbox = document.querySelector('.vbox');
  var ctlEl = document.getElementById('ctl');
  var seekEl = document.getElementById('seek');
  var fillEl = document.getElementById('fill');
  var bufEl = document.getElementById('buf');
  var knobEl = document.getElementById('knob');
  var playBtn = document.getElementById('playBtn');
  var tCurEl = document.getElementById('tCur');
  var tDurEl = document.getElementById('tDur');
  var volEl = document.getElementById('vol');
  var muteBtn = document.getElementById('muteBtn');
  var spdBtn = document.getElementById('spdBtn');
  var spdMenu = document.getElementById('spdMenu');
  var fsBtn = document.getElementById('fsBtn');
  var dragging = false;
  var lastVol = 1;

  function fmt(s){
    if (!isFinite(s) || s < 0) s = 0;
    s = Math.floor(s);
    var h = Math.floor(s / 3600), m = Math.floor(s % 3600 / 60), x = s % 60;
    function p2(n){ return n < 10 ? '0' + n : '' + n; }
    return h > 0 ? h + ':' + p2(m) + ':' + p2(x) : m + ':' + p2(x);
  }
  function dur(){ return (isFinite(p.duration) && p.duration > 0) ? p.duration : 0; }
  function paint(){
    var d = dur();
    var t = p.currentTime || 0;
    if (!dragging){
      var pct = d > 0 ? (t / d * 100) : 0;
      fillEl.style.width = pct + '%';
      knobEl.style.left = pct + '%';
    }
    tCurEl.textContent = fmt(dragging ? dragTime : t);
    tDurEl.textContent = fmt(d);
    try {
      if (d > 0 && p.buffered && p.buffered.length){
        var end = p.buffered.end(p.buffered.length - 1);
        bufEl.style.width = Math.min(100, end / d * 100) + '%';
      }
    } catch(e){}
  }
  function syncPlayIcon(){
    playBtn.textContent = p.paused ? '▶' : '❚❚';
  }
  playBtn.onclick = function(){
    if (p.paused){ var r = p.play(); if (r && r.catch) r.catch(function(){}); }
    else p.pause();
  };
  document.getElementById('prevBtn').onclick = function(){ step(-1); };
  document.getElementById('nextBtn').onclick = function(){ step(1); };
  document.getElementById('back10').onclick = function(){ p.currentTime = Math.max(0, p.currentTime - 10); };
  document.getElementById('fwd10').onclick = function(){ p.currentTime = Math.min(dur(), p.currentTime + 10); };

  p.addEventListener('timeupdate', paint);
  p.addEventListener('durationchange', paint);
  p.addEventListener('progress', paint);
  p.addEventListener('play', function(){ syncPlayIcon(); render(); });
  p.addEventListener('pause', function(){ syncPlayIcon(); render(); });
  p.addEventListener('seeked', paint);
  p.addEventListener('volumechange', function(){
    volEl.value = Math.round((p.muted ? 0 : p.volume) * 100);
    muteBtn.textContent = (p.muted || p.volume === 0) ? '🔇' : (p.volume < 0.5 ? '🔉' : '🔊');
  });

  var dragTime = 0;
  function seekPos(e){
    var r = seekEl.getBoundingClientRect();
    var x = (e.clientX - r.left) / Math.max(1, r.width);
    return Math.min(1, Math.max(0, x));
  }
  seekEl.addEventListener('pointerdown', function(e){
    var d = dur();
    if (d <= 0) return;
    dragging = true;
    seekEl.classList.add('drag');
    seekEl.setPointerCapture(e.pointerId);
    dragTime = seekPos(e) * d;
    fillEl.style.width = (dragTime / d * 100) + '%';
    knobEl.style.left = (dragTime / d * 100) + '%';
    tCurEl.textContent = fmt(dragTime);
  });
  seekEl.addEventListener('pointermove', function(e){
    if (!dragging) return;
    var d = dur();
    dragTime = seekPos(e) * d;
    fillEl.style.width = (dragTime / d * 100) + '%';
    knobEl.style.left = (dragTime / d * 100) + '%';
    tCurEl.textContent = fmt(dragTime);
  });
  function endDrag(){
    if (!dragging) return;
    dragging = false;
    seekEl.classList.remove('drag');
    if (dur() > 0) p.currentTime = dragTime;
    paint();
  }
  seekEl.addEventListener('pointerup', endDrag);
  seekEl.addEventListener('pointercancel', endDrag);

  volEl.addEventListener('input', function(){
    var v = Number(volEl.value) / 100;
    p.volume = v;
    p.muted = v === 0;
    if (v > 0) lastVol = v;
  });
  muteBtn.onclick = function(){
    if (p.muted || p.volume === 0){ p.muted = false; if (p.volume === 0) p.volume = lastVol || 1; }
    else { lastVol = p.volume; p.muted = true; }
  };

  var savedRate = 1;
  try { var sr = parseFloat(localStorage.getItem('ls_rate')); if (sr > 0) savedRate = sr; } catch(e){}
  function applyRate(r){
    p.playbackRate = r;
    try { p.defaultPlaybackRate = r; } catch(e){}
    savedRate = r;
    try { localStorage.setItem('ls_rate', String(r)); } catch(e){}
    spdBtn.textContent = (r === 1 ? '1.0' : String(r)) + '×';
    var bs = spdMenu.querySelectorAll('b');
    for (var i = 0; i < bs.length; i++){
      bs[i].classList.toggle('on', Math.abs(parseFloat(bs[i].getAttribute('data-r')) - r) < 0.001);
    }
  }
  spdBtn.onclick = function(e){
    e.stopPropagation();
    spdMenu.classList.toggle('open');
  };
  spdMenu.addEventListener('click', function(e){
    var b = e.target.closest ? e.target.closest('b') : null;
    if (!b) return;
    applyRate(parseFloat(b.getAttribute('data-r')));
    spdMenu.classList.remove('open');
    e.stopPropagation();
  });
  document.addEventListener('click', function(){ spdMenu.classList.remove('open'); });
  applyRate(savedRate);
  p.addEventListener('loadedmetadata', function(){
    try { p.playbackRate = savedRate; } catch(e){}
    paint();
  });

  fsBtn.onclick = function(){
    var t = vbox;
    var doc = document;
    if (doc.fullscreenElement || doc.webkitFullscreenElement){
      (doc.exitFullscreen || doc.webkitExitFullscreen || function(){}).call(doc);
    } else if (t.requestFullscreen){
      t.requestFullscreen().catch(function(){});
    } else if (t.webkitRequestFullscreen){
      t.webkitRequestFullscreen();
    } else if (p.webkitEnterFullscreen){
      p.webkitEnterFullscreen();
    }
  };
  var hideTimer = null;
  function pokeCtl(){
    ctlEl.classList.add('pin');
    if (hideTimer) clearTimeout(hideTimer);
    hideTimer = setTimeout(function(){ ctlEl.classList.remove('pin'); }, 2600);
  }
  vbox.addEventListener('pointerdown', function(e){
    if (e.target.closest && e.target.closest('.ctl')) return;
    if (ctlEl.classList.contains('pin')) { ctlEl.classList.remove('pin'); if (hideTimer) clearTimeout(hideTimer); }
    else pokeCtl();
  });
  ['play','pause','seeked'].forEach(function(ev){ p.addEventListener(ev, pokeCtl); });

  document.addEventListener('keydown', function(e){
    if (e.target && e.target.tagName === 'INPUT') return;
    if (e.code === 'Space'){ e.preventDefault(); if (p.paused) { var r = p.play(); if (r && r.catch) r.catch(function(){}); } else p.pause(); }
    else if (e.code === 'ArrowRight'){ e.preventDefault(); p.currentTime = Math.min(dur(), p.currentTime + 10); }
    else if (e.code === 'ArrowLeft'){ e.preventDefault(); p.currentTime = Math.max(0, p.currentTime - 10); }
    else if (e.code === 'ArrowUp'){ e.preventDefault(); p.volume = Math.min(1, p.volume + 0.1); }
    else if (e.code === 'ArrowDown'){ e.preventDefault(); p.volume = Math.max(0, p.volume - 0.1); }
    else if (e.code === 'KeyN'){ step(1); }
    else if (e.code === 'KeyP'){ step(-1); }
    else if (e.code === 'KeyM'){ muteBtn.onclick(); }
    else if (e.code === 'KeyF'){ fsBtn.onclick(); }
    else if (e.code === 'BracketRight' || e.code === 'Period'){ applyRate(Math.min(3, savedRate + 0.25)); }
    else if (e.code === 'BracketLeft' || e.code === 'Comma'){ applyRate(Math.max(0.5, savedRate - 0.25)); }
  });
  syncPlayIcon();
  paint();

  build();
})();
</script>
</body>
</html>
"""
    }
}
