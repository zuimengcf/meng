package io.localsync.files

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.localsync.core.ConflictPolicy
import io.localsync.core.IncrementalCollection
import io.localsync.core.SyncStore
import io.localsync.core.Units
import io.localsync.crypto.Bytes
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

data class FileContent(
    val h: String,
    val s: Long,
    val m: Long,
    val b: List<String>,
    val a: List<String> = emptyList()
) {
    val blockSize: Int get() = Blocks.sizeFor(s)

    fun blockLen(i: Int): Int = if (i < b.size - 1) blockSize else (s - blockSize.toLong() * (b.size - 1)).toInt()

    fun toUnits(): Units = mapOf(UNIT to toJson())

    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("h", h); addProperty("s", s); addProperty("m", m)
        add("b", com.google.gson.JsonArray().apply { b.forEach { add(it) } })
        add("a", com.google.gson.JsonArray().apply { a.forEach { add(it) } })
    }

    companion object {
        const val UNIT = "c"
        const val MAX_ANC = 16

        fun fromJson(o: JsonObject) = FileContent(
            o["h"].asString, o["s"].asLong, o["m"].asLong,
            o["b"].asJsonArray.map { it.asString },
            o["a"]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty()
        )

        fun fromUnits(u: Units): FileContent? = u[UNIT]?.takeIf { it.isJsonObject }?.let { fromJson(it.asJsonObject) }
    }
}

object Blocks {
    const val MIN = 256 * 1024
    const val MAX = 16 * 1024 * 1024
    const val TARGET_BLOCKS = 256

    fun sizeFor(size: Long): Int {
        var bs = MIN
        while (bs < MAX && size / bs > TARGET_BLOCKS) bs *= 2
        return bs
    }

    fun sha(data: ByteArray, off: Int = 0, len: Int = data.size): String =
        Bytes.hex(MessageDigest.getInstance("SHA-256").apply { update(data, off, len) }.digest())

    const val PARALLEL_MIN_FILE = 8L * 1024 * 1024
    private const val PARALLEL_MAX_BUF = 32L * 1024 * 1024

    @JvmStatic
    var hashWorkers: Int = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(0, 4)

    private val hashPool: java.util.concurrent.ExecutorService by lazy {
        val n = java.util.concurrent.atomic.AtomicInteger()
        java.util.concurrent.Executors.newFixedThreadPool(maxOf(1, hashWorkers)) { r ->
            Thread(r, "localsync-hash-${n.incrementAndGet()}").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
        }
    }

    fun hashFile(f: File, mtime: Long, anc: List<String>): FileContent {
        val size = f.length()
        if (hashWorkers > 0 && size >= PARALLEL_MIN_FILE) return hashFileParallel(f, size, mtime, anc)
        return hashFileSerial(f, size, mtime, anc)
    }

    fun hashFileParallel(f: File, size: Long, mtime: Long, anc: List<String>): FileContent {
        val bs = sizeFor(size)
        val ring = (PARALLEL_MAX_BUF / bs).toInt().coerceIn(2, hashWorkers + 2)
        val bufs = Array(ring) { ByteArray(bs) }
        val pending = arrayOfNulls<java.util.concurrent.Future<String>>(ring)
        val whole = MessageDigest.getInstance("SHA-256")
        val blocks = ArrayList<String>()
        var idx = 0
        try {
            f.inputStream().use { input ->
                while (true) {
                    val slot = idx % ring
                    pending[slot]?.let { blocks += it.get(); pending[slot] = null }
                    val buf = bufs[slot]
                    var n = 0
                    while (n < bs) {
                        val r = input.read(buf, n, bs - n)
                        if (r < 0) break
                        n += r
                    }
                    if (n == 0) break
                    whole.update(buf, 0, n)
                    val len = n
                    pending[slot] = hashPool.submit(java.util.concurrent.Callable { sha(buf, 0, len) })
                    idx++
                    if (n < bs) break
                }
            }
            val start = maxOf(0, idx - ring)
            for (i in start until idx) pending[i % ring]?.let { blocks += it.get(); pending[i % ring] = null }
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause as? Exception) ?: e
        } finally {
            pending.forEach { it?.cancel(false) }
        }
        return FileContent(Bytes.hex(whole.digest()), size, mtime, blocks, anc)
    }

    fun hashFileSerial(f: File, size: Long = f.length(), mtime: Long, anc: List<String>): FileContent {
        val bs = sizeFor(size)
        val whole = MessageDigest.getInstance("SHA-256")
        val blocks = ArrayList<String>()
        val buf = ByteArray(bs)
        f.inputStream().use { input ->
            while (true) {
                var n = 0
                while (n < bs) {
                    val r = input.read(buf, n, bs - n)
                    if (r < 0) break
                    n += r
                }
                if (n == 0) break
                whole.update(buf, 0, n)
                blocks += sha(buf, 0, n)
                if (n < bs) break
            }
        }
        return FileContent(Bytes.hex(whole.digest()), size, mtime, blocks, anc)
    }
}

data class FolderSpec(
    val id: String,
    val root: File,
    val ignore: List<String> = emptyList(),
    val allowedPeers: Set<String>? = null,
    val uri: String? = null,
    val filters: List<String> = emptyList(),
    val maxFileSize: Long? = null,
    val metaDir: String = IgnoreRules.META_DIR
) {
    val collectionName get() = "folder:$id"
}

data class FileNeed(val folder: String, val path: String, val hash: String, val missing: List<Int>)

class FolderCollection(
    val spec: FolderSpec,
    private val store: SyncStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> }
) : IncrementalCollection {

    override val name: String = spec.collectionName
    override val policy: ConflictPolicy = ConflictPolicy.UPDATE_REVIVES

    private val root: File = spec.root.absoluteFile
    private val lock = Any()

    private val dirtyMeta = LinkedHashSet<String>()

    @Volatile
    var allowedPeers: Set<String>? = spec.allowedPeers?.toSet()

    @Volatile
    var filters: List<String> = spec.filters.toList()
    @Volatile
    var maxFileSize: Long? = spec.maxFileSize
    @Volatile
    var onConflict: ((folder: String, path: String, conflictName: String) -> Unit)? = null

    fun allows(peerId: String): Boolean = allowedPeers?.contains(peerId) ?: true

    private data class Entry(val size: Long, val mtime: Long, val content: FileContent)

    private val cache = HashMap<String, Entry>()
    private var cacheLoaded = false

    private val pending = HashMap<String, FileContent>()
    private val pendingAt = HashMap<String, Long>()

    private val verified = HashMap<String, MutableSet<Int>>()

    private val metaPrefix get() = "fidx|${spec.id}|"

    private val pendingStore = PendingStore(root, logger, now, spec.metaDir)
    private var unflushed = 0

    private val scanCache = ScanCache(File(File(root, spec.metaDir), ScanCache.FILE), logger, now)

    @Volatile
    private var lastRules: IgnoreRules? = null

    @Volatile
    var prunedOnLoad = 0
        private set

    fun resetLocalState() = locked {
        runCatching {
            pending.clear(); pendingAt.clear(); verified.clear()
            cache.clear(); cacheLoaded = false
            scanCache.invalidate()
            val meta = File(root, spec.metaDir)
            File(meta, PendingStore.FILE).delete()
            File(meta, "$PendingStore.FILE.tmp").delete()
            File(meta, ScanCache.FILE).delete()
            root.walkTopDown()
                .filter { it.isFile && it.name.startsWith(IgnoreRules.TMP_PREFIX) }
                .forEach { it.delete() }
            meta.mkdirs()
        }.onFailure { logger("resetLocalState failed", it) }
    }

    init {
        root.mkdirs()
        val loaded = pendingStore.load()
        var dropped = pendingStore.droppedOnLoad
        runCatching { ensureCache() }
        for ((p, item) in loaded) {
            if (!validKey(p)) { dropped++; continue }
            val target = runCatching { fileOf(p) }.getOrNull() ?: run { dropped++; null } ?: continue
            val tmp = tempFile(target, item.content)
            if (isOrphan(p, target, item.content)) {
                tmp.delete(); verified.remove(tmp.name); prunedOnLoad++; dropped++
                continue
            }
            pending[p] = item.content
            pendingAt[p] = if (item.at > 0) item.at else now()
            if (tmp.isFile && tmp.length() == item.content.s) verified[tmp.name] = item.verified.toMutableSet()
        }
        if (dropped > 0) flushPending()
        runCatching { sweepTemps() }
    }

    private fun isOrphan(path: String, target: File, want: FileContent): Boolean {
        val st = runCatching { store.getState(name, path) }.getOrNull() ?: return true
        if (!st.isAlive(policy)) return true
        val cur = runCatching { FileContent.fromUnits(st.values) }.getOrNull() ?: return true
        if (cur.h != want.h) return true
        val e = cache[path]
        return e != null && e.content.h == want.h && target.isFile && target.length() == e.size && target.lastModified() == e.mtime
    }

    private fun maybeFlush() {
        if (unflushed >= PendingStore.FLUSH_EVERY || now() - lastFlushAt >= FLUSH_INTERVAL_MS) flushPending()
    }

    private var lastFlushAt = 0L

    private fun flushPending() {
        unflushed = 0
        lastFlushAt = now()
        val t = now()
        pendingStore.save(pending.mapValues { (p, c) ->
            val tmpName = runCatching { tempFile(fileOf(p), c).name }.getOrNull()
            PendingStore.Item(c, tmpName?.let { verified[it] }.orEmpty().toSet(), pendingAt.getOrPut(p) { t })
        })
    }

    private fun putPending(key: String, want: FileContent) {
        val old = pending.put(key, want)
        if (old != want) { pendingAt[key] = now(); flushPending() }
    }

    private fun removePending(key: String) {
        pendingAt.remove(key)
        if (pending.remove(key) != null) flushPending()
    }

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------

    private fun ensureCache() {
        if (cacheLoaded) return
        store.metaWithPrefix(metaPrefix).forEach { (k, v) ->
            runCatching {
                val o = JsonParser.parseString(v).asJsonObject
                cache[k.removePrefix(metaPrefix)] = Entry(o["S"].asLong, o["M"].asLong, FileContent.fromJson(o["c"].asJsonObject))
            }
        }
        cacheLoaded = true
    }

    private fun putCache(path: String, e: Entry?) {
        if (e == null) cache.remove(path) else cache[path] = e
        dirtyMeta += path
        blockMap = null
    }

    private fun entryJson(e: Entry): String = JsonObject().apply {
        addProperty("S", e.size); addProperty("M", e.mtime); add("c", e.content.toJson())
    }.toString()

    private fun flushMeta() {
        if (Thread.holdsLock(lock)) return
        if (synchronized(lock) { dirtyMeta.isEmpty() }) return
        runCatching {
            store.transaction {
                synchronized(lock) {
                    val keys = dirtyMeta.toList()
                    dirtyMeta.clear()
                    for (k in keys) store.setMeta(metaPrefix + k, cache[k]?.let { entryJson(it) })
                }
            }
        }.onFailure { logger("flush index cache failed", it) }
    }

    private fun loadCacheOutside() {
        if (cacheLoaded || Thread.holdsLock(lock)) return
        runCatching { store.transaction { synchronized(lock) { ensureCache() } } }.onFailure { logger("load index cache failed", it) }
    }

    private inline fun <T> locked(block: () -> T): T {
        loadCacheOutside()
        try {
            return synchronized(lock) { block() }
        } finally {
            flushMeta()
        }
    }

    private fun ruleLines(): List<String> {
        val f = File(root, IgnoreRules.FILE)
        return (if (f.isFile) runCatching { f.readLines() }.getOrDefault(emptyList()) else emptyList()) + spec.ignore + filters
    }

    private fun rules(): IgnoreRules = IgnoreRules(ruleLines(), spec.metaDir)

    private fun tooBig(size: Long): Boolean = maxFileSize?.let { size > it } ?: false

    private fun fileOf(path: String): File {
        val f = File(root, path).canonicalFile
        require(f.path.startsWith(root.canonicalPath + File.separator)) { "path escapes folder: $path" }
        return f
    }

    private val rootReal: java.nio.file.Path by lazy {
        runCatching { root.toPath().toRealPath() }.getOrElse { root.toPath().toAbsolutePath().normalize() }
    }

    private fun checkReal(f: File) {
        var a: File? = f.parentFile
        while (a != null && !a.exists()) a = a.parentFile
        val real = (a ?: throw SecurityException("no existing ancestor: ${f.path}")).toPath().toRealPath()
        if (!real.startsWith(rootReal)) throw SecurityException("path escapes folder via link: ${f.path}")
        if (Files.isSymbolicLink(f.toPath())) throw SecurityException("refusing symlink: ${f.path}")
    }

    private fun realFileOf(path: String): File = fileOf(path).also { checkReal(it) }

    private fun validKey(path: String): Boolean =
        path.isNotEmpty() && !path.startsWith("/") && path.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                !path.contains('\\') && !path.contains('\u0000')

    private fun walk(): Map<String, File> {
        val lines = ruleLines()
        val r = IgnoreRules(lines, spec.metaDir)
        lastRules = r
        val pass = scanCache.begin(lines)
        val out = HashMap<String, File>()
        fun visit(dir: File, rel: String) {
            if (rel.isNotEmpty() && Files.isSymbolicLink(dir.toPath())) return
            val listing = pass.listing(dir, rel) {
                val list = dir.listFiles() ?: return@listing null
                val files = ArrayList<String>()
                val dirs = ArrayList<String>()
                for (f in list) {
                    val p = if (rel.isEmpty()) f.name else "$rel/${f.name}"
                    if (r.isIgnored(p)) continue
                    if (Files.isSymbolicLink(f.toPath())) continue
                    if (f.isDirectory) dirs += f.name else if (f.isFile) files += f.name
                }
                ScanCache.Listing(files.sorted(), dirs.sorted())
            } ?: return
            for (n in listing.files) out[if (rel.isEmpty()) n else "$rel/$n"] = File(dir, n)
            for (n in listing.dirs) visit(File(dir, n), if (rel.isEmpty()) n else "$rel/$n")
        }
        visit(root, "")
        pass.finish()
        return out
    }

    override fun retainsMissing(key: String): Boolean = synchronized(lock) {
        if (!validKey(key)) return false
        val f = runCatching { realFileOf(key) }.getOrNull() ?: return false
        if (!f.isFile) return false
        val r = lastRules ?: rules()
        r.isIgnored(key) || tooBig(f.length())
    }

    // ------------------------------------------------------------------
    // IncrementalCollection
    // ------------------------------------------------------------------

    override fun tokens(): Map<String, String> = synchronized(lock) {
        val out = HashMap<String, String>()
        for ((p, f) in walk()) {
            val len = f.length()
            val mt = f.lastModified()
            if (mt == 0L && !f.isFile) continue
            if (tooBig(len)) continue
            out[p] = "$len:$mt"
        }
        out
    }

    override fun load(keys: Collection<String>): Map<String, Units> = locked {
        val out = HashMap<String, Units>()
        for (k in keys) {
            if (!validKey(k)) continue
            val f = runCatching { realFileOf(k) }.getOrNull() ?: continue
            if (!f.isFile || rules().isIgnored(k) || tooBig(f.length())) continue
            out[k] = localContent(k, f)?.toUnits() ?: continue
        }
        out
    }

    private fun localContent(path: String, f: File): FileContent? {
        val size = f.length()
        val mtime = f.lastModified()
        val e = cache[path]
        if (e != null && e.size == size && e.mtime == mtime) return e.content
        val anc = if (e == null) emptyList() else (listOf(e.content.h) + e.content.a).distinct().take(FileContent.MAX_ANC)
        val c = runCatching { Blocks.hashFile(f, mtime, anc) }.getOrElse {
            logger("hash $path failed", it); return null
        }
        if (e != null && e.content.h == c.h) {
            putCache(path, Entry(size, mtime, e.content))
            return e.content
        }
        putCache(path, Entry(size, mtime, c))
        return c
    }

    override fun upsert(key: String, units: Units): Boolean = locked {
        if (!validKey(key) || rules().isIgnored(key)) return false
        val want = FileContent.fromUnits(units) ?: return false
        if (tooBig(want.s)) return false
        val target = runCatching { realFileOf(key) }.getOrElse { logger("upsert $key refused: ${it.message}", null); return false }
        val local = if (target.isFile) localContent(key, target) else null
        if (local != null && local.h == want.h) {
            if (target.lastModified() != want.m) target.setLastModified(want.m)
            putCache(key, Entry(target.length(), target.lastModified(), want))
            removePending(key)
            return true
        }
        val tmp = tempFile(target, want)
        cleanStaleTemps(target, tmp)
        target.parentFile?.mkdirs()
        if (runCatching { checkReal(tmp) }.onFailure { logger("upsert $key refused: ${it.message}", null) }.isFailure) return false
        closeHandle(tmp)
        if (!assemble(tmp, want)) {
            putPending(key, want)
            return false
        }
        val actual = runCatching { Blocks.hashFile(tmp, 0, emptyList()).h }.getOrNull()
        if (actual != want.h) {
            logger("pre-move hash mismatch ${tmp.name}, re-pulling", null)
            closeHandle(tmp)
            verified.remove(tmp.name); tmp.delete()
            putPending(key, want)
            flushPending()
            return false
        }
        if (local != null && local.h !in want.a) {
            val cf = File(target.parentFile, conflictName(target.name, local.h))
            if (!cf.exists()) {
                runCatching { Files.move(target.toPath(), cf.toPath()) }.onFailure {
                    logger("conflict copy $key failed", it); return false
                }
                onConflict?.invoke(spec.id, key, cf.name)
            }
        }
        target.parentFile?.mkdirs()
        val escape = runCatching { checkReal(tmp); checkReal(target) }.exceptionOrNull()
        if (escape != null) {
            logger("refusing to land $key: ${escape.message}", null)
            putPending(key, want)
            return false
        }
        tmp.setLastModified(want.m)
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        target.setLastModified(want.m)
        verified.remove(tmp.name)
        dropTempsFor(target)
        putCache(key, Entry(target.length(), target.lastModified(), want))
        removePending(key)
        true
    }

    override fun delete(key: String): Unit = locked {
        removePending(key)
        if (!validKey(key)) return
        val f = runCatching { realFileOf(key) }.getOrElse { logger("delete $key refused: ${it.message}", null); return }
        // The on-disk file may have been touched by another writer (or the cached
        // size/mtime was stale). A delete request from the sync state wins: always
        // remove the file so the next scan does not turn it into a resurrect-UPSERT.
        if (f.isFile) {
            val e = cache[key]
            if (e != null && (e.size != f.length() || e.mtime != f.lastModified())) {
                logger("delete $key despite stale cache (size/mtime changed)", null)
            }
            if (!f.delete()) logger("delete $key failed (file busy?)", null)
        }
        dropTempsFor(f)
        putCache(key, null)
        pruneEmptyDirs(f.parentFile)
    }

    /** Removes temporary assembly files belonging to [target] (same name suffix). */
    private fun dropTempsFor(target: File) {
        val suffix = "-" + Bytes.hex(Bytes.sha256(Bytes.utf8(target.name))).take(8)
        target.parentFile?.listFiles()?.forEach {
            if (it.isFile && it.name.startsWith(IgnoreRules.TMP_PREFIX) && it.name.endsWith(suffix)) {
                verified.remove(it.name)
                it.delete()
            }
        }
    }

    /**
     * Removes leftover temp files that no pending entry refers to (crashed
     * assemblies, aborted transfers). Returns how many files were removed.
     */
    fun sweepTemps(graceMs: Long = 60_000L): Int {
        val keep = HashSet<String>()
        for ((p, c) in pending) {
            val f = runCatching { fileOf(p) }.getOrNull() ?: continue
            runCatching { keep += tempFile(f, c).absolutePath }
        }
        val cutoff = now() - graceMs
        var n = 0
        root.walkTopDown().forEach { f ->
            if (!f.isFile || !f.name.startsWith(IgnoreRules.TMP_PREFIX)) return@forEach
            if (f.absolutePath in keep) return@forEach
            if (f.lastModified() > cutoff) return@forEach
            verified.remove(f.name)
            if (f.delete()) n++
        }
        return n
    }

    private fun pruneEmptyDirs(dir: File?) {
        var d = dir
        while (d != null && !Files.isSymbolicLink(d.toPath()) && d.canonicalPath != root.canonicalPath && d.list()?.isEmpty() == true) {
            d.delete(); d = d.parentFile
        }
    }

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------

    private fun tempFile(target: File, want: FileContent) =
        File(target.parentFile, IgnoreRules.TMP_PREFIX + want.h.take(16) + "-" + Bytes.hex(Bytes.sha256(Bytes.utf8(target.name))).take(8))

    private fun cleanStaleTemps(target: File, keep: File) {
        val suffix = keep.name.substringAfterLast('-')
        target.parentFile?.listFiles()?.forEach {
            if (it.name.startsWith(IgnoreRules.TMP_PREFIX) && it.name.endsWith("-$suffix") && it.name != keep.name) {
                verified.remove(it.name); it.delete()
            }
        }
    }

    private var blockMap: Map<String, Pair<String, Long>>? = null

    private fun blocks(): Map<String, Pair<String, Long>> {
        blockMap?.let { return it }
        val m = HashMap<String, Pair<String, Long>>()
        for ((p, e) in cache) {
            val bs = e.content.blockSize.toLong()
            e.content.b.forEachIndexed { i, h -> m.putIfAbsent(h, p to i * bs) }
        }
        blockMap = m
        return m
    }

    private fun assemble(tmp: File, want: FileContent): Boolean {
        tmp.parentFile?.mkdirs()
        val have = verified.getOrPut(tmp.name) { HashSet() }
        RandomAccessFile(tmp, "rw").use { raf ->
            if (raf.length() != want.s) raf.setLength(want.s)
            val buf = ByteArray(want.blockSize)
            for (i in want.b.indices) {
                if (i in have) continue
                val len = want.blockLen(i)
                val off = i.toLong() * want.blockSize
                raf.seek(off); raf.readFully(buf, 0, len)
                if (Blocks.sha(buf, 0, len) == want.b[i]) { have += i; continue }
                val src = blocks()[want.b[i]]
                if (src != null && readLocal(src.first, src.second, len, buf) && Blocks.sha(buf, 0, len) == want.b[i]) {
                    raf.seek(off); raf.write(buf, 0, len); have += i
                }
            }
        }
        return have.size >= want.b.size
    }

    private fun readLocal(path: String, off: Long, len: Int, buf: ByteArray): Boolean = runCatching {
        RandomAccessFile(realFileOf(path), "r").use { it.seek(off); it.readFully(buf, 0, len) }
        true
    }.getOrDefault(false)

    fun needs(limit: Int = 1000): List<FileNeed> = synchronized(lock) {
        pending.entries.take(limit).map { (p, c) ->
            val have = verified[tempFile(fileOf(p), c).name].orEmpty()
            FileNeed(spec.id, p, c.h, c.b.indices.filter { it !in have })
        }
    }

    fun pendingContent(path: String): FileContent? = synchronized(lock) { pending[path] }

    fun putBlock(path: String, hash: String, index: Int, data: ByteArray): Boolean = synchronized(lock) {
        val want = pending[path] ?: return false
        if (want.h != hash || index !in want.b.indices) return false
        if (data.size != want.blockLen(index) || Blocks.sha(data) != want.b[index]) {
            throw IllegalArgumentException("block hash mismatch $path#$index")
        }
        val tmp = tempFile(fileOf(path), want)
        tmp.parentFile?.mkdirs()
        val bad = runCatching { checkReal(tmp) }.exceptionOrNull()
        if (bad != null) { logger("putBlock $path refused: ${bad.message}", null); return false }
        val raf = writeHandles.getOrPut(tmp) {
            RandomAccessFile(tmp, "rw").also { if (it.length() != want.s) it.setLength(want.s) }
        }
        if (raf.length() != want.s) raf.setLength(want.s)
        raf.seek(index.toLong() * want.blockSize)
        raf.write(data)
        val have = verified.getOrPut(tmp.name) { HashSet() }
        have += index
        val complete = have.size == want.b.size
        if (complete) { closeHandle(tmp); flushPending() }
        else { unflushed++; maybeFlush() }
        complete
    }

    private val writeHandles = HashMap<File, RandomAccessFile>()

    private fun closeHandle(f: File) {
        writeHandles.remove(f)?.let { runCatching { it.close() } }
    }

    fun closeWriteHandles() = synchronized(lock) {
        writeHandles.values.forEach { runCatching { it.close() } }
        writeHandles.clear()
    }

    fun getBlock(path: String, hash: String, index: Int): ByteArray? = locked {
        if (!validKey(path)) return null
        val f = runCatching { realFileOf(path) }.getOrNull() ?: return null
        val c = if (f.isFile) localContent(path, f) else null
        val want: FileContent = when {
            c != null && c.h == hash -> c
            else -> {
                return null
            }
        }
        if (index !in want.b.indices) return null
        val len = want.blockLen(index)
        val buf = ByteArray(len)
        if (!readLocal(path, index.toLong() * want.blockSize, len, buf)) return null
        if (Blocks.sha(buf) != want.b[index]) return null
        buf
    }

    fun getBlockByHash(blockHash: String, len: Int): ByteArray? = locked {
        if (len <= 0 || len > Blocks.MAX || blockHash.length != 64) return null
        val src = blocks()[blockHash] ?: return null
        val buf = ByteArray(len)
        if (!readLocal(src.first, src.second, len, buf)) return null
        if (Blocks.sha(buf) != blockHash) null else buf
    }

    companion object {
        private const val FLUSH_INTERVAL_MS = 2_000L

        fun conflictName(name: String, hash: String): String {
            val dot = name.lastIndexOf('.')
            val tag = ".sync-conflict-${hash.take(8)}"
            return if (dot > 0) name.substring(0, dot) + tag + name.substring(dot) else name + tag
        }
    }
}
