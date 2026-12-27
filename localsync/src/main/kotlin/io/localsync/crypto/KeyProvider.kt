package io.localsync.crypto

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.localsync.core.SyncStore
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

interface KeyProvider {
    fun load(): DeviceIdentity?

    fun save(identity: DeviceIdentity)

    fun delete()

    fun exportFingerprint(): String?

    val kind: String
}

class StoreKeyProvider(private val store: SyncStore) : KeyProvider {
    override val kind = "store-plain"
    override fun load(): DeviceIdentity? {
        val priv = store.getMeta(META_PRIV) ?: return null
        val pub = store.getMeta(META_PUB) ?: return null
        return DeviceIdentity.import(priv, pub)
    }

    override fun save(identity: DeviceIdentity) = store.transaction {
        store.setMeta(META_PRIV, identity.exportPrivate()); store.setMeta(META_PUB, identity.publicB64)
    }

    override fun delete() = store.transaction { store.setMeta(META_PRIV, null); store.setMeta(META_PUB, null) }

    override fun exportFingerprint(): String? =
        store.getMeta(META_PUB)?.let { runCatching { DeviceIdentity.fingerprintOf(Bytes.unb64(it)) }.getOrNull() }

    companion object {
        const val META_PRIV = "identity.priv"
        const val META_PUB = "identity.pub"
    }
}

class MemoryKeyProvider(@Volatile private var identity: DeviceIdentity? = null) : KeyProvider {
    override val kind = "memory"
    override fun load() = identity
    override fun save(identity: DeviceIdentity) { this.identity = identity }
    override fun delete() { identity = null }
    override fun exportFingerprint() = identity?.fingerprint
}

class FileKeyProvider(val file: File) : KeyProvider {
    override val kind = "file"
    private val posix = runCatching { "posix" in FileSystems.getDefault().supportedFileAttributeViews() }.getOrDefault(false)

    override fun load(): DeviceIdentity? {
        if (!file.isFile) return null
        tighten(file)
        val o = JsonParser.parseString(file.readText()).asJsonObject
        return DeviceIdentity.import(o.get("priv").asString, o.get("pub").asString)
    }

    override fun save(identity: DeviceIdentity) {
        val dir = file.absoluteFile.parentFile.apply { mkdirs() }
        val body = JsonObject().apply {
            addProperty("v", 1); addProperty("fp", identity.fingerprint)
            addProperty("pub", identity.publicB64); addProperty("priv", identity.exportPrivate())
        }.toString().toByteArray(Charsets.UTF_8)
        val tmp = File(dir, file.name + ".tmp-" + Bytes.hex(Bytes.rnd(6)))
        try {
            if (posix) Files.createFile(tmp.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            else { tmp.createNewFile(); tighten(tmp) }
            FileOutputStream(tmp).use { it.write(body); it.flush(); runCatching { it.fd.sync() } }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            tighten(file)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    override fun delete() {
        if (!file.exists()) return
        runCatching { val n = file.length().toInt(); FileOutputStream(file).use { it.write(ByteArray(n)); it.fd.sync() } }
        file.delete()
    }

    override fun exportFingerprint(): String? = runCatching {
        JsonParser.parseString(file.readText()).asJsonObject.get("pub").asString.let { DeviceIdentity.fingerprintOf(Bytes.unb64(it)) }
    }.getOrNull()

    private fun tighten(f: File) {
        runCatching {
            if (posix) Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------"))
            else {
                f.setReadable(false, false); f.setReadable(true, true)
                f.setWritable(false, false); f.setWritable(true, true)
                f.setExecutable(false, false)
            }
        }
    }
}
