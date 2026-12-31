/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.webdav

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * WebDAV 云同步的云端层加密（见 notes/2026-12-31-WebDAV云同步-数据提名.md §四）。
 *
 * 密钥链：**用户主密码** → PBKDF2-HMAC-SHA256（≥210k 迭代 + 随机盐）→ 32B 主密钥
 * → HKDF-SHA256 派生子密钥：
 *  - `k_content`：文件内容（AES-256-GCM，随机 96bit nonce）
 *  - `k_name`：路径混淆（HMAC-SHA256，可选）
 *  - `k_meta`：清单/版本号
 *
 * 与本机层（AndroidKeyStore）完全独立：主密码不落盘、不进 prefs，
 * 只在调用方持有；密文里带盐，换主密码 = 换一套密文。
 */
object WebDavCrypto {
    /** 密文格式魔数 + 版本：`MENGWDB1`。 */
    val MAGIC = "MENGWDB1".toByteArray(StandardCharsets.US_ASCII)
    private const val PBKDF2_ITERATIONS = 210_000
    private const val SALT_LEN = 16
    private const val NONCE_LEN = 12
    private const val KEY_LEN = 32
    private const val TAG_BITS = 128

    private val random = SecureRandom()

    /** HKDF-SHA256 extract + expand（RFC 5869）。 */
    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: String, len: Int = KEY_LEN): ByteArray {
        val prk = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        }.doFinal(ikm)
        return Mac.getInstance("HmacSHA256").let { mac ->
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            var t = ByteArray(0)
            var okm = ByteArray(0)
            var counter = 1
            while (okm.size < len) {
                mac.reset()
                mac.update(t); mac.update(info.toByteArray(StandardCharsets.UTF_8)); mac.update(counter.toByte())
                t = mac.doFinal()
                okm += t
                counter++
            }
            okm.copyOf(len)
        }
    }

    private fun deriveKeys(password: CharArray, salt: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password, salt, PBKDF2_ITERATIONS, KEY_LEN * 8)
        val master = factory.generateSecret(spec).encoded
        return Triple(
            hkdf(master, salt, "meng/webdav/k_content"),
            hkdf(master, salt, "meng/webdav/k_name"),
            hkdf(master, salt, "meng/webdav/k_meta"),
        )
    }
    /** 加密任意字节：输出 = magic(8) + salt(16) + nonce(12) + ciphertext(tag 128bit)。 */
    fun encrypt(plain: ByteArray, password: CharArray): ByteArray {
        val salt = ByteArray(SALT_LEN).also(random::nextBytes)
        val nonce = ByteArray(NONCE_LEN).also(random::nextBytes)
        val (kContent, _, _) = deriveKeys(password, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kContent, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(MAGIC)
        val ct = cipher.doFinal(plain)
        return MAGIC + salt + nonce + ct
    }

    /**
     * 流式格式（v2）魔数：`MENGWDB2`。
     *
     * 【为什么不能再沿用单段 GCM 的流式写法】Android 的 AES/GCM `Cipher` 是
     * **攒到最后才吐密文**的：`update()` 只进不出，全部明文都压在 Cipher 内部，
     * `doFinal()` 才一次性输出——于是 `CipherOutputStream` 看似「流式」，
     * 实际还是在内存里攒了 100MB+，直接 OOM。所以流式必须**分块**：
     * 每块单独 GCM（独立 nonce），内存只占一块大小。
     */
    val MAGIC_STREAM = "MENGWDB2".toByteArray(StandardCharsets.US_ASCII)
    private const val CHUNK_SIZE = 512 * 1024

    /** 第 i 块的 nonce：基础 nonce 末 4 字节与 i 异或（各块 nonce 互不相同）。 */
    private fun chunkNonce(base: ByteArray, i: Int): ByteArray {
        val n = base.copyOf()
        val v = i.toInt()
        n[n.size - 4] = (n[n.size - 4].toInt() xor (v ushr 24 and 0xff)).toByte()
        n[n.size - 3] = (n[n.size - 3].toInt() xor (v ushr 16 and 0xff)).toByte()
        n[n.size - 2] = (n[n.size - 2].toInt() xor (v ushr 8 and 0xff)).toByte()
        n[n.size - 1] = (n[n.size - 1].toInt() xor (v and 0xff)).toByte()
        return n
    }

    private fun writeIntLe(out: java.io.OutputStream, v: Int) {
        out.write(v and 0xff); out.write(v ushr 8 and 0xff); out.write(v ushr 16 and 0xff); out.write(v ushr 24 and 0xff)
    }

    private fun readIntLe(input: java.io.InputStream): Int {
        val b = ByteArray(4)
        var got = 0
        while (got < 4) {
            val n = input.read(b, got, 4 - got)
            require(n > 0) { "webdav stream truncated" }
            got += n
        }
        return (b[0].toInt() and 0xff) or ((b[1].toInt() and 0xff) shl 8) or
            ((b[2].toInt() and 0xff) shl 16) or ((b[3].toInt() and 0xff) shl 24)
    }

    /**
     * 分块流式加密：内存里只有一块（512KB）的副本。
     * 格式：`MENGWDB2` + salt(16) + nonce(12) + 若干 [len:int32le][GCM 密文块] + 结束标记 -1。
     * **不关闭 [output]**（调用方自己 use）。
     */
    fun encryptStream(input: java.io.InputStream, output: java.io.OutputStream, password: CharArray) {
        val salt = ByteArray(SALT_LEN).also(random::nextBytes)
        val nonce = ByteArray(NONCE_LEN).also(random::nextBytes)
        val (kContent, _, _) = deriveKeys(password, salt)
        output.write(MAGIC_STREAM); output.write(salt); output.write(nonce)
        val key = SecretKeySpec(kContent, "AES")
        val buf = ByteArray(CHUNK_SIZE)
        var idx = 0
        while (true) {
            val n = readUpTo(input, buf)
            if (n <= 0) break
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, chunkNonce(nonce, idx)))
            cipher.updateAAD(MAGIC_STREAM)
            val ct = cipher.doFinal(buf, 0, n)
            writeIntLe(output, ct.size)
            output.write(ct)
            idx++
        }
        writeIntLe(output, -1)
        output.flush()
    }

    /** 读满 [buf]（允许短读，返回 0 = EOF）。 */
    private fun readUpTo(input: java.io.InputStream, buf: ByteArray): Int {
        var got = 0
        while (got < buf.size) {
            val n = input.read(buf, got, buf.size - got)
            if (n < 0) break
            got += n
        }
        return got
    }

    /** 分块流式解密：读 [encryptStream] 的输出，明文写到 [output]。查 tag，坏块/错密码抛异常。 */
    fun decryptStream(input: java.io.InputStream, output: java.io.OutputStream, password: CharArray) {
        val head = ByteArray(MAGIC_STREAM.size + SALT_LEN + NONCE_LEN)
        var got = 0
        while (got < head.size) {
            val n = input.read(head, got, head.size - got)
            require(n > 0) { "webdav blob too small" }
            got += n
        }
        require(head.copyOfRange(0, MAGIC_STREAM.size).contentEquals(MAGIC_STREAM)) { "not a meng webdav blob" }
        var off = MAGIC_STREAM.size
        val salt = head.copyOfRange(off, off + SALT_LEN); off += SALT_LEN
        val nonce = head.copyOfRange(off, off + NONCE_LEN)
        val (kContent, _, _) = deriveKeys(password, salt)
        val key = SecretKeySpec(kContent, "AES")
        var idx = 0
        while (true) {
            val len = readIntLe(input)
            if (len < 0) break
            require(len in 0..(CHUNK_SIZE + 64)) { "webdav chunk too large: $len" }
            val ct = ByteArray(len)
            var r = 0
            while (r < len) {
                val n = input.read(ct, r, len - r)
                require(n > 0) { "webdav stream truncated" }
                r += n
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, chunkNonce(nonce, idx)))
            cipher.updateAAD(MAGIC_STREAM)
            output.write(cipher.doFinal(ct))
            idx++
        }
        output.flush()
    }


    /** 解密 [encrypt] 的输出；密码错 / 密文损坏抛异常。 */
    fun decrypt(blob: ByteArray, password: CharArray): ByteArray {
        require(blob.size > MAGIC.size + SALT_LEN + NONCE_LEN + 16) { "webdav blob too small" }
        require(blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "not a meng webdav blob" }
        var off = MAGIC.size
        val salt = blob.copyOfRange(off, off + SALT_LEN); off += SALT_LEN
        val nonce = blob.copyOfRange(off, off + NONCE_LEN); off += NONCE_LEN
        val ct = blob.copyOfRange(off, blob.size)
        val (kContent, _, _) = deriveKeys(password, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(kContent, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(MAGIC)
        return cipher.doFinal(ct)
    }

    /** 路径混淆：HMAC-SHA256(k_name, path) 的 hex。主密码不变时同路径恒定同名。 */
    fun obfuscatePath(path: String, password: CharArray, salt: ByteArray): String {
        val (_, kName, _) = deriveKeys(password, salt)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(kName, "HmacSHA256"))
        return mac.doFinal(path.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** 指纹（校验/去重用）：SHA-256 hex。 */
    fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
}
