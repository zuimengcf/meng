package io.localsync.util

import io.localsync.crypto.Bytes
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

object AtomicFiles {
    const val MAGIC = "#localsync1"
    private const val TMP_TAG = ".tmp-"

    fun writeAtomically(file: File, content: String) {
        val dir = file.absoluteFile.parentFile
        dir.mkdirs()
        val body = content.toByteArray(Charsets.UTF_8)
        val head = "$MAGIC ${checksum(body)}\n".toByteArray(Charsets.UTF_8)
        val tmp = File(dir, file.name + TMP_TAG + Bytes.hex(Bytes.rnd(6)))
        try {
            FileOutputStream(tmp).use { out ->
                out.write(head); out.write(body)
                out.flush()
                runCatching { out.fd.sync() }
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            runCatching { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun readVerified(file: File): String? {
        if (!file.isFile) return null
        val all = file.readBytes()
        if (all.size < MAGIC.length || String(all, 0, MAGIC.length, Charsets.UTF_8) != MAGIC) {
            return String(all, Charsets.UTF_8)
        }
        val nl = all.indexOf('\n'.code.toByte())
        if (nl < 0) throw CorruptStateException("${file.name}: truncated header")
        val head = String(all, 0, nl, Charsets.UTF_8).trim()
        val want = head.substringAfter(' ', "")
        val body = all.copyOfRange(nl + 1, all.size)
        if (want.isEmpty() || checksum(body) != want) throw CorruptStateException("${file.name}: checksum mismatch")
        return String(body, Charsets.UTF_8)
    }

    fun quarantine(file: File, now: Long = System.currentTimeMillis()): File? {
        if (!file.exists()) return null
        val bak = File(file.parentFile, "." + file.name + ".bak-" + now)
        return if (file.renameTo(bak)) bak else { file.delete(); null }
    }

    fun cleanTemps(file: File) {
        file.absoluteFile.parentFile?.listFiles()?.forEach {
            if (it.name.startsWith(file.name + TMP_TAG)) it.delete()
        }
    }

    fun checksum(body: ByteArray): String =
        Bytes.hex(MessageDigest.getInstance("SHA-256").digest(body)).take(16)
}

class CorruptStateException(msg: String) : Exception(msg)
