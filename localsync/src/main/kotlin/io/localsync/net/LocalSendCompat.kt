package io.localsync.net

import io.localsync.crypto.Bytes
import io.localsync.send.IncomingOffer
import io.localsync.send.ReceivedFile
import io.localsync.send.SendFileMeta
import io.localsync.net.wireGson
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit



data class LocalSendInfo(
    val alias: String = "",
    val version: String = "2.2",
    val deviceModel: String = "",
    val deviceType: String = "mobile", // mobile | desktop | web | headless
    val fingerprint: String = "",
    val port: Int = 0,
    val protocol: String = "http",
    val download: Boolean = false,
    val announce: Boolean = true
)

data class LocalSendFileInfo(
    val id: String = "",
    val fileName: String = "",
    val size: Long = 0,
    val fileType: String = "application/octet-stream",
    val sha256: String? = null,
    val preview: String? = null
)

data class LocalSendPrepareRequest(
    val info: LocalSendInfo = LocalSendInfo(),
    val files: Map<String, LocalSendFileInfo> = emptyMap()
)

data class LocalSendPrepareResponse(
    val sessionId: String = "",
    val files: Map<String, String> = emptyMap() // fileId -> token
)


class LocalSendReceiver(
    private val alias: () -> String,
    private val deviceModel: () -> String,
    private val deviceType: () -> String = { "mobile" },
    private val fingerprint: () -> String,
    private val port: () -> Int,
    private val inbox: () -> File,
    private val decide: ((IncomingOffer, (Boolean) -> Unit) -> Unit)? = null,
    private val silent: () -> Boolean = { false },
    private val confirmTimeoutMs: Long = 60_000,
    private val onReceived: (ReceivedFile) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val onProgress: (String, String, Int, Int, Long, Long) -> Unit = { _, _, _, _, _, _ -> }
) {
    private data class Session(
        val senderName: String, val files: List<LocalSendFileInfo>,
        val targets: List<File>, val tokens: List<String>
    ) {
        @Volatile var accepted: Boolean? = null
        val received = LongArray(files.size)
        val done = BooleanArray(files.size)
        @Volatile var touched: Long = 0
        val finished: Boolean get() = done.all { it }
    }

    private val sessions = ConcurrentHashMap<String, Session>()

    companion object {
        private const val STREAM_BUF = 256 * 1024
    }

    val pathPrefix: String = "/api/localsend/v2/"

    fun canHandle(path: String) = path.startsWith(pathPrefix)

    /**
     * @return RpcResponse
     */
    fun handle(method: String, fullPath: String, body: ByteArray): RpcResponse {
        val path = fullPath.substringBefore('?')
        val query = if (fullPath.contains('?')) fullPath.substringAfter('?') else ""
        return try {
            when (path) {
                "/api/localsend/v2/info" -> {
                    if (method != "GET") return err(405, "GET only")
                    json(LocalSendInfo(alias(), "2.2", deviceModel(), deviceType(), fingerprint(), port()))
                }
                "/api/localsend/v2/register" -> {
                    if (method != "POST") return err(405, "POST only")
                    json(LocalSendInfo(alias(), "2.2", deviceModel(), deviceType(), fingerprint(), port()))
                }
                "/api/localsend/v2/prepare-upload" -> {
                    if (method != "POST") return err(405, "POST only")
                    prepareUpload(body)
                }
                "/api/localsend/v2/upload" -> {
                    if (method != "POST") return err(405, "POST only")
                    upload(query, body)
                }
                "/api/localsend/v2/cancel" -> {
                    if (method != "POST") return err(405, "POST only")
                    cancel(query)
                }
                "/api/localsend/v2/prepare-download" -> {
                    err(501, "download not supported")
                }
                "/api/localsend/v2/download" -> {
                    err(501, "download not supported")
                }
                else -> err(404, "unknown localsend path $path")
            }
        } catch (e: Exception) {
            err(500, e.message ?: e.toString())
        }
    }

    private fun prepareUpload(body: ByteArray): RpcResponse {
        val req = wireGson.fromJson(String(body, Charsets.UTF_8), LocalSendPrepareRequest::class.java)
        if (req.files.isEmpty()) return err(400, "no files")

        val senderAlias = req.info.alias.ifBlank { "LocalSend" }

        val fileInfos = req.files.entries.sortedBy { it.key }.map { (id, f) ->
            if (!safeName(f.fileName)) return err(400, "bad file name")
            f
        }

        val sessionId = UUID.randomUUID().toString()
        val tokens = fileInfos.map { UUID.randomUUID().toString() }
        val dir = inbox().apply { mkdirs() }
        val root = dir.canonicalPath + File.separator
        val targets = fileInfos.map { f ->
            val t = File(dir, f.fileName)
            val base = if (t.canonicalPath.startsWith(root)) t else File(dir, f.fileName)
            uniqueTarget(base)
        }
        val s = Session(senderAlias, fileInfos, targets, tokens).also { it.touched = now() }
        sessions[sessionId] = s

        val metas = fileInfos.map { f -> SendFileMeta(f.fileName, f.size, f.sha256 ?: "") }
        if (!silent() && decide != null) {
            val offer = IncomingOffer(
                senderId = "localsend:" + req.info.fingerprint,
                senderName = senderAlias,
                fingerprint = req.info.fingerprint,
                paired = false, files = metas, offerId = sessionId, kind = "file"
            )
            val latch = java.util.concurrent.CountDownLatch(1)
            var hostError: Throwable? = null
            try {
                decide(offer) { ok -> s.accepted = ok; latch.countDown() }
            } catch (e: Exception) {
                hostError = e
            }
            val decided = hostError == null && latch.await(confirmTimeoutMs, TimeUnit.MILLISECONDS)
            if (hostError != null) { sessions.remove(sessionId); return err(500, hostError!!.message ?: "host error") }
            if (!decided) { sessions.remove(sessionId); return err(408, "confirmation timeout") }
            if (s.accepted != true) { sessions.remove(sessionId); return err(403, "declined") }
        }
        s.accepted = true

        val filesMap = s.files.mapIndexed { i, f -> f.id to s.tokens[i] }.toMap()
        return json(LocalSendPrepareResponse(sessionId, filesMap))
    }

    private fun upload(query: String, body: ByteArray): RpcResponse {
        val params = parseQuery(query)
        val sid = params["sessionId"] ?: return err(400, "missing sessionId")
        val fileId = params["fileId"] ?: return err(400, "missing fileId")
        val token = params["token"] ?: return err(400, "missing token")

        val s = sessions[sid] ?: return err(404, "no session")
        if (s.accepted != true) return err(403, "not accepted")
        val idx = s.files.indexOfFirst { it.id == fileId && s.tokens[s.files.indexOf(it)] == token }
        if (idx < 0) return err(403, "bad token")

        val meta = s.files[idx]
        val target = s.targets[idx]
        target.parentFile?.mkdirs()

        val offset = s.received[idx]
        if (offset + body.size > meta.size) return err(413, "exceeds declared size")

        RandomAccessFile(target, "rw").use { raf ->
            raf.seek(offset)
            raf.write(body)
        }
        s.received[idx] = offset + body.size
        s.touched = now()
        runCatching { onProgress(sid, s.senderName, s.files.size, s.done.count { it }, s.received.sum(), s.files.sumOf { it.size }) }

        if (s.received[idx] >= meta.size) {
            s.done[idx] = true
            runCatching {
                onReceived(ReceivedFile(target, "localsend:" + meta.sha256.orEmpty(), s.senderName, "file", meta.fileName))
            }
            if (s.finished) sessions.remove(sid)
        }
        return RpcResponse(200, ByteArray(0), "application/json")
    }

    private fun cancel(query: String): RpcResponse {
        val sid = parseQuery(query)["sessionId"]
        if (sid != null) sessions.remove(sid)
        return RpcResponse(200, ByteArray(0), "application/json")
    }

    fun handleStream(method: String, fullPath: String, input: java.io.InputStream, contentLength: Long): RpcResponse? {
        if (method != "POST") return null
        val path = fullPath.substringBefore('?')
        if (path != "/api/localsend/v2/upload") return null
        val params = parseQuery(fullPath.substringAfter('?', ""))
        val sid = params["sessionId"] ?: return null
        val fileId = params["fileId"] ?: return null
        val token = params["token"] ?: return null

        val s = sessions[sid] ?: return err(404, "no session")
        if (s.accepted != true) return err(403, "not accepted")
        val idx = s.files.indexOfFirst { it.id == fileId && s.tokens[s.files.indexOf(it)] == token }
        if (idx < 0) return err(403, "bad token")

        val meta = s.files[idx]
        val target = s.targets[idx]
        target.parentFile?.mkdirs()
        if (contentLength > meta.size) return err(413, "exceeds declared size")

        val buf = ByteArray(STREAM_BUF)
        var written = 0L
        RandomAccessFile(target, "rw").use { raf ->
            raf.seek(s.received[idx])
            while (true) {
                val want = if (contentLength >= 0) minOf(buf.size.toLong(), contentLength - written).toInt() else buf.size
                if (contentLength >= 0 && want <= 0) break
                val n = runCatching { input.read(buf, 0, want) }.getOrNull() ?: -1
                if (n < 0) break
                if (n == 0) continue
                if (written + n > meta.size) return err(413, "exceeds declared size")
                raf.write(buf, 0, n)
                written += n
                runCatching { onProgress(sid, s.senderName, s.files.size, s.done.count { it }, s.received[idx] + written, s.files.sumOf { it.size }) }
                if (written >= meta.size) break
            }
        }
        if (contentLength >= 0 && written != contentLength) return err(500, "short read")
        s.received[idx] = s.received[idx] + written
        s.touched = now()

        if (s.received[idx] >= meta.size) {
            s.done[idx] = true
            runCatching {
                onReceived(ReceivedFile(target, "localsend:" + meta.sha256.orEmpty(), s.senderName, "file", meta.fileName))
            }
            if (s.finished) sessions.remove(sid)
        }
        return RpcResponse(200, ByteArray(0), "application/json")
    }

    private fun parseQuery(q: String): Map<String, String> {
        return q.split('&').mapNotNull {
            val i = it.indexOf('=')
            if (i < 0) null else it.substring(0, i) to it.substring(i + 1)
        }.toMap()
    }

    private fun safeName(n: String) =
        n.isNotBlank() && !n.contains('/') && !n.contains('\\') && n != "." && n != ".."

    private fun uniqueTarget(f: File): File {
        if (!f.exists()) return f
        val base = f.nameWithoutExtension
        val ext = f.extension.let { if (it.isEmpty()) "" else ".$it" }
        var i = 1
        while (true) {
            val c = File(f.parentFile, "$base ($i)$ext")
            if (!c.exists()) return c
            i++
        }
    }

    private fun json(o: Any) =
        RpcResponse(200, wireGson.toJson(o).toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")

    private fun err(code: Int, msg: String) =
        RpcResponse(code, """{"error":"$msg"}""".toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")
}


class LocalSendSender(
    private val myAlias: () -> String,
    private val myModel: () -> String,
    private val myType: () -> String = { "mobile" },
    private val myFingerprint: () -> String,
    private val myPort: () -> Int,
    private val chunkSize: Int = 1 shl 20,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 60_000
) {
    data class Result(val accepted: Boolean, val sentBytes: Long)

    private val clientCertPem: String = """
        -----BEGIN CERTIFICATE-----
        MIIDFTCCAf2gAwIBAgIUGstGtehpiYGwXbEvJg/neYrOIYIwDQYJKoZIhvcNAQEL
        BQAwGTEXMBUGA1UEAwwOTG9jYWxTeW5jIFVzZXIwIBcNMjYxMTE4MDU0MjE1WhgP
        MjEyNjEwMjUwNTQyMTVaMBkxFzAVBgNVBAMMDkxvY2FsU3luYyBVc2VyMIIBIjAN
        BgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA1jD4/sNRVcgqU7OHJl0yxlOBxZPM
        jb3RwtJ5FxHE35OMcRjhHgoiYtDYTWZEb9cCz+7gKvlcuSBXOUukiXFHS8cyFLj0
        E45deaClIu6EsNBTUpNLOWw07g0uc+59UicTSoLMLuLCeod5ARetVpfGhw36qGEY
        ZNonBuLpbRZCXbUxtx9pgBCsqz2I3vqfY4b3kTSXd7TGExK/Qaqldfe9w8aYSOCv
        Fw1bJAks3y3Qnz5fP+SoQBwN0Z8vN0d9Uw1vv0kcr8y0ShaghhhyZYT35BpXnBWf
        4KRH2qaO/A1uLsbVNmmlJsAfmgVS7Ir3Q0z3nrHnK83QyPKuuUGRtKAg/wIDAQAB
        o1MwUTAdBgNVHQ4EFgQUVUMysN6kAf3dcx5eF/kO1ql/9QYwHwYDVR0jBBgwFoAU
        VUMysN6kAf3dcx5eF/kO1ql/9QYwDwYDVR0TAQH/BAUwAwEB/zANBgkqhkiG9w0B
        AQsFAAOCAQEAAw72qiCvmdYKJg4UXc2niRklkSQlqP9NC9U9wAHWby4CXBsjk4lY
        b0z72NPiOOHMAkTfvKS9fXo08KIM01T7DSy2mc2xLYTHEVLjsnyrRb6fFAJg58hf
        X3pTaa9fPgxNyuCvD8ottZIJK8HGOZEAf2ZwETUkFjlnIQlZoI6dNq4jLJuOTzei
        H6w7pVdc820P6wXz3QN4UI17XVheZOf8nx6EAhBVV1dJ/r7fZ5IQHkzjx44zM+IX
        rekdTmPWTs4Zo9r+bR6hEUCBgrds1iM4wRjGeBH90M6vZJQAxNg4Sv/5q9+GqDxR
        ilLiDVJF+z/LgBCN3C82GIwNnZawewsVWw==
        -----END CERTIFICATE-----
    """.trimIndent()

    private val clientKeyPem: String = """
        -----BEGIN PRIVATE KEY-----
        MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQDWMPj+w1FVyCpT
        s4cmXTLGU4HFk8yNvdHC0nkXEcTfk4xxGOEeCiJi0NhNZkRv1wLP7uAq+Vy5IFc5
        S6SJcUdLxzIUuPQTjl15oKUi7oSw0FNSk0s5bDTuDS5z7n1SJxNKgswu4sJ6h3kB
        F61Wl8aHDfqoYRhk2icG4ultFkJdtTG3H2mAEKyrPYje+p9jhveRNJd3tMYTEr9B
        qqV1973DxphI4K8XDVskCSzfLdCfPl8/5KhAHA3Rny83R31TDW+/SRyvzLRKFqCG
        GHJlhPfkGlecFZ/gpEfapo78DW4uxtU2aaUmwB+aBVLsivdDTPeesecrzdDI8q65
        QZG0oCD/AgMBAAECggEAAuvns3HiYMob3X+kbWs/QCTjENLWgGDQiANe63QcTpKq
        i1mDVYHwi9gei+4xvViYGWqJQ9Xvdmh8/vA2Vb+vIdb+qrxb2W9LTA5bLCy1EXsw
        np09/pHxjbwnh8PB8vuUUX7oXkCugLADZ9g3+W1wi2apB9QPyCpHrZ0hMlUMWGdp
        UjixVL5MyXy2eoINrpu5KS0bGDvHapMo9qwxDnlnHvPhQgv+vuUhMwFba+NtwvkB
        M/4NUD/MlCuhf6Dq/MJAbiDbl4mmnqgVNwpt9xmbQchAkl0VY6Ea2niOODRR1hre
        FCcXY0c+KvA4SlvIq/6id2c7EoIl07zE/qweG7zVoQKBgQD5FptOAgxIWzQ+8Eg/
        /KT+volTJi/8zTvpg9HqnSbbf6EZwNRBJtBLD8J0QqcI9+CA7VqnQQBBdTAITCof
        /979zARHxzdYIdjvKtLSpDHKVB+vYwNjY5pI0qdsnbeZHSUvHKK3+Bp45noR01Ye
        dXnLwmK0aQWOafs7Z8/ZB+YtIwKBgQDcInnRDrus+pB4y5QLGOk9FEwcHSWIxqfy
        EsbAaUR0FXc0ELe0n/pEdmM1xdKDRTQybLfHVVwXz774faa7+pDWwfgiM2WAngCw
        WlZa94GGRWMZe12VzLsBxWXDEkaFAVZ7V4TjxpPIAaEhmB8WLk2Vl/bGJWKlmhBH
        ZvIEGnSAdQKBgBDXTXLNwqTVvcePmWLyIvmySjib+VyfR7C3H+c77teiXnMOTYuG
        I0kf7KbNptt9Xul4ostyIqFKWhAFjkeRljMUqylrN7u2tiMdgxmIznD+lRHXoPAE
        WPcZfwZh93rbtJrl1b6YgLmx44j2//iZOr3jC6dk/mItmjXfA/eJiC9/AoGBAKts
        YYZuPbHvkW+vwMJ/jKnW04oVHHSNlp1JB+MwVnE7gg9WcWhEKCUGOC3Yth0pWANo
        bBjbHRMh4Soq1xuNfRrwA+XGNmXZJNowDw1ZrlC8Wfau/eq4emxfpuYopifPKeR0
        +/RQYCahNjQt/Q9N0XcL1szoshAZkFG6Ff8iBtU9AoGAc7MnedeoS4z1DeOhfFiN
        9H84cqqOpyMGG6qMeR32i4X47Yfs313NA9bpAY7Xmky5W6nfI6NdwV7RRhWnFO0s
        oneeK1EjaAlcNAsg5bOtLt0RjjEED75SdWHToSVhJfwOhtht8BGO6Cp6HPnZBs9q
        XknCw6lcqiWy2PukZ9nLJMM=
        -----END PRIVATE KEY-----
    """.trimIndent()

    private val clientFingerprint: String by lazy {
        val der = java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(clientCertPem.byteInputStream()) as java.security.cert.X509Certificate
        Bytes.hex(Bytes.sha256(der.encoded)).uppercase()
    }

    private fun pemBody(pem: String): ByteArray =
        java.util.Base64.getMimeDecoder().decode(
            pem.lineSequence().filter { !it.startsWith("-----") }.joinToString(""))

    private val mtlsSsl: javax.net.ssl.SSLSocketFactory by lazy {
        val tm = arrayOf<javax.net.ssl.TrustManager>(object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(c: Array<java.security.cert.X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<java.security.cert.X509Certificate>, a: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
        })
        val priv = java.security.KeyFactory.getInstance("RSA").generatePrivate(
            java.security.spec.PKCS8EncodedKeySpec(pemBody(clientKeyPem)))
        val cert = java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(clientCertPem.byteInputStream()) as java.security.cert.X509Certificate
        val km = arrayOf<javax.net.ssl.KeyManager>(FixedClientKeyManager(ALIAS, cert, priv))
        javax.net.ssl.SSLContext.getInstance("TLS").apply { init(km, tm, java.security.SecureRandom()) }.socketFactory
    }

    private val ALIAS = "ls-client"

    private class FixedClientKeyManager(
        private val alias: String,
        private val cert: java.security.cert.X509Certificate,
        private val key: java.security.PrivateKey
    ) : javax.net.ssl.X509KeyManager {
        override fun getClientAliases(keyType: String?, issuers: Array<java.security.Principal>?): Array<String>? = arrayOf(alias)
        override fun chooseClientAlias(keyType: Array<String>?, issuers: Array<java.security.Principal>?, socket: java.net.Socket?): String? = alias
        override fun getServerAliases(keyType: String?, issuers: Array<java.security.Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<java.security.Principal>?, socket: java.net.Socket?): String? = null
        override fun getCertificateChain(alias: String?): Array<java.security.cert.X509Certificate> = arrayOf(cert)
        override fun getPrivateKey(alias: String?): java.security.PrivateKey = key
    }

    fun fetchInfo(baseUrl: String): io.localsync.net.LocalSendInfo? = runCatching {
        val (code, bytes) = httpGet("$baseUrl/api/localsend/v2/info")
        if (code != 200) return null
        wireGson.fromJson(String(bytes, Charsets.UTF_8), io.localsync.net.LocalSendInfo::class.java)
    }.getOrNull()

    fun send(
        baseUrl: String,
        files: List<File>,
        names: List<String>? = null,
        progress: (Long, Long) -> Unit = { _, _ -> }
    ): Result {
        val total = files.sumOf { it.length() }
        val fileMap = LinkedHashMap<String, LocalSendFileInfo>()
        files.forEachIndexed { i, f ->
            val name = names?.getOrNull(i) ?: f.name
            val sha = sha256(f)
            fileMap["$i"] = LocalSendFileInfo(
                id = "$i",
                fileName = name,
                size = f.length(),
                sha256 = sha
            )
        }

        // 2. prepare-upload
        val isHttps = baseUrl.startsWith("https", ignoreCase = true)
        val prepReq = LocalSendPrepareRequest(
            info = LocalSendInfo(
                alias = myAlias(),
                deviceModel = myModel(),
                deviceType = myType(),
                fingerprint = if (isHttps) clientFingerprint else myFingerprint(),
                port = myPort(),
                protocol = if (isHttps) "https" else "http",
                download = false
            ),
            files = fileMap
        )
        val prepBody = wireGson.toJson(prepReq).toByteArray(Charsets.UTF_8)
        val (code, respBytes) = httpPost("$baseUrl/api/localsend/v2/prepare-upload", prepBody, "application/json")
        if (code != 200) {
            val sent = String(prepBody, Charsets.UTF_8).let { if (it.length > 500) it.take(500) + "…" else it }
            throw RpcException(code, "prepare-upload failed($code): ${String(respBytes, Charsets.UTF_8).take(200)} | sent: $sent")
        }
        val prepResp = wireGson.fromJson(String(respBytes, Charsets.UTF_8), LocalSendPrepareResponse::class.java)
        if (prepResp.sessionId.isEmpty()) return Result(false, 0)

        var sent = 0L
        for ((fileId, info) in fileMap) {
            val token = prepResp.files[fileId] ?: throw RpcException(403, "no token for file $fileId")
            val fileIdx = fileId.toInt()
            val file = files[fileIdx]
            val url = "$baseUrl/api/localsend/v2/upload?sessionId=${prepResp.sessionId}&fileId=$fileId&token=$token"
            val (uc, err) = httpPut(url, file) { chunkSent ->
                progress(sent + chunkSent, total)
            }
            if (uc != 200) {
                runCatching { httpPost("$baseUrl/api/localsend/v2/cancel?sessionId=${prepResp.sessionId}", ByteArray(0), "application/json") }
                throw RpcException(uc, "upload failed for file $fileId: ${err.take(120)}")
            }
            sent += file.length()
            progress(sent, total)
        }
        return Result(true, sent)
    }

    private fun httpPut(url: String, file: File, onChunk: (Long) -> Unit = {}): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            if (c is javax.net.ssl.HttpsURLConnection) {
                c.sslSocketFactory = mtlsSsl
                c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            }
            c.requestMethod = "POST"
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.doOutput = true
            c.setFixedLengthStreamingMode(file.length())
            c.setRequestProperty("Content-Type", "application/octet-stream")
            val buf = ByteArray(1 shl 16)
            file.inputStream().use { input -> c.outputStream.use { out ->
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                    onChunk(total)
                }
            } }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
            return code to text
        } finally {
            c.disconnect()
        }
    }

    private fun httpGet(url: String): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            if (c is javax.net.ssl.HttpsURLConnection) {
                c.sslSocketFactory = mtlsSsl
                c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            }
            c.requestMethod = "GET"
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return code to bytes
        } finally {
            c.disconnect()
        }
    }

    private fun httpPost(url: String, body: ByteArray, contentType: String): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            if (c is javax.net.ssl.HttpsURLConnection) {
                c.sslSocketFactory = mtlsSsl
                c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            }
            c.requestMethod = "POST"
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.setRequestProperty("Content-Type", contentType)
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return code to bytes
        } finally {
            c.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val b = ByteArray(1 shl 16)
            while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) }
        }
        return Bytes.hex(md.digest())
    }
}
