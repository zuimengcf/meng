package io.localsync

import com.google.gson.Gson
import io.localsync.core.ConflictPolicy
import io.localsync.core.GsonEntityCollection
import io.localsync.core.InMemorySyncStore
import io.localsync.net.PeerAddr
import io.localsync.net.Transport
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

data class Note(
    var id: String = "",
    var title: String? = null,
    var body: String? = null,
    var pos: Int = 0,
    var chapter: Int = 0,
    var localOnly: String? = null,
    var pinned: Boolean = false
)

object TempDirs {
    private val dirs = java.util.Collections.synchronizedList(ArrayList<File>())
    private val hook = Thread {
        synchronized(dirs) {
            dirs.forEach { runCatching { it.deleteRecursively() } }
            dirs.clear()
        }
    }

    init { Runtime.getRuntime().addShutdownHook(hook) }

    fun path(prefix: String): java.nio.file.Path =
        Files.createTempDirectory(prefix).also { dirs += it.toFile() }

    fun dir(prefix: String): File = path(prefix).toFile()

    fun file(prefix: String, suffix: String): File =
        Files.createTempFile(prefix, suffix).toFile().also { dirs += it }
}

class VClock(var t: Long = 1_700_000_000_000L) {
    val fn: () -> Long = { t }
    fun advance(ms: Long = 1) { t += ms }
}

class Net : Transport {
    val nodes = HashMap<String, LocalSyncNode>()
    var down = false
    var interceptor: ((url: String, req: ByteArray?, resp: Pair<Int, ByteArray>) -> Pair<Int, ByteArray>)? = null
    var beforeRequest: ((url: String, req: ByteArray?) -> Unit)? = null
    val log: MutableList<Pair<String, ByteArray?>> = java.util.Collections.synchronizedList(ArrayList())

    override fun request(method: String, url: String, body: ByteArray?): Pair<Int, ByteArray> {
        if (down) throw java.io.IOException("network down")
        beforeRequest?.invoke(url, body)
        val rest = url.removePrefix("http://")
        val host = rest.substringBefore('/')
        val path = "/" + rest.substringAfter('/')
        log += url to body
        val r = nodes.getValue(host).handle(method, path, body ?: ByteArray(0))
        val resp = r.code to r.body
        return interceptor?.invoke(url, body, resp) ?: resp
    }
}

class TestDevice(
    val name: String,
    val clock: VClock,
    val net: Net,
    policy: ConflictPolicy = ConflictPolicy.DELETE_WINS,
    groupPassword: String? = null,
    driftMs: Long = 24L * 3600 * 1000,
    ownClock: (() -> Long)? = null,
    val store: InMemorySyncStore = InMemorySyncStore()
) {
    val table = ConcurrentHashMap<String, Note>()
    val refuse = HashSet<String>()
    val node = LocalSyncNode(store, name, net, ownClock ?: clock.fn, groupPassword = groupPassword, maxForwardDriftMs = driftMs)
    val coll = GsonEntityCollection(
        name = "notes",
        gson = Gson(),
        clazz = Note::class.java,
        keyOf = { it.id },
        loadAll = { table.values.map { it.copy() } },
        findByKey = { table[it]?.copy() },
        save = { e, _ -> if (e.id in refuse) error("refused") else table[e.id] = e },
        remove = { table.remove(it.id) },
        excluded = setOf("localOnly"),
        groups = mapOf("progress" to listOf("pos", "chapter")),
        policy = policy
    )
    val engine get() = node.engine
    val addr get() = PeerAddr("http://$name", node.deviceId)

    init {
        node.registerCollection(coll)
        net.nodes[name] = node
    }

    fun put(n: Note) { table[n.id] = n.copy() }
    fun edit(id: String, f: Note.() -> Unit) { table[id]?.let { val c = it.copy(); c.f(); table[id] = c } }
    fun del(id: String) { table.remove(id) }
    fun syncWith(o: TestDevice) = node.syncWith(o.addr)

    var dir: File? = null
    fun folder(id: String = "f", ignore: List<String> = emptyList(), reuse: File? = null): File {
        val d = reuse ?: TempDirs.dir("ls-$name-")
        dir = d
        node.registerFolder(io.localsync.files.FolderSpec(id, d, ignore))
        return d
    }

    fun write(rel: String, data: ByteArray) {
        val f = File(dir!!, rel)
        f.parentFile.mkdirs()
        f.writeBytes(data)
        clock.advance(1000)
        f.setLastModified(clock.t / 1000 * 1000)
    }

    fun read(rel: String): ByteArray? = File(dir!!, rel).takeIf { it.isFile }?.readBytes()

    fun tree(): Map<String, String> {
        val root = dir!!
        return root.walkTopDown().filter { it.isFile }
            .map { it.relativeTo(root).path.replace(File.separatorChar, '/') }
            .filter { !it.startsWith(".lstmp-") && !it.contains("/.lstmp-") && !it.startsWith(".localsync/") }
            .associateWith { io.localsync.send.QuickSendReceiver.sha256(File(root, it)) }
    }
}

fun pair(a: TestDevice, b: TestDevice) {
    val p = a.node.startPairing("http://${b.name}")
    val q = b.node.pendingPairings().first { it.peerId == a.node.deviceId }
    check(p.code == q.code) { "codes differ ${p.code} ${q.code}" }
    a.node.confirmPairing(p.peerId)
    b.node.confirmPairing(a.node.deviceId)
}

fun pairAll(ds: Collection<TestDevice>) {
    val l = ds.toList()
    for (i in l.indices) for (j in i + 1 until l.size) pair(l[i], l[j])
}
