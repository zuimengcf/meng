package io.localsync

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.localsync.core.SyncCollection
import io.localsync.core.SyncEngine
import io.localsync.core.SyncStore
import io.localsync.crypto.Bytes
import io.localsync.crypto.DeviceIdentity
import io.localsync.crypto.KeyChangedException
import io.localsync.crypto.PairRevealReq
import io.localsync.crypto.PairingResult
import io.localsync.crypto.PairRevealResp
import io.localsync.crypto.PairStartReq
import io.localsync.crypto.PairStartResp
import io.localsync.crypto.Pairing
import io.localsync.crypto.PendingPairing
import io.localsync.crypto.SimpleKeyRing
import io.localsync.discovery.Announcement
import io.localsync.discovery.DiscoveredDevice
import io.localsync.discovery.DiscoveryHub
import io.localsync.discovery.DiscoverySource
import io.localsync.files.FolderCollection
import io.localsync.files.FolderSpec
import io.localsync.net.DeviceInfo
import io.localsync.net.LocalSendReceiver
import io.localsync.net.LocalSendSender
import io.localsync.net.MiniHttpServer
import io.localsync.net.PeerAddr
import io.localsync.net.RpcClient
import io.localsync.net.RpcException
import io.localsync.net.RpcResponse
import io.localsync.net.RpcServer
import io.localsync.net.KernelPaths
import io.localsync.net.KernelProfile
import io.localsync.net.SyncPaths
import io.localsync.net.SyncService
import io.localsync.net.SyncSession
import io.localsync.net.Transport
import io.localsync.net.UrlConnectionTransport
import io.localsync.net.wireGson
import io.localsync.send.IncomingMessage
import io.localsync.send.IncomingOffer
import io.localsync.send.MsgPaths
import io.localsync.send.MsgReceiver
import io.localsync.send.MsgSender
import io.localsync.send.QuickSendReceiver
import io.localsync.send.QuickSender
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class TrustedPeer(val deviceId: String, val name: String, val pub: String, val avatar: String = "", val trusted: Boolean = false) {
    val fingerprint get() = DeviceIdentity.fingerprintOf(Bytes.unb64(pub))
}

/**
 *
 * ```
 * val node = LocalSyncNode(store, "Pixel")
 * node.start(port = 53318, discovery = listOf(MulticastDiscovery()))
 * node.confirmPairing(p.peerId)
 * node.syncWith(PeerAddr(url, p.peerId))
 * ```
 */
class LocalSyncNode(
    val store: SyncStore,
    name: String,
    private val transport: Transport = io.localsync.net.PooledTransport(),
    private val now: () -> Long = System::currentTimeMillis,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
    groupPassword: String? = null,
    maxForwardDriftMs: Long = 24L * 3600 * 1000,
    beforeHello: (() -> Unit)? = null,
    val keyProvider: io.localsync.crypto.KeyProvider = io.localsync.crypto.StoreKeyProvider(store),
    val profile: KernelProfile = KernelProfile.LOCALSYNC
) {
    val paths = KernelPaths(profile)
    val identity: DeviceIdentity = keyProvider.load()
        ?: DeviceIdentity.generate().also { keyProvider.save(it) }

    val engine = SyncEngine(store, emptyList(), name, now, logger, maxForwardDriftMs,
        deviceId = store.getMeta(SyncEngine.META_DEVICE_ID) ?: identity.fingerprint)

    val deviceId: String get() = engine.deviceId
    var name: String
        get() = engine.deviceName
        set(v) { engine.deviceName = v }

    @Volatile
    var avatar: String = ""

    @Volatile
    var mediaPortProvider: () -> Int = { 0 }

    @Volatile
    var mediaTokenProvider: () -> String = { "" }

    val keyRing = SimpleKeyRing(identity, deviceId, groupPassword)
    private val folders = ConcurrentHashMap<String, FolderCollection>()
    val rpcServer = RpcServer({ deviceId }, identity, keyRing, now, logger, profile.pathPrefix + "/")
    val rpcClient = RpcClient({ deviceId }, identity, keyRing, transport, now)
    @Volatile
    var blockWindow: Int = 4
    @Volatile
    var syncBudgetMs: Long = 300_000L

    @Volatile
    var quickSendWindow: Int = 4

    @Volatile
    var receiveWindow: Int = QuickSendReceiver.RECV_WINDOW

    val throttle = io.localsync.net.Throttle()
    var rateBps: Long
        get() = throttle.rateBps
        set(v) { throttle.rateBps = v }

    @Volatile
    var messageSeen: (peerId: String, msgId: String) -> Boolean = { _, _ -> false }

    private val pairFailures = io.localsync.net.FailureLock(now = now)

    @Volatile
    var windowAdaptive: Boolean = true

    @Volatile
    var quickSendQuota: io.localsync.send.QuickSendQuota = io.localsync.send.QuickSendQuota()

    @Volatile
    var maxConnections: Int = 32
        set(v) { field = v.coerceIn(4, 1024); http?.maxConnections = field }

    val session = SyncSession(engine, rpcClient, { HashMap(folders) }, window = { blockWindow }, throttle = throttle,
        adaptive = { windowAdaptive }, avatarSource = { avatar }, onPeerAvatar = { id, av -> onPeerAvatar?.invoke(id, av) },
        syncBudgetMs = { syncBudgetMs }, paths = paths)
    private var http: MiniHttpServer? = null
    var discovery: DiscoveryHub? = null
        private set

    /**
     * Attaches a caller-built [DiscoveryHub] (for example one fed by a custom
     * [DiscoverySource]) instead of the one [start] would create from the source list.
     */
    fun attachDiscovery(hub: DiscoveryHub) {
        discovery = hub
    }
    private var discoverySources: List<DiscoverySource> = emptyList()

    @Volatile
    var localSendReceiver: LocalSendReceiver? = null
        private set

    @Volatile
    var localSendSender: LocalSendSender? = null
        private set

    @Volatile
    var localSendCompat: Boolean = profile.localSendCompat

    @Volatile
    var localSendDeviceType: String = "mobile"

    @Volatile
    var localSendAutoAccept: Boolean = false

    @Volatile
    var onIncomingOffer: (IncomingOffer) -> Boolean = { false }

    @Volatile
    var onIncomingOfferAsync: ((IncomingOffer, (Boolean) -> Unit) -> Unit)? = null

    @Volatile
    var onMessage: (IncomingMessage) -> Unit = {}

    @Volatile
    var quickSendPollMs: Long = 2_000

    @Volatile
    var tempDir: File = File(System.getProperty("java.io.tmpdir"))

    @Volatile
    var inbox: File = File(System.getProperty("java.io.tmpdir"), "localsync-inbox")

    @Volatile
    var onFileReceived: (File) -> Unit = {}

    @Volatile
    var onFileReceivedFrom: (io.localsync.send.ReceivedFile) -> Unit = {}

    @Volatile
    var onPairingRequest: (PendingPairing) -> Unit = {}

    private val pendingPairs = ConcurrentHashMap<String, Pair<PendingPairing, Long>>()
    private val pendingNames = ConcurrentHashMap<String, String>()
    private val responderState = ConcurrentHashMap<String, Triple<String, ByteArray, Long>>() // peer -> (commit, myNonce, at)
    private val responderIp = ConcurrentHashMap<String, String>()

    @Volatile
    var onPeerAvatar: ((peerId: String, avatar: String) -> Unit)? = null

    @Volatile
    var onPeerMissingFolders: ((peerId: String, missing: List<String>) -> Unit)? = null

    @Volatile
    var onReceiveProgress: ((String, String, Int, Int, Long, Long) -> Unit)? = null

    init {
        loadTrusted().forEach { keyRing.trust(it.deviceId, Bytes.unb64(it.pub)) }
        SyncService(engine, { HashMap(folders) }, beforeHello = beforeHello ?: { engine.scan(); Unit },
            avatar = { avatar },
            onPeerFolders = { peerId, missing -> onPeerMissingFolders?.invoke(peerId, missing) }, paths = paths).install(rpcServer)
        QuickSendReceiver({ inbox }, { offer, answer ->
            val async = onIncomingOfferAsync
            if (async != null) async(offer, answer) else answer(onIncomingOffer(offer))
        }, { rf ->
            if (rf.kind == "text") {
                val text = runCatching { rf.file.readText() }.getOrDefault("")
                onMessage(IncomingMessage("file:" + rf.file.name, rf.senderId, rf.senderName, "file-text", text, now(), rf.file.absolutePath))
            } else {
                runCatching { onFileReceivedFrom(rf) }
                onFileReceived(rf.file)
            }
        }, { id -> trustedPeers().firstOrNull { it.deviceId == id }?.fingerprint }, now,
            window = { receiveWindow }, quota = { quickSendQuota },
            onProgress = { sKey, sName, total, done, bytes, totBytes -> onReceiveProgress?.invoke(sKey, sName, total, done, bytes, totBytes) },
            paths = paths).install(rpcServer)
        MsgReceiver(onMessage = { m ->
            val n = if (m.senderName.isNotEmpty()) m.senderName else trustedPeers().firstOrNull { it.deviceId == m.senderId }?.name.orEmpty()
            onMessage(m.copy(senderName = n))
        }, seenBefore = { p, id -> messageSeen(p, id) }, now = now, paths = paths).install(rpcServer)
        installPairing()
        rpcServer.plainRoute(paths.info) { wireGson.toJson(info()).toByteArray() }

        localSendReceiver = LocalSendReceiver(
            alias = { name },
            deviceModel = { name },
            deviceType = { localSendDeviceType },
            fingerprint = { identity.fingerprint },
            port = { http?.port ?: -1 },
            inbox = { inbox },
            decide = onIncomingOfferAsync,
            silent = { localSendAutoAccept },
            onReceived = { rf ->
                runCatching { onFileReceivedFrom(rf) }
                onFileReceived(rf.file)
            },
            now = now,
            onProgress = { sKey, sName, total, done, bytes, totBytes -> onReceiveProgress?.invoke(sKey, sName, total, done, bytes, totBytes) }
        )
        localSendSender = LocalSendSender(
            myAlias = { name },
            myModel = { name },
            myType = { localSendDeviceType },
            myFingerprint = { identity.fingerprint },
            myPort = { http?.port ?: -1 }
        )
    }

    fun reconfigure(c: NodeConfig) {
        val w = c.window.coerceIn(1, 16)
        windowAdaptive = c.windowAdaptive
        blockWindow = if (c.windowAdaptive) 4 else w
        quickSendWindow = if (c.windowAdaptive) 4 else w
        rpcServer.compressionEnabled = c.compression
        rpcClient.compressionEnabled = c.compression
        quickSendQuota = c.quota.sanitized()
        maxConnections = c.maxConnections
        if (c.rateBps != null) rateBps = c.rateBps
    }

    fun currentConfig() = NodeConfig(windowAdaptive, blockWindow,
        rpcClient.compressionEnabled, quickSendQuota, maxConnections, rateBps)

    fun info() = DeviceInfo(deviceId, name, identity.fingerprint, identity.publicB64, http?.port ?: 0, SyncPaths.PROTOCOL, SyncPaths.CAPS, avatar, profile.appId)

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------

    fun registerCollection(c: SyncCollection) {
        require(!c.name.startsWith("folder:")) { "collection name prefix 'folder:' is reserved" }
        engine.register(c)
    }

    fun registerFolder(spec: FolderSpec): FolderCollection {
        val s = if (spec.metaDir == io.localsync.files.IgnoreRules.META_DIR) spec.copy(metaDir = profile.metaDir) else spec
        val f = FolderCollection(s, store, now, logger)
        folders[s.id] = f
        engine.register(f)
        return f
    }

    fun folders(): Map<String, FolderCollection> = HashMap(folders)

    fun resetFolderLocalState(): Int {
        var n = 0
        for (f in folders.values) { runCatching { f.resetLocalState(); n++ } }
        return n
    }

    fun setFolderAccess(id: String, allowed: Set<String>?) {
        val f = folders[id] ?: throw IllegalArgumentException("no folder $id")
        f.allowedPeers = allowed?.toSet()
    }

    fun setFolderFilters(id: String, filters: List<String>, maxFileSize: Long?) {
        val f = folders[id] ?: throw IllegalArgumentException("no folder $id")
        f.filters = filters.map { it.trim() }.filter { it.isNotEmpty() }
        f.maxFileSize = maxFileSize?.takeIf { it > 0 }
    }

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------

    fun handle(method: String, path: String, body: ByteArray): RpcResponse =
        route(method, path, body, "")

    fun handle(method: String, path: String, body: ByteArray, remote: String): RpcResponse =
        route(method, path, body, remote)

    @Volatile
    var onIncomingTraffic: (() -> Unit)? = null

    private fun route(method: String, fullPath: String, body: ByteArray, remote: String): RpcResponse {
        onIncomingTraffic?.invoke()
        val lsReceiver = if (localSendCompat) localSendReceiver else null
        if (lsReceiver != null && lsReceiver.canHandle(fullPath)) {
            return lsReceiver.handle(method, fullPath, body)
        }
        val cleanPath = fullPath.substringBefore('?')
        return rpcServer.handle(method, cleanPath, body, remote)
    }

    fun start(port: Int = 53318, discovery: List<DiscoverySource> = emptyList()) {
        val h = MiniHttpServer({ m, p, b -> handle(m, p, b) }, maxConns = maxConnections, logger = logger,
            remoteHandler = { m, p, b, ip -> handle(m, p, b, ip) },
            streamHandler = { m, p, input, len, ip ->
                val lsReceiver = if (localSendCompat) localSendReceiver else null
                if (lsReceiver != null && lsReceiver.canHandle(p)) lsReceiver.handleStream(m, p, input, len) else null
            })
        h.start(port)
        http = h
        discoverySources = discovery
        if (discovery.isNotEmpty()) startDiscovery()
    }

    fun startDiscovery() {
        val src = discoverySources
        if (src.isEmpty() || discovery != null) return
        val h = http ?: return
        val hub = DiscoveryHub(src, { deviceId }, now = now, appId = profile.appId)
        this.discovery = hub
        Thread({
            runCatching {
                hub.start(Announcement(app = profile.appId, deviceId = deviceId, alias = name, fingerprint = identity.fingerprint,
                    pub = identity.publicB64, port = h.port, avatar = avatar,
                    mediaPort = mediaPortProvider(), mediaToken = mediaTokenProvider()))
            }
        }, "localsync-discovery").apply { isDaemon = true }.start()
    }

    fun refreshAnnouncement() {
        val hub = discovery ?: return
        val h = http ?: return
        runCatching {
            val a = Announcement(app = profile.appId, deviceId = deviceId, alias = name,
                fingerprint = identity.fingerprint, pub = identity.publicB64, port = h.port, avatar = avatar,
                mediaPort = mediaPortProvider(), mediaToken = mediaTokenProvider())
            hub.updateSelf(a)
        }
    }

    fun stopDiscovery() {
        discovery?.stop(); discovery = null
    }

    val port: Int get() = http?.port ?: -1

    fun stop() {
        stopAutoSync()
        discovery?.stop(); discovery = null
        http?.stop(); http = null
    }

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------

    fun fetchInfo(baseUrl: String): DeviceInfo {
        val info = wireGson.fromJson(String(rpcClient.getPlain(baseUrl, paths.info), Charsets.UTF_8), DeviceInfo::class.java)
        if (info.appId != profile.appId) throw RpcException(403, "wrong app: ${info.appId}")
        return info
    }

    fun startPairing(baseUrl: String): PendingPairing {
        val myNonce = Bytes.rnd(Pairing.NONCE)
        val commit = Pairing.commit(identity.publicEncoded, myNonce)
        val r1 = wireGson.fromJson(String(rpcClient.postPlain(baseUrl, paths.pairStart,
            wireGson.toJson(PairStartReq(deviceId, name, commit)).toByteArray()), Charsets.UTF_8), PairStartResp::class.java)
        val peerPub = Bytes.unb64(r1.pub)
        if (r1.deviceId.isEmpty() || r1.deviceId == deviceId) throw RpcException(409, "bad peer")
        rpcClient.postPlain(baseUrl, paths.pairReveal,
            wireGson.toJson(PairRevealReq(deviceId, identity.publicB64, Bytes.b64(myNonce))).toByteArray())
        val code = Pairing.code(identity.publicEncoded, peerPub, myNonce, Bytes.unb64(r1.nonce))
        val p = PendingPairing(r1.deviceId, r1.name, peerPub, code, previousFingerprint = previousFingerprint(r1.deviceId, peerPub))
        pendingPairs[r1.deviceId] = p to now()
        return p
    }

    fun pendingPairings(): List<PendingPairing> {
        val cut = now() - PAIR_TTL
        pendingPairs.values.removeIf { it.second < cut }
        return pendingPairs.values.map { it.first }
    }

    private fun previousFingerprint(peerId: String, peerPub: ByteArray): String? {
        val old = loadTrusted().firstOrNull { it.deviceId == peerId } ?: return null
        val oldPub = runCatching { Bytes.unb64(old.pub) }.getOrNull() ?: return null
        return if (oldPub.contentEquals(peerPub)) null else old.fingerprint
    }

    fun checkPairing(peerId: String): PairingResult {
        val p = pendingPairs[peerId]?.first ?: throw IllegalStateException("no pending pairing for $peerId")
        return PairingResult(p.previousFingerprint == null, p.previousFingerprint)
    }

    fun confirmPairing(peerId: String, acceptKeyChange: Boolean = false): TrustedPeer {
        val (p, at) = pendingPairs.remove(peerId) ?: throw IllegalStateException("no pending pairing for $peerId")
        if (now() - at > PAIR_TTL) throw IllegalStateException("pairing expired")
        val prev = previousFingerprint(p.peerId, p.peerPub)
        if (prev != null && !acceptKeyChange) {
            pendingPairs[peerId] = p to at
            throw KeyChangedException(p.peerId, prev, p.fingerprint)
        }
        val knownAvatar = loadTrusted().firstOrNull { it.deviceId == p.peerId }?.avatar.orEmpty()
        val t = TrustedPeer(p.peerId, p.peerName, Bytes.b64(p.peerPub), knownAvatar)
        saveTrusted(t)
        keyRing.trust(t.deviceId, p.peerPub)
        if (prev != null) logger("identity key of ${p.peerId} (${p.peerName}) changed: #${prev.take(8)} -> #${p.fingerprint.take(8)}, accepted by user", null)
        return t
    }

    fun updatePeerAvatar(deviceId: String, avatar: String) {
        if (avatar.isBlank()) return
        val t = loadTrusted().firstOrNull { it.deviceId == deviceId } ?: return
        if (t.avatar == avatar) return
        saveTrusted(t.copy(avatar = avatar))
    }

    fun rejectPairing(peerId: String) { pendingPairs.remove(peerId) }

    fun unpair(peerId: String) {
        store.setMeta(META_PEER + peerId, null)
        keyRing.untrust(peerId)
        engine.forgetPeer(peerId)
    }

    fun forgetSelfRecords(selfFingerprint: String, selfPub: String): List<String> {
        val hit = loadTrusted().filter { t ->
            t.deviceId == selfFingerprint ||
                    t.fingerprint == selfFingerprint ||
                    (selfPub.isNotEmpty() && t.pub == selfPub)
        }.map { it.deviceId }
        hit.forEach { unpair(it) }
        return hit
    }

    fun trustedPeers(): List<TrustedPeer> = loadTrusted()

    private fun installPairing() {
        rpcServer.plainRouteFrom(paths.pairStart) { ip, body ->
            val req = wireGson.fromJson(String(body, Charsets.UTF_8), PairStartReq::class.java)
            if (req.deviceId.isEmpty() || req.commit.isEmpty() || req.deviceId == deviceId) throw RpcException(400, "bad pairing request")
            if (req.deviceId.length > 128 || req.name.length > 256) throw RpcException(400, "bad pairing request")
            if (pairFailures.isLocked("$ip|${req.deviceId}")) throw RpcException(403, "too many failed pairing attempts, locked")
            if (responderState.size > 32) {
                responderState.entries.removeIf { now() - it.value.third > PAIR_TTL }
                responderIp.keys.retainAll(responderState.keys)
            }
            if (ip.isNotEmpty() && !responderState.containsKey(req.deviceId) &&
                responderIp.entries.count { it.value == ip && responderState.containsKey(it.key) } >= PAIR_PER_IP) {
                throw RpcException(429, "too many pending pairings from this address")
            }
            if (responderState.size >= PAIR_MAX && !responderState.containsKey(req.deviceId)) throw RpcException(429, "too many pending pairings")
            val nonce = Bytes.rnd(Pairing.NONCE)
            responderState[req.deviceId] = Triple(req.commit, nonce, now())
            responderIp[req.deviceId] = ip
            pendingNames[req.deviceId] = req.name
            wireGson.toJson(PairStartResp(deviceId, name, identity.publicB64, Bytes.b64(nonce))).toByteArray()
        }
        rpcServer.plainRouteFrom(paths.pairReveal) { ip, body ->
            val req = wireGson.fromJson(String(body, Charsets.UTF_8), PairRevealReq::class.java)
            val lockKey = "$ip|${req.deviceId}"
            if (pairFailures.isLocked(lockKey)) throw RpcException(403, "too many failed pairing attempts, locked")
            val (commit, myNonce, at) = responderState.remove(req.deviceId) ?: throw RpcException(404, "no pairing in progress")
            responderIp.remove(req.deviceId)
            if (now() - at > PAIR_TTL) throw RpcException(410, "pairing expired")
            val peerPub = runCatching { Bytes.unb64(req.pub) }.getOrNull()
            val peerNonce = runCatching { Bytes.unb64(req.nonce) }.getOrNull()
            if (peerPub == null || peerNonce == null || runCatching { Pairing.commit(peerPub, peerNonce) }.getOrNull() != commit) {
                val locked = pairFailures.fail(lockKey)
                throw RpcException(403, if (locked) "commitment mismatch, locked for 10 minutes" else "commitment mismatch")
            }
            pairFailures.succeed(lockKey)
            val code = Pairing.code(peerPub, identity.publicEncoded, peerNonce, myNonce)
            val p = PendingPairing(req.deviceId, pendingNames.remove(req.deviceId) ?: "", peerPub, code,
                previousFingerprint = previousFingerprint(req.deviceId, peerPub))
            pendingPairs[req.deviceId] = p to now()
            runCatching { onPairingRequest(p) }
            wireGson.toJson(PairRevealResp(true)).toByteArray()
        }
    }

    private fun saveTrusted(t: TrustedPeer) = store.setMeta(META_PEER + t.deviceId, JsonObject().apply {
        addProperty("name", t.name); addProperty("pub", t.pub); if (t.avatar.isNotEmpty()) addProperty("avatar", t.avatar)
        if (t.trusted) addProperty("trusted", true)
    }.toString())

    private fun loadTrusted(): List<TrustedPeer> = store.metaWithPrefix(META_PEER).mapNotNull { (k, v) ->
        runCatching {
            val o = JsonParser.parseString(v).asJsonObject
            TrustedPeer(k.removePrefix(META_PEER), o["name"].asString, o["pub"].asString,
                o["avatar"]?.takeIf { it.isJsonPrimitive }?.asString ?: "",
                o["trusted"]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false)
        }.getOrNull()
    }

    fun setTrusted(deviceId: String, trusted: Boolean) {
        val t = loadTrusted().firstOrNull { it.deviceId == deviceId } ?: return
        if (t.trusted == trusted) return
        saveTrusted(t.copy(trusted = trusted))
    }

    fun isTrusted(deviceId: String): Boolean = loadTrusted().any { it.deviceId == deviceId && it.trusted }

    // ------------------------------------------------------------------
    // ------------------------------------------------------------------

    fun syncWith(peer: PeerAddr, scan: Boolean = true): SyncSession.Report = session.sync(peer, scan)

    // ------------------------------------------------------------------
    // Zero-configuration folder sync
    // ------------------------------------------------------------------

    /**
     * Registers a folder to sync, creating it when missing.
     *
     * With the defaults this is a folder named `localsync`, so two hosts that both call
     * `syncFolder(myRoot)` exchange that folder's content with no other setup.
     */
    fun syncFolder(
        root: File,
        id: String = DEFAULT_FOLDER_ID,
        ignore: List<String> = emptyList()
    ): FolderCollection {
        if (!root.exists()) root.mkdirs()
        return registerFolder(FolderSpec(id = id, root = root, ignore = ignore))
    }

    /** Called after every successful automatic sync pass. */
    @Volatile
    var onSyncDone: ((peerId: String, report: SyncSession.Report) -> Unit)? = null

    /**
     * One sync pass over every trusted peer that is currently visible: rescans the local
     * folders, then syncs with each of them. Returns how many peers were synced.
     */
    fun syncOnce(): Int {
        val trusted = trustedPeers().map { it.deviceId }.toSet()
        if (trusted.isEmpty()) return 0
        runCatching { engine.scan() }
        var n = 0
        for (d in discovery?.devices().orEmpty()) {
            if (d.deviceId !in trusted) continue
            runCatching { syncWith(PeerAddr(d.baseUrl, d.deviceId)) }
                .onSuccess { n++; onSyncDone?.invoke(d.deviceId, it) }
                .onFailure { logger("sync with ${d.alias} failed", it) }
        }
        return n
    }

    private var autoSyncExec: java.util.concurrent.ScheduledExecutorService? = null
    @Volatile private var autoSyncTask: java.util.concurrent.ScheduledFuture<*>? = null

    /**
     * Repeats [syncOnce] every [intervalMs] on a daemon thread. No-op when already running.
     * Pairing stays a deliberate user action (the 6-digit code check); after that everything
     * is automatic. Stopped by [stopAutoSync] and by [stop].
     */
    fun startAutoSync(intervalMs: Long = 20_000L) {
        if (autoSyncTask != null) return
        val ex = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "localsync-autosync").apply { isDaemon = true }
        }
        autoSyncExec = ex
        autoSyncTask = ex.scheduleWithFixedDelay(
            { runCatching { syncOnce() }.onFailure { logger("auto sync failed", it) } },
            intervalMs, intervalMs, java.util.concurrent.TimeUnit.MILLISECONDS
        )
    }

    fun stopAutoSync() {
        autoSyncTask?.cancel(false)
        autoSyncTask = null
        autoSyncExec?.shutdownNow()
        autoSyncExec = null
    }

    fun syncAll(): List<Pair<String, Result<SyncSession.Report>>> {
        val trusted = trustedPeers().map { it.deviceId }.toSet()
        val found = discovery?.devices().orEmpty().filter { it.deviceId in trusted }
        engine.scan()
        return found.map { d -> d.deviceId to runCatching { session.sync(PeerAddr(d.baseUrl, d.deviceId), scan = false) } }
    }

    fun sendFiles(
        peer: PeerAddr, files: List<File>, peerPub: String? = null,
        relPaths: List<String>? = null, progress: (Long, Long) -> Unit = { _, _ -> },
        fileProgress: (Int, Long) -> Unit = { _, _ -> }
    ): QuickSender.Result {
        val paired = keyRing.kidFor(peer.deviceId) != null
        val pub = if (paired) null else (peerPub ?: fetchInfo(peer.baseUrl).pub).let { Bytes.unb64(it) }
        return QuickSender(rpcClient, { name }, pollMs = quickSendPollMs, window = quickSendWindow, throttle = throttle, paths = paths)
            .send(peer, pub, files, progress, relPaths = relPaths, fileProgress = fileProgress)
    }

    data class TextResult(val delivered: Boolean, val viaFile: Boolean, val msgId: String, val dup: Boolean = false, val deliveredAt: Long = 0)

    fun sendText(
        peer: PeerAddr, text: String, type: String = "text", peerPub: String? = null,
        msgId: String = java.util.UUID.randomUUID().toString()
    ): TextResult {
        val paired = keyRing.kidFor(peer.deviceId) != null
        if (paired && text.toByteArray(Charsets.UTF_8).size <= MsgPaths.MAX_TEXT) {
            val r = MsgSender(rpcClient, { name }, now, paths).send(peer, text, type, msgId)
            return TextResult(r.ok, false, msgId, r.dup, r.deliveredAt)
        }
        val f = File(tempDir.apply { mkdirs() }, "lstext-$msgId.txt")
        try {
            f.writeText(text)
            val pub = if (paired) null else Bytes.unb64(peerPub ?: fetchInfo(peer.baseUrl).pub)
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date(now()))
            val r = QuickSender(rpcClient, { name }, pollMs = quickSendPollMs, window = quickSendWindow, throttle = throttle, paths = paths)
                .send(peer, pub, listOf(f), kind = "text", names = listOf("text-$stamp.txt"))
            return TextResult(r.accepted, true, msgId)
        } finally {
            f.delete()
        }
    }

    fun sendText(device: DiscoveredDevice, text: String, type: String = "text") =
        sendText(PeerAddr(device.baseUrl, device.deviceId), text, type, device.pub)

    fun sendFiles(device: DiscoveredDevice, files: List<File>, relPaths: List<String>? = null, progress: (Long, Long) -> Unit = { _, _ -> }) =
        sendFiles(PeerAddr(device.baseUrl, device.deviceId), files, device.pub, relPaths, progress)

    fun sendFilesLocalSend(
        baseUrl: String, files: List<File>, names: List<String>? = null,
        progress: (Long, Long) -> Unit = { _, _ -> }
    ): LocalSendSender.Result {
        val sender = localSendSender ?: throw IllegalStateException("LocalSend sender not initialized")
        return sender.send(baseUrl, files, names, progress)
    }

    fun collectGarbage(minAgeMs: Long = 30L * 24 * 3600 * 1000) =
        engine.collectGarbage(minAgeMs, trustedPeers().map { it.deviceId }.toSet())

    companion object {
        const val META_PRIV = "identity.priv"
        const val META_PUB = "identity.pub"
        const val META_PEER = "peer|"
        /** Id of the folder used by [syncFolder] when the caller does not name one. */
        const val DEFAULT_FOLDER_ID = "localsync"
        const val PAIR_START = "/localsync/pair/start"
        const val PAIR_REVEAL = "/localsync/pair/reveal"
        const val PAIR_TTL = 5 * 60_000L
        const val PAIR_PER_IP = 8
        const val PAIR_MAX = 64
    }
}

data class NodeConfig(
    val windowAdaptive: Boolean = true,
    val window: Int = 4,
    val compression: Boolean = true,
    val quota: io.localsync.send.QuickSendQuota = io.localsync.send.QuickSendQuota(),
    val maxConnections: Int = 32,
    val rateBps: Long? = null
)
