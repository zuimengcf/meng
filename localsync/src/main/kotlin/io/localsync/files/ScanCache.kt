package io.localsync.files

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.localsync.crypto.Bytes
import io.localsync.util.AtomicFiles
import java.io.File
import java.security.MessageDigest

/**
 * ```
 * #localsync1 <checksum>
 * ```
 */
internal class ScanCache(
    private val file: File,
    private val logger: (String, Throwable?) -> Unit,
    private val now: () -> Long
) {
    data class Listing(val files: List<String>, val dirs: List<String>)
    private data class Entry(val mtime: Long, val stable: Boolean, val listing: Listing)

    private var loaded = false
    private var rulesHash = ""
    private var dirs = HashMap<String, Entry>()
    private var passes = 0
    private var lastFull = 0L

    @Volatile var lastListed = 0
        private set
    @Volatile var lastReused = 0
        private set

    inner class Pass(private val full: Boolean, private val startedAt: Long) {
        private val next = HashMap<String, Entry>()
        private var dirty = full
        private var listed = 0
        private var reused = 0

        fun listing(dir: File, rel: String, list: () -> Listing?): Listing? {
            val mt = dir.lastModified()
            val old = dirs[rel]
            if (!full && old != null && old.stable && mt != 0L && old.mtime == mt) {
                next[rel] = old; reused++
                return old.listing
            }
            val l = list() ?: return null
            listed++
            val stable = mt != 0L && mt <= startedAt - GRANULARITY_MS
            val e = Entry(mt, stable, l)
            if (old != e) dirty = true
            next[rel] = e
            return l
        }

        fun finish() {
            if (next.size != dirs.size) dirty = true
            dirs = next
            lastListed = listed; lastReused = reused
            if (full) lastFull = startedAt
            if (dirty) save()
        }
    }

    fun begin(ruleLines: List<String>): Pass {
        if (!loaded) load()
        val rh = hashRules(ruleLines)
        val t = now()
        val full = rh != rulesHash || dirs.isEmpty() || ++passes % FULL_EVERY == 0 || t - lastFull > FULL_EVERY_MS
        if (rh != rulesHash) { rulesHash = rh; dirs = HashMap() }
        return Pass(full, t)
    }

    fun invalidate() { dirs = HashMap() }

    private fun load() {
        loaded = true
        AtomicFiles.cleanTemps(file)
        val text = try {
            AtomicFiles.readVerified(file) ?: return
        } catch (e: Exception) {
            val bak = AtomicFiles.quarantine(file, now())
            logger("scan-cache.json corrupt, moved to ${bak?.name}", e)
            return
        }
        runCatching {
            val o = JsonParser.parseString(text).asJsonObject
            if (o["v"]?.asInt != 1) return
            rulesHash = o["rules"].asString
            val m = HashMap<String, Entry>()
            for ((rel, v) in o["dirs"].asJsonObject.entrySet()) {
                val d = v.asJsonObject
                m[rel] = Entry(d["m"].asLong, d["s"].asBoolean,
                    Listing(d["f"].asJsonArray.map { it.asString }, d["d"].asJsonArray.map { it.asString }))
            }
            dirs = m
        }.onFailure {
            val bak = AtomicFiles.quarantine(file, now())
            logger("scan-cache.json unreadable, moved to ${bak?.name}", it)
            rulesHash = ""; dirs = HashMap()
        }
    }

    private fun save() {
        runCatching {
            val d = JsonObject()
            for ((rel, e) in dirs) d.add(rel, JsonObject().apply {
                addProperty("m", e.mtime); addProperty("s", e.stable)
                add("f", JsonArray().apply { e.listing.files.forEach { add(it) } })
                add("d", JsonArray().apply { e.listing.dirs.forEach { add(it) } })
            })
            val o = JsonObject().apply { addProperty("v", 1); addProperty("rules", rulesHash); add("dirs", d) }
            AtomicFiles.writeAtomically(file, o.toString())
        }.onFailure { logger("write scan-cache.json failed", it) }
    }

    private fun hashRules(lines: List<String>): String =
        Bytes.hex(MessageDigest.getInstance("SHA-256").digest(lines.joinToString("\n").toByteArray(Charsets.UTF_8))).take(16)

    companion object {
        const val FILE = "scan-cache.json"
        const val GRANULARITY_MS = 2_000L
        const val FULL_EVERY = 30
        const val FULL_EVERY_MS = 30 * 60_000L
    }
}
