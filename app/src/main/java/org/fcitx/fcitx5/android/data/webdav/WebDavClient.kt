/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.webdav

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 极简 WebDAV 客户端：只实现云同步用得到的四个动词 ——
 * PUT（上传）、GET（下载）、MKCOL（建目录）、PROPFIND（存在性/列目录）。
 *
 * Basic 认证（用户名 + 应用密码，坚果云等网盘走这条路）；
 * 服务器地址、账号都由 [WebDavConfig] 提供，本类不做任何持久化。
 */
class WebDavClient(
    private val baseUrl: String,
    private val username: String,
    private val password: String,
) {
    /** 服务器根 URL（末尾无斜杠）。 */
    private val root: String = baseUrl.trimEnd('/')

    private fun auth(): String =
        java.util.Base64.getEncoder()
            .encodeToString("$username:$password".toByteArray(java.nio.charset.StandardCharsets.UTF_8))

    /** 转义 URL 路径段（空格/中文/特殊字符）。 */
    private fun encodedPath(path: String): String =
        path.trim('/').split('/').filter { it.isNotEmpty() }
            .joinToString("/") { segment ->
                java.net.URLEncoder.encode(segment, "UTF-8")
                    .replace("+", "%20")
                    .replace("%2F", "/")
            }

    /**
     * 设置任意 HTTP 动词。
     *
     * 为什么不能直接 `c.requestMethod = "PROPFIND"`：
     * `java.net.HttpURLConnection.setRequestMethod` 硬编码了白名单
     * `[OPTIONS, GET, HEAD, POST, PUT, DELETE, TRACE]`，WebDAV 的 PROPFIND/MKCOL
     * 会在**本地**就抛 `ProtocolException: Expected one of [...] but was PROPFIND`
     * （请求根本没发出去，跟服务器无关）。
     *
     * 绕法：`HttpURLConnection` 的 `protected String method` 字段才是真正发请求时
     * 用的动词，直接写它即可跳过白名单校验。
     */
    private fun setMethod(c: HttpURLConnection, method: String) {
        try {
            c.requestMethod = method
        } catch (e: java.net.ProtocolException) {
            try {
                val f = HttpURLConnection::class.java.getDeclaredField("method")
                f.isAccessible = true
                f.set(c, method)
            } catch (t: Throwable) {
                throw e
            }
        }
    }

    private fun open(method: String, path: String, len: Int = -1): HttpURLConnection {
        val url = URL("$root/${encodedPath(path)}")
        val c = url.openConnection() as HttpURLConnection
        setMethod(c, method)
        c.setRequestProperty("Authorization", "Basic ${auth()}")
        if (len >= 0) { c.doOutput = true; c.setFixedLengthStreamingMode(len) }
        c.connectTimeout = 15_000
        c.readTimeout = 60_000
        return c
    }

    /** 上传字节。返回 null 表示成功，否则是 HTTP 状态码。 */
    fun put(path: String, data: ByteArray): Int? {
        val c = open("PUT", path, data.size)
        return try {
            c.outputStream.use { it.write(data) }
            val code = c.responseCode
            if (code in 200..299 || code == 201 || code == 204) null else code
        } finally { c.disconnect() }
    }

    /** 下载字节；不存在返回 null。注意：整包 100MB+ 时请用 [readTo]。 */
    fun get(path: String): ByteArray? {
        val c = open("GET", path)
        return try {
            if (c.responseCode == 404) return null
            if (c.responseCode !in 200..299) error("GET $path -> ${c.responseCode}")
            c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    /**
     * 流式下载：把响应体交给 [sink] 消费。不存在返回 null。
     * 全程不把整包读进内存（备份包 100MB+，readBytes 会 OOM）。
     */
    fun readTo(path: String, sink: (java.io.InputStream) -> Unit): Boolean {
        val c = open("GET", path)
        try {
            if (c.responseCode == 404) return false
            if (c.responseCode !in 200..299) error("GET $path -> ${c.responseCode}")
            c.inputStream.use { sink(it) }
            return true
        } finally { c.disconnect() }
    }

    /** 流式上传一个文件（按文件长度做 chunked-free fixed length）。返回 null 表示成功。 */
    fun putFile(path: String, file: File): Int? {
        val len = file.length().toInt()
        val c = open("PUT", path, len)
        return try {
            c.outputStream.use { out -> file.inputStream().use { it.copyTo(out, 64 * 1024) } }
            val code = c.responseCode
            if (code in 200..299) null else code
        } finally { c.disconnect() }
    }

    /** 递归建目录（对已存在的目录 WebDAV 约定返回 405，按成功处理）。 */
    fun mkdirs(path: String): Int? {
        var cur = ""
        for (seg in path.trim('/').split('/').filter { it.isNotEmpty() }) {
            cur += "/$seg"
            val c = open("MKCOL", cur)
            try {
                val code = c.responseCode
                if (code !in 200..299 && code != 405 && code != 301) return code
            } finally { c.disconnect() }
        }
        return null
    }

    /** 目录是否存在（PROPFIND Depth:0）。 */
    fun exists(path: String): Boolean {
        val c = open("PROPFIND", path)
        return try {
            c.setRequestProperty("Depth", "0")
            c.responseCode in 200..299
        } finally { c.disconnect() }
    }

    /** 删除文件/目录。返回 null 表示成功，否则是 HTTP 状态码。 */
    fun delete(path: String): Int? {
        val c = open("DELETE", path)
        return try {
            val code = c.responseCode
            if (code in 200..299 || code == 404) null else code
        } finally { c.disconnect() }
    }

    /**
     * 列一级目录（PROPFIND Depth:1），返回子项名字列表。
     * 解析用正则提 `<href>`（各服务器命名空间前缀不一，正则最省事且够用）。
     */
    fun listDir(path: String): List<String> {
        val c = open("PROPFIND", path)
        return try {
            c.setRequestProperty("Depth", "1")
            if (c.responseCode == 404) return emptyList()
            require(c.responseCode in 200..299) { "PROPFIND $path -> ${c.responseCode}" }
            val body = c.inputStream.use { it.readBytes().toString(java.nio.charset.StandardCharsets.UTF_8) }
            val parent = encodedPath(path)
            Regex("<(?:[A-Za-z0-9]+:)?href>\\s*(.*?)\\s*</(?:[A-Za-z0-9]+:)?href>",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                .findAll(body)
                .mapNotNull { m ->
                    val href = m.groupValues[1]
                        .replace(Regex("<!\\[CDATA\\[(.*)]]>"), "$1").trim()
                    // 服务器可能返回完整 URL 或相对路径，统一取路径部分
                    val pathOnly = runCatching { java.net.URI(href).path }.getOrDefault(href)
                    val decoded = java.net.URLDecoder.decode(pathOnly, "UTF-8")
                    val norm = "/" + decoded.trim('/')
                    val parentNorm = "/" + parent.trim('/')
                    if (!norm.startsWith("$parentNorm/")) return@mapNotNull null
                    val rest = norm.removePrefix("$parentNorm/")
                    if (rest.isBlank() || '/' in rest) null else rest
                }
                .toList()
        } finally { c.disconnect() }
    }

    /** 确保远程目录树存在（幂等）。 */
    fun ensureDir(path: String) { mkdirs(path)?.let { error("MKCOL $path -> $it") } }

    /** 把 HTTP 错误码翻译成人话（测试连接时直接展示给用户）。 */
    private fun describe(code: Int, message: String?): String {
        val hint = when (code) {
            401 -> "账号或应用密码不对"
            403 -> "没有权限（检查账号是否开通 WebDAV / 应用密码权限）"
            404 -> "路径不存在（服务器地址可能要带 /dav/ 之类的前缀）"
            405 -> "方法不允许（这个地址可能不是 WebDAV 服务）"
            409 -> "父目录不存在"
            507 -> "服务器空间不足"
            else -> ""
        }
        val m = message?.takeIf { it.isNotBlank() } ?: ""
        return buildString {
            append("HTTP ").append(code)
            if (m.isNotEmpty()) append(" ").append(m)
            if (hint.isNotEmpty()) append(" —— ").append(hint)
        }
    }

    /** 连通性测试：PROPFIND 根目录。失败时 Result 里带可读原因（含状态码/异常消息）。 */
    fun ping(): Result<Unit> = runCatching {
        val c = open("PROPFIND", "")
        try {
            c.setRequestProperty("Depth", "0")
            val code = c.responseCode
            if (code !in 200..299) error(describe(code, c.responseMessage))
        } finally { c.disconnect() }
    }

    companion object {
        /** 用一份现填的账号密码测试连接（保存前先试）。 */
        fun test(baseUrl: String, username: String, password: String): Result<Unit> =
            runCatching {
                WebDavClient(baseUrl.trim().trimEnd('/'), username.trim(), password).ping().getOrThrow()
            }

        /** 从服务器地址推断账号（仅 UI 显示用）。 */
        fun accountLabel(baseUrl: String): String =
            runCatching { URL(baseUrl).host }.getOrDefault(baseUrl)
    }
}

/** 服务器配置（存 prefs 明文？不——账号地址不敏感可明文，密码见下）。 */
data class WebDavConfig(
    val baseUrl: String,
    val username: String,
    /** 应用密码/账号密码：按「用户主密码派生密钥」加密后存 prefs（Keystore 不够——换机要能解）。 */
    val password: CharArray,
) {
    override fun equals(other: Any?) = this === other
    override fun hashCode() = System.identityHashCode(this)
}
