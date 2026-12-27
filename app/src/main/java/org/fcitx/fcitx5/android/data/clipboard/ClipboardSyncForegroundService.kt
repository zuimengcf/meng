package org.fcitx.fcitx5.android.data.clipboard

import android.app.*
import android.content.*
import android.os.*
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.ui.main.ClipboardManageActivity
import org.fcitx.fcitx5.android.utils.notificationManager
import timber.log.Timber

/**
 * 对等同步前台服务：只要对等同步在跑，就让节点常驻（Wi-Fi 锁 + 组播锁 + 网络感知）。
 * 没有房间、没有主从，通知栏只显示「已配对 N 台 · 发现 M 台」和「停止同步」。
 */
class ClipboardSyncForegroundService : Service() {
    companion object {
        private const val ACTION_STOP = "org.fcitx.fcitx5.android.clipboard.SYNC_STOP"
        private const val CHANNEL_ID = "clipboard-sync-room"
        private const val NOTIFY_ID = 0x4D51
        private const val RESULT_NOTIFY_ID = 0x4D52
        private const val STOP_REQ = 1001
        private const val OPEN_REQ = 1002
        private const val BATTERY_REQ = 1004
        private const val TIMEOUT_NOTIFY_ID = 0x4D53
        private const val PAIRING_NOTIFY_ID = 0x4D54

        fun start(c: Context) {
            ContextCompat.startForegroundService(c, Intent(c, ClipboardSyncForegroundService::class.java))
        }
        fun requestStop(c: Context) {
            c.startService(Intent(c, ClipboardSyncForegroundService::class.java).setAction(ACTION_STOP))
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notifyHandler = Handler(Looper.getMainLooper())
    private var startupJob: Job? = null
    private var lastNotificationText: String? = null
    @Volatile private var startupDone = false
    private var startupWatchdog: Runnable? = null
    private val resultChannelId = "clipboard-sync-changes"
    private val resultListener: (ClipboardSyncResult) -> Unit = { result ->
        if (result.hasVisibleChanges) notifyHandler.post {
            runCatching { notificationManager.notify(RESULT_NOTIFY_ID, buildResultNotification(result)) }
                .onFailure { Timber.w("clipboard result notification unavailable; result retained in app (%s)", it.javaClass.simpleName) }
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null

    // ---- 后台保活与断开感知 ----
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var screenReceiver: BroadcastReceiver? = null

    private fun acquireKeepAlive() {
        runCatching {
            if (wifiLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val type = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(type, "fcitx5:clipboard-sync").apply { setReferenceCounted(false); acquire() }
            }
        }.onFailure { Timber.w("clipboard sync wifi lock unavailable: %s", it.javaClass.simpleName) }
        // 组播发现（224.0.0.167，端口是本应用专属的 profile.multicastPort）需要 MulticastLock，
        // 否则 Wi-Fi 芯片会吞掉组播包。
        runCatching {
            if (multicastLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                multicastLock = wm.createMulticastLock("fcitx5:clipboard-sync-disc").apply {
                    setReferenceCounted(false); acquire()
                }
            }
        }.onFailure { Timber.w("clipboard sync multicast lock unavailable: %s", it.javaClass.simpleName) }
        runCatching {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fcitx5:clipboard-sync-peer")
                    .apply { setReferenceCounted(false); acquire() }
            }
        }.onFailure { Timber.w("clipboard sync wake lock unavailable: %s", it.javaClass.simpleName) }
    }

    private fun releaseKeepAlive() {
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }; wifiLock = null
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }; multicastLock = null
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }; wakeLock = null
    }

    /** 网络恢复、亮屏、解锁后立刻重新扫描一次，不等 5 秒轮询。 */
    private fun registerLinkWatchers() {
        if (networkCallback == null) runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { ClipboardPeerSync.requestScan(); scheduleNotificationsSafe() }
                override fun onLost(network: Network) {
                    val active = runCatching { cm.activeNetwork }.getOrNull()
                    if (active == null || active == network) scheduleNotificationsSafe()
                }
            }
            cm.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), cb)
            networkCallback = cb
        }.onFailure { Timber.w("clipboard sync network callback unavailable: %s", it.javaClass.simpleName) }
        if (screenReceiver == null) runCatching {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) { ClipboardPeerSync.requestScan(); scheduleNotificationsSafe() }
            }
            val filter = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(r, filter)
            screenReceiver = r
        }.onFailure { Timber.w("clipboard sync screen receiver unavailable: %s", it.javaClass.simpleName) }
    }

    private fun unregisterLinkWatchers() {
        networkCallback?.let { cb -> runCatching { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb) } }; networkCallback = null
        screenReceiver?.let { r -> runCatching { unregisterReceiver(r) } }; screenReceiver = null
    }

    private fun scheduleNotificationsSafe() { notifyHandler.post { if (startupDone) scheduleNotifications() } }

    private fun batteryRestricted(): Boolean = Build.VERSION.SDK_INT >= 23 && runCatching {
        !(getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
    }.getOrDefault(false)

    private fun batteryExemptIntent(): PendingIntent? = if (Build.VERSION.SDK_INT < 23) null else runCatching {
        @android.annotation.SuppressLint("BatteryLife")
        val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName"))
        PendingIntent.getActivity(this, BATTERY_REQ, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }.getOrNull()

    override fun onCreate() {
        super.onCreate()
        ClipboardSyncNotifications.addListener(resultListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAndCleanup(); return START_NOT_STICKY }
        createChannel(); startupDone = false
        if (!runCatching { startForegroundCompat(buildStatusNotification("启动中…")) }
                .onFailure { Timber.w(it, "clipboard sync FGS start not allowed") }.isSuccess) {
            notifyResumeNeeded("系统不允许后台启动同步，点按重新开启")
            stopSelf(startId); return START_NOT_STICKY
        }
        acquireKeepAlive(); registerLinkWatchers()
        // 有设备请求配对时弹通知（剪切板管理页没在前台时也要让用户知道有人在等确认）。
        ClipboardPeerSync.onPairingRequest = { p ->
            notifyHandler.post {
                runCatching {
                    createChannel()
                    notificationManager.notify(PAIRING_NOTIFY_ID, NotificationCompat.Builder(this, resultChannelId)
                        .setSmallIcon(R.drawable.ic_baseline_sync_24)
                        .setContentTitle("有设备请求配对")
                        .setContentText("${p.peerName.ifBlank { p.peerId.take(8) }}：${p.code}")
                        .setStyle(NotificationCompat.BigTextStyle().bigText(
                            "${p.peerName.ifBlank { p.peerId.take(8) }} 请求与这台设备配对。\n" +
                                "校验码 ${p.code} —— 点开剪切板管理页确认。"))
                        .setContentIntent(openManageIntent(false))
                        .setAutoCancel(true)
                        .setPriority(NotificationCompat.PRIORITY_DEFAULT).build())
                }
            }
        }
        runCatching { notificationManager.cancel(TIMEOUT_NOTIFY_ID) }
        notifyHandler.removeCallbacks(notifyRefresh); notifyHandler.post(notifyRefresh)
        startupJob?.cancel(); startupWatchdog?.let { notifyHandler.removeCallbacks(it) }; startupWatchdog = null
        startupJob = serviceScope.launch {
            try {
                withContext(Dispatchers.Main.immediate) { ClipboardPeerSync.start(this@ClipboardSyncForegroundService) }
                startupDone = true
                withContext(Dispatchers.Main.immediate) { scheduleNotifications() }
            } catch (e: Exception) {
                Timber.w(e, "clipboard peer sync startup failed")
                withContext(Dispatchers.Main.immediate) {
                    lastNotificationText = null
                    runCatching { notificationManager.notify(NOTIFY_ID, buildStatusNotification("启动失败：${e.message?.take(40) ?: e.javaClass.simpleName}")) }
                    stopNetworkOnly(); stopForegroundCompat(); stopSelf()
                }
            }
        }
        val watchdog = Runnable {
            if (!startupDone) {
                lastNotificationText = null
                runCatching { notificationManager.notify(NOTIFY_ID, buildStatusNotification("启动异常，已停留过久，请停止后重试")) }
            }
        }
        startupWatchdog = watchdog
        notifyHandler.postDelayed(watchdog, 45_000L)
        return START_STICKY
    }

    private fun scheduleNotifications() { notifyHandler.removeCallbacks(notifyRefresh); notifyHandler.post(notifyRefresh) }

    private val notifyRefresh = object : Runnable {
        override fun run() {
            val text = statusText()
            if (text != lastNotificationText) {
                lastNotificationText = text
                runCatching { notificationManager.notify(NOTIFY_ID, buildStatusNotification(text)) }
            }
            notifyHandler.postDelayed(this, 1000)
        }
    }

    private fun statusText(): String = when {
        !startupDone && ClipboardPeerSync.running -> "启动中…"
        ClipboardPeerSync.running -> {
            val paired = ClipboardPeerSync.trustedPeers().size
            val found = ClipboardPeerSync.devices().size
            "对等同步已开启 · 已配对 $paired 台 · 发现 $found 台"
        }
        else -> "同步已停止"
    } + (if (ClipboardPeerSync.running && batteryRestricted()) " · 受电池优化限制，后台可能被冻结" else "")

    private fun buildStatusNotification(text: String): Notification = NotificationCompat.Builder(this, CHANNEL_ID).setSmallIcon(R.drawable.ic_baseline_sync_24).setContentTitle("剪切板同步").setContentText(text).setContentIntent(openManageIntent(false)).setOngoing(true).setPriority(NotificationCompat.PRIORITY_LOW).setCategory(NotificationCompat.CATEGORY_SERVICE).addAction(NotificationCompat.Action.Builder(0, "停止同步", stopActionIntent()).build())
        .apply { if (batteryRestricted()) batteryExemptIntent()?.let { addAction(NotificationCompat.Action.Builder(0, "允许后台运行", it).build()) } }.build()

    private fun buildResultNotification(result: ClipboardSyncResult): Notification = NotificationCompat.Builder(this, resultChannelId).setSmallIcon(R.drawable.ic_baseline_sync_24).setContentTitle("剪切板同步有变动").setContentText(result.headline()).setStyle(NotificationCompat.BigTextStyle().bigText(result.headline())).setContentIntent(openManageIntent(true)).setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_DEFAULT).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(NotificationCompat.Builder(this, resultChannelId).setSmallIcon(R.drawable.ic_baseline_sync_24).setContentTitle("剪切板同步").setContentText("同步完成").build()).build()

    private fun openManageIntent(showResult: Boolean) = PendingIntent.getActivity(this, OPEN_REQ + if (showResult) 1 else 0, Intent(this, ClipboardManageActivity::class.java).putExtra("show_sync_result", showResult), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun stopActionIntent() = PendingIntent.getService(this, STOP_REQ, Intent(this, ClipboardSyncForegroundService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            if (notificationManager.getNotificationChannel(CHANNEL_ID) == null) notificationManager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "剪切板局域网同步", NotificationManager.IMPORTANCE_LOW))
            if (notificationManager.getNotificationChannel(resultChannelId) == null) notificationManager.createNotificationChannel(NotificationChannel(resultChannelId, "剪切板条目变动", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    /**
     * Android 15 起 dataSync 前台服务每 24 小时最多跑 6 小时，到点系统调用 onTimeout 强停。
     * 34+ 改用 connectedDevice（局域网设备互联，无时长上限），失败再退回 dataSync。
     */
    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            val ok = runCatching { startForeground(NOTIFY_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
                .onFailure { Timber.w("connectedDevice FGS rejected, falling back to dataSync: %s", it.javaClass.simpleName) }.isSuccess
            if (!ok) startForeground(NOTIFY_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(NOTIFY_ID, n)
    }

    private fun stopForegroundCompat() { if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else { @Suppress("DEPRECATION") stopForeground(true) } }

    private fun stopNetworkOnly() {
        ClipboardPeerSync.onPairingRequest = null
        ClipboardPeerSync.stop()
        startupJob = null
        releaseKeepAlive(); unregisterLinkWatchers()
    }

    private fun stopAndCleanup() {
        stopNetworkOnly()
        notifyHandler.removeCallbacksAndMessages(null)
        startupWatchdog?.let { notifyHandler.removeCallbacks(it) }; startupWatchdog = null
        startupDone = true
        stopForegroundCompat(); stopSelf()
    }

    override fun onDestroy() {
        ClipboardSyncNotifications.removeListener(resultListener)
        notifyHandler.removeCallbacksAndMessages(null)
        startupJob?.cancel(); startupWatchdog?.let { notifyHandler.removeCallbacks(it) }; startupWatchdog = null
        serviceScope.cancel()
        stopNetworkOnly()
        super.onDestroy()
    }

    private fun notifyResumeNeeded(text: String) {
        runCatching {
            createChannel()
            notificationManager.notify(TIMEOUT_NOTIFY_ID, NotificationCompat.Builder(this, resultChannelId).setSmallIcon(R.drawable.ic_baseline_sync_24)
                .setContentTitle("剪切板同步已暂停").setContentText(text)
                .setContentIntent(openManageIntent(false)).setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_DEFAULT).build())
        }
    }

    @Volatile private var timedOut = false
    override fun onTimeout(startId: Int) {
        if (timedOut) return
        timedOut = true
        Timber.w("clipboard sync service timed out; user must reopen sync")
        stopNetworkOnly(); stopForegroundCompat()
        runCatching {
            notificationManager.notify(TIMEOUT_NOTIFY_ID, NotificationCompat.Builder(this, resultChannelId).setSmallIcon(R.drawable.ic_baseline_sync_24)
                .setContentTitle("剪切板同步已被系统暂停").setContentText("已达到系统后台运行时长上限，同步已断开，点按重新开启")
                .setContentIntent(openManageIntent(false)).setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_DEFAULT).build())
        }
        stopSelf(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) { onTimeout(startId) }
}