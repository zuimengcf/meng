package io.localsync.core

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.security.MessageDigest

typealias Units = Map<String, JsonElement>

enum class OpType { UPSERT, DELETE }

enum class ConflictPolicy {
    DELETE_WINS,

    UPDATE_REVIVES
}

data class SyncOp(
    val origin: String,
    val seq: Long,
    val collection: String,
    val key: String,
    val hlc: String,
    val type: OpType,
    val create: Boolean = false,
    val units: Map<String, JsonElement>? = null
)

data class RecordState(
    val collection: String,
    val key: String,
    val values: MutableMap<String, JsonElement> = LinkedHashMap(),
    val clocks: MutableMap<String, String> = LinkedHashMap(),
    var born: String? = null,
    var deleted: String? = null,
    var shadow: Boolean = false
) {
    fun maxUnitClock(): String? = clocks.values.maxOrNull()

    fun isAlive(policy: ConflictPolicy): Boolean {
        val b = born ?: return false
        val lastWrite = if (policy == ConflictPolicy.UPDATE_REVIVES) Hlc.max(b, maxUnitClock()) else b
        return Hlc.cmp(lastWrite, deleted) > 0
    }

    fun hash(): String = Json.hash(values)

    fun copyDeep(): RecordState = RecordState(
        collection, key,
        LinkedHashMap(values.mapValues { it.value.deepCopy() }),
        LinkedHashMap(clocks), born, deleted, shadow
    )
}

typealias VersionVector = Map<String, Long>

object Json {

    fun canonical(e: JsonElement?): String {
        val sb = StringBuilder()
        write(e ?: JsonNull.INSTANCE, sb)
        return sb.toString()
    }

    private fun write(e: JsonElement, sb: StringBuilder) {
        when (e) {
            is JsonObject -> {
                sb.append('{')
                e.keySet().sorted().forEachIndexed { i, k ->
                    if (i > 0) sb.append(',')
                    sb.append(JsonPrimitive(k).toString()).append(':')
                    write(e.get(k), sb)
                }
                sb.append('}')
            }

            is JsonArray -> {
                sb.append('[')
                e.forEachIndexed { i, v ->
                    if (i > 0) sb.append(',')
                    write(v, sb)
                }
                sb.append(']')
            }

            is JsonPrimitive -> {
                if (e.isNumber) {
                    val d = e.asNumber.toDouble()
                    if (d == Math.rint(d) && !d.isInfinite() && Math.abs(d) < 9.0E15) {
                        sb.append(e.asNumber.toLong())
                    } else {
                        sb.append(e.asNumber.toString())
                    }
                } else {
                    sb.append(e.toString())
                }
            }

            else -> sb.append("null")
        }
    }

    fun hash(units: Map<String, JsonElement>): String {
        val obj = JsonObject()
        units.forEach { (k, v) -> obj.add(k, v) }
        val md = MessageDigest.getInstance("SHA-1")
        return md.digest(canonical(obj).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun same(a: JsonElement?, b: JsonElement?): Boolean {
        val x = a ?: JsonNull.INSTANCE
        val y = b ?: JsonNull.INSTANCE
        if (x == y) return true
        return canonical(x) == canonical(y)
    }

    fun unitsToJson(units: Map<String, JsonElement>?): String? {
        if (units == null) return null
        val o = JsonObject()
        units.forEach { (k, v) -> o.add(k, v) }
        return o.toString()
    }

    fun unitsFromJson(s: String?): MutableMap<String, JsonElement> {
        if (s.isNullOrEmpty()) return LinkedHashMap()
        val o = JsonParser.parseString(s).asJsonObject
        val m = LinkedHashMap<String, JsonElement>()
        o.entrySet().forEach { m[it.key] = it.value }
        return m
    }

    fun clocksToJson(c: Map<String, String>): String {
        val o = JsonObject()
        c.forEach { (k, v) -> o.addProperty(k, v) }
        return o.toString()
    }

    fun clocksFromJson(s: String?): MutableMap<String, String> {
        if (s.isNullOrEmpty()) return LinkedHashMap()
        val o = JsonParser.parseString(s).asJsonObject
        val m = LinkedHashMap<String, String>()
        o.entrySet().forEach { m[it.key] = it.value.asString }
        return m
    }
}
