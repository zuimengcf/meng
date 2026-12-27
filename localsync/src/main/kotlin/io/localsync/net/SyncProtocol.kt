package io.localsync.net

import io.localsync.core.SyncEngine
import io.localsync.core.SyncOp
import io.localsync.core.OpType
import io.localsync.files.FileNeed
import io.localsync.files.FolderCollection
import io.localsync.files.FileContent
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

object SyncPaths {
    const val PROTOCOL = 2
    const val INFO = "/localsync/info"
    const val HELLO = "/localsync/hello"
    const val PULL = "/localsync/pull"
    const val PUSH = "/localsync/push"
    const val NEEDS = "/localsync/files/needs"
    const val BLOCK = "/localsync/files/block"
    const val PUT = "/localsync/files/put"

    const val CAP_KEEPALIVE = "keepalive"
    const val CAP_WINDOW = "window"
    const val CAP_ACL = "acl"
    const val CAP_RELPATH = "relpath"
    const val CAP_BLOCKHASH = "blockhash"
    const val CAP_RESUMECHECK = "resumecheck"
    const val CAP_MSGACK = "msgack"
    const val CAP_GZIP = "gzip"
    val CAPS = listOf(CAP_KEEPALIVE, CAP_WINDOW, CAP_ACL, CAP_RELPATH, CAP_BLOCKHASH, CAP_RESUMECHECK, CAP_MSGACK, CAP_GZIP)
}

/**
 * Route table bound to one [KernelProfile]. Every path is prefixed with the
 * profile's appId, so requests from another application never resolve.
 */
class KernelPaths(val profile: KernelProfile) {
    val prefix: String = profile.pathPrefix
    val info: String = "$prefix/info"
    val hello: String = "$prefix/hello"
    val pull: String = "$prefix/pull"
    val push: String = "$prefix/push"
    val needs: String = "$prefix/files/needs"
    val block: String = "$prefix/files/block"
    val put: String = "$prefix/files/put"
    val prepare: String = "$prefix/send/prepare"
    val chunk: String = "$prefix/send/chunk"
    val msg: String = "$prefix/send/msg"
    val batch: String = "$prefix/send/batch"
    val avatar: String = "$prefix/avatar"
    val pairStart: String = "$prefix/pair/start"
    val pairReveal: String = "$prefix/pair/reveal"

    companion object {
        val DEFAULT = KernelPaths(KernelProfile.LOCALSYNC)
    }
}

data class HelloReq(
    val protocol: Int = SyncPaths.PROTOCOL,
    val deviceId: String = "",
    val deviceName: String = "",
    val vv: Map<String, Long> = emptyMap(),
    val acks: Map<String, Map<String, Long>> = emptyMap(),
    val caps: List<String> = emptyList(),
    val avatar: String = "",
    val folders: List<String> = emptyList(),
    val appId: String = KernelProfile.LOCALSYNC_ID
)

data class HelloResp(
    val protocol: Int = SyncPaths.PROTOCOL,
    val deviceId: String = "",
    val deviceName: String = "",
    val vv: Map<String, Long> = emptyMap(),
    val acks: Map<String, Map<String, Long>> = emptyMap(),
    val caps: List<String> = emptyList(),
    val denied: List<String> = emptyList(),
    val avatar: String = "",
    val folders: List<String> = emptyList(),
    val appId: String = KernelProfile.LOCALSYNC_ID
)

data class PullReq(val vv: Map<String, Long> = emptyMap(), val limit: Int = 300)
data class PullResp(val ops: List<SyncOp> = emptyList(), val hasMore: Boolean = false, val vv: Map<String, Long> = emptyMap())
data class PushReq(val ops: List<SyncOp> = emptyList(), val done: Boolean = false)
data class PushResp(val applied: Int = 0, val vv: Map<String, Long> = emptyMap())
data class NeedsReq(val limit: Int = 500)
data class NeedsResp(val needs: List<FileNeed> = emptyList())
data class BlockReq(
    val folder: String = "", val path: String = "", val hash: String = "", val index: Int = 0,
    val blockHash: String = "",
    val len: Int = 0
)
data class PutHeader(val folder: String = "", val path: String = "", val hash: String = "", val index: Int = 0)
data class PutResp(val accepted: Boolean = false, val complete: Boolean = false)

data class DeviceInfo(
    val deviceId: String = "",
    val name: String = "",
    val fingerprint: String = "",
    val pub: String = "",
    val port: Int = 0,
    val protocol: Int = SyncPaths.PROTOCOL,
    val caps: List<String> = emptyList(),
    val avatar: String = "",
    val appId: String = KernelProfile.LOCALSYNC_ID
)

object Frames {
    fun pack(header: Any, data: ByteArray): ByteArray {
        val h = wireGson.toJson(header).toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(4 + h.size + data.size).putInt(h.size).put(h).put(data).array()
    }

    fun <T> unpack(body: ByteArray, clazz: Class<T>): Pair<T, ByteArray> {
        val bb = ByteBuffer.wrap(body)
        val n = bb.int
        require(n in 0..(body.size - 4)) { "bad frame" }
        val h = wireGson.fromJson(String(body, 4, n, Charsets.UTF_8), clazz)
        return h to body.copyOfRange(4 + n, body.size)
    }
}

class SyncService(
    private val engine: SyncEngine,
    private val folders: () -> Map<String, FolderCollection>,
    private val onPeerSeen: (deviceId: String, deviceName: String) -> Unit = { _, _ -> },
    private val beforeHello: () -> Unit = { engine.scan() },
    private val avatar: () -> String = { "" },
    private val onPeerFolders: ((peerId: String, missing: List<String>) -> Unit)? = null,
    private val paths: KernelPaths = KernelPaths.DEFAULT
) {
    fun install(rpc: RpcServer) {
        rpc.secureRoute(paths.hello) { ctx, body ->
            val req = wireGson.fromJson(String(body, Charsets.UTF_8), HelloReq::class.java)
            if (req.protocol != SyncPaths.PROTOCOL) throw RpcException(409, "protocol mismatch: ${req.protocol}")
            if (req.appId != paths.profile.appId) throw RpcException(403, "wrong app: ${req.appId}")
            if (req.deviceId != ctx.peerId) throw RpcException(400, "deviceId mismatch")
            if (req.deviceId == engine.deviceId) throw RpcException(409, "same device")
            onPeerSeen(req.deviceId, req.deviceName)
            engine.recordPeerAck(req.deviceId, req.vv)
            engine.mergeAckGossip(req.acks)
            beforeHello()
            val denied = folders().filter { !it.value.allows(ctx.peerId) }.keys.sorted()
            val shared = folders().filter { it.value.allows(ctx.peerId) }.keys.sorted()
            if (req.folders.isNotEmpty()) {
                val mine = folders().keys
                runCatching { onPeerFolders?.invoke(ctx.peerId, req.folders.filter { it !in mine }) }
            }
            json(HelloResp(SyncPaths.PROTOCOL, engine.deviceId, engine.deviceName, engine.versionVector(), engine.ackGossip(),
                SyncPaths.CAPS, denied, avatar(), shared, paths.profile.appId))
        }
        rpc.secureRoute(paths.pull) { ctx, body ->
            val req = wireGson.fromJson(String(body, Charsets.UTF_8), PullReq::class.java)
            engine.recordPeerAck(ctx.peerId, req.vv)
            val page = engine.opsFor(req.vv, req.limit.coerceIn(1, 2000))
            json(PullResp(page.ops, page.hasMore, page.vv))
        }
        rpc.secureRoute(paths.push) { _, body ->
            val req = wireGson.fromJson(String(body, Charsets.UTF_8), PushReq::class.java)
            val r = engine.applyRemote(req.ops)
            json(PushResp(r.applied, engine.versionVector()))
        }
        rpc.secureRoute(paths.needs) { ctx, body ->
            val req = wireGson.fromJson(String(body, Charsets.UTF_8), NeedsReq::class.java)
            json(NeedsResp(folders().values.filter { it.allows(ctx.peerId) }.flatMap { it.needs(req.limit) }.take(req.limit)))
        }
        rpc.secureRoute(paths.block) { ctx, body ->
            val req = wireGson.fromJson(String(body, Charsets.UTF_8), BlockReq::class.java)
            val f = folders()[req.folder] ?: throw RpcException(404, "no folder ${req.folder}")
            if (!f.allows(ctx.peerId)) throw RpcException(403, "folder ${req.folder} not shared with you")
            f.getBlock(req.path, req.hash, req.index)
                ?: (if (req.blockHash.isNotEmpty()) f.getBlockByHash(req.blockHash, req.len) else null)
                ?: throw RpcException(404, "block not available")
        }
        rpc.secureRoute(paths.put) { ctx, body ->
            val (h, data) = Frames.unpack(body, PutHeader::class.java)
            val f = folders()[h.folder] ?: throw RpcException(404, "no folder ${h.folder}")
            if (!f.allows(ctx.peerId)) throw RpcException(403, "folder ${h.folder} not shared with you")
            if (f.pendingContent(h.path)?.h != h.hash) return@secureRoute json(PutResp(false, false))
            val complete = try {
                f.putBlock(h.path, h.hash, h.index, data)
            } catch (e: IllegalArgumentException) {
                throw RpcException(400, e.message ?: "bad block")
            }
            if (complete) engine.scan(listOf(f.name))
            json(PutResp(true, complete))
        }
    }

    private fun json(o: Any) = wireGson.toJson(o).toByteArray(Charsets.UTF_8)
}

class SyncSession(
    private val engine: SyncEngine,
    private val rpc: RpcClient,
    private val folders: () -> Map<String, FolderCollection>,
    private val pageSize: Int = 300,
    private val window: () -> Int = { 4 },
    private val throttle: Throttle? = null,
    private val adaptive: () -> Boolean = { true },
    private val avatarSource: () -> String = { "" },
    private val onPeerAvatar: ((peerId: String, avatar: String) -> Unit)? = null,
    private val syncBudgetMs: () -> Long = { 120_000L },
    private val paths: KernelPaths = KernelPaths.DEFAULT
) {
    data class Report(
        val peerId: String,
        val peerName: String,
        var localOps: Int = 0,
        var pulled: Int = 0,
        var pushed: Int = 0,
        var blocksIn: Int = 0,
        var blocksOut: Int = 0,
        var filesPending: Int = 0,
        var budgetExceeded: Boolean = false,
        var missingFolders: List<String> = emptyList(),
        val skippedFolders: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet(),
        val fileEvents: MutableList<FileEvent> = CopyOnWriteArrayList(),
        internal val seenEvents: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet(),
        var peerCaps: List<String> = emptyList()
    )

    data class FileEvent(
        val folder: String,
        val path: String,
        val action: String,
        val size: Long = 0
    )

    fun hello(peer: PeerAddr): HelloResp {
        val resp: HelloResp = call(peer, paths.hello,
            HelloReq(SyncPaths.PROTOCOL, engine.deviceId, engine.deviceName, engine.versionVector(), engine.ackGossip(),
                SyncPaths.CAPS, avatarSource(), folders().filter { it.value.allows(peer.deviceId) }.keys.sorted(),
                paths.profile.appId))
        if (resp.protocol != SyncPaths.PROTOCOL) throw RpcException(409, "protocol mismatch: ${resp.protocol}")
        if (resp.appId != paths.profile.appId) throw RpcException(403, "wrong app: ${resp.appId}")
        if (resp.deviceId != peer.deviceId) throw RpcException(409, "peer id mismatch")
        engine.recordPeerAck(resp.deviceId, resp.vv)
        engine.mergeAckGossip(resp.acks)
        onPeerAvatar?.invoke(resp.deviceId, resp.avatar)
        return resp
    }

    fun sync(peer: PeerAddr, scan: Boolean = true, files: Boolean = true): Report {
        val budget = syncBudgetMs()
        val deadline = if (budget > 0) System.currentTimeMillis() + budget else Long.MAX_VALUE
        val localOps = if (scan) engine.scan().opCount else 0
        val hello = hello(peer)
        val report = Report(hello.deviceId, hello.deviceName, localOps = localOps, peerCaps = hello.caps)
        report.missingFolders = hello.folders.filter { it !in folders().keys }
        var guard = 0
        while (true) {
            if (System.currentTimeMillis() > deadline) return report.budgetExceeded()
            val page: PullResp = call(peer, paths.pull, PullReq(engine.versionVector(), pageSize))
            report.pulled += engine.applyRemote(page.ops).applied
            noteFileEvents(report, page.ops, "down")
            if (!page.hasMore) break
            if (page.ops.isEmpty() || ++guard > MAX_PAGES) throw RpcException(500, "pull not progressing")
        }
        var remoteVv = hello.vv
        guard = 0
        while (true) {
            if (System.currentTimeMillis() > deadline) return report.budgetExceeded()
            val page = engine.opsFor(remoteVv, pageSize)
            val resp: PushResp = call(peer, paths.push, PushReq(page.ops, !page.hasMore))
            report.pushed += resp.applied
            noteFileEvents(report, page.ops, "up")
            engine.recordPeerAck(peer.deviceId, resp.vv)
            if (!page.hasMore) break
            if (resp.vv == remoteVv || ++guard > MAX_PAGES) throw RpcException(500, "push not progressing")
            remoteVv = resp.vv
        }
        if (files && folders().isNotEmpty()) {
            val usable = usableFolders(peer.deviceId, hello.denied)
            report.skippedFolders += folders().keys - usable.keys
            if (System.currentTimeMillis() > deadline) return report.budgetExceeded()
            pullBlocks(peer, report, usable, deadline)
            pushBlocks(peer, report, usable, deadline)
            report.filesPending = usable.values.sumOf { it.needs().size }
        }
        return report
    }
    private fun Report.budgetExceeded(): Report {
        budgetExceeded = true
        return this
    }

    private fun noteFileEvents(report: Report, ops: List<SyncOp>, dir: String) {
        for (op in ops) {
            if (!op.collection.startsWith("folder:")) continue
            val folder = op.collection.removePrefix("folder:")
            val path = op.key
            val isDelete = op.type == OpType.DELETE
            val action = when {
                isDelete && dir == "down" -> "deleted"
                isDelete -> "deleted_up"
                dir == "down" -> "downloaded"
                else -> "uploaded"
            }
            report.recordFileEvent(folder, path, action)
        }
    }

    private fun Report.recordFileEvent(folder: String, path: String, action: String, size: Long = 0) {
        val key = "$folder\u0000$path\u0000$action"
        if (seenEvents.add(key)) fileEvents += FileEvent(folder, path, action, size)
    }

    private fun usableFolders(peer: String, denied: List<String>): Map<String, FolderCollection> =
        folders().filter { (id, f) -> f.allows(peer) && id !in denied }

    private val windows = java.util.concurrent.ConcurrentHashMap<String, AimdWindow>()

    private fun windowFor(peer: String): AimdWindow {
        val w = window().coerceIn(1, 16)
        val fixed = w == 1 || !adaptive()
        val cur = windows[peer]
        if (cur != null && (if (fixed) cur.min == w && cur.max == w else cur.max == 16 && cur.min == 1)) return cur
        return (if (fixed) AimdWindow.fixed(w) else AimdWindow(w, 1, 16)).also { windows[peer] = it }
    }

    fun windowSize(peer: String): Int = windows[peer]?.size ?: window()

    private data class BlockJob(
        val folder: String, val f: FolderCollection, val path: String, val hash: String, val index: Int,
        val blockHash: String = "", val len: Int = 0
    )

    private fun pullBlocks(peer: PeerAddr, report: Report, folders: Map<String, FolderCollection>, deadline: Long = Long.MAX_VALUE) {
        val jobs = ArrayList<BlockJob>()
        for ((id, f) in folders) for (need in f.needs()) {
            val want = f.pendingContent(need.path)?.takeIf { it.h == need.hash }
            for (i in need.missing) jobs += BlockJob(id, f, need.path, need.hash, i,
                want?.b?.getOrNull(i).orEmpty(), if (want != null && i in want.b.indices) want.blockLen(i) else 0)
        }
        if (jobs.isEmpty()) return
        val skip = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val landed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val counter = java.util.concurrent.atomic.AtomicInteger()
        try {
            Pipeline.run(jobs, windowFor(peer.deviceId), task = { j ->
                if (System.currentTimeMillis() > deadline) throw BudgetExceeded(deadline)
                val fk = j.folder + "/" + j.path
                if (fk in skip) return@run Unit
                val data = try {
                    rpc.call(peer, paths.block, json(BlockReq(j.folder, j.path, j.hash, j.index, j.blockHash, j.len)))
                } catch (e: RpcException) {
                    if (e.code == 404) { skip += fk; return@run Unit }
                    if (e.code == 403) { skip += fk; report.skippedFolders += j.folder; return@run Unit }
                    throw e
                }
                throttle?.acquire(data.size)
                val complete = try { j.f.putBlock(j.path, j.hash, j.index, data) } catch (e: IllegalArgumentException) { skip += fk; return@run Unit }
                counter.incrementAndGet()
                if (complete) { landed += j.f.name; report.recordFileEvent(j.folder, j.path, "downloaded") }
                Unit
            }, onError = { report.budgetExceeded = report.budgetExceeded || it is BudgetExceeded })
        } catch (e: BudgetExceeded) {
        }
        report.blocksIn += counter.get()
        if (landed.isNotEmpty()) engine.scan(landed)
    }

    private fun pushBlocks(peer: PeerAddr, report: Report, local: Map<String, FolderCollection>, deadline: Long = Long.MAX_VALUE) {
        val needs: NeedsResp = call(peer, paths.needs, NeedsReq())
        val jobs = ArrayList<BlockJob>()
        for (need in needs.needs) {
            val f = local[need.folder] ?: continue
            for (i in need.missing) jobs += BlockJob(need.folder, f, need.path, need.hash, i)
        }
        val skip = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val counter = java.util.concurrent.atomic.AtomicInteger()
        try {
            Pipeline.run(jobs, windowFor(peer.deviceId), task = { j ->
                if (System.currentTimeMillis() > deadline) throw BudgetExceeded(deadline)
                val fk = j.folder + "/" + j.path
                if (fk in skip) return@run Unit
                val data = j.f.getBlock(j.path, j.hash, j.index)
                if (data == null) { skip += fk; return@run Unit }
                throttle?.acquire(data.size)
                val r: PutResp = try {
                    callFramed(peer, PutHeader(j.folder, j.path, j.hash, j.index), data)
                } catch (e: RpcException) {
                    if (e.code == 403) { skip += fk; report.skippedFolders += j.folder; return@run Unit }
                    throw e
                }
                if (!r.accepted) skip += fk else {
                    counter.incrementAndGet()
                    report.recordFileEvent(j.folder, j.path, "uploaded")
                }
                Unit
            }, onError = { report.budgetExceeded = report.budgetExceeded || it is BudgetExceeded })
        } catch (e: BudgetExceeded) {
        }
        report.blocksOut += counter.get()
    }

    private inline fun <reified T> call(peer: PeerAddr, path: String, payload: Any): T {
        val out = rpc.call(peer, path, json(payload))
        return wireGson.fromJson(String(out, Charsets.UTF_8), T::class.java)
    }

    private fun callFramed(peer: PeerAddr, h: PutHeader, data: ByteArray): PutResp {
        val out = rpc.call(peer, paths.put, Frames.pack(h, data))
        return wireGson.fromJson(String(out, Charsets.UTF_8), PutResp::class.java)
    }

    private fun json(o: Any) = wireGson.toJson(o).toByteArray(Charsets.UTF_8)

    companion object {
        private const val MAX_PAGES = 100_000
    }
}

private class BudgetExceeded(val deadline: Long) : Exception("sync budget exceeded")
