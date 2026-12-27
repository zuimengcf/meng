package io.localsync.core

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject

interface SyncCollection {

    val name: String

    val policy: ConflictPolicy get() = ConflictPolicy.DELETE_WINS

    fun snapshot(): Map<String, Units>

    fun upsert(key: String, units: Units): Boolean

    fun delete(key: String)

    fun retainsMissing(key: String): Boolean = false
}

interface IncrementalCollection : SyncCollection {
    fun tokens(): Map<String, String>

    fun load(keys: Collection<String>): Map<String, Units>

    override fun snapshot(): Map<String, Units> = load(tokens().keys)
}

open class GsonEntityCollection<T : Any>(
    override val name: String,
    private val gson: Gson,
    private val clazz: Class<T>,
    private val keyOf: (T) -> String,
    private val loadAll: () -> List<T>,
    private val findByKey: (String) -> T?,
    private val save: (entity: T, old: T?) -> Unit,
    private val remove: (T) -> Unit,
    private val excluded: Set<String> = emptySet(),
    private val groups: Map<String, List<String>> = emptyMap(),
    private val filter: (T) -> Boolean = { true },
    override val policy: ConflictPolicy = ConflictPolicy.DELETE_WINS
) : SyncCollection {

    private val groupedFields: Map<String, String> =
        groups.flatMap { (g, fs) -> fs.map { it to g } }.toMap()

    override fun snapshot(): Map<String, Units> {
        val out = LinkedHashMap<String, Units>()
        for (e in loadAll()) {
            if (!filter(e)) continue
            out[keyOf(e)] = toUnits(e)
        }
        return out
    }

    fun toUnits(entity: T): Units {
        val tree = gson.toJsonTree(entity).asJsonObject
        val units = LinkedHashMap<String, JsonElement>()
        val groupObjs = LinkedHashMap<String, JsonObject>()
        for ((field, value) in tree.entrySet()) {
            if (field in excluded || value.isJsonNull) continue
            val g = groupedFields[field]
            if (g != null) {
                groupObjs.getOrPut(g) { JsonObject() }.add(field, value)
            } else {
                units[field] = value
            }
        }
        units.putAll(groupObjs)
        return units
    }

    fun fromUnits(units: Units, local: T?): T {
        val base: JsonObject = local?.let { gson.toJsonTree(it).asJsonObject } ?: JsonObject()
        for ((unit, value) in units) {
            val fields = groups[unit]
            if (fields != null) {
                fields.forEach { base.remove(it) }
                if (value is JsonObject) {
                    value.entrySet().forEach { (f, v) -> if (!v.isJsonNull) base.add(f, v) }
                }
            } else if (unit !in excluded) {
                if (value is JsonNull) base.remove(unit) else base.add(unit, value)
            }
        }
        return gson.fromJson(base, clazz)
    }

    override fun upsert(key: String, units: Units): Boolean {
        val local = findByKey(key)
        if (local != null && !filter(local)) return false
        val entity = fromUnits(units, local)
        if (!filter(entity)) return false
        save(entity, local)
        return true
    }

    override fun delete(key: String) {
        val local = findByKey(key) ?: return
        if (!filter(local)) return
        remove(local)
    }
}
