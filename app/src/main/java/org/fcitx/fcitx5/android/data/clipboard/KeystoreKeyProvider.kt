/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.clipboard

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.localsync.crypto.Bytes
import io.localsync.crypto.DeviceIdentity
import io.localsync.crypto.KeyProvider
import io.localsync.core.SyncStore
import io.localsync.crypto.StoreKeyProvider
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * P2-4：设备身份私钥不再明文落盘。Android Keystore 里生成 AES 主密钥（[MASTER_ALIAS]），
 * 用它把私钥加密包裹后存文件（`clipboard_sync/identity.keystore`），文件即使被拉走也无法单独使用。
 *
 * 迁移：首次 [load] 发现旧明文 `identity.priv`/`identity.pub`（StoreKeyProvider 时代的产物，
 * 留在 [PeerSyncStore] 元数据里）时，读出并重存到 Keystore 载体，然后清掉明文 ——
 * 指纹不变，已有配对关系全部保留。
 */
class KeystoreKeyProvider(private val legacyStore: SyncStore, private val file: File) : KeyProvider {

    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun masterKey(): SecretKey {
        (keyStore.getEntry(MASTER_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(MASTER_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun wrap(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, masterKey())
        val iv = cipher.iv
        return byteArrayOf(iv.size.toByte()) + iv + cipher.doFinal(plain)
    }

    private fun unwrap(blob: ByteArray): ByteArray {
        require(blob.size > 1 + 12) { "identity blob too short" }
        val ivLen = blob[0].toInt() and 0xFF
        require(ivLen in 12..16 && blob.size > 1 + ivLen) { "identity blob corrupted" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(128, blob, 1, ivLen))
        return cipher.doFinal(blob, 1 + ivLen, blob.size - 1 - ivLen)
    }

    override fun load(): DeviceIdentity? {
        readWrapped()?.let { blob ->
            val priv = runCatching { String(unwrap(blob), Charsets.UTF_8) }.getOrNull() ?: return null
            val pub = legacyStore.getMeta(StoreKeyProvider.META_PUB) ?: return null
            return runCatching { DeviceIdentity.import(priv, pub) }.getOrNull()
        }
        // 迁移：旧明文身份（StoreKeyProvider 载体）
        val priv = legacyStore.getMeta(StoreKeyProvider.META_PRIV) ?: return null
        val pub = legacyStore.getMeta(StoreKeyProvider.META_PUB) ?: return null
        val identity = runCatching { DeviceIdentity.import(priv, pub) }.getOrNull() ?: return null
        runCatching { save(identity); legacyStore.transaction { legacyStore.setMeta(StoreKeyProvider.META_PRIV, null) } }
        return identity
    }

    private fun readWrapped(): ByteArray? {
        if (!file.isFile) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    override fun save(identity: DeviceIdentity) {
        file.parentFile?.mkdirs()
        val blob = wrap(identity.exportPrivate().toByteArray(Charsets.UTF_8))
        // 简单原子写：临时文件 + rename
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(blob)
        if (!tmp.renameTo(file)) {
            file.delete(); tmp.renameTo(file)
        }
        // 确保公钥在 legacy store 里可见（exportFingerprint / 配对 UI 可能用到）
        runCatching { legacyStore.transaction { legacyStore.setMeta(StoreKeyProvider.META_PUB, identity.publicB64) } }
    }

    override fun delete() {
        file.delete()
    }

    override fun exportFingerprint(): String? =
        legacyStore.getMeta(StoreKeyProvider.META_PUB)?.let { pub ->
            runCatching { io.localsync.crypto.DeviceIdentity.fingerprintOf(Bytes.unb64(pub)) }.getOrNull()
        }

    override val kind: String = "android-keystore"

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val MASTER_ALIAS = "meng-identity-wrap"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}