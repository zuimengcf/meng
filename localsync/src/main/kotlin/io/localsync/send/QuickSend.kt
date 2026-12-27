package io.localsync.send
import io.localsync.net.KernelPaths

import io.localsync.crypto.Bytes
import io.localsync.crypto.DeviceIdentity
import io.localsync.net.AimdWindow
import io.localsync.net.Frames
import io.localsync.net.Pipeline
import io.localsync.net.PeerAddr
import io.localsync.net.RpcClient
import io.localsync.net.RpcException
import io.localsync.net.RpcServer
import io.localsync.net.wireGson
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class SendFileMeta(
    val name: String = "", val size: Long = 0, val sha256: String = "",
    val relPath: String = ""
)
data class PrepareReq(
    val senderName: String = "",
    val files: List<SendFileMeta> = emptyList(),
    val offerId: String = "",
    val kind: String = ""
)
data class PrepareResp(
    val session: String = "",
    val accepted: Boolean = false,
    val offsets: List<Long> = emptyList(),
    val pending: Boolean = false,
    val offerId: String = "",
    val window: Int = 0,
    val prefix: List<String> = emptyList()
)
data class ChunkHeader(
    val session: String = "", val file: Int = 0, val offset: Long = 0,
    val reset: Boolean = false
)
data class ChunkResp(val received: Long = 0, val done: Boolean = false)

data class IncomingOffer(
    val senderId: String,
    val senderName: String,
    val fingerprint: String,
    val paired: Boolean,
    val files: List<SendFileMeta>,
    val offerId: String = "",
    val kind: String = ""
) {
    val isText get() = kind == "text"
}

data class ReceivedFile(val file: File, val senderId: String, val senderName: String, val kind: String, val relPath: String = "")

object QuickSendPaths {
    const val PREPARE = "/localsync/send/prepare"
    const val CHUNK = "/localsync/send/chunk"
}

class QuickSendReceiver(
    private val inbox: () -> File,
    private val decide: (IncomingOffer, (Boolean) -> Unit) -> Unit,
    private val onReceived: (ReceivedFile) -> Unit = {},
    private val pairedFingerprint: (String) -> String? = { null },
    private val now: () -> Long = System::currentTimeMillis,
    private val offerTtlMs: Long = 60_000,
    private val window: () -> Int = { RECV_WINDOW },
    private val quota: () -> QuickSendQuota = { QuickSendQuota() },
    private val onProgress: (String, String, Int, Int, Long, Long) -> Unit = { _, _, _, _, _, _ -> },
    private val paths: KernelPaths = KernelPaths.DEFAULT
) {
    private class Session(
        val sender: String, val senderName: String, val kind: String,
        val files: List<SendFileMeta>, val targets: List<File>, val received: LongArray
    ) {
        val ahead = Array(files.size) { java.util.TreeMap<Long, ByteArray>() }
        var aheadBytes = 0L
        val done = BooleanArray(files.size)
        @Volatile var touched: Long = 0
        val finished: Boolean get() = done.all { it }
    }

    private class Offer(val sender: String, val req: PrepareReq, val at: Long) {
        @Volatile var answer: Boolean? = null
        @Volatile var resp: PrepareResp? = null
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val offers = ConcurrentHashMap<String, Offer>()

    private val sessionIds = java.util.Collections.synchronizedMap(HashMap<Session, String>())

    fun install(rpc: RpcServer) {
        rpc.secureRoute(paths.prepare, quickSend = true) { ctx, body ->
            val req = wireGson.fromJson(String(body, Charsets.UTF_8), PrepareReq::class.java)
            if (req.files.isEmpty() || req.files.any { !safeName(it.name) || it.size < 0 || it.sha256.length != 64 || !safeRel(it) }) {
                throw RpcException(400, "bad file list")
            }
            if (req.offerId.length > 64) throw RpcException(400, "bad offer id")
            expire()
            if (req.offerId.isEmpty() || !offers.containsKey(ctx.peerId + "|" + req.offerId)) checkQuota(ctx, req)
            if (req.offerId.isEmpty()) {
                val o = Offer(ctx.peerId, req, now())
                val latch = java.util.concurrent.CountDownLatch(1)
                ask(ctx, req, o) { latch.countDown() }
                latch.await(offerTtlMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                return@secureRoute json(resolve(ctx.peerId, o))
            }
            val key = ctx.peerId + "|" + req.offerId
            val existing = offers[key]
            if (existing != null) return@secureRoute json(resolve(ctx.peerId, existing))
            if (offers.size > MAX_OFFERS) throw RpcException(429, "too many pending offers")
            val o = Offer(ctx.peerId, req, now())
            offers[key] = o
            ask(ctx, req, o) {}
            json(resolve(ctx.peerId, o))
        }
        rpc.secureRoute(paths.chunk, quickSend = true) { ctx, body ->
            val (h, data) = Frames.unpack(body, ChunkHeader::class.java)
            val s = sessions[h.session] ?: throw RpcException(404, "no session")
            if (s.sender != ctx.peerId) throw RpcException(403, "not your session")
            val meta = s.files.getOrNull(h.file) ?: throw RpcException(400, "bad file index")
            s.touched = now()
            json(synchronized(s) { chunk(s, h, meta, data) })
        }
    }

    private fun chunk(s: Session, h: ChunkHeader, meta: SendFileMeta, data: ByteArray): ChunkResp {
        val i = h.file
        val cur = s.received[i]
        if (s.done[i]) return ChunkResp(cur, true)
        if (h.reset && h.offset == 0L && cur > 0) {
            s.received[i] = 0
            s.aheadBytes -= s.ahead[i].values.sumOf { it.size.toLong() }; s.ahead[i].clear()
            runCatching { RandomAccessFile(partFile(inbox(), s.sender, meta), "rw").use { it.setLength(0) } }
            return chunk(s, h.copy(reset = false), meta, data)
        }
        if (h.offset < 0 || h.offset + data.size > meta.size) throw RpcException(409, "offset $cur")
        if (h.offset < cur) {
            if (h.offset + data.size <= cur) return ChunkResp(cur, false)
            throw RpcException(409, "offset $cur")
        }
        if (h.offset > cur) {
            if (window() <= 0) throw RpcException(409, "offset $cur")
            if (s.ahead[i].containsKey(h.offset)) return ChunkResp(cur, false)
            if (s.aheadBytes + data.size > MAX_AHEAD_BYTES) throw RpcException(409, "offset $cur")
            s.ahead[i][h.offset] = data
            s.aheadBytes += data.size
            return ChunkResp(cur, false)
        }
        val dir = inbox()
        val part = partFile(dir, s.sender, meta)
        RandomAccessFile(part, "rw").use { raf ->
            raf.seek(h.offset); raf.write(data)
            var pos = h.offset + data.size
            while (true) {
                val next = s.ahead[i].remove(pos) ?: break
                s.aheadBytes -= next.size
                raf.seek(pos); raf.write(next)
                pos += next.size
            }
            s.received[i] = pos
        }
        runCatching { onProgress(sidOf(s), s.senderName, s.files.size, s.done.count { it }, s.received.sum(), s.files.sumOf { it.size }) }
        s.ahead[i].headMap(s.received[i]).keys.toList().forEach { k -> s.aheadBytes -= s.ahead[i].remove(k)!!.size }
        if (s.received[i] < meta.size) return ChunkResp(s.received[i], false)
        if (sha256(part) != meta.sha256) {
            part.delete(); s.received[i] = 0
            s.aheadBytes -= s.ahead[i].values.sumOf { it.size.toLong() }; s.ahead[i].clear()
            throw RpcException(422, "checksum mismatch, restart file")
        }
        val target = uniqueTarget(s.targets[i])
        target.parentFile?.mkdirs()
        if (!part.renameTo(target)) { part.copyTo(target, true); part.delete() }
        s.done[i] = true
        runCatching { onReceived(ReceivedFile(target, s.sender, s.senderName, s.kind, meta.relPath)) }
        return ChunkResp(s.received[i], true)
    }

    private fun ask(ctx: io.localsync.net.CallCtx, req: PrepareReq, o: Offer, after: () -> Unit) {
        val fp = ctx.senderPub?.let { DeviceIdentity.fingerprintOf(it) } ?: pairedFingerprint(ctx.peerId) ?: ""
        val offer = IncomingOffer(ctx.peerId, req.senderName, fp, ctx.kid != "qs", req.files, req.offerId, req.kind)
        val once = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            decide(offer) { yes ->
                if (once.compareAndSet(false, true)) { o.answer = yes; after() }
            }
        } catch (e: Exception) {
            if (once.compareAndSet(false, true)) { o.answer = false; after() }
        }
    }

    @Synchronized
    private fun resolve(sender: String, o: Offer): PrepareResp {
        o.resp?.let { return it }
        val ans = o.answer
        val timedOut = now() - o.at > offerTtlMs
        if (ans == null && !timedOut) return PrepareResp("", false, emptyList(), pending = true, offerId = o.req.offerId)
        if (ans != true) return PrepareResp("", false, emptyList(), offerId = o.req.offerId).also { o.resp = it }
        val req = o.req
        val dir = inbox().apply { mkdirs() }
        val root = dir.canonicalPath + File.separator
        val targets = req.files.map { m ->
            val t = if (m.relPath.isNotEmpty()) File(dir, m.relPath) else File(dir, m.name)
            if (t.canonicalPath.startsWith(root)) t else File(dir, m.name)
        }
        val offsets = req.files.map { f ->
            val part = partFile(dir, sender, f)
            if (part.isFile && part.length() <= f.size) part.length() else 0L
        }
        val prefix = req.files.mapIndexed { i, f ->
            if (offsets[i] <= 0) "" else runCatching { sha256Prefix(partFile(dir, sender, f), offsets[i]) }.getOrDefault("")
        }
        val fixed = offsets.mapIndexed { i, o -> if (o > 0 && prefix[i].isEmpty()) 0L else o }
        val sid = UUID.randomUUID().toString()
        sessions[sid] = Session(sender, req.senderName, req.kind, req.files, targets, fixed.toLongArray()).also {
            it.touched = now()
            sessionIds[it] = sid
        }
        runCatching { prunePartFiles(dir) }
        return PrepareResp(sid, true, fixed, offerId = req.offerId, window = window(), prefix = prefix).also { o.resp = it }
    }

    private fun expire() {
        val cut = now() - 3 * offerTtlMs
        offers.values.removeIf { it.at < cut }
        val idle = now() - SESSION_IDLE_MS
        sessions.values.removeIf { it.finished || it.touched < idle }
    }

    private fun activeSessions(): List<Session> = sessions.values.filter { !it.finished && it.touched >= now() - SESSION_IDLE_MS }

    private fun checkQuota(ctx: io.localsync.net.CallCtx, req: PrepareReq) {
        val q = quota().sanitized()
        if (req.files.size > q.maxFiles) throw RpcException(413, "too many files (max ${q.maxFiles})")
        val unpaired = ctx.kid == "qs"
        val total = req.files.sumOf { it.size }
        if (unpaired) {
            if (req.files.any { it.size > q.maxFileUnpaired }) throw RpcException(413, "file too large for unpaired sender")
            if (total > q.maxSessionUnpaired) throw RpcException(413, "offer too large for unpaired sender")
        }
        val active = activeSessions()
        if (active.count { it.sender == ctx.peerId } >= q.sessionsPerSender || active.size >= q.maxSessions) {
            throw RpcException(429, "too many active transfers")
        }
        val dir = inbox().apply { mkdirs() }
        val already = req.files.sumOf { f ->
            val part = partFile(dir, ctx.peerId, f)
            if (part.isFile && part.length() <= f.size) part.length() else 0L
        }
        val needed = total - already
        val usable = runCatching { dir.usableSpace }.getOrDefault(0L)
        if (usable > 0) {
            val allowed = if (unpaired) usable / 2 else usable - q.reserveBytes
            if (needed > allowed) throw RpcException(413, "not enough free space")
        }
    }

    private fun prunePartFiles(dir: File) {
        val keep = HashSet<String>()
        for (s in activeSessions()) s.files.forEachIndexed { i, f -> if (!s.done[i]) keep += partFile(dir, s.sender, f).name }
        val parts = dir.listFiles { f -> f.isFile && f.name.startsWith(".lspart-") }?.toList().orEmpty()
        var sum = parts.sumOf { it.length() }
        val old = now() - PART_MAX_AGE_MS
        for (f in parts.sortedBy { it.lastModified() }) {
            if (f.name in keep) continue
            if (sum <= MAX_PART_BYTES && f.lastModified() >= old) continue
            val len = f.length()
            if (f.delete()) sum -= len
        }
    }

    fun pendingOffers(): Int = offers.values.count { it.answer == null }

    private fun sidOf(s: Session): String = sessionIds[s] ?: (s.sender + "/" + s.files.firstOrNull()?.sha256.orEmpty().take(8))

    private fun partFile(dir: File, sender: String, f: SendFileMeta) =
        File(dir, ".lspart-" + Bytes.hex(Bytes.sha256(Bytes.utf8("$sender|${f.sha256}|${f.name}"))).take(20))

    private fun uniqueTarget(f: File): File {
        if (!f.exists()) return f
        val base = f.nameWithoutExtension
        val ext = f.extension.let { if (it.isEmpty()) "" else ".$it" }
        var i = 1
        while (true) {
            val c = File(f.parentFile, "$base ($i)$ext")
            if (!c.exists()) return c
            i++
        }
    }

    private fun safeRel(m: SendFileMeta): Boolean {
        if (m.relPath.isEmpty()) return true
        if (m.relPath.length > 1024 || m.relPath.contains('\\') || m.relPath.contains('\u0000') || m.relPath.startsWith("/")) return false
        val segs = m.relPath.split('/')
        return segs.size <= 32 && segs.last() == m.name && segs.all { safeName(it) }
    }

    private fun safeName(n: String) = n.isNotBlank() && !n.contains('/') && !n.contains('\\') && n != "." && n != ".." && !n.startsWith(".lspart-")

    private fun json(o: Any) = wireGson.toJson(o).toByteArray(Charsets.UTF_8)

    companion object {
        const val MAX_OFFERS = 64
        const val MAX_FILES = 1024
        const val MAX_FILE_UNPAIRED = 4L shl 30
        const val MAX_SESSION_UNPAIRED = 2L shl 30
        const val RESERVE_BYTES = 256L shl 20
        const val MAX_SESSIONS_PER_SENDER = 4
        const val MAX_SESSIONS = 16
        const val SESSION_IDLE_MS = 30 * 60_000L
        const val MAX_PART_BYTES = 4L shl 30
        const val PART_MAX_AGE_MS = 7L * 24 * 3600_000
        const val RECV_WINDOW = 8
        const val MAX_AHEAD_BYTES = 32L * 1024 * 1024

        fun sha256Prefix(f: File, len: Long): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i ->
                val b = ByteArray(1 shl 16)
                var left = len
                while (left > 0) {
                    val n = i.read(b, 0, minOf(b.size.toLong(), left).toInt())
                    if (n < 0) throw java.io.EOFException("short file")
                    md.update(b, 0, n); left -= n
                }
            }
            return Bytes.hex(md.digest())
        }

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i ->
                val b = ByteArray(1 shl 16)
                while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) }
            }
            return Bytes.hex(md.digest())
        }
    }
}

class QuickSender(
    private val rpc: RpcClient,
    private val myName: () -> String,
    private val chunk: Int = 1 shl 20,
    private val pollMs: Long = 2_000,
    private val waitMs: Long = 65_000,
    private val window: Int = 4,
    private val throttle: io.localsync.net.Throttle? = null,
    private val paths: KernelPaths = KernelPaths.DEFAULT
) {
    data class Result(val accepted: Boolean, val sentBytes: Long, val resetFiles: List<Int> = emptyList())

    private class Job(val file: Int, val offset: Long, val len: Int, val reset: Boolean = false)

    fun send(
        peer: PeerAddr, peerPub: ByteArray?, files: List<File>,
        progress: (Long, Long) -> Unit = { _, _ -> },
        kind: String = "",
        names: List<String>? = null,
        relPaths: List<String>? = null,
        fileProgress: (Int, Long) -> Unit = { _, _ -> }
    ): Result {
        val metas = files.mapIndexed { i, f ->
            val name = names?.getOrNull(i) ?: f.name
            val rel = relPaths?.getOrNull(i).orEmpty().trim('/')
            SendFileMeta(name, f.length(), QuickSendReceiver.sha256(f), if (rel.isEmpty() || rel == name) "" else rel)
        }
        val qs = peerPub?.let { rpc.newQuickSendKey(it) }
        fun call(path: String, body: ByteArray): ByteArray =
            if (qs != null) rpc.callQuickSend(peer, peerPub, path, body, qs) else rpc.call(peer, path, body)

        val req = wireGson.toJson(PrepareReq(myName(), metas, UUID.randomUUID().toString(), kind)).toByteArray()
        val deadline = System.nanoTime() + waitMs * 1_000_000
        var prep: PrepareResp
        while (true) {
            prep = wireGson.fromJson(String(call(paths.prepare, req), Charsets.UTF_8), PrepareResp::class.java)
            if (!prep.pending) break
            if (System.nanoTime() > deadline) return Result(false, 0)
            Thread.sleep(pollMs)
        }
        if (!prep.accepted) return Result(false, 0)
        val total = metas.sumOf { it.size }
        val starts = LongArray(metas.size) { prep.offsets.getOrElse(it) { 0L } }
        val reset = ArrayList<Int>()
        for (i in metas.indices) {
            val o = starts[i]
            if (o <= 0) continue
            val claimed = prep.prefix.getOrNull(i).orEmpty()
            val bad = o > metas[i].size ||
                (claimed.isNotEmpty() && runCatching { QuickSendReceiver.sha256Prefix(files[i], o) }.getOrNull() != claimed)
            if (bad) { starts[i] = 0; reset += i }
        }
        val sent = java.util.concurrent.atomic.AtomicLong(starts.sum())
        val perFile = java.util.concurrent.atomic.AtomicLongArray(starts)
        for (i in metas.indices) runCatching { fileProgress(i, starts[i]) }
        val first = ArrayList<Job>()
        val jobs = ArrayList<Job>()
        metas.forEachIndexed { i, m ->
            val start = starts[i]
            if (start >= m.size) { (if (i in reset) first else jobs) += Job(i, m.size, 0, i in reset); return@forEachIndexed }
            var off = start
            while (off < m.size) {
                val n = minOf(chunk.toLong(), m.size - off).toInt()
                val isReset = i in reset && off == 0L
                (if (isReset) first else jobs) += Job(i, off, n, isReset); off += n
            }
        }
        val w = minOf(window, if (prep.window > 0) prep.window else 1).coerceAtLeast(1)
        val raf = arrayOfNulls<RandomAccessFile>(files.size)
        val done = BooleanArray(files.size)
        val task = { j: Job ->
            val buf = ByteArray(j.len)
            if (j.len > 0) {
                val r = synchronized(raf) { raf[j.file] ?: RandomAccessFile(files[j.file], "r").also { raf[j.file] = it } }
                synchronized(r) { r.seek(j.offset); r.readFully(buf) }
            }
            throttle?.acquire(j.len)
            val resp = wireGson.fromJson(String(call(paths.chunk,
                Frames.pack(ChunkHeader(prep.session, j.file, j.offset, j.reset), buf)), Charsets.UTF_8), ChunkResp::class.java)
            progress(sent.addAndGet(j.len.toLong()), total)
            runCatching { fileProgress(j.file, perFile.addAndGet(j.file, j.len.toLong())) }
            resp
        }
        try {
            Pipeline.run(first, AimdWindow.fixed(1), task = task, handle = { j, resp -> if (resp.done) done[j.file] = true; true })
            Pipeline.run(jobs, AimdWindow.fixed(w), task = task, handle = { j, resp -> if (resp.done) done[j.file] = true; true })
        } finally {
            raf.forEach { runCatching { it?.close() } }
        }
        val missing = done.indices.filter { !done[it] }
        if (missing.isNotEmpty()) throw RpcException(409, "receiver did not confirm files $missing")
        return Result(true, sent.get(), reset)
    }
}

data class QuickSendQuota(
    val maxFiles: Int = QuickSendReceiver.MAX_FILES,
    val maxFileUnpaired: Long = QuickSendReceiver.MAX_FILE_UNPAIRED,
    val maxSessionUnpaired: Long = QuickSendReceiver.MAX_SESSION_UNPAIRED,
    val reserveBytes: Long = QuickSendReceiver.RESERVE_BYTES,
    val sessionsPerSender: Int = QuickSendReceiver.MAX_SESSIONS_PER_SENDER,
    val maxSessions: Int = QuickSendReceiver.MAX_SESSIONS
) {
    fun sanitized() = QuickSendQuota(
        maxFiles.coerceIn(1, 100_000),
        maxFileUnpaired.coerceIn(1L shl 20, 1L shl 40),
        maxSessionUnpaired.coerceIn(1L shl 20, 1L shl 40),
        reserveBytes.coerceIn(0L, 1L shl 34),
        sessionsPerSender.coerceIn(1, 64),
        maxSessions.coerceIn(1, 256)
    )
}
