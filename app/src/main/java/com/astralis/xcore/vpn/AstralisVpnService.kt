package com.astralis.xcore.vpn

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.system.Os
import androidx.core.app.NotificationCompat
import com.astralis.xcore.core.XrayConfigBuilder
import com.astralis.xcore.model.AppPrefs
import com.astralis.xcore.model.NotificationTapAction
import com.astralis.xcore.model.PowerProfile
import com.astralis.xcore.model.ProxyProfile
import com.astralis.xcore.model.RuntimeSnapshot
import com.astralis.xcore.ui.MainActivity
import hev.htproxy.TProxyService
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * Process-safe state bridge backed by filesDir/vpn_state.json so the UI process
 * can always observe truthful VPN state without waking the :vpn daemon.
 */
object VpnStateBridge {
    private const val STATE_FILE = "vpn_state.json"

    fun write(context: Context, snap: RuntimeSnapshot) {
        runCatching {
            val target = File(context.filesDir, STATE_FILE)
            val tmp = File(context.filesDir, "$STATE_FILE.tmp")
            val json = JSONObject().apply {
                put("connected", snap.connected)
                put("activeNodeId", snap.activeNodeId ?: JSONObject.NULL)
                put("activeNodeName", snap.activeNodeName ?: JSONObject.NULL)
                put("connectedSinceMs", snap.connectedSinceMs)
                put("lastError", snap.lastError ?: JSONObject.NULL)
                put("coreVersion", snap.coreVersion)
                put("pid", snap.pid)
            }
            tmp.writeText(json.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(json.toString())
                tmp.delete()
            }
        }
    }

    fun read(context: Context): RuntimeSnapshot {
        return runCatching {
            val file = File(context.filesDir, STATE_FILE)
            if (!file.exists()) return RuntimeSnapshot()
            val json = JSONObject(file.readText())
            val rawConnected = json.optBoolean("connected", false)
            val pid = json.optInt("pid", 0)
            val isAlive = if (rawConnected && pid > 0) {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val procs = am?.runningAppProcesses
                if (procs != null) {
                    procs.any { it.pid == pid && it.processName.endsWith(":vpn") }
                } else {
                    true
                }
            } else {
                false
            }
            RuntimeSnapshot(
                connected = isAlive,
                activeNodeId = json.optString("activeNodeId").takeIf { it.isNotBlank() && it != "null" },
                activeNodeName = json.optString("activeNodeName").takeIf { it.isNotBlank() && it != "null" },
                connectedSinceMs = if (isAlive) json.optLong("connectedSinceMs", 0L) else 0L,
                lastError = json.optString("lastError").takeIf { it.isNotBlank() && it != "null" },
                coreVersion = json.optString("coreVersion", "v26"),
                pid = if (isAlive) pid else 0
            )
        }.getOrDefault(RuntimeSnapshot())
    }
}

/**
 * Isolated (:vpn) ultra-low-power Android VpnService combining:
 * - AndroidLibXrayLite (Xray-core v26.12.11) for XHTTP & WebSocket proxying
 * - hev-socks5-tunnel (2.21.0) in C for lean low-CPU TUN <-> SOCKS5 forwarding
 *
 * Lifecycle & memory invariants:
 * - Runs in android:process=":vpn" with START_NOT_STICKY.
 * - On disconnect/revoke, stops tunnel + core, clears notification, broadcasts state,
 *   and exits the :vpn process so 100% of Go/C heap memory is returned to Android immediately.
 * - Notification speed updates drop to 0 Hz when disabled OR when the screen is off.
 */
class AstralisVpnService : VpnService() {

    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var vpnInterface: ParcelFileDescriptor? = null
    private var coreController: CoreController? = null

    @Volatile private var connected = false
    @Volatile private var activeNodeId: String? = null
    @Volatile private var activeNodeName: String = "Astralis"
    @Volatile private var connectedSinceMs = 0L
    @Volatile private var lastError: String? = null
    @Volatile private var coreVersion = "v26"
    @Volatile private var notifTapAction = NotificationTapAction.DISCONNECT
    @Volatile private var showNotifSpeed = false
    @Volatile private var powerProfile = PowerProfile.ULTRA_ECO
    @Volatile private var screenReceiverRegistered = false
    @Volatile private var shuttingDown = false

    private var lastRx = 0L
    private var lastTx = 0L
    private var lastSampleMs = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> stopSpeedTicker()
                Intent.ACTION_SCREEN_ON -> if (connected && showNotifSpeed) startSpeedTicker()
            }
        }
    }

    private val speedRunnable = object : Runnable {
        override fun run() {
            if (!connected || !showNotifSpeed || shuttingDown) return
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isInteractive) return

            val uid = Process.myUid()
            val rx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
            val tx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
            val now = System.currentTimeMillis()
            val elapsedSec = maxOf(0.5, (now - lastSampleMs) / 1000.0)
            val dlRate = ((rx - lastRx).coerceAtLeast(0L) / elapsedSec).toLong()
            val ulRate = ((tx - lastTx).coerceAtLeast(0L) / elapsedSec).toLong()
            lastRx = rx
            lastTx = tx
            lastSampleMs = now

            updateNotification(
                title = "ASTRALIS • ${activeNodeName.take(20)}",
                text = "↓ ${formatRateMinimal(dlRate)}   ↑ ${formatRateMinimal(ulRate)}",
                showActions = true
            )

            val baseMs = if (powerProfile == PowerProfile.BALANCED) 2000L else 3000L
            val delay = if (pm.isPowerSaveMode) maxOf(baseMs, 5000L) else baseMs
            mainHandler.postDelayed(this, delay)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownAndReleaseMemory(errorMsg = null)
                return START_NOT_STICKY
            }
            ACTION_UPDATE_NOTIF -> {
                if (connected && !shuttingDown) {
                    notifTapAction = runCatching {
                        NotificationTapAction.valueOf(intent.getStringExtra(EXTRA_TAP_ACTION) ?: "DISCONNECT")
                    }.getOrDefault(NotificationTapAction.DISCONNECT)
                    showNotifSpeed = intent.getBooleanExtra(EXTRA_SHOW_SPEED, false)
                    powerProfile = runCatching {
                        PowerProfile.valueOf(intent.getStringExtra(EXTRA_POWER_PROFILE) ?: "ULTRA_ECO")
                    }.getOrDefault(PowerProfile.ULTRA_ECO)
                    applyNotificationMode()
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                shuttingDown = false
                mainHandler.removeCallbacksAndMessages(null)
                val configJson = intent.getStringExtra(EXTRA_CONFIG_JSON).orEmpty()
                val nodeName = intent.getStringExtra(EXTRA_NODE_NAME) ?: "Astralis Node"
                val nodeId = intent.getStringExtra(EXTRA_NODE_ID)
                val socksPort = intent.getIntExtra(EXTRA_SOCKS_PORT, 10808)
                notifTapAction = runCatching {
                    NotificationTapAction.valueOf(intent.getStringExtra(EXTRA_TAP_ACTION) ?: "DISCONNECT")
                }.getOrDefault(NotificationTapAction.DISCONNECT)
                showNotifSpeed = intent.getBooleanExtra(EXTRA_SHOW_SPEED, false)
                powerProfile = runCatching {
                    PowerProfile.valueOf(intent.getStringExtra(EXTRA_POWER_PROFILE) ?: "ULTRA_ECO")
                }.getOrDefault(PowerProfile.ULTRA_ECO)

                activeNodeName = nodeName
                startForeground(
                    NOTIF_ID,
                    buildNotification(
                        title = "ASTRALIS // XCore",
                        text = "Connecting • $nodeName",
                        showActions = true
                    )
                )
                worker.execute {
                    startTunnel(configJson, nodeName, nodeId, socksPort)
                }
                return START_NOT_STICKY
            }
            else -> {
                // Unexpected null/unknown restart — never stay resident in RAM
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun startTunnel(configJson: String, nodeName: String, nodeId: String?, socksPort: Int) {
        stopTunnelInternal()
        try {
            runCatching {
                Os.setenv("GOMEMLIMIT", "40MiB", true)
                Os.setenv("GOGC", "50", true)
            }

            Libv2ray.initCoreEnv(filesDir.absolutePath, "")
            coreVersion = runCatching { Libv2ray.checkVersionX() }.getOrDefault("Xray v26")

            val callback = object : CoreCallbackHandler {
                override fun startup(): Long = 0L
                override fun shutdown(): Long = 0L
                override fun onEmitStatus(p0: Long, p1: String?): Long {
                    if (!p1.isNullOrBlank() && (p1.contains("error", true) || p1.contains("failed", true))) {
                        lastError = p1.take(240)
                    }
                    return 0L
                }
            }

            // Pick collision-free loopback ports if preferred port (e.g., 10828) is occupied by another VPN
            val effectiveSocksPort = findFreePort(socksPort)
            val effectiveHttpPort = findFreePort(if (effectiveSocksPort == socksPort) socksPort + 1 else effectiveSocksPort + 1)
            val patchedConfig = if (effectiveSocksPort != socksPort || effectiveHttpPort != socksPort + 1) {
                patchInboundPorts(configJson, effectiveSocksPort, effectiveHttpPort)
            } else {
                configJson
            }

            val ctrl = Libv2ray.newCoreController(callback)
            ctrl.startLoop(patchedConfig, 0)
            coreController = ctrl

            val builder = Builder()
                .setSession("ASTRALIS XCore")
                .setMtu(1500)
                .addAddress("10.10.14.1", 30)
                .addRoute("0.0.0.0", 0)
                // Virtual mapdns IP inside 10.10.14.0/30 so domains are passed directly to Xray SOCKS5
                .addDnsServer("10.10.14.2")
                .setBlocking(false)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }
            runCatching { builder.addDisallowedApplication(packageName) }

            val pfd = builder.establish() ?: error("Failed to establish Android VPN interface.")
            vpnInterface = pfd

            val yamlFile = File(cacheDir, "tproxy.yaml")
            yamlFile.writeText(
                """
                tunnel:
                  mtu: 1500
                  ipv4: 10.10.14.1
                socks5:
                  port: $effectiveSocksPort
                  address: 127.0.0.1
                  udp: 'udp'
                mapdns:
                  address: 10.10.14.2
                  port: 53
                  network: 198.18.0.0
                  netmask: 255.254.0.0
                  cache-size: 10000
                misc:
                  task-stack-size: 86016
                  connect-timeout: 10000
                  tcp-read-write-timeout: 300000
                  udp-read-write-timeout: 60000
                  udp-new-timeout: 10000
                  log-level: warn
                """.trimIndent()
            )

            val started = TProxyService.TProxyStartService(yamlFile.absolutePath, pfd.fd)
            if (!started) {
                error("hev-socks5-tunnel failed to start.")
            }

            connected = true
            activeNodeId = nodeId
            activeNodeName = nodeName
            connectedSinceMs = System.currentTimeMillis()
            lastError = null
            publishState()

            mainHandler.post { applyNotificationMode() }
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            shutdownAndReleaseMemory(errorMsg = msg)
        }
    }

    private fun applyNotificationMode() {
        if (!connected || shuttingDown) return
        val hint = if (notifTapAction == NotificationTapAction.DISCONNECT) "Tap to disconnect" else "Connected"
        if (showNotifSpeed) {
            val uid = Process.myUid()
            lastRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
            lastTx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
            lastSampleMs = System.currentTimeMillis()
            updateNotification(
                title = "ASTRALIS • ${activeNodeName.take(20)}",
                text = "↓ 0 B/s   ↑ 0 B/s",
                showActions = true
            )
            registerScreenReceiver()
            startSpeedTicker()
        } else {
            stopSpeedTicker()
            unregisterScreenReceiver()
            updateNotification(
                title = "ASTRALIS // XCore",
                text = "$hint • $activeNodeName",
                showActions = true
            )
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(screenReceiver, filter)
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { unregisterReceiver(screenReceiver) }
        screenReceiverRegistered = false
    }

    private fun startSpeedTicker() {
        mainHandler.removeCallbacks(speedRunnable)
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isInteractive || !showNotifSpeed || !connected || shuttingDown) return
        val baseMs = if (powerProfile == PowerProfile.BALANCED) 2000L else 3000L
        val delay = if (pm.isPowerSaveMode) maxOf(baseMs, 5000L) else baseMs
        mainHandler.postDelayed(speedRunnable, delay)
    }

    private fun stopSpeedTicker() {
        mainHandler.removeCallbacks(speedRunnable)
    }

    private fun shutdownAndReleaseMemory(errorMsg: String?) {
        if (shuttingDown) return
        shuttingDown = true
        stopSpeedTicker()
        unregisterScreenReceiver()
        worker.execute {
            stopTunnelInternal()
            lastError = errorMsg
            publishState()
            mainHandler.post {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIF_ID)
                stopSelf()
                // Exit isolated :vpn process so Go/C native memory is returned to Android immediately
                mainHandler.postDelayed({
                    Process.killProcess(Process.myPid())
                }, 120L)
            }
        }
    }

    private fun stopTunnelInternal() {
        runCatching {
            if (TProxyService.TProxyIsRunning()) {
                TProxyService.TProxyStopService()
            }
        }
        runCatching { vpnInterface?.close() }
        vpnInterface = null

        runCatching {
            coreController?.let { if (it.isRunning) it.stopLoop() }
        }
        coreController = null

        connected = false
        connectedSinceMs = 0L
    }

    private fun publishState() {
        val snap = RuntimeSnapshot(
            connected = connected,
            activeNodeId = activeNodeId,
            activeNodeName = activeNodeName,
            connectedSinceMs = connectedSinceMs,
            lastError = lastError,
            coreVersion = coreVersion,
            pid = if (connected) Process.myPid() else 0
        )
        VpnStateBridge.write(this, snap)
        val bcast = Intent(ACTION_VPN_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_CONNECTED, snap.connected)
            putExtra(EXTRA_NODE_ID, snap.activeNodeId)
            putExtra(EXTRA_NODE_NAME, snap.activeNodeName)
            putExtra(EXTRA_CONNECTED_SINCE, snap.connectedSinceMs)
            putExtra(EXTRA_LAST_ERROR, snap.lastError)
            putExtra(EXTRA_CORE_VERSION, snap.coreVersion)
        }
        sendBroadcast(bcast)
    }

    override fun onRevoke() {
        shutdownAndReleaseMemory(errorMsg = null)
        super.onRevoke()
    }

    override fun onDestroy() {
        stopSpeedTicker()
        unregisterScreenReceiver()
        stopTunnelInternal()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun updateNotification(title: String, text: String, showActions: Boolean) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(title, text, showActions))
    }

    private fun buildNotification(title: String, text: String, showActions: Boolean): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Astralis VPN", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ch)
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val stopIntent = Intent(this, AstralisVpnService::class.java).apply {
            action = ACTION_STOP
        }

        val bodyIntent = if (notifTapAction == NotificationTapAction.DISCONNECT) {
            PendingIntent.getService(this, REQ_BODY_STOP, stopIntent, flags)
        } else {
            PendingIntent.getActivity(this, REQ_BODY_OPEN, openIntent, flags)
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(bodyIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (showActions) {
            val openBtnPi = PendingIntent.getActivity(this, REQ_BTN_OPEN, openIntent, flags)
            val stopBtnPi = PendingIntent.getService(this, REQ_BTN_STOP, stopIntent, flags)
            builder.addAction(0, "Open", openBtnPi)
            builder.addAction(0, "Disconnect", stopBtnPi)
        }
        return builder.build()
    }

    private fun findFreePort(preferred: Int): Int {
        runCatching {
            ServerSocket(preferred, 1, InetAddress.getByName("127.0.0.1")).use { return preferred }
        }
        return runCatching {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }.getOrDefault(preferred)
    }

    private fun patchInboundPorts(configJson: String, socksPort: Int, httpPort: Int): String =
        runCatching {
            val root = JSONObject(configJson)
            val inbounds = root.optJSONArray("inbounds") ?: return configJson
            for (i in 0 until inbounds.length()) {
                val obj = inbounds.optJSONObject(i) ?: continue
                when (obj.optString("tag")) {
                    "socks-in" -> obj.put("port", socksPort)
                    "http-in" -> obj.put("port", httpPort)
                }
            }
            root.toString()
        }.getOrDefault(configJson)

    private fun formatRateMinimal(bytesPerSec: Long): String = when {
        bytesPerSec >= 1_048_576L -> String.format("%.1f MB/s", bytesPerSec / 1_048_576.0)
        bytesPerSec >= 1024L -> String.format("%.0f KB/s", bytesPerSec / 1024.0)
        else -> "$bytesPerSec B/s"
    }

    companion object {
        const val ACTION_START = "com.astralis.xcore.START"
        const val ACTION_STOP = "com.astralis.xcore.STOP"
        const val ACTION_UPDATE_NOTIF = "com.astralis.xcore.UPDATE_NOTIF"
        const val ACTION_VPN_STATE = "com.astralis.xcore.VPN_STATE"

        const val EXTRA_CONFIG_JSON = "config_json"
        const val EXTRA_NODE_NAME = "node_name"
        const val EXTRA_NODE_ID = "node_id"
        const val EXTRA_SOCKS_PORT = "socks_port"
        const val EXTRA_TAP_ACTION = "tap_action"
        const val EXTRA_SHOW_SPEED = "show_speed"
        const val EXTRA_POWER_PROFILE = "power_profile"

        const val EXTRA_CONNECTED = "connected"
        const val EXTRA_CONNECTED_SINCE = "connected_since"
        const val EXTRA_LAST_ERROR = "last_error"
        const val EXTRA_CORE_VERSION = "core_version"

        private const val CHANNEL_ID = "astralis_vpn_low_power"
        private const val NOTIF_ID = 1001
        private const val REQ_BODY_STOP = 2001
        private const val REQ_BODY_OPEN = 2002
        private const val REQ_BTN_OPEN = 2003
        private const val REQ_BTN_STOP = 2004

        fun createStartIntent(ctx: Context, profile: ProxyProfile, prefs: AppPrefs): Intent {
            return Intent(ctx, AstralisVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CONFIG_JSON, XrayConfigBuilder.build(profile, prefs))
                putExtra(EXTRA_NODE_NAME, profile.name)
                putExtra(EXTRA_NODE_ID, profile.id)
                putExtra(EXTRA_SOCKS_PORT, prefs.socksPort)
                putExtra(EXTRA_TAP_ACTION, prefs.notifTapAction.name)
                putExtra(EXTRA_SHOW_SPEED, prefs.showNotifSpeed)
                putExtra(EXTRA_POWER_PROFILE, prefs.powerProfile.name)
            }
        }

        fun createUpdateNotifIntent(ctx: Context, prefs: AppPrefs): Intent {
            return Intent(ctx, AstralisVpnService::class.java).apply {
                action = ACTION_UPDATE_NOTIF
                putExtra(EXTRA_TAP_ACTION, prefs.notifTapAction.name)
                putExtra(EXTRA_SHOW_SPEED, prefs.showNotifSpeed)
                putExtra(EXTRA_POWER_PROFILE, prefs.powerProfile.name)
            }
        }
    }
}
