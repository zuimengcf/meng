package io.localsync.net

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

class PooledTransport(
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 60_000,
    private val maxIdlePerHost: Int = 16,
    private val idleTimeoutMs: Long = 30_000,
    private val maxHosts: Int = 32,
    private val maxResponse: Int = 128 * 1024 * 1024
) : Transport, Closeable {

    private class Conn(val key: String, val socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream(), 1 shl 16)
        val out = BufferedOutputStream(socket.getOutputStream(), 1 shl 16)
        var lastUsed = System.nanoTime()
        fun close() = runCatching { socket.close() }
    }

    private val pool = object : LinkedHashMap<String, ArrayDeque<Conn>>(16, 0.75f, true) {}

    private val opened = AtomicInteger()
    private val reused = AtomicInteger()

    val connectionsOpened: Int get() = opened.get()
    val connectionsReused: Int get() = reused.get()

    fun idleCount(): Int = synchronized(pool) { pool.values.sumOf { it.size } }

    private class Stale(cause: IOException) : IOException(cause)

    private fun resolveHost(u: URI, url: String): String {
        val raw = u.host ?: throw IOException("bad url $url")
        if (!raw.startsWith("[")) return raw
        val inner = raw.removePrefix("[").removeSuffix("]")
        return inner.replace("%25", "%").replace("%2525", "%25")
    }

    override fun request(method: String, url: String, body: ByteArray?): Pair<Int, ByteArray> {
        val u = URI(url)
        if (!u.scheme.equals("http", true)) throw IOException("only http:// is supported: $url")
        val host = resolveHost(u, url)
        val port = if (u.port > 0) u.port else 80
        val path = (u.rawPath?.ifEmpty { "/" } ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
        val key = "$host:$port"
        var retried = false
        while (true) {
            val pooled = take(key)
            val c = pooled ?: open(host, port, key)
            if (pooled != null) reused.incrementAndGet()
            try {
                val r = exchange(c, method, host, port, path, body, reusedConn = pooled != null)
                if (r.keepAlive) release(c) else c.close()
                return r.code to r.body
            } catch (e: Stale) {
                c.close()
                if (retried) throw (e.cause as? IOException ?: e)
                retried = true
            } catch (e: IOException) {
                c.close(); throw e
            } catch (e: RuntimeException) {
                c.close(); throw IOException(e)
            }
        }
    }

    private class Resp(val code: Int, val body: ByteArray, val keepAlive: Boolean)

    private fun exchange(c: Conn, method: String, host: String, port: Int, path: String, body: ByteArray?, reusedConn: Boolean): Resp {
        var gotBytes = false
        try {
            val sb = StringBuilder()
            sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            val hostHeader = if (host.contains(':')) "[${host.substringBefore('%')}]" else host
            sb.append("Host: ").append(hostHeader).append(':').append(port).append("\r\n")
            sb.append("Connection: keep-alive\r\n")
            if (body != null) sb.append("Content-Type: application/octet-stream\r\n")
            sb.append("Content-Length: ").append(body?.size ?: 0).append("\r\n\r\n")
            c.out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (body != null) c.out.write(body)
            c.out.flush()

            val first = c.input.read()
            if (first < 0) throw EOFException("connection closed before response")
            gotBytes = true
            val status = first.toChar().toString() + (readLine(c.input) ?: throw EOFException("no status line"))
            val parts = status.split(' ')
            if (parts.size < 2 || !parts[0].startsWith("HTTP/")) throw IOException("bad status line: $status")
            val code = parts[1].toIntOrNull() ?: throw IOException("bad status: $status")
            val http10 = parts[0] == "HTTP/1.0"
            var len = -1L
            var chunked = false
            var close = http10
            while (true) {
                val line = readLine(c.input) ?: throw EOFException("headers truncated")
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i <= 0) continue
                val name = line.substring(0, i).trim()
                val v = line.substring(i + 1).trim()
                when {
                    name.equals("content-length", true) -> len = v.toLongOrNull() ?: throw IOException("bad content-length")
                    name.equals("transfer-encoding", true) -> chunked = v.contains("chunked", true)
                    name.equals("connection", true) -> close = if (v.equals("close", true)) true else if (v.equals("keep-alive", true)) false else close
                }
            }
            val bytes: ByteArray = when {
                method == "HEAD" || code == 204 || code == 304 || code in 100..199 -> ByteArray(0)
                chunked -> readChunked(c.input)
                len >= 0 -> {
                    if (len > maxResponse) throw IOException("response too large: $len")
                    readExact(c.input, len.toInt())
                }
                else -> { close = true; readToEof(c.input) }
            }
            val clean = c.input.available() == 0
            c.lastUsed = System.nanoTime()
            return Resp(code, bytes, !close && clean)
        } catch (e: IOException) {
            if (reusedConn && !gotBytes) throw Stale(e)
            throw e
        }
    }

    private fun readExact(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw EOFException("short body: $off of $n")
            off += r
        }
        return b
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input) ?: throw EOFException("chunk header")
            val size = line.substringBefore(';').trim().toInt(16)
            if (size == 0) {
                while (true) { val t = readLine(input) ?: break; if (t.isEmpty()) break }
                return out.toByteArray()
            }
            if (out.size() + size > maxResponse) throw IOException("response too large")
            out.write(readExact(input, size))
            readLine(input)
        }
    }

    private fun readToEof(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > maxResponse) throw IOException("response too large")
        }
        return out.toByteArray()
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 16384) throw IOException("header line too long")
        }
        return buf.toString("ISO-8859-1")
    }

    private fun open(host: String, port: Int, key: String): Conn {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(host, port), connectTimeoutMs)
            s.soTimeout = readTimeoutMs
        } catch (e: IOException) {
            runCatching { s.close() }; throw e
        }
        opened.incrementAndGet()
        return Conn(key, s)
    }

    private fun expired(c: Conn) = (System.nanoTime() - c.lastUsed) / 1_000_000 > idleTimeoutMs

    private fun take(key: String): Conn? {
        val dead = ArrayList<Conn>()
        val got = synchronized(pool) {
            val q = pool[key] ?: return@synchronized null
            var found: Conn? = null
            while (q.isNotEmpty()) {
                val c = q.removeLast()
                if (expired(c) || c.socket.isClosed || runCatching { c.input.available() > 0 }.getOrDefault(true)) dead += c
                else { found = c; break }
            }
            if (q.isEmpty()) pool.remove(key)
            found
        }
        dead.forEach { it.close() }
        return got
    }

    private fun release(c: Conn) {
        val evict = ArrayList<Conn>()
        synchronized(pool) {
            val q = pool.getOrPut(c.key) { ArrayDeque() }
            q.addLast(c)
            while (q.size > maxIdlePerHost) evict += q.removeFirst()
            val it = pool.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                e.value.removeAll { x -> expired(x).also { d -> if (d) evict += x } }
                if (e.value.isEmpty()) it.remove()
            }
            while (pool.size > maxHosts) {
                val eldest = pool.entries.iterator().next()
                evict += eldest.value; pool.remove(eldest.key)
            }
        }
        evict.forEach { it.close() }
    }

    override fun close() {
        val all = synchronized(pool) { pool.values.flatten().also { pool.clear() } }
        all.forEach { it.close() }
    }
}
