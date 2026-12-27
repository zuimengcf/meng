/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.clipboard

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.localsync.core.ConflictPolicy
import io.localsync.core.PeerAck
import io.localsync.core.RecordState
import io.localsync.core.StateDigest
import io.localsync.core.SyncOp
import io.localsync.core.SyncStore
import io.localsync.util.AtomicFiles
import java.io.File
import java.util.TreeMap

/**
 * localsync 的持久化存储：整份状态以 JSON 快照落在一个文件里，写入走 [AtomicFiles]
 * （临时文件 + fsync + 原子改名），崩溃时磁盘上要么是旧完整文件、要么是新完整文件。
 *
 * 现状：一次「快照 → 修改 → 落盘」，适合剪贴板这种每秒级写入频率；
 * 以后若写频变高，可换成 SQLite 版本（接口不变）。
 */
class PeerSyncStore(private val file: File) : SyncStore {
    private val lock = Any()
    private val gson = Gson()

    private val meta = TreeMap<String, String>()
    private val vv = HashMap<String, Long>()
    private val acks = HashMap<String, PeerAck>()
    private val states = HashMap<String, HashMap<String, RecordState>>()
    private val ops = TreeMap<Pair<String, Long>, SyncOp>(
        compareBy<Pair<String, Long>> { it.first }.thenBy { it.second }
    )
    private val byKey = HashMap<Pair<String, String>, MutableSet<Pair<String, Long>>>()

    init { load() }

    // ---------------- 持久化 ----------------

    private fun load() {
        if (!file.isFile) return
        runCatching {
            val text = file.readText().substringAfter('\n')
            val o = JsonParser.parseString(text).asJsonObject
            o.getAsJsonObject("meta")?.entrySet()?.forEach { (k, v) -> meta[k] = v.asString }
            o.getAsJsonObject("vv")?.entrySet()?.forEach { (k, v) -> vv[k] = v.asLong }
            o.getAsJsonObject("acks")?.entrySet()?.forEach { (k, v) ->
                val a = v.asJsonObject
                acks[k] = PeerAck(
                    a.getAsJsonObject("vv").entrySet().associate { it.key to it.value.asLong },
                    a.get("at").asLong
                )
            }
            o.getAsJsonObject("states")?.entrySet()?.forEach { (coll, collEl) ->
                val m = HashMap<String, RecordState>()
                collEl.asJsonObject.entrySet().forEach { (key, stEl) ->
                    val st = stEl.asJsonObject
                    val rs = RecordState(coll, key)
                    st.getAsJsonObject("values")?.entrySet()?.forEach { (u, v) ->
                        rs.values[u] = v
                    }
                    st.getAsJsonObject("clocks")?.entrySet()?.forEach { (u, v) ->
                        rs.clocks[u] = v.asString
                    }
                    rs.born = st.get("born")?.takeIf { !it.isJsonNull }?.asString
                    rs.deleted = st.get("deleted")?.takeIf { !it.isJsonNull }?.asString
                    rs.shadow = st.get("shadow")?.asBoolean ?: false
                    m[key] = rs
                }
                states[coll] = m
            }
            val opsArr = o.getAsJsonArray("ops") ?: return@runCatching
            for (el in opsArr) {
                val op = gson.fromJson(el, SyncOp::class.java)
                ops[op.origin to op.seq] = op
                byKey.getOrPut(op.collection to op.key) { HashSet() }.add(op.origin to op.seq)
            }
        }
    }

    private fun save() {
        val root = JsonObject()
        val m = JsonObject(); meta.forEach { (k, v) -> m.addProperty(k, v) }; root.add("meta", m)
        val v = JsonObject(); vv.forEach { (k, x) -> v.addProperty(k, x) }; root.add("vv", v)
        val a = JsonObject()
        acks.forEach { (k, x) ->
            val o = JsonObject()
            val av = JsonObject(); x.vv.forEach { (kk, vv2) -> av.addProperty(kk, vv2) }
            o.add("vv", av); o.addProperty("at", x.at); a.add(k, o)
        }
        root.add("acks", a)
        val s = JsonObject()
        states.forEach { (coll, map) ->
            val c = JsonObject()
            map.forEach { (key, rs) ->
                val st = JsonObject()
                val vals = JsonObject()
                rs.values.forEach { (u, el) -> vals.add(u, el) }
                st.add("values", vals)
                val cl = JsonObject()
                rs.clocks.forEach { (u, v2) -> cl.addProperty(u, v2) }
                st.add("clocks", cl)
                st.addProperty("born", rs.born)
                st.addProperty("deleted", rs.deleted)
                st.addProperty("shadow", rs.shadow)
                c.add(key, st)
            }
            s.add(coll, c)
        }
        root.add("states", s)
        val opsArr = com.google.gson.JsonArray()
        ops.values.forEach { opsArr.add(gson.toJsonTree(it)) }
        root.add("ops", opsArr)
        runCatching { AtomicFiles.writeAtomically(file, root.toString()) }
    }

    // ---------------- SyncStore ----------------

    override fun <T> transaction(block: () -> T): T = synchronized(lock) {
        val r = block()
        save()
        r
    }

    override fun getMeta(key: String): String? = synchronized(lock) { meta[key] }
    override fun setMeta(key: String, value: String?) {
        synchronized(lock) { if (value == null) meta.remove(key) else meta[key] = value }
    }

    override fun metaWithPrefix(prefix: String): Map<String, String> = synchronized(lock) {
        meta.subMap(prefix, true, prefix + '\uffff', true).toMap()
    }

    override fun versionVector(): Map<String, Long> = synchronized(lock) { HashMap(vv) }

    override fun setVersion(origin: String, seq: Long) {
        synchronized(lock) { vv[origin] = seq }
    }

    override fun setPeerAck(peer: String, vv: Map<String, Long>, at: Long) {
        synchronized(lock) { acks[peer] = PeerAck(HashMap(vv), at) }
    }

    override fun peerAcks(): Map<String, PeerAck> = synchronized(lock) { HashMap(acks) }

    override fun removePeerAck(peer: String) {
        synchronized(lock) { acks.remove(peer) }
    }

    override fun getState(collection: String, key: String): RecordState? =
        synchronized(lock) { states[collection]?.get(key)?.copyDeep() }

    override fun putState(state: RecordState, alive: Boolean, token: String?) {
        synchronized(lock) {
            states.getOrPut(state.collection) { HashMap() }[state.key] = state.copyDeep()
        }
    }

    override fun removeState(collection: String, key: String) {
        synchronized(lock) { states[collection]?.remove(key) }
    }

    override fun stateDigests(collection: String): Map<String, StateDigest> = synchronized(lock) {
        states[collection].orEmpty().mapValues { (_, rs) ->
            StateDigest(rs.hash(), rs.isAlive(ConflictPolicy.DELETE_WINS), rs.shadow, null)
        }
    }

    override fun shadowKeys(collection: String): List<String> = synchronized(lock) {
        states[collection].orEmpty().values.filter { it.shadow }.map { it.key }
    }

    override fun tombstones(): List<Pair<String, String>> = synchronized(lock) {
        states.values.flatMap { m ->
            m.values.filter { it.deleted != null && !it.shadow }.map { it.collection to it.key }
        }
    }

    override fun appendOp(op: SyncOp) {
        synchronized(lock) {
            ops[op.origin to op.seq] = op
            byKey.getOrPut(op.collection to op.key) { HashSet() }.add(op.origin to op.seq)
        }
    }

    override fun hasOp(origin: String, seq: Long): Boolean =
        synchronized(lock) { ops.containsKey(origin to seq) }

    override fun opsForKey(collection: String, key: String): List<SyncOp> = synchronized(lock) {
        byKey[collection to key].orEmpty().mapNotNull { ops[it] }
    }

    override fun deleteOp(origin: String, seq: Long) {
        synchronized(lock) {
            val op = ops.remove(origin to seq) ?: return
            byKey[op.collection to op.key]?.remove(origin to seq)
        }
    }

    override fun opsAfter(vv: Map<String, Long>, limit: Int): List<SyncOp> = synchronized(lock) {
        ops.values.asSequence().filter { it.seq > (vv[it.origin] ?: 0L) }.take(limit).toList()
    }

    override fun opCount(): Long = synchronized(lock) { ops.size.toLong() }
}