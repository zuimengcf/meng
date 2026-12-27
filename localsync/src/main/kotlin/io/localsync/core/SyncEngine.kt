package io.localsync.core

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class SyncEngine(
    private val store: SyncStore,
    collections: List<SyncCollection> = emptyList(),
    deviceName: String = "",
    private val now: () -> Long = System::currentTimeMillis,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
    maxForwardDriftMs: Long = 24L * 3600 * 1000,
    deviceId: String? = null
) {
    private val lock = ReentrantLock()
    private val collLocks = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()

    private fun collLock(name: String): ReentrantLock = collLocks.getOrPut(name) { ReentrantLock() }

    private inline fun <T> withCollectionLocks(names: Collection<String>, block: () -> T): T {
        val locks = names.toSortedSet().map { collLock(it) }
        locks.forEach { it.lock() }
        try {
            return block()
        } finally {
            locks.asReversed().forEach { it.unlock() }
        }
    }
    private val collections = java.util.concurrent.ConcurrentHashMap<String, SyncCollection>(collections.associateBy { it.name })
    private val enabled = HashSet<String>(this.collections.keys)
    private val dirty = HashMap<String, MutableSet<String>>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<ChangeListener>()

    val deviceId: String = store.transaction {
        val saved = store.getMeta(META_DEVICE_ID)
        when {
            deviceId != null -> {
                require(saved == null || saved == deviceId) { "store belongs to device $saved, not $deviceId" }
                if (saved == null) store.setMeta(META_DEVICE_ID, deviceId)
                deviceId
            }
            saved != null -> saved
            else -> UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                .also { store.setMeta(META_DEVICE_ID, it) }
        }
    }

    @Volatile
    var deviceName: String = deviceName

    private val clock = HlcClock(
        this.deviceId,
        store.getMeta(META_HLC)?.let { runCatching { Hlc.decode(it) }.getOrNull() },
        now,
        maxForwardDriftMs
    )

    fun interface ChangeListener {
        fun onRemoteChanged(collection: String, keys: Set<String>)
    }

    fun addListener(l: ChangeListener) = listeners.add(l)
    fun removeListener(l: ChangeListener) = listeners.remove(l)

    fun collectionNames(): Set<String> = collections.keys.toSet()

    fun register(c: SyncCollection, enable: Boolean = true) = lock.withLock {
        collections[c.name] = c
        if (enable) enabled.add(c.name)
    }

    fun collection(name: String): SyncCollection? = collections[name]

    fun markDirty(collection: String, keys: Collection<String>) = lock.withLock {
        dirty.getOrPut(collection) { HashSet() }.addAll(keys)
    }

    fun setEnabled(names: Set<String>) = lock.withLock {
        enabled.clear()
        enabled.addAll(names.filter { collections.containsKey(it) })
    }

    fun isEnabled(name: String) = lock.withLock { name in enabled }

    private fun policyOf(collection: String) =
        collections[collection]?.policy ?: ConflictPolicy.DELETE_WINS

    // ====================================================================
    // ====================================================================

    data class ScanResult(
        var created: Int = 0, var updated: Int = 0, var deleted: Int = 0, var materialized: Int = 0,
        var loaded: Int = 0, var hashed: Int = 0
    ) {
        val opCount get() = created + updated + deleted
    }

    fun scan(only: Collection<String>? = null): ScanResult {
        val result = ScanResult()
        val names = lock.withLock { (only ?: collections.keys).filter { it in enabled } }
        val changed = HashMap<String, MutableSet<String>>()
        for (name in names) {
            val c = collections[name] ?: continue
            collLock(name).withLock {
                try {
                    scanCollection(c, result, changed)
                } catch (e: Exception) {
                    logger("scan ${c.name} failed", e)
                }
            }
        }
        notify(changed)
        return result
    }

    private fun scanCollection(c: SyncCollection, r: ScanResult, changed: MutableMap<String, MutableSet<String>>) {
        val policy = c.policy
        val inc = c as? IncrementalCollection
        val forced = lock.withLock { dirty.remove(c.name).orEmpty() }
        val tokens: Map<String, String>? = inc?.tokens()
        val present: (String) -> Boolean
        val loaded: Map<String, Units>
        if (inc != null && tokens != null) {
            val digests0 = store.stateDigests(c.name)
            val need = HashSet<String>(forced.filter { it in tokens })
            for ((key, tok) in tokens) {
                val d = digests0[key]
                if (d == null || !d.alive || d.shadow || d.token != tok) need.add(key)
            }
            loaded = if (need.isEmpty()) emptyMap() else inc.load(need)
            val live = HashSet(tokens.keys)
            present = { it in live || it in loaded }
        } else {
            loaded = c.snapshot()
            present = { it in loaded }
        }
        r.loaded += loaded.size
        lock.withLock { store.transaction {
            val snapshot: MutableMap<String, Units> = HashMap(loaded)
            val removedByShadow = HashSet<String>()

            for (key in store.shadowKeys(c.name)) {
                val st = store.getState(c.name, key) ?: continue
                val alive = st.isAlive(policy)
                if (alive) {
                    if (safeUpsert(c, key, st.values)) {
                        st.shadow = false
                        snapshot[key] = HashMap(st.values)
                        r.materialized++
                        changed.getOrPut(c.name) { HashSet() }.add(key)
                    }
                } else {
                    if (present(key)) {
                        safeDelete(c, key)
                        snapshot.remove(key)
                        removedByShadow.add(key)
                        r.materialized++
                        changed.getOrPut(c.name) { HashSet() }.add(key)
                    }
                    st.shadow = false
                }
                store.putState(st, alive, null)
            }

            val digests = store.stateDigests(c.name)

            for ((key, units) in snapshot) {
                val tok = tokens?.get(key)
                val d = digests[key]
                r.hashed++
                if (d != null && d.alive && !d.shadow && d.hash == Json.hash(units)) {
                    if (tok != d.token) store.getState(c.name, key)?.let { store.putState(it, true, tok) }
                    continue
                }
                val st = store.getState(c.name, key) ?: RecordState(c.name, key)
                if (st.shadow) continue
                val op: SyncOp
                if (!st.isAlive(policy)) {
                    val all = LinkedHashMap<String, JsonElement>(units)
                    st.values.keys.forEach { if (it !in all) all[it] = JsonNull.INSTANCE }
                    op = newOp(c.name, key, OpType.UPSERT, true, all)
                    r.created++
                } else {
                    val diff = diff(units, st.values)
                    if (diff.isEmpty()) {
                        store.putState(st, true, tok)
                        continue
                    }
                    op = newOp(c.name, key, OpType.UPSERT, false, diff)
                    r.updated++
                }
                merge(st, op)
                commitLocal(st, op, policy, tok)
            }

            for ((key, d) in digests) {
                if (present(key) || key in snapshot || key in removedByShadow || !d.alive || d.shadow) continue
                if (runCatching { c.retainsMissing(key) }.getOrDefault(false)) continue
                val st = store.getState(c.name, key) ?: continue
                val op = newOp(c.name, key, OpType.DELETE, false, null)
                merge(st, op)
                commitLocal(st, op, policy, null)
                r.deleted++
            }
        } }
    }

    private fun diff(now: Units, old: Map<String, JsonElement>): Map<String, JsonElement> {
        val out = LinkedHashMap<String, JsonElement>()
        for (u in now.keys + old.keys) {
            val a = now[u]
            val b = old[u]
            if (!Json.same(a, b)) out[u] = a ?: JsonNull.INSTANCE
        }
        return out
    }

    private fun newOp(collection: String, key: String, type: OpType, create: Boolean, units: Map<String, JsonElement>?): SyncOp {
        val hlc = clock.tick()
        store.setMeta(META_HLC, hlc.encode())
        val seq = nextSeq()
        return SyncOp(deviceId, seq, collection, key, hlc.encode(), type, create, units)
    }

    private fun nextSeq(): Long {
        val cur = maxOf(store.getMeta(META_SEQ)?.toLongOrNull() ?: 0L, store.versionVector()[deviceId] ?: 0L)
        val next = cur + 1
        store.setMeta(META_SEQ, next.toString())
        return next
    }

    private fun commitLocal(st: RecordState, op: SyncOp, policy: ConflictPolicy, token: String?) {
        st.shadow = false
        store.putState(st, st.isAlive(policy), token)
        store.appendOp(op)
        store.setVersion(op.origin, op.seq)
        compactKey(st, policy)
    }

    // ====================================================================
    // ====================================================================

    private fun merge(st: RecordState, op: SyncOp): Boolean {
        var changed = false
        when (op.type) {
            OpType.UPSERT -> {
                op.units?.forEach { (u, v) ->
                    if (Hlc.cmp(op.hlc, st.clocks[u]) > 0) {
                        st.clocks[u] = op.hlc
                        val old = st.values[u]
                        if (v.isJsonNull) st.values.remove(u) else st.values[u] = v
                        if (!Json.same(old, v)) changed = true
                    }
                }
                if (op.create && Hlc.cmp(op.hlc, st.born) > 0) st.born = op.hlc
            }

            OpType.DELETE -> if (Hlc.cmp(op.hlc, st.deleted) > 0) st.deleted = op.hlc
        }
        return changed
    }

    private fun compactKey(st: RecordState, policy: ConflictPolicy) {
        val deleteWins = policy == ConflictPolicy.DELETE_WINS
        for (op in store.opsForKey(st.collection, st.key)) {
            val superseded = when (op.type) {
                OpType.DELETE -> Hlc.cmp(st.deleted, op.hlc) > 0
                OpType.UPSERT -> {
                    val unitsNewer = op.units.orEmpty().keys.all { Hlc.cmp(st.clocks[it], op.hlc) > 0 }
                    val killedByDelete = deleteWins && Hlc.cmp(st.deleted, op.hlc) > 0
                    if (op.create) (unitsNewer && Hlc.cmp(st.born, op.hlc) > 0) || killedByDelete
                    else unitsNewer || killedByDelete
                }
            }
            if (superseded) store.deleteOp(op.origin, op.seq)
        }
    }

    data class ApplyResult(var applied: Int = 0, var skipped: Int = 0, var rejected: Int = 0)

    fun applyRemote(ops: List<SyncOp>): ApplyResult {
        if (ops.isEmpty()) return ApplyResult()
        val changed = HashMap<String, MutableSet<String>>()
        val r = withCollectionLocks(ops.map { it.collection }) { lock.withLock { applyLocked(ops, changed) } }
        notify(changed)
        return r
    }

    private fun applyLocked(ops: List<SyncOp>, changed: HashMap<String, MutableSet<String>>): ApplyResult {
        val decoded = ops.map { op ->
            val h = runCatching { Hlc.decode(op.hlc) }.getOrNull()
                ?: throw BadOpException("bad op hlc ${op.hlc} from ${op.origin}")
            if (op.origin.isEmpty() || op.seq <= 0 || op.collection.isEmpty()) throw BadOpException("bad op id ${op.origin}/${op.seq}")
            if (clock.isTooFarAhead(h)) throw ClockDriftException(op.origin, op.hlc)
            h
        }
        val result = ApplyResult()
        store.transaction {
            for ((i, op) in ops.withIndex()) {
                val known = store.versionVector()[op.origin] ?: 0L
                if (op.origin == deviceId || op.seq <= known || store.hasOp(op.origin, op.seq)) {
                    result.skipped++
                    continue
                }
                if (!clock.receive(decoded[i])) throw ClockDriftException(op.origin, op.hlc)
                val policy = policyOf(op.collection)
                val st = store.getState(op.collection, op.key) ?: RecordState(op.collection, op.key)
                val wasAlive = st.isAlive(policy)
                val valuesChanged = merge(st, op)
                val nowAlive = st.isAlive(policy)
                val coll = collections[op.collection]
                val needsWrite = nowAlive && (valuesChanged || !wasAlive || st.shadow)
                val needsDelete = !nowAlive && (wasAlive || st.shadow)
                if (coll != null && op.collection in enabled) {
                    if (needsWrite) {
                        val ok = safeUpsert(coll, op.key, st.values)
                        st.shadow = !ok
                        if (ok) changed.getOrPut(op.collection) { HashSet() }.add(op.key) else result.rejected++
                    } else if (needsDelete) {
                        safeDelete(coll, op.key)
                        st.shadow = false
                        changed.getOrPut(op.collection) { HashSet() }.add(op.key)
                    }
                } else if (needsWrite || needsDelete) {
                    st.shadow = true
                }
                store.putState(st, nowAlive, null)
                store.appendOp(op)
                store.setVersion(op.origin, op.seq)
                compactKey(st, policy)
                result.applied++
            }
            store.setMeta(META_HLC, clock.current().encode())
        }
        return result
    }

    // ====================================================================
    // ====================================================================

    fun versionVector(): VersionVector = lock.withLock { store.versionVector() }

    data class OpsPage(val ops: List<SyncOp>, val hasMore: Boolean, val vv: VersionVector)

    fun opsFor(remoteVv: VersionVector, limit: Int = 300): OpsPage = lock.withLock {
        val list = store.opsAfter(remoteVv, limit + 1)
        val hasMore = list.size > limit
        OpsPage(if (hasMore) list.subList(0, limit) else list, hasMore, store.versionVector())
    }

    // ====================================================================
    // ====================================================================

    fun recordPeerAck(peer: String, vv: VersionVector) = lock.withLock {
        if (peer == deviceId) return@withLock
        store.transaction {
            val old = store.peerAcks()[peer]?.vv.orEmpty()
            val merged = HashMap(old)
            vv.forEach { (o, s) -> if (s > (merged[o] ?: 0L)) merged[o] = s }
            store.setPeerAck(peer, merged, now())
        }
    }

    fun mergeAckGossip(acks: Map<String, Map<String, Long>>) {
        acks.forEach { (peer, vv) -> recordPeerAck(peer, vv) }
    }

    fun ackGossip(): Map<String, Map<String, Long>> = lock.withLock {
        val out = HashMap<String, Map<String, Long>>()
        store.peerAcks().forEach { (p, a) -> out[p] = a.vv }
        out[deviceId] = store.versionVector()
        out
    }

    fun forgetPeer(peer: String) = lock.withLock { store.removePeerAck(peer) }

    data class GcResult(var purged: Int = 0, var waiting: Int = 0)

    fun collectGarbage(minAgeMs: Long = 30L * 24 * 3600 * 1000, knownPeers: Set<String> = emptySet()): GcResult =
        lock.withLock {
            val r = GcResult()
            store.transaction {
                val acks = store.peerAcks()
                val myVv = store.versionVector()
                val required = (knownPeers + acks.keys + myVv.keys) - deviceId
                val cutoff = now() - minAgeMs
                for ((cName, key) in store.tombstones()) {
                    val st = store.getState(cName, key) ?: continue
                    val del = st.deleted ?: continue
                    if (st.isAlive(policyOf(cName))) continue
                    if (Hlc.decode(del).wall > cutoff) { r.waiting++; continue }
                    val ops = store.opsForKey(cName, key)
                    val delOp = ops.firstOrNull { it.type == OpType.DELETE && it.hlc == del }
                    if (delOp == null) { r.waiting++; continue }
                    val ok = required.all { p ->
                        val a = acks[p]?.vv ?: return@all false
                        (a[delOp.origin] ?: 0L) >= delOp.seq && (myVv[p] ?: 0L) >= (a[p] ?: 0L)
                    }
                    if (!ok) { r.waiting++; continue }
                    ops.forEach { store.deleteOp(it.origin, it.seq) }
                    store.removeState(cName, key)
                    r.purged++
                }
            }
            r
        }

    fun opCount(): Long = store.opCount()

    // ====================================================================

    private fun safeUpsert(c: SyncCollection, key: String, values: Map<String, JsonElement>): Boolean =
        try {
            c.upsert(key, HashMap(values))
        } catch (e: Exception) {
            logger("upsert ${c.name}/$key failed", e)
            false
        }

    private fun safeDelete(c: SyncCollection, key: String) {
        try {
            c.delete(key)
        } catch (e: Exception) {
            logger("delete ${c.name}/$key failed", e)
        }
    }

    private fun notify(changed: Map<String, Set<String>>) {
        if (changed.isEmpty()) return
        for ((c, keys) in changed) {
            for (l in listeners) {
                runCatching { l.onRemoteChanged(c, keys) }.onFailure { logger("listener failed", it) }
            }
        }
    }

    companion object {
        const val META_DEVICE_ID = "deviceId"
        const val META_SEQ = "seq"
        const val META_HLC = "hlc"
    }
}

class ClockDriftException(val origin: String, val hlc: String) :
    Exception("clock drift: op from $origin at $hlc is too far ahead of local time")

class BadOpException(msg: String) : Exception(msg)
