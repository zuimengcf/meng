/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.webdav

import android.content.Context
import org.fcitx.fcitx5.android.utils.appContext

/**
 * WebDAV 云同步的本地配置存取。
 *
 * - 服务器地址 / 账号：明文存 prefs（不敏感，丢了也只是连不上）；
 * - 服务器密码（应用密码）：**用主密码派生的 k_meta 加密后存 prefs**——
 *   不走 AndroidKeyStore，因为换机时要用主密码解出来继续用；
 * - 主密码本身：**永不落盘**，每次上传/恢复时用户输入（或会话内存缓存）。
 *
 * prefs 名 `webdav_sync`（与文档 §三 白名单对齐——注意：**这份 prefs 不进云同步**，
 * 它属于「本机连接配置」，换机要用户重新填）。
 */
object WebDavSyncStore {
    private const val PREFS = "webdav_sync"
    private const val KEY_URL = "server_url"
    private const val KEY_USER = "username"
    private const val KEY_PASS_ENC = "password_enc"   // base64(WebDavCrypto blob, k_meta 派生)
    private const val KEY_AUTO = "auto_backup"
    private const val KEY_KEEP = "keep_versions"

    /** 远端仓库根（相对服务器地址）。 */
    const val REMOTE_ROOT = "meng"
    /** 版本目录数上限（备份语义：留 N 份）。 */
    const val DEFAULT_KEEP_VERSIONS = 7

    private fun prefs(context: Context = appContext) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun serverUrl(context: Context = appContext): String = prefs(context).getString(KEY_URL, "") ?: ""
    fun username(context: Context = appContext): String = prefs(context).getString(KEY_USER, "") ?: ""

    /** 存服务器密码：用主密码派生密钥加密（不落明文）。 */
    fun saveServerPassword(plain: CharArray, masterPassword: CharArray, context: Context = appContext) {
        val enc = WebDavCrypto.encrypt(String(plain).toByteArray(), masterPassword)
        prefs(context).edit()
            .putString(KEY_PASS_ENC, android.util.Base64.encodeToString(enc, android.util.Base64.NO_WRAP))
            .apply()
    }

    /** 读服务器密码（要用主密码解）；未配置/解不开返回 null。 */
    fun serverPassword(masterPassword: CharArray, context: Context = appContext): CharArray? {
        val enc = prefs(context).getString(KEY_PASS_ENC, null) ?: return null
        return runCatching {
            val blob = android.util.Base64.decode(enc, android.util.Base64.NO_WRAP)
            String(WebDavCrypto.decrypt(blob, masterPassword)).toCharArray()
        }.getOrNull()
    }

    fun hasServerPassword(context: Context = appContext): Boolean =
        prefs(context).getString(KEY_PASS_ENC, null)?.isNotBlank() == true

    fun isConfigured(context: Context = appContext): Boolean =
        serverUrl(context).isNotBlank() && username(context).isNotBlank() && hasServerPassword(context)

    fun saveConfig(url: String, user: String, context: Context = appContext) {
        prefs(context).edit().putString(KEY_URL, url.trim()).putString(KEY_USER, user.trim()).apply()
    }

    fun clearAll(context: Context = appContext) { prefs(context).edit().clear().apply() }

    fun autoBackup(context: Context = appContext): Boolean = prefs(context).getBoolean(KEY_AUTO, false)
    fun setAutoBackup(v: Boolean, context: Context = appContext) {
        // 主密码缓存与自动备份开关解耦：关自动备份不清主密码缓存，否则每次操作都要重输
        prefs(context).edit().putBoolean(KEY_AUTO, v).apply()
    }
    fun keepVersions(context: Context = appContext): Int =
        prefs(context).getInt(KEY_KEEP, DEFAULT_KEEP_VERSIONS).coerceAtLeast(1)
    fun setKeepVersions(n: Int, context: Context = appContext) {
        prefs(context).edit().putInt(KEY_KEEP, n.coerceAtLeast(1)).apply()
    }

    // ---- 主密码的 Keystore 缓存（自动备份用） ----
    // 手动备份/恢复时用户现输主密码；自动备份没有用户在场，主密码必须能取到——
    // 用 AndroidKeyStore 加密后存 prefs（设备绑定，换机自动失效，云上只有密文）。
    // 用户在配置页关闭「自动备份」时会顺手清掉这份缓存。
    private const val KEY_MASTER_ENC = "master_password_enc"
    private const val MASTER_KEY_ALIAS = "webdav-auto-backup-key-v1"
    private val masterKeyLock = Any()

    private fun masterKey(): javax.crypto.SecretKey = synchronized(masterKeyLock) {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(MASTER_KEY_ALIAS, null) as? javax.crypto.SecretKey) ?: run {
            val generator = javax.crypto.KeyGenerator.getInstance(
                android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(android.security.keystore.KeyGenParameterSpec.Builder(
                MASTER_KEY_ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(false).build())
            generator.generateKey()
        }
    }

    /** 开启自动备份时调用：主密码用 Keystore 加密缓存（设备绑定）。 */
    fun cacheMasterPasswordForAuto(master: CharArray, context: Context = appContext) {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, masterKey())
        val blob = cipher.iv + cipher.doFinal(String(master).toByteArray(Charsets.UTF_8))
        prefs(context).edit()
            .putString(KEY_MASTER_ENC, android.util.Base64.encodeToString(blob, android.util.Base64.NO_WRAP))
            .apply()
    }

    /** 自动备份时取主密码（Keystore 解密）；没缓存/解不开返回 null。 */
    fun cachedMasterPassword(context: Context = appContext): CharArray? {
        val enc = prefs(context).getString(KEY_MASTER_ENC, null) ?: return null
        return runCatching {
            val blob = android.util.Base64.decode(enc, android.util.Base64.NO_WRAP)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, masterKey(),
                javax.crypto.spec.GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            String(cipher.doFinal(blob.copyOfRange(12, blob.size))).toCharArray()
        }.getOrNull()
    }

    private fun clearCachedMaster(context: Context = appContext) {
        prefs(context).edit().remove(KEY_MASTER_ENC).apply()
    }

    /** 组装客户端（需要主密码来解服务器密码）。 */
    fun client(masterPassword: CharArray, context: Context = appContext): WebDavClient? {
        val pass = serverPassword(masterPassword, context) ?: return null
        return WebDavClient(serverUrl(context), username(context), String(pass))
    }
}
