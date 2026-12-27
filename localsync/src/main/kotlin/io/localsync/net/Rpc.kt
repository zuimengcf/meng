package io.localsync.net

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import io.localsync.crypto.Bytes
import io.localsync.crypto.Compression
import io.localsync.crypto.DeviceIdentity
import io.localsync.crypto.Envelope
import io.localsync.crypto.EnvelopeException
import io.localsync.crypto.EnvelopeHeader
import io.localsync.crypto.KeyRing
import io.localsync.crypto.Keys
import io.localsync.crypto.ReplayCache
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

val wireGson: Gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()

class RpcException(val code: Int, msg: String) : Exception(msg)

data class ErrorBody(val error: String = "", val serverTime: Long? = null)

fun interface Transport {
    fun request(method: String, url: String, body: ByteArray?): Pair<Int, ByteArray>
}

class UrlConnectionTransport(
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 60_000
) : Transport {
    override fun request(method: String, url: String, body: ByteArray?): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.useCaches = false
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return code to bytes
        } finally {
            c.disconnect()
        }
    }
}

data class CallCtx(
    val peerId: String,
    val kid: String,
    val header: EnvelopeHeader,
    val senderPub: ByteArray? = null
)

data class RpcResponse(
    val code: Int, val body: ByteArray, val contentType: String = "application/octet-stream",
    val headers: Map<String, String> = emptyMap()
)

class RpcServer(
    private val myId: () -> String,
    private val identity: DeviceIdentity,
    private val keyRing: KeyRing,
    private val now: () -> Long = System::currentTimeMillis,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
    val pathPrefix: String = "/$DEFAULT_APP_ID/"
) {
    private val replay = ReplayCache()
    private val plain = HashMap<String, (String, ByteArray) -> ByteArray>()
    private val secure = HashMap<String, Pair<Boolean, (CallCtx, ByteArray) -> ByteArray>>()
    private val bodyLimits = HashMap<String, Int>()

    @Volatile
    var plainLimiter: RateLimiter? = RateLimiter(now = now)

    @Volatile
    var compressionEnabled: Boolean = true

    fun plainRoute(path: String, h: (ByteArray) -> ByteArray) { plain[path] = { _, b -> h(b) } }

    fun plainRouteFrom(path: String, h: (remote: String, body: ByteArray) -> ByteArray) { plain[path] = h }

    fun secureRoute(path: String, quickSend: Boolean = false, maxBody: Int = Int.MAX_VALUE, h: (CallCtx, ByteArray) -> ByteArray) {
        secure[path] = quickSend to h
        if (maxBody < Int.MAX_VALUE) bodyLimits[path] = maxBody else bodyLimits.remove(path)
    }

    fun canHandle(path: String) = path.startsWith(pathPrefix)

    fun handle(method: String, path: String, body: ByteArray): RpcResponse = handle(method, path, body, "")

    fun handle(method: String, path: String, body: ByteArray, remote: String): RpcResponse {
        return try {
            plain[path]?.let { h ->
                val lim = plainLimiter
                if (lim != null && remote.isNotEmpty()) {
                    val wait = lim.tryAcquire(remote)
                    if (wait > 0) {
                        val sec = ((wait + 999) / 1000).toString()
                        return err(429, "too many requests, retry after ${sec}s").copy(headers = mapOf("Retry-After" to sec))
                    }
                }
                return RpcResponse(200, h(remote, body), JSON)
            }
            val (allowQs, h) = secure[path] ?: throw RpcException(404, "unknown path $path")
            if (method != "POST") throw RpcException(405, "POST only")
            bodyLimits[path]?.let { if (body.size > it) throw RpcException(413, "request too large") }
            val header = Envelope.peek(body)
            val me = myId()
            var senderPub: ByteArray? = null
            val key: ByteArray = when (header.kid) {
                "qs" -> {
                    if (!allowQs) throw RpcException(401, "quick-send key not allowed here")
                    val eph = header.eph?.let { runCatching { Bytes.unb64(it) }.getOrNull() }
                    val idk = header.idk?.let { runCatching { Bytes.unb64(it) }.getOrNull() }
                    if (eph == null || idk == null) throw RpcException(400, "missing quick-send keys")
                    senderPub = idk
                    Keys.quickSendKey(identity.agree(eph), identity.agree(idk), eph)
                }
                else -> keyRing.keyFor(header.from, header.kid) ?: throw RpcException(401, "unknown or untrusted device")
            }
            val (hdr, pt) = Envelope.open(key, body, now(), Envelope.REQUEST, path, me,
                maxPlain = bodyLimits[path] ?: Compression.MAX_PLAIN)
            if (!replay.check(hdr.from, hdr.rid, now())) throw RpcException(409, "replayed request")
            val caller = if (senderPub != null) "qs:" + DeviceIdentity.fingerprintOf(senderPub) else hdr.from
            val out = h(CallCtx(caller, hdr.kid, hdr, senderPub), pt)
            val resp = Envelope.seal(key, EnvelopeHeader(
                dir = Envelope.RESPONSE, path = path, rid = hdr.rid, from = me, to = hdr.from,
                at = now(), kid = hdr.kid, ae = Compression.GZIP
            ), out, compress = compressionEnabled && Compression.accepts(hdr.ae) && Compression.compressible(path))
            RpcResponse(200, resp)
        } catch (e: RpcException) {
            err(e.code, e.message)
        } catch (e: EnvelopeException) {
            err(e.code, e.message)
        } catch (e: Exception) {
            logger("rpc error on $path", e)
            err(statusOf(e), e.toString())
        }
    }

    private fun err(code: Int, msg: String?) =
        RpcResponse(code, Bytes.utf8(wireGson.toJson(ErrorBody(msg ?: "", now()))), JSON)

    companion object {
        const val DEFAULT_APP_ID = "localsync"
        const val PREFIX = "/localsync/"
        const val JSON = "application/json; charset=utf-8"

        fun statusOf(e: Exception): Int = when (e) {
            is io.localsync.core.ClockDriftException -> 409
            is io.localsync.core.BadOpException -> 400
            else -> 500
        }
    }
}

data class PeerAddr(val baseUrl: String, val deviceId: String)

class RpcClient(
    private val myId: () -> String,
    private val identity: DeviceIdentity,
    private val keyRing: KeyRing,
    private val transport: Transport = UrlConnectionTransport(),
    private val now: () -> Long = System::currentTimeMillis
) {
    fun getPlain(baseUrl: String, path: String): ByteArray = postPlain(baseUrl, path, null, "GET")

    fun postPlain(baseUrl: String, path: String, body: ByteArray?, method: String = "POST"): ByteArray {
        val (code, bytes) = transport.request(method, baseUrl.trimEnd('/') + path, body)
        if (code != 200) throw RpcException(code, errorText(code, bytes))
        return bytes
    }

    fun call(peer: PeerAddr, path: String, body: ByteArray): ByteArray {
        val kid = keyRing.kidFor(peer.deviceId) ?: throw RpcException(401, "device ${peer.deviceId} is not paired")
        val key = keyRing.keyFor(peer.deviceId, kid)!!
        return exchange(peer, path, body, key, kid, null, null)
    }

    fun callQuickSend(peer: PeerAddr, peerPub: ByteArray, path: String, body: ByteArray, session: QuickSendKey): ByteArray =
        exchange(peer, path, body, session.key, "qs", session.ephPubB64, identity.publicB64)

    data class QuickSendKey(val key: ByteArray, val ephPubB64: String)

    fun newQuickSendKey(peerPub: ByteArray): QuickSendKey {
        val eph = DeviceIdentity.newKeyPair()
        val pub = DeviceIdentity.decodePublic(peerPub)
        val dh1 = DeviceIdentity.ecdh(eph.private, pub)
        val dh2 = identity.agree(peerPub)
        return QuickSendKey(Keys.quickSendKey(dh1, dh2, eph.public.encoded), Bytes.b64(eph.public.encoded))
    }

    private val offsets = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val gzipPeers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    @Volatile
    var compressionEnabled: Boolean = true

    val plainBytesOut = java.util.concurrent.atomic.AtomicLong()
    val wireBytesOut = java.util.concurrent.atomic.AtomicLong()

    fun peerSupportsGzip(peerId: String): Boolean = peerId in gzipPeers

    private fun exchange(peer: PeerAddr, path: String, body: ByteArray, key: ByteArray, kid: String, eph: String?, idk: String?): ByteArray {
        val me = myId()
        var attempt = 0
        while (true) {
            val rid = UUID.randomUUID().toString()
            val peerNow = now() + (offsets[peer.deviceId] ?: 0L)
            val env = Envelope.seal(key, EnvelopeHeader(
                dir = Envelope.REQUEST, path = path, rid = rid, from = me, to = peer.deviceId,
                at = peerNow, kid = kid, eph = eph, idk = idk, ae = Compression.GZIP
            ), body, compress = compressionEnabled && peer.deviceId in gzipPeers && Compression.compressible(path))
            plainBytesOut.addAndGet(body.size.toLong()); wireBytesOut.addAndGet(env.size.toLong())
            val (code, bytes) = transport.request("POST", peer.baseUrl.trimEnd('/') + path, env)
            if (code == 401 && attempt++ == 0) {
                val st = runCatching { wireGson.fromJson(String(bytes, Charsets.UTF_8), ErrorBody::class.java)?.serverTime }.getOrNull()
                if (st != null && Math.abs(st - peerNow) > Envelope.MAX_SKEW_MS / 2) {
                    offsets[peer.deviceId] = st - now()
                    continue
                }
            }
            if (code != 200) throw RpcException(code, errorText(code, bytes))
            return openResponse(peer, path, key, bytes, rid, me)
        }
    }

    private fun openResponse(peer: PeerAddr, path: String, key: ByteArray, bytes: ByteArray, rid: String, me: String): ByteArray {
        val (h, pt) = try {
            Envelope.open(key, bytes, now() + (offsets[peer.deviceId] ?: 0L), Envelope.RESPONSE, path, me, expectRid = rid, expectFrom = peer.deviceId)
        } catch (e: EnvelopeException) {
            throw RpcException(502, "bad response: ${e.message}")
        }
        if (Compression.accepts(h.ae)) gzipPeers.add(peer.deviceId)
        return pt
    }

    private fun errorText(code: Int, bytes: ByteArray): String {
        val t = String(bytes, Charsets.UTF_8)
        val m = runCatching { wireGson.fromJson(t, ErrorBody::class.java)?.error }.getOrNull()
        return "HTTP $code: ${m ?: t.take(200)}"
    }
}
