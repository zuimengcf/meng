package io.localsync.files

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.localsync.util.AtomicFiles
import java.io.File

/**
 * ```
 * #localsync1 <checksum>
 * { "path": { "content": {FileContent}, "verified": [0,1,3], "at": 1700000000000 } }
 * ```
 */
class PendingStore(
    root: File,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
    private val now: () -> Long = System::currentTimeMillis,
    metaDir: String = IgnoreRules.META_DIR
) {
    val file = File(File(root, metaDir), FILE)

    data class Item(val content: FileContent, val verified: Set<Int>, val at: Long = 0)

    @Volatile var droppedOnLoad = 0
        private set
    @Volatile var quarantinedOnLoad: File? = null
        private set

    fun load(): Map<String, Item> {
        droppedOnLoad = 0; quarantinedOnLoad = null
        AtomicFiles.cleanTemps(file)
        File(file.parentFile, "$FILE.tmp").delete()
        val text = try {
            AtomicFiles.readVerified(file) ?: return emptyMap()
        } catch (e: Exception) {
            quarantine("pending.json corrupt", e)
            return emptyMap()
        }
        val root = try {
            JsonParser.parseString(text).asJsonObject
        } catch (e: Exception) {
            quarantine("pending.json unreadable", e)
            return emptyMap()
        }
        val out = HashMap<String, Item>()
        val loadedAt = now()
        for ((path, v) in root.entrySet()) {
            val item = runCatching { parseItem(v.asJsonObject, loadedAt) }.getOrNull()
            if (item == null) { droppedOnLoad++; continue }
            out[path] = item
        }
        if (droppedOnLoad > 0) logger("pending.json: dropped $droppedOnLoad invalid entries", null)
        return out
    }

    private fun parseItem(e: JsonObject, loadedAt: Long): Item? {
        val c = FileContent.fromJson(e["content"].asJsonObject)
        if (!validContent(c)) return null
        val raw = e["verified"]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asInt }.orEmpty()
        if (raw.any { it !in c.b.indices }) return null
        val at = e["at"]?.takeIf { it.isJsonPrimitive }?.asLong ?: loadedAt
        return Item(c, raw.toSet(), at)
    }

    private fun quarantine(msg: String, e: Throwable) {
        quarantinedOnLoad = AtomicFiles.quarantine(file, now())
        logger("$msg, moved to ${quarantinedOnLoad?.name ?: "(deleted)"}", e)
    }

    fun save(items: Map<String, Item>) {
        runCatching {
            if (items.isEmpty()) { file.delete(); return }
            val o = JsonObject()
            for ((p, it) in items) o.add(p, JsonObject().apply {
                add("content", it.content.toJson())
                add("verified", JsonArray().apply { it.verified.sorted().forEach { i -> add(i) } })
                addProperty("at", it.at)
            })
            AtomicFiles.writeAtomically(file, o.toString())
        }.onFailure { logger("write pending.json failed", it) }
    }

    companion object {
        const val FILE = "pending.json"
        const val FLUSH_EVERY = 10
        private val HEX64 = Regex("[0-9a-f]{64}")

        fun validContent(c: FileContent): Boolean {
            if (!HEX64.matches(c.h) || c.s < 0) return false
            val bs = Blocks.sizeFor(c.s).toLong()
            val expect = if (c.s == 0L) 0L else (c.s + bs - 1) / bs
            if (c.b.size.toLong() != expect) return false
            return c.b.all { HEX64.matches(it) }
        }
    }
}
