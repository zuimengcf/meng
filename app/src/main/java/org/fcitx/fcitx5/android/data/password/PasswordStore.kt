/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.password
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.utils.appContext
import java.security.KeyStore
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 密码库加密存储（AndroidKeyStore + AES/GCM）。
 *
 * 【为什么不直接存 SharedPreferences】密码是这台机器上最不该明文落盘的东西。
 * 复用 [org.fcitx.fcitx5.android.data.clipboard.ClipboardSyncSettings] 那套模型：
 * 密钥在 AndroidKeyStore 里（不进备份、不随 APK 走），密文放私有 prefs。
 * 每条记录用「条目 id」当 AAD，密文被搬到别的条目上会解密失败。
 */
@Serializable
data class PasswordEntry(
    val id: String,
    /** 站点 / 应用名（用户自填；输入法拿不到域名） */
    val site: String = "",
    /** 用户名 / 邮箱 / 手机号 */
    val username: String = "",
    /** 密码 */
    val password: String = "",
    /** 备注 */
    val note: String = ""
)

object PasswordStore {
    private const val PREFS = "password_vault_secure"
    private const val KEY_ALIAS = "meng-password-vault-v1"
    private const val ENTRIES_KEY = "entries"
    private val keyLock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val listSerializer = ListSerializer(PasswordEntry.serializer())

    private fun prefs(context: Context = appContext) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(): SecretKey = synchronized(keyLock) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
            )
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(false)
                    .build()
            )
            generator.generateKey()
        }
    }

    private fun encrypt(value: String, aad: String): String = synchronized(keyLock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
        Base64.encodeToString(
            cipher.iv + cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8)),
            Base64.NO_WRAP
        )
    }

    private fun decrypt(value: String, aad: String): String? = synchronized(keyLock) {
        runCatching {
            val bytes = Base64.decode(value, Base64.NO_WRAP)
            require(bytes.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            cipher.updateAAD(aad.toByteArray(StandardCharsets.UTF_8))
            String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    /** 读出全部条目；解不开（换机 / 数据被搬走）就返回空表，不抛异常。 */
    fun list(): List<PasswordEntry> {
        val raw = prefs().getString(ENTRIES_KEY, null) ?: return emptyList()
        val plain = decrypt(raw, ENTRIES_KEY) ?: return emptyList()
        return runCatching { json.decodeFromString(listSerializer, plain) }.getOrDefault(emptyList())
    }

    /** 写回全部条目（整表重写：条目数量少，这样最省心）。 */
    fun save(entries: List<PasswordEntry>) {
        val plain = json.encodeToString(listSerializer, entries)
        prefs().edit().putString(ENTRIES_KEY, encrypt(plain, ENTRIES_KEY)).apply()
    }

    fun add(entry: PasswordEntry) {
        save(list() + entry)
    }

    fun update(entry: PasswordEntry) {
        save(list().map { if (it.id == entry.id) entry else it })
    }

    fun remove(id: String) {
        save(list().filterNot { it.id == id })
    }

    /** 按站点/用户名模糊匹配（官方 Autofill 匹配的简化版：只对用户输入做子串匹配）。 */
    fun search(site: String): List<PasswordEntry> {
        if (site.isBlank()) return emptyList()
        val q = site.trim().lowercase()
        return list().filter {
            it.site.lowercase().contains(q) || it.username.lowercase().contains(q)
        }
    }

    /**
     * 按「网页域名 / 应用包名」挑出候选条目（系统自动填充与输入法内部填充共用）。
     *
     * 【为什么不能沿用 `site.contains(packageName)`】包名是 com.taobao.taobao 这种
     * 整串，而用户填的 site 是「淘宝」「taobao.com」——整串包含几乎永远不成立，
     * 老实现等于「匹配不到就列全部」。这里改成打分的近似匹配：
     *
     *   域名侧：存档站名 == host / 互为后缀（m.taobao.com 与 taobao.com）→ 高分；
     *           互相包含（长度 >=3）→ 中分。
     *   包名侧：按 '.' 切词，任一词（长度 >=3）出现在站名里 → 中分；
     *           反过来站名出现在词里 → 略低分。
     *
     * 命中（score > 0）的按分数降序返回；一个都没命中的时候把整库按站名序
     * 返回（调用方只取前几条）——「没认出来」时列出来让用户自己选，
     * 比什么都不给好。空库返回空表。
     */
    fun match(webDomain: String?, packageName: String?): List<PasswordEntry> {
        val all = list()
        if (all.isEmpty()) return emptyList()
        val host = normalizeHost(webDomain)
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        val tokens = pkg.split('.').filter { it.length >= 3 && it !in PKG_NOISE }
        val scored = all.map { e ->
            e to scoreEntry(e, host, pkg, tokens)
        }
        val hit = scored.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<PasswordEntry, Int>> { it.second }
                .thenBy { it.first.site.lowercase() })
            .map { it.first }
        return hit.ifEmpty { all.sortedBy { it.site.lowercase() } }
    }

    /** 域名归一：小写、去 www.、去端口、去路径 */ 
    private fun normalizeHost(webDomain: String?): String {
        val d = webDomain?.trim()?.lowercase().orEmpty()
        if (d.isEmpty()) return ""
        return d.substringBefore('/').substringBefore(':').removePrefix("www.")
    }

    private fun scoreEntry(e: PasswordEntry, host: String, pkg: String, tokens: List<String>): Int {
        val site = e.site.trim().lowercase()
        if (site.isEmpty()) return 0
        var score = 0
        if (host.isNotEmpty()) {
            if (site == host) score = maxOf(score, 100)
            else if (host.endsWith("." + site) || site.endsWith("." + host)) score = maxOf(score, 90)
            else if (site.length >= 3 && host.contains(site)) score = maxOf(score, 70)
            else if (host.length >= 3 && site.contains(host)) score = maxOf(score, 65)
        }
        if (pkg.isNotEmpty()) {
            if (site == pkg) score = maxOf(score, 100)
        }
        for (t in tokens) {
            if (site.contains(t)) score = maxOf(score, 60)
            else if (site.length >= 3 && t.contains(site)) score = maxOf(score, 55)
            // 用户拿中文店名当 site：包名认不出，用户名里的邮箱域名能兜一部分
            val mail = e.username.substringAfter('@', "").lowercase()
            if (mail.isNotEmpty()) {
                val mailHost = normalizeHost(mail)
                if (mailHost == host && host.isNotEmpty()) score = maxOf(score, 80)
                else if (mailHost.isNotEmpty() && tokens.any { mailHost.contains(it) }) {
                    score = maxOf(score, 50)
                }
            }
        }
        return score
    }

    /** 包名里的噪声词：com / android / app / mobile / cn 这些做不了区分，不参与匹配 */
    private val PKG_NOISE = setOf("com", "org", "net", "android", "app", "apps", "mobile", "client", "cn")
}
