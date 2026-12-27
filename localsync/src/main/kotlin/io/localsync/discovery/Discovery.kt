package io.localsync.discovery

import io.localsync.net.wireGson
import java.net.DatagramPacket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class Announcement(
    val app: String = "",
    val deviceId: String = "",
    val alias: String = "",
    val version: String = "2.2",
    val deviceModel: String = "",
    val deviceType: String = "mobile",
    val fingerprint: String = "",
    val pub: String = "",
    val port: Int = 0,
    val protocol: String = "http",
    val avatar: String = "",
    val download: Boolean = false,
    val mediaPort: Int = 0,
    val mediaToken: String = "",
    val announce: Boolean = true
)

data class DiscoveredDevice(
    val deviceId: String,
    val alias: String,
    val fingerprint: String,
    val pub: String,
    val host: String,
    val port: Int,
    val lastSeen: Long,
    val via: String,
    val avatar: String = "",
    val app: String = "localsync",
    val protocol: String = "http",
    val mediaPort: Int = 0,
    val mediaToken: String = ""
) {
    val baseUrl get() = "$protocol://${urlHost(host)}:$port"

    private fun urlHost(h: String): String {
        if (!h.contains(':')) return h
        val zoneIdx = h.indexOf('%')
        val body = if (zoneIdx >= 0) h.substring(0, zoneIdx) else h
        val zone = if (zoneIdx >= 0) "%25" + h.substring(zoneIdx + 1) else ""
        return "[$body$zone]"
    }

    private fun plainHost(h: String): String = urlHost(h)
    val isLocalSend: Boolean get() = app == "localsend"

    val mediaUrl: String?
        get() {
            if (mediaPort <= 0 || isLocalSend) return null
            val t = if (mediaToken.isEmpty()) "" else "?t=" + java.net.URLEncoder.encode(mediaToken, "UTF-8")
            return "$protocol://${plainHost(host)}:$mediaPort/$t"
        }

    val mediaPlaylistUrl: String?
        get() {
            if (mediaPort <= 0 || isLocalSend) return null
            val t = if (mediaToken.isEmpty()) "" else "?t=" + java.net.URLEncoder.encode(mediaToken, "UTF-8")
            return "$protocol://${plainHost(host)}:$mediaPort/playlist.m3u$t"
        }

    val hasMedia: Boolean get() = mediaPort > 0 && !isLocalSend
}

interface DiscoverySource {
    fun start(self: Announcement, onFound: (DiscoveredDevice) -> Unit)
    fun stop()
    fun refresh() {}
    fun updateSelf(self: Announcement) { refresh() }
}

class DiscoveryHub(
    private val sources: List<DiscoverySource>,
    private val selfId: () -> String,
    private val ttlMs: Long = 90_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val appId: String = "localsync"
) {
    private val devices = ConcurrentHashMap<String, DiscoveredDevice>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(List<DiscoveredDevice>) -> Unit>()

    fun addListener(l: (List<DiscoveredDevice>) -> Unit) { listeners += l }
    fun start(self: Announcement) {
        sources.forEach { s ->
            Thread({
                runCatching { s.start(self) { found(it) } }
            }, "localsync-disc-${s.javaClass.simpleName}").apply { isDaemon = true }.start()
        }
    }

    fun stop() = sources.forEach { runCatching { it.stop() } }
    fun refresh() = sources.forEach { runCatching { it.refresh() } }

    fun updateSelf(self: Announcement) = sources.forEach { runCatching { it.updateSelf(self) } }

    fun clear() { devices.clear(); notifyListeners() }

    fun found(d: DiscoveredDevice) {
        if (d.deviceId == selfId() || d.deviceId.isEmpty()) return
        // Defence in depth: peers from another appId namespace never enter the list.
        // LocalSend compatibility belongs to the default localsync namespace only.
        val allowed = d.app == appId || (appId == "localsync" && d.isLocalSend)
        if (!allowed) return
        val old = devices[d.deviceId]
        val merged = when {
            old == null -> d
            isV6LinkLocal(d.host) && !isV6LinkLocal(old.host) ->
                d.copy(host = old.host, port = old.port, protocol = old.protocol)
            d.mediaPort <= 0 && old.mediaPort > 0 -> d.copy(mediaPort = old.mediaPort, mediaToken = old.mediaToken)
            else -> d
        }
        val keepAvatar = if (merged.avatar.isBlank() && old != null) old.avatar else merged.avatar
        devices[d.deviceId] = if (keepAvatar == merged.avatar) merged else merged.copy(avatar = keepAvatar)
        notifyListeners()
    }

    private fun isV6LinkLocal(host: String): Boolean {
        val h = host.substringBefore('%').lowercase()
        return h.startsWith("fe8") || h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")
    }

    fun devices(): List<DiscoveredDevice> {
        val cut = now() - ttlMs
        devices.values.removeIf { it.lastSeen < cut }
        return devices.values.sortedBy { it.alias }
    }

    fun get(deviceId: String): DiscoveredDevice? = devices().firstOrNull { it.deviceId == deviceId }

    private fun notifyListeners() {
        val list = devices()
        listeners.forEach { runCatching { it(list) } }
    }
}

class MulticastDiscovery(
    private val group: String = "224.0.0.167",
    private val port: Int = 53317,
    private val intervalMs: Long = 30_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> }
) : DiscoverySource {
    private var socket: MulticastSocket? = null
    private val running = AtomicBoolean(false)
    @Volatile private var self: Announcement? = null

    override fun start(self: Announcement, onFound: (DiscoveredDevice) -> Unit) {
        if (!running.compareAndSet(false, true)) return
        this.self = self
        val addr = InetAddress.getByName(group)
        val s = MulticastSocket(port).apply { reuseAddress = true; timeToLive = 1 }
        val nis = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback && it.supportsMulticast() }
        }.getOrDefault(emptyList())
        if (nis.isEmpty()) {
            @Suppress("DEPRECATION") runCatching { s.joinGroup(addr) }
        } else {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(nis.size, 4)) { r ->
                Thread(r, "localsync-mcast-join").apply { isDaemon = true }
            }
            nis.forEach { ni -> pool.execute { runCatching { s.joinGroup(InetSocketAddress(addr, port), ni) } } }
            pool.shutdown()
        }
        socket = s
        Thread({
            val buf = ByteArray(4096)
            while (running.get()) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    val a = wireGson.fromJson(String(p.data, 0, p.length, Charsets.UTF_8), Announcement::class.java)
                    if (a.deviceId == this.self?.deviceId) continue
                    val app = if (a.app.isEmpty()) "localsend" else a.app
                    // Only peers announcing the same appId namespace are visible.
                    val mine = this.self?.app?.takeIf { it.isNotEmpty() } ?: "localsync"
                    if (app != mine && !(mine == "localsync" && app == "localsend")) continue
                    onFound(DiscoveredDevice(a.deviceId.ifEmpty { a.fingerprint }, a.alias, a.fingerprint, a.pub,
                        hostOf(p) ?: continue,
                        a.port, now(), "multicast", a.avatar, app,
                        if (a.protocol == "https") "https" else "http",
                        mediaPort = if (app == "localsync") a.mediaPort else 0,
                        mediaToken = if (app == "localsync") a.mediaToken else ""))
                    if (a.announce) send(false)
                } catch (e: Exception) {
                    if (running.get()) logger("multicast receive", e)
                }
            }
        }, "localsync-mcast").apply { isDaemon = true }.start()
        Thread({
            while (running.get()) {
                send(true)
                try { Thread.sleep(intervalMs) } catch (e: InterruptedException) { break }
            }
        }, "localsync-mcast-tx").apply { isDaemon = true }.start()
    }

    override fun refresh() = send(true)

    override fun updateSelf(self: Announcement) {
        this.self = self
        send(true)
    }

    private fun hostOf(p: DatagramPacket): String? {
        val addr = p.address ?: return null
        val raw = addr.hostAddress ?: return null
        if (addr !is Inet6Address) return raw
        if (raw.contains('%')) return raw
        if (!addr.isLinkLocalAddress && !addr.isSiteLocalAddress) return raw
        val byName = runCatching { NetworkInterface.getByInetAddress(addr)?.name }.getOrNull()
        if (!byName.isNullOrEmpty()) return "$raw%$byName"
        @Suppress("DEPRECATION")
        val sid = runCatching { addr.scopeId }.getOrDefault(0)
        return if (sid > 0) "$raw%$sid" else raw
    }

    private fun send(announce: Boolean) {
        val me = self ?: return
        val s = socket ?: return
        runCatching {
            val data = wireGson.toJson(me.copy(announce = announce)).toByteArray(Charsets.UTF_8)
            s.send(DatagramPacket(data, data.size, InetAddress.getByName(group), port))
        }.onFailure { logger("multicast send", it) }
    }

    override fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
    }
}

class SubnetScanner(
    private val port: Int = 53317,
    private val timeoutMs: Int = 800,
    private val concurrency: Int = 32,
    private val minIntervalMs: Long = 30_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
    private val httpsProbe: ((String) -> io.localsync.net.LocalSendInfo?)? = null
) : DiscoverySource {
    @Volatile private var onFound: ((DiscoveredDevice) -> Unit)? = null
    private val running = AtomicBoolean(false)
    @Volatile private var lastScan = 0L
    private val pool = java.util.concurrent.Executors.newFixedThreadPool(concurrency) { r ->
        Thread(r, "localsync-subnet").apply { isDaemon = true }
    }

    override fun start(self: Announcement, onFound: (DiscoveredDevice) -> Unit) {
        if (!running.compareAndSet(false, true)) return
        this.onFound = onFound
        Thread({
            try { Thread.sleep(1500) } catch (e: InterruptedException) { return@Thread }
            refresh()
        }, "localsync-subnet-init").apply { isDaemon = true }.start()
    }

    override fun stop() { running.set(false) }

    override fun refresh() {
        if (!running.get() || onFound == null) return
        if (now() - lastScan < minIntervalMs) return
        scan()
    }

    private fun scan() {
        val ips = candidateIps()
        if (ips.isEmpty()) return
        lastScan = now()
        for (ip in ips) {
            pool.execute {
                try { probe(ip) } catch (e: Exception) { logger("subnet probe $ip", e) }
            }
        }
    }

    private fun candidateIps(): List<String> {
        val out = ArrayList<String>()
        val nis = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
        }.getOrDefault(emptyList())
        for (ni in nis) {
            val v4 = ni.inetAddresses?.toList().orEmpty().firstOrNull { it is java.net.Inet4Address } ?: continue
            val prefix = v4.hostAddress.substringBeforeLast('.')
            val selfLast = v4.hostAddress.substringAfterLast('.').toIntOrNull()
            for (i in 1..254) {
                if (i == selfLast) continue
                out += "$prefix.$i"
            }
        }
        return out.distinct()
    }

    private fun probe(ip: String) {
        val f = onFound ?: return
        var info: io.localsync.net.LocalSendInfo? = null
        var proto = "http"
        val httpConn = java.net.URL("http://$ip:$port/api/localsend/v2/info").openConnection() as java.net.HttpURLConnection
        httpConn.connectTimeout = timeoutMs
        httpConn.readTimeout = timeoutMs
        try {
            if (httpConn.responseCode == 200) {
                info = wireGson.fromJson(httpConn.inputStream.bufferedReader().readText(), io.localsync.net.LocalSendInfo::class.java)
            }
        } catch (e: Exception) {
        } finally {
            httpConn.disconnect()
        }
        if (info == null && httpsProbe != null) {
            info = httpsProbe("https://$ip:$port")
            if (info != null) proto = "https"
        }
        if (info == null) return
        if (info.fingerprint.isEmpty() && info.alias.isEmpty()) return
        f(DiscoveredDevice(
            deviceId = info.fingerprint.ifEmpty { "ls:$ip" },
            alias = info.alias.ifEmpty { ip },
            fingerprint = info.fingerprint,
            pub = "",
            host = ip,
            port = if (info.port > 0) info.port else port,
            lastSeen = now(),
            via = "subnet",
            avatar = "",
            app = "localsend",
            protocol = proto
        ))
    }
}
