package io.localsync.crypto

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object Bytes {
    val random = SecureRandom()
    fun rnd(n: Int) = ByteArray(n).also(random::nextBytes)
    fun b64(v: ByteArray): String = Base64.getEncoder().encodeToString(v)
    fun unb64(v: String): ByteArray = Base64.getDecoder().decode(v)
    fun hex(v: ByteArray) = v.joinToString("") { "%02x".format(it) }
    fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        parts.forEach { update(it) }; digest()
    }
    fun utf8(s: String) = s.toByteArray(Charsets.UTF_8)
    fun constEq(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)
}

/** HKDF-SHA256（RFC 5869） */
object Hkdf {
    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int = 32): ByteArray {
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < len) {
            t = hmac(prk, t + info + byteArrayOf(i.toByte()))
            out.write(t); i++
        }
        return out.toByteArray().copyOf(len)
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
}

class DeviceIdentity(val keyPair: KeyPair) {
    val publicEncoded: ByteArray get() = keyPair.public.encoded
    val publicB64: String get() = Bytes.b64(publicEncoded)
    val fingerprint: String get() = fingerprintOf(publicEncoded)

    fun agree(peerPublic: ByteArray): ByteArray = ecdh(keyPair.private, decodePublic(peerPublic))

    fun exportPrivate(): String = Bytes.b64(keyPair.private.encoded)

    companion object {
        fun generate(): DeviceIdentity = DeviceIdentity(newKeyPair())

        fun import(privB64: String, pubB64: String): DeviceIdentity {
            val kf = KeyFactory.getInstance("EC")
            val priv = kf.generatePrivate(PKCS8EncodedKeySpec(Bytes.unb64(privB64)))
            val pub = kf.generatePublic(X509EncodedKeySpec(Bytes.unb64(pubB64)))
            return DeviceIdentity(KeyPair(pub, priv))
        }

        fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), Bytes.random)
        }.generateKeyPair()

        fun decodePublic(enc: ByteArray): PublicKey =
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(enc))

        fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray =
            KeyAgreement.getInstance("ECDH").apply { init(priv); doPhase(pub, true) }.generateSecret()

        fun fingerprintOf(pub: ByteArray): String = Bytes.hex(Bytes.sha256(pub).copyOf(8))
    }
}

object Keys {
    fun pairKey(me: DeviceIdentity, myId: String, peerPub: ByteArray, peerId: String): ByteArray {
        val ids = listOf(myId, peerId).sorted().joinToString("|")
        return Hkdf.derive(me.agree(peerPub), Bytes.utf8("localsync-pair-v1|$ids"), Bytes.utf8("pair-key"))
    }

    private val groupCache = object : LinkedHashMap<String, ByteArray>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?) = size > 8
    }

    fun groupKey(password: String, group: String = "default"): ByteArray {
        require(password.isNotEmpty()) { "group password must not be empty" }
        val ck = Bytes.hex(Bytes.sha256(Bytes.utf8("$group\u0000$password")))
        synchronized(groupCache) { groupCache[ck]?.let { return it } }
        val spec = PBEKeySpec(password.toCharArray(), Bytes.utf8("localsync-group-v1|$group"), 150_000, 256)
        val k = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } catch (e: Exception) {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        synchronized(groupCache) { groupCache[ck] = k }
        return k
    }

    fun quickSendKey(dh1: ByteArray, dh2: ByteArray, ephPub: ByteArray): ByteArray =
        Hkdf.derive(dh1 + dh2, Bytes.sha256(ephPub), Bytes.utf8("localsync-quicksend-v1"))
}
