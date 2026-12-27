package io.localsync.crypto

import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class EnvelopeHeader(
    val v: Int = Envelope.VERSION,
    val dir: String = Envelope.REQUEST,
    val path: String = "",
    val rid: String = "",
    val from: String = "",
    val to: String = "",
    val at: Long = 0,
    val kid: String = "pair",
    val n: String = "",
    val eph: String? = null,
    val idk: String? = null,
    val enc: String? = null,
    val ae: String? = null
)

class EnvelopeException(val code: Int, msg: String) : Exception(msg)

object Envelope {
    const val VERSION = 1
    const val REQUEST = "req"
    const val RESPONSE = "resp"
    const val MAX_SKEW_MS = 5 * 60_000L
    private val MAGIC = byteArrayOf('L'.code.toByte(), 'S'.code.toByte(), 'E'.code.toByte(), '1'.code.toByte())
    private val gson = Gson()

    fun seal(key: ByteArray, header: EnvelopeHeader, plaintext: ByteArray, compress: Boolean = false): ByteArray {
        require(key.size == 32) { "key must be 32 bytes" }
        val nonce = Bytes.rnd(12)
        var body = plaintext
        var enc: String? = null
        if (compress && plaintext.size >= Compression.MIN_SIZE) {
            val gz = Compression.gzip(plaintext)
            if (gz.size < plaintext.size - plaintext.size / 10) { body = gz; enc = Compression.GZIP }
        }
        val h = header.copy(n = Bytes.b64(nonce), enc = enc)
        val hb = Bytes.utf8(gson.toJson(h))
        require(hb.size < 65536)
        val prefix = ByteArrayOutputStream().apply {
            write(MAGIC); write(hb.size ushr 8); write(hb.size and 0xff); write(hb)
        }.toByteArray()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(prefix)
        return prefix + c.doFinal(body)
    }

    fun peek(data: ByteArray): EnvelopeHeader {
        if (data.size < 6 || !data.copyOf(4).contentEquals(MAGIC)) throw EnvelopeException(400, "not an envelope")
        val len = ((data[4].toInt() and 0xff) shl 8) or (data[5].toInt() and 0xff)
        if (data.size < 6 + len + 16) throw EnvelopeException(400, "truncated envelope")
        val h = runCatching { gson.fromJson(String(data, 6, len, Charsets.UTF_8), EnvelopeHeader::class.java) }
            .getOrNull() ?: throw EnvelopeException(400, "bad envelope header")
        if (h.v != VERSION) throw EnvelopeException(409, "unsupported envelope version ${h.v}")
        return h
    }

    fun open(
        key: ByteArray, data: ByteArray, now: Long,
        expectDir: String, expectPath: String, expectTo: String,
        expectRid: String? = null, expectFrom: String? = null,
        maxPlain: Int = Compression.MAX_PLAIN
    ): Pair<EnvelopeHeader, ByteArray> {
        val h = peek(data)
        if (h.dir != expectDir) throw EnvelopeException(400, "unexpected direction")
        if (h.path != expectPath) throw EnvelopeException(400, "path mismatch")
        if (h.to != expectTo) throw EnvelopeException(400, "not addressed to this device")
        if (expectRid != null && h.rid != expectRid) throw EnvelopeException(400, "requestId mismatch")
        if (expectFrom != null && h.from != expectFrom) throw EnvelopeException(400, "unexpected sender")
        if (h.rid.isBlank() || h.from.isBlank()) throw EnvelopeException(400, "missing identity")
        if (Math.abs(now - h.at) > MAX_SKEW_MS) throw EnvelopeException(401, "envelope expired or clock skew")
        val len = ((data[4].toInt() and 0xff) shl 8) or (data[5].toInt() and 0xff)
        val nonce = runCatching { Bytes.unb64(h.n) }.getOrNull()
        if (nonce == null || nonce.size != 12) throw EnvelopeException(400, "bad nonce")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(data, 0, 6 + len)
        val pt = try {
            c.doFinal(data, 6 + len, data.size - 6 - len)
        } catch (e: Exception) {
            throw EnvelopeException(401, "authentication failed")
        }
        return h to when (h.enc) {
            null, "", "none" -> pt
            Compression.GZIP -> Compression.gunzip(pt, maxPlain)
            else -> throw EnvelopeException(415, "unsupported encoding ${h.enc}")
        }
    }
}

class ReplayCache(private val windowMs: Long = 2 * Envelope.MAX_SKEW_MS, private val maxEntries: Int = 100_000) {
    private val seen = LinkedHashMap<String, Long>()

    @Synchronized
    fun check(from: String, rid: String, now: Long): Boolean {
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value < now && seen.size > 0) it.remove() else break
        }
        if (seen.size >= maxEntries) return false
        val k = "$from\u0000$rid"
        if (seen.containsKey(k)) return false
        seen[k] = now + windowMs
        return true
    }
}

interface KeyRing {
    fun keyFor(peerId: String, kid: String): ByteArray?

    fun kidFor(peerId: String): String? = when {
        keyFor(peerId, "pair") != null -> "pair"
        keyFor(peerId, "group") != null -> "group"
        else -> null
    }
}

class SimpleKeyRing(
    private val me: DeviceIdentity,
    private val myId: String,
    groupPassword: String? = null,
    private val group: String = "default"
) : KeyRing {
    private val peers = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    private val pairKeys = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    @Volatile
    private var groupKey: ByteArray? = groupPassword?.let {
        require(it.isNotEmpty()) { "group password must not be empty" }
        Keys.groupKey(it, group)
    }

    fun setGroupPassword(pw: String?) {
        require(pw == null || pw.isNotEmpty()) { "group password must not be empty" }
        groupKey = pw?.let { Keys.groupKey(it, group) }
    }

    fun trust(peerId: String, peerPub: ByteArray) {
        peers[peerId] = peerPub
        pairKeys[peerId] = Keys.pairKey(me, myId, peerPub, peerId)
    }

    fun untrust(peerId: String) {
        peers.remove(peerId); pairKeys.remove(peerId)
    }

    fun trusted(): Map<String, ByteArray> = HashMap(peers)

    override fun keyFor(peerId: String, kid: String): ByteArray? = when (kid) {
        "pair" -> pairKeys[peerId]
        "group" -> groupKey
        else -> null
    }
}

object Compression {
    const val GZIP = "gzip"
    const val MIN_SIZE = 512
    const val MAX_PLAIN = 64 * 1024 * 1024

    /** Route suffixes that carry binary frames and must not be gzip-compressed. */
    val BINARY_SUFFIXES = listOf("/files/block", "/files/put", "/send/chunk")

    fun compressible(path: String): Boolean = BINARY_SUFFIXES.none { path.endsWith(it) }

    fun accepts(ae: String?): Boolean = ae?.split(',')?.any { it.trim().equals(GZIP, true) } == true

    fun gzip(data: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream(maxOf(64, data.size / 4))
        java.util.zip.GZIPOutputStream(bos).use { it.write(data) }
        return bos.toByteArray()
    }

    fun gunzip(data: ByteArray, max: Int = MAX_PLAIN): ByteArray {
        val out = ByteArrayOutputStream(maxOf(64, minOf(max, data.size * 4)))
        try {
            java.util.zip.GZIPInputStream(data.inputStream()).use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > max) throw EnvelopeException(413, "decompressed payload too large")
                    out.write(buf, 0, n)
                }
            }
        } catch (e: EnvelopeException) {
            throw e
        } catch (e: Exception) {
            throw EnvelopeException(400, "bad compressed payload")
        }
        return out.toByteArray()
    }
}
