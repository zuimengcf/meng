package io.localsync.net

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MiniHttpServer(
    private val handler: (method: String, path: String, body: ByteArray) -> RpcResponse,
    private val maxBody: Int = 64 * 1024 * 1024,
    maxConns: Int = 32,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
    private val keepAliveMs: Int = 35_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxRequestsPerConn: Int = 10_000,
    private val maxConnMs: Long = 10 * 60_000L,
    private val remoteHandler: ((method: String, path: String, body: ByteArray, remote: String) -> RpcResponse)? = null,
    private val streamHandler: ((method: String, path: String, input: InputStream, contentLength: Long, remote: String) -> RpcResponse?)? = null
) {
    private var socket: ServerSocket? = null
    private var pool: ThreadPoolExecutor? = null

    @Volatile private var maxConns: Int = maxConns.coerceIn(1, 1024)

    var maxConnections: Int
        get() = maxConns
        set(v) {
            val n = v.coerceIn(1, 1024)
            maxConns = n
            pool?.let { p ->
                runCatching { p.maximumPoolSize = n + 4 }
            }
        }
    private val running = AtomicBoolean(false)
    private val accepted = AtomicInteger()
    private val served = AtomicInteger()
    private val rejected = AtomicInteger()
    private val evicted = AtomicInteger()

    private class Conn(val socket: Socket, val opened: Long) {
        @Volatile var idleSince: Long = 0
        @Volatile var inHandler: Boolean = false
        @Volatile var served: Int = 0
    }

    private val live = java.util.concurrent.ConcurrentHashMap<Socket, Conn>()
    private var reaper: java.util.concurrent.ScheduledExecutorService? = null

    val activeConnections: Int get() = live.size
    val connectionsRejected: Int get() = rejected.get()
    val connectionsEvicted: Int get() = evicted.get()

    val port: Int get() = socket?.localPort ?: -1
    val connectionsAccepted: Int get() = accepted.get()
    val requestsServed: Int get() = served.get()

    @Synchronized
    fun start(port: Int = 0, bind: String = "0.0.0.0") {
        if (running.get()) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(bind, port))
        socket = ss
        val p = ThreadPoolExecutor(0, maxConns + 4, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
            Thread(r, "localsync-http").apply { isDaemon = true }
        }
        pool = p
        running.set(true)
        reaper = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "localsync-http-reaper").apply { isDaemon = true }
        }.also { it.scheduleWithFixedDelay({ reap() }, 5, 5, TimeUnit.SECONDS) }
        Thread({
            while (running.get()) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                accepted.incrementAndGet()
                if (live.size >= maxConns && !evictIdle()) { busy(s); continue }
                val c = Conn(s, System.currentTimeMillis())
                live[s] = c
                try {
                    p.execute { serve(c) }
                } catch (e: RejectedExecutionException) {
                    live.remove(s)
                    busy(s)
                }
            }
        }, "localsync-accept").apply { isDaemon = true }.start()
    }

    private fun busy(s: Socket) {
        rejected.incrementAndGet()
        runCatching {
            s.soTimeout = 2_000
            write(s.getOutputStream(), 503, "text/plain", "busy".toByteArray(), keepAlive = false, extra = mapOf("Retry-After" to "2"))
            s.close()
        }
    }

    private fun evictIdle(): Boolean {
        val victim = live.values.filter { it.idleSince > 0 && it.served > 0 }.minByOrNull { it.idleSince } ?: return false
        victim.idleSince = 0
        live.remove(victim.socket)
        runCatching { victim.socket.close() }
        evicted.incrementAndGet()
        return true
    }

    private fun reap() {
        val now = System.currentTimeMillis()
        for (c in live.values) {
            if (!c.inHandler && now - c.opened > maxConnMs) {
                live.remove(c.socket)
                runCatching { c.socket.close() }
            }
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        live.keys.forEach { runCatching { it.close() } }
        live.clear()
        pool?.shutdownNow()
        reaper?.shutdownNow()
        socket = null; pool = null; reaper = null
    }

    private fun serve(c: Conn) {
        val s = c.socket
        try {
            s.use { sock ->
                sock.tcpNoDelay = true
                val input = BufferedInputStream(sock.getInputStream(), 1 shl 16)
                val out = BufferedOutputStream(sock.getOutputStream(), 1 shl 16)
                var n = 0
                while (running.get()) {
                    sock.soTimeout = if (n == 0) readTimeoutMs else keepAliveMs
                    if (n > 0) c.idleSince = System.currentTimeMillis()
                    val requestLine = try { readLine(input) } catch (e: SocketTimeoutException) { return } ?: return
                    c.idleSince = 0
                    if (requestLine.isEmpty()) continue
                    sock.soTimeout = readTimeoutMs
                    val parts = requestLine.split(' ')
                    if (parts.size < 2) return write(out, 400, "text/plain", "bad request".toByteArray(), false)
                    val method = parts[0]
                    val path = parts[1]
                    val http10 = parts.getOrNull(2) == "HTTP/1.0"
                    var len = 0
                    var chunked = false
                    var close = http10
                    while (true) {
                        val line = readLine(input) ?: return
                        if (line.isEmpty()) break
                        val i = line.indexOf(':')
                        if (i <= 0) continue
                        val name = line.substring(0, i).trim()
                        val v = line.substring(i + 1).trim()
                        when {
                            name.equals("content-length", true) -> len = v.toIntOrNull() ?: -1
                            name.equals("transfer-encoding", true) -> chunked = v.contains("chunked", true)
                            name.equals("connection", true) ->
                                close = if (v.equals("close", true)) true else if (v.equals("keep-alive", true)) false else close
                        }
                    }
                    val remote = sock.inetAddress?.hostAddress.orEmpty()
                    fun respond(r: RpcResponse): Boolean {
                        served.incrementAndGet()
                        n++
                        c.served = n
                        val keep = !close && running.get() && n < maxRequestsPerConn &&
                                System.currentTimeMillis() - c.opened < maxConnMs && live.containsKey(sock)
                        write(out, r.code, r.contentType, r.body, keep, r.headers)
                        return keep
                    }
                    if (chunked) {
                        val cin = ChunkedInputStream(input)
                        if (streamHandler != null) {
                            val r = streamHandler(method, path, cin, -1L, remote)
                            if (r != null) { if (!respond(r)) return; continue }
                        }
                        val body = cin.readBytes()
                        c.inHandler = true
                        val r = try {
                            remoteHandler?.invoke(method, path, body, remote) ?: handler(method, path, body)
                        } finally {
                            c.inHandler = false
                        }
                        if (!respond(r)) return
                    } else if (len < 0) {
                        return write(out, 413, "text/plain", "too large".toByteArray(), false)
                    } else if (len > maxBody && streamHandler != null) {
                        val r = streamHandler(method, path, input, len.toLong(), remote)
                        if (r != null) { if (!respond(r)) return; continue }
                        return write(out, 413, "text/plain", "too large".toByteArray(), false)
                    } else {
                        val body = ByteArray(len)
                        var off = 0
                        while (off < len) {
                            val r = input.read(body, off, len - off)
                            if (r < 0) return
                            off += r
                        }
                        c.inHandler = true
                        val r = try {
                            remoteHandler?.invoke(method, path, body, remote) ?: handler(method, path, body)
                        } finally {
                            c.inHandler = false
                        }
                        if (!respond(r)) return
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get() && e !is java.net.SocketException) logger("http serve failed", e)
        } finally {
            live.remove(s)
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 8192) throw IllegalStateException("header too long")
        }
        return buf.toString("ISO-8859-1")
    }

    private inner class ChunkedInputStream(private val src: InputStream) : InputStream() {
        private var remaining = 0L
        private var done = false

        private fun nextChunk(): Boolean {
            if (done) return false
            var sizeLine: String? = null
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = src.read()
                if (b < 0) return false
                if (b == '\n'.code) { sizeLine = buf.toString("ISO-8859-1"); break }
                if (b != '\r'.code) buf.write(b)
            }
            val hex = sizeLine?.substringBefore(';')?.trim().orEmpty()
            val size = hex.toLongOrNull(16) ?: return false
            if (size == 0L) {
                while (true) {
                    val line = readLine(src) ?: break
                    if (line.isEmpty()) break
                }
                done = true
                return false
            }
            remaining = size
            return true
        }

        private fun readChunked(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0 && !nextChunk()) return -1
            val want = minOf(len.toLong(), remaining).toInt()
            val n = src.read(b, off, want)
            if (n < 0) return -1
            remaining -= n
            if (remaining <= 0) {
                src.read(); src.read()
            }
            return n
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = readChunked(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || off + len > b.size) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            return readChunked(b, off, len)
        }
    }

    private fun write(out: OutputStream, code: Int, type: String, body: ByteArray, keepAlive: Boolean,
                      extra: Map<String, String> = emptyMap()) {
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
                "Content-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                extra.entries.joinToString("") { (k, v) -> "${k.filter { it.isLetterOrDigit() || it == '-' }}: ${v.filter { it >= ' ' }}\r\n" } +
                (if (keepAlive) "Connection: keep-alive\r\nKeep-Alive: timeout=${keepAliveMs / 1000}\r\n" else "Connection: close\r\n") +
                "\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }
}
