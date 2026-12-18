package com.astralis.xcore.ui

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.astralis.xcore.R
import com.astralis.xcore.core.LowPowerMonitor
import com.astralis.xcore.core.ProfileStore
import com.astralis.xcore.core.RealDelayTester
import com.astralis.xcore.core.ShareLinkParser
import com.astralis.xcore.core.SubscriptionFetcher
import com.astralis.xcore.model.AppPrefs
import com.astralis.xcore.model.NotificationTapAction
import com.astralis.xcore.model.PowerProfile
import com.astralis.xcore.model.ProxyProfile
import com.astralis.xcore.model.RoutingMode
import com.astralis.xcore.model.RuntimeSnapshot
import com.astralis.xcore.model.SubscriptionGroup
import com.astralis.xcore.model.UploadFixMode
import com.astralis.xcore.vpn.AstralisVpnService
import com.astralis.xcore.vpn.VpnStateBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.ceil

/**
 * Ultra-low-power OLED (#000000) Android client for Astralis XCore (XHTTP & WS).
 */
class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var store: ProfileStore
    private lateinit var powerMonitor: LowPowerMonitor
    private lateinit var prefs: AppPrefs
    private var profiles: MutableList<ProxyProfile> = mutableListOf()
    private var subscriptions: MutableList<SubscriptionGroup> = mutableListOf()
    private val expandedGroupIds: MutableSet<String> = mutableSetOf()
    private var groupExpandInitialized = false
    private var currentTab = 0

    private var vpnSnapshot: RuntimeSnapshot = RuntimeSnapshot()
    private var isConnecting = false
    private var vpnReceiverRegistered = false
    private var delayJob: Job? = null

    private var lastRx = 0L
    private var lastTx = 0L
    private var lastSampleMs = 0L
    private val dlHistory = ArrayDeque<Long>()
    private val ulHistory = ArrayDeque<Long>()

    private lateinit var tvStatus: TextView
    private lateinit var tvProtoPill: TextView
    private lateinit var ivSignalWave: ImageView
    private lateinit var saturnHero: SaturnHeroView
    private lateinit var saturnFaceButton: View
    private lateinit var saturnStatusPill: View
    private lateinit var saturnStatusDot: View
    private lateinit var tvConnectLabel: TextView
    private lateinit var tvSubCue: TextView
    private lateinit var saturnStatsBlock: View
    private lateinit var tvNodeHost: TextView
    private lateinit var tvPing: TextView
    private lateinit var tvUptime: TextView
    private lateinit var tvTraffic: TextView
    private lateinit var tvDlRate: TextView
    private lateinit var tvUlRate: TextView
    private lateinit var dlSpark: SparklineView
    private lateinit var ulSpark: SparklineView
    private lateinit var teleDlSpark: SparklineView
    private lateinit var teleUlSpark: SparklineView
    private lateinit var nodesContainer: LinearLayout
    private lateinit var allNodesContainer: LinearLayout
    private lateinit var btnUpdateAllSubs: Button
    private lateinit var btnPingAll: Button
    private lateinit var btnRealDelayAll: Button
    private lateinit var btnUploadFix: Button
    private lateinit var btnModeRule: Button
    private lateinit var btnModeGlobal: Button
    private lateinit var btnModeDirect: Button
    private lateinit var btnPowerProfile: Button
    private lateinit var btnNotifTapAction: Button
    private lateinit var btnNotifSpeed: Button
    private lateinit var tvEngineInfo: TextView
    private lateinit var tvCoreStatus: TextView

    private lateinit var pages: List<View>
    private lateinit var bottomLabels: List<TextView>
    private lateinit var bottomIcons: List<ImageView>

    private val vpnStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AstralisVpnService.ACTION_VPN_STATE) return
            vpnSnapshot = RuntimeSnapshot(
                connected = intent.getBooleanExtra(AstralisVpnService.EXTRA_CONNECTED, false),
                activeNodeId = intent.getStringExtra(AstralisVpnService.EXTRA_NODE_ID),
                activeNodeName = intent.getStringExtra(AstralisVpnService.EXTRA_NODE_NAME),
                connectedSinceMs = intent.getLongExtra(AstralisVpnService.EXTRA_CONNECTED_SINCE, 0L),
                lastError = intent.getStringExtra(AstralisVpnService.EXTRA_LAST_ERROR),
                coreVersion = intent.getStringExtra(AstralisVpnService.EXTRA_CORE_VERSION) ?: "v26"
            )
            isConnecting = false
            if (vpnSnapshot.connected) {
                handler.removeCallbacks(telemetryRunnable)
                if (powerMonitor.shouldPollTelemetry()) {
                    val uid = Process.myUid()
                    lastRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
                    lastTx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
                    lastSampleMs = System.currentTimeMillis()
                    handler.post(telemetryRunnable)
                }
            } else {
                handler.removeCallbacks(telemetryRunnable)
                dlHistory.clear()
                ulHistory.clear()
                tvDlRate.text = "0 bps"
                tvUlRate.text = "0 bps"
                tvUptime.text = "UPTIME: --:--:--"
                tvTraffic.text = "TRAFFIC: --"
                dlSpark.setSeries(emptyList(), "#67E8F9")
                ulSpark.setSeries(emptyList(), "#A78BFA")
                teleDlSpark.setSeries(emptyList(), "#67E8F9")
                teleUlSpark.setSeries(emptyList(), "#A78BFA")
            }
            renderAll()
        }
    }

    private val telemetryRunnable = object : Runnable {
        override fun run() {
            if (!powerMonitor.shouldPollTelemetry()) return
            if (vpnSnapshot.connected) {
                sampleTraffic()
                val delay = powerMonitor.effectiveIntervalMs(prefs.powerProfile.pollIntervalMs)
                handler.postDelayed(this, delay)
            } else {
                renderStatusOnly()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = ProfileStore(this)
        powerMonitor = LowPowerMonitor(this)
        prefs = store.loadPrefs()
        profiles = store.loadProfiles().toMutableList()
        subscriptions = store.loadSubscriptions().toMutableList()
        reconcileOrphanNodes()

        bindViews()
        selectTab(0)
        vpnSnapshot = VpnStateBridge.read(this)
        renderAll()
    }

    override fun onStart() {
        super.onStart()
        powerMonitor.isUiVisible = true
        registerVpnReceiver()
        vpnSnapshot = VpnStateBridge.read(this)
        if (vpnSnapshot.connected) {
            isConnecting = false
            val uid = Process.myUid()
            lastRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
            lastTx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
            lastSampleMs = System.currentTimeMillis()
        }
        saturnHero.setHostActive(currentTab == 0 && powerMonitor.isInteractive())
        renderAll()
        handler.removeCallbacks(telemetryRunnable)
        if (vpnSnapshot.connected) {
            handler.post(telemetryRunnable)
        }
    }

    override fun onStop() {
        powerMonitor.isUiVisible = false
        saturnHero.setHostActive(false)
        unregisterVpnReceiver()
        handler.removeCallbacks(telemetryRunnable)
        super.onStop()
    }

    override fun onDestroy() {
        delayJob?.cancel()
        unregisterVpnReceiver()
        handler.removeCallbacks(telemetryRunnable)
        scope.cancel()
        val shouldReleaseGoMem = isFinishing && !isChangingConfigurations && RealDelayTester.coreLoadedInUi
        super.onDestroy()
        if (shouldReleaseGoMem) {
            // Free Go runtime memory loaded by RealDelayTester in the UI process without touching :vpn
            Handler(Looper.getMainLooper()).postDelayed({
                Process.killProcess(Process.myPid())
            }, 150L)
        }
    }

    private fun registerVpnReceiver() {
        if (vpnReceiverRegistered) return
        val filter = IntentFilter(AstralisVpnService.ACTION_VPN_STATE)
        ContextCompat.registerReceiver(this, vpnStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        vpnReceiverRegistered = true
    }

    private fun unregisterVpnReceiver() {
        if (!vpnReceiverRegistered) return
        runCatching { unregisterReceiver(vpnStateReceiver) }
        vpnReceiverRegistered = false
    }

    private fun reconcileOrphanNodes() {
        val validSubIds = subscriptions.map { it.id }.toSet()
        val dedupedSubs = subscriptions.distinctBy { it.url.trim() }.toMutableList()
        var changed = dedupedSubs.size != subscriptions.size
        subscriptions = dedupedSubs

        val normalizedProfiles = profiles.map { p ->
            if (p.groupId != "manual" && p.groupId !in validSubIds) {
                changed = true
                p.copy(groupId = "manual")
            } else p
        }.toMutableList()
        profiles = normalizedProfiles

        val activeCounts = profiles.groupingBy { it.groupId }.eachCount()
        subscriptions = subscriptions.map { s ->
            val cnt = activeCounts[s.id] ?: 0
            if (cnt != s.nodeCount) {
                changed = true
                s.copy(nodeCount = cnt)
            } else s
        }.toMutableList()

        if (changed) {
            store.saveSubscriptions(subscriptions)
            store.saveProfiles(profiles)
        }
    }

    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        tvProtoPill = findViewById(R.id.tvProtoPill)
        ivSignalWave = findViewById(R.id.ivSignalWave)
        saturnHero = findViewById(R.id.saturnHero)
        saturnFaceButton = findViewById(R.id.saturnFaceButton)
        saturnStatusPill = findViewById(R.id.saturnStatusPill)
        saturnStatusDot = findViewById(R.id.saturnStatusDot)
        tvConnectLabel = findViewById(R.id.tvConnectLabel)
        tvSubCue = findViewById(R.id.tvSubCue)
        saturnStatsBlock = findViewById(R.id.saturnStatsBlock)
        tvNodeHost = findViewById(R.id.tvNodeHost)
        tvPing = findViewById(R.id.tvPing)
        tvUptime = findViewById(R.id.tvUptime)
        tvTraffic = findViewById(R.id.tvTraffic)
        tvDlRate = findViewById(R.id.tvDlRate)
        tvUlRate = findViewById(R.id.tvUlRate)
        dlSpark = findViewById(R.id.dlSpark)
        ulSpark = findViewById(R.id.ulSpark)
        teleDlSpark = findViewById(R.id.teleDlSpark)
        teleUlSpark = findViewById(R.id.teleUlSpark)
        nodesContainer = findViewById(R.id.nodesContainer)
        allNodesContainer = findViewById(R.id.allNodesContainer)
        btnUpdateAllSubs = findViewById(R.id.btnUpdateAllSubs)
        btnPingAll = findViewById(R.id.btnPingAll)
        btnRealDelayAll = findViewById(R.id.btnRealDelayAll)
        btnUploadFix = findViewById(R.id.btnUploadFix)
        btnModeRule = findViewById(R.id.btnModeRule)
        btnModeGlobal = findViewById(R.id.btnModeGlobal)
        btnModeDirect = findViewById(R.id.btnModeDirect)
        btnPowerProfile = findViewById(R.id.btnPowerProfile)
        btnNotifTapAction = findViewById(R.id.btnNotifTapAction)
        btnNotifSpeed = findViewById(R.id.btnNotifSpeed)
        tvEngineInfo = findViewById(R.id.tvEngineInfo)
        tvCoreStatus = findViewById(R.id.tvCoreStatus)

        pages = listOf(
            findViewById(R.id.pageDashboard),
            findViewById(R.id.pageNodes),
            findViewById(R.id.pageProxies),
            findViewById(R.id.pageTelemetry),
            findViewById(R.id.pageSettings)
        )
        bottomLabels = listOf(
            findViewById(R.id.lblDashboard),
            findViewById(R.id.lblNodes),
            findViewById(R.id.lblProxies),
            findViewById(R.id.lblTelemetry),
            findViewById(R.id.lblSettings)
        )
        bottomIcons = listOf(
            findViewById(R.id.iconDashboard),
            findViewById(R.id.iconNodes),
            findViewById(R.id.iconProxies),
            findViewById(R.id.iconTelemetry),
            findViewById(R.id.iconSettings)
        )

        val navIds = listOf(
            R.id.navDashboard,
            R.id.navNodes,
            R.id.navProxies,
            R.id.navTelemetry,
            R.id.navSettings
        )
        for (i in 0..4) {
            findViewById<View>(navIds[i]).setOnClickListener { selectTab(i) }
        }

        saturnFaceButton.setOnClickListener {
            it.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90L).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(200L).start()
            }.start()
            if (vpnSnapshot.connected || isConnecting) disconnectVpn() else requestConnect()
        }
        tvStatus.setOnClickListener {
            val fullErr = vpnSnapshot.lastError
            if (!fullErr.isNullOrBlank()) {
                AlertDialog.Builder(this)
                    .setTitle("Connection Error")
                    .setMessage(fullErr)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
        tvPing.setOnClickListener {
            activeProfile()?.let { testSingleRealDelay(it) }
        }

        findViewById<View>(R.id.btnPasteClipboard).setOnClickListener { pasteFromClipboard() }
        findViewById<View>(R.id.btnNodesPaste).setOnClickListener { pasteFromClipboard() }
        btnUpdateAllSubs.setOnClickListener { refreshAllSubscriptions() }
        btnPingAll.setOnClickListener { pingAllNodesTcp() }
        btnRealDelayAll.setOnClickListener { testAllNodesRealDelay() }

        btnModeRule.setOnClickListener { updateRouting(RoutingMode.RULE) }
        btnModeGlobal.setOnClickListener { updateRouting(RoutingMode.GLOBAL) }
        btnModeDirect.setOnClickListener { updateRouting(RoutingMode.DIRECT) }

        btnUploadFix.setOnClickListener {
            val next = when (prefs.uploadFixMode) {
                UploadFixMode.OFF -> UploadFixMode.PACKET_UP
                UploadFixMode.PACKET_UP -> UploadFixMode.STREAM_UP
                UploadFixMode.STREAM_UP -> UploadFixMode.OFF
            }
            prefs = prefs.copy(uploadFixMode = next)
            store.savePrefs(prefs)
            renderAll()
            toast("Upload Fix: ${next.name}")
            if (vpnSnapshot.connected) requestConnect()
        }

        btnPowerProfile.setOnClickListener {
            val next = if (prefs.powerProfile == PowerProfile.ULTRA_ECO) {
                PowerProfile.BALANCED
            } else {
                PowerProfile.ULTRA_ECO
            }
            prefs = prefs.copy(powerProfile = next)
            store.savePrefs(prefs)
            pushNotifPrefsIfConnected()
            renderAll()
            toast("Power mode: ${next.label}")
        }

        btnNotifTapAction.setOnClickListener {
            val next = if (prefs.notifTapAction == NotificationTapAction.DISCONNECT) {
                NotificationTapAction.OPEN_APP
            } else {
                NotificationTapAction.DISCONNECT
            }
            prefs = prefs.copy(notifTapAction = next)
            store.savePrefs(prefs)
            pushNotifPrefsIfConnected()
            renderAll()
            toast("Notification tap: ${next.label}")
        }

        btnNotifSpeed.setOnClickListener {
            ensureNotificationPermissionIfNeeded()
            val next = !prefs.showNotifSpeed
            prefs = prefs.copy(showNotifSpeed = next)
            store.savePrefs(prefs)
            pushNotifPrefsIfConnected()
            renderAll()
            toast(if (next) "Notification speed: ON" else "Notification speed: OFF")
        }
    }

    private fun ensureNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }
    }

    private fun pushNotifPrefsIfConnected() {
        if (!VpnStateBridge.read(this).connected) return
        runCatching {
            startService(AstralisVpnService.createUpdateNotifIntent(this, prefs))
        }
    }

    private fun selectTab(idx: Int) {
        currentTab = idx
        val activeColor = Color.parseColor("#67E8F9")
        val dimColor = Color.parseColor("#94A3B8")
        for (i in pages.indices) {
            pages[i].visibility = if (i == idx) View.VISIBLE else View.GONE
            bottomLabels[i].setTextColor(if (i == idx) activeColor else dimColor)
            bottomIcons[i].setColorFilter(if (i == idx) activeColor else dimColor)
        }
        if (::saturnHero.isInitialized) {
            saturnHero.setHostActive(idx == 0 && powerMonitor.isUiVisible && powerMonitor.isInteractive())
        }
    }

    private fun updateRouting(mode: RoutingMode) {
        prefs = prefs.copy(routingMode = mode)
        store.savePrefs(prefs)
        renderAll()
        toast("Mode: ${mode.name}")
        if (vpnSnapshot.connected) requestConnect()
    }

    private fun activeProfile(): ProxyProfile? =
        profiles.firstOrNull { it.id == prefs.activeProfileId }
            ?: profiles.firstOrNull { it.id == prefs.lastConnectedProfileId }
            ?: profiles.firstOrNull()

    private fun effectivePingMs(p: ProxyProfile): Int {
        p.lastRealDelayMs?.takeIf { it > 0 }?.let { return it }
        p.lastPingMs?.takeIf { it > 0 }?.let { return it }
        return Int.MAX_VALUE
    }

    /**
     * Exact dashboard ordering:
     * 1) Last connected config first
     * 2) Starred configs next (ordered by lastConnectedAt desc, then lowest ping asc)
     * 3) Unstarred configs next (ordered by lastConnectedAt desc, then lowest ping asc)
     */
    private fun sortedForDashboard(): List<ProxyProfile> {
        val lastId = prefs.lastConnectedProfileId
        val comparator = Comparator<ProxyProfile> { a, b ->
            val aLast = if (a.id == lastId) 0 else 1
            val bLast = if (b.id == lastId) 0 else 1
            if (aLast != bLast) return@Comparator aLast - bLast

            val aStar = if (a.isStarred) 0 else 1
            val bStar = if (b.isStarred) 0 else 1
            if (aStar != bStar) return@Comparator aStar - bStar

            val aRecent = a.lastConnectedAt
            val bRecent = b.lastConnectedAt
            if (aRecent != bRecent) return@Comparator bRecent.compareTo(aRecent)

            val aPing = effectivePingMs(a)
            val bPing = effectivePingMs(b)
            if (aPing != bPing) return@Comparator aPing.compareTo(bPing)

            a.name.compareTo(b.name, ignoreCase = true)
        }
        val sorted = profiles.sortedWith(comparator)
        val starredCount = sorted.count { it.isStarred }
        val extraForLast = if (lastId != null && sorted.firstOrNull()?.id == lastId && sorted.firstOrNull()?.isStarred == false) 1 else 0
        val limit = maxOf(5, starredCount + extraForLast).coerceAtMost(12)
        return sorted.take(limit)
    }

    private fun toggleStar(node: ProxyProfile) {
        val idx = profiles.indexOfFirst { it.id == node.id }
        if (idx == -1) return
        val updated = profiles[idx].copy(isStarred = !profiles[idx].isStarred)
        profiles[idx] = updated
        store.saveProfiles(profiles)
        renderAll()
    }

    private fun selectNode(node: ProxyProfile) {
        prefs = prefs.copy(activeProfileId = node.id)
        store.savePrefs(prefs)
        renderAll()
    }

    private fun requestConnect() {
        if (activeProfile() == null) {
            toast("Tap + Paste to import a subscription URL or XHTTP/WS node first.")
            return
        }
        ensureNotificationPermissionIfNeeded()
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(prepare, REQ_VPN)
        } else {
            startVpnNow()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN && resultCode == Activity.RESULT_OK) {
            startVpnNow()
        }
    }

    private fun startVpnNow() {
        val node = activeProfile() ?: return
        val now = System.currentTimeMillis()

        // Record recency + last connected node for Dashboard smart sorting
        val idx = profiles.indexOfFirst { it.id == node.id }
        if (idx != -1) {
            profiles[idx] = profiles[idx].copy(lastConnectedAt = now)
            store.saveProfiles(profiles)
        }
        prefs = prefs.copy(activeProfileId = node.id, lastConnectedProfileId = node.id)
        store.savePrefs(prefs)

        val intent = AstralisVpnService.createStartIntent(this, node, prefs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        val uid = Process.myUid()
        lastRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
        lastTx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
        lastSampleMs = now
        isConnecting = true
        vpnSnapshot = vpnSnapshot.copy(activeNodeId = node.id, activeNodeName = node.name, lastError = null)
        renderAll()
        handler.removeCallbacks(telemetryRunnable)
        handler.postDelayed(telemetryRunnable, 1200L)
        toast("Starting ${node.name}...")
    }

    private fun disconnectVpn() {
        isConnecting = false
        startService(Intent(this, AstralisVpnService::class.java).apply {
            action = AstralisVpnService.ACTION_STOP
        })
        vpnSnapshot = vpnSnapshot.copy(connected = false)
        renderAll()
        handler.postDelayed({
            vpnSnapshot = VpnStateBridge.read(this)
            renderAll()
        }, 450L)
    }

    private fun nodeIdentityKey(p: ProxyProfile): String {
        val cred = if (p.protocol.name == "TROJAN") p.password else p.uuid
        return "${p.protocol.name}|${p.network.name}|${p.address.lowercase()}:${p.port}|${p.path}|$cred"
    }

    private fun mergeSubscriptionResult(res: SubscriptionFetcher.FetchOutcome) {
        val oldNodes = profiles.filter { it.groupId == res.group.id }
        val oldByKey = oldNodes.associateBy { nodeIdentityKey(it) }
        val oldByName = oldNodes.associateBy { "${it.name}|${it.address.lowercase()}:${it.port}" }

        var newActiveId = prefs.activeProfileId
        var newLastId = prefs.lastConnectedProfileId

        val merged = res.profiles.map { incoming ->
            val prev = oldByKey[nodeIdentityKey(incoming)]
                ?: oldByName["${incoming.name}|${incoming.address.lowercase()}:${incoming.port}"]
            if (prev != null) {
                if (newActiveId == prev.id) newActiveId = prev.id
                incoming.copy(
                    id = prev.id,
                    isStarred = prev.isStarred,
                    lastConnectedAt = prev.lastConnectedAt,
                    lastPingMs = prev.lastPingMs,
                    lastRealDelayMs = prev.lastRealDelayMs
                )
            } else {
                incoming
            }
        }

        profiles.removeAll { it.groupId == res.group.id }
        profiles.addAll(merged)
        store.saveProfiles(profiles)

        val subIdx = subscriptions.indexOfFirst { it.id == res.group.id || it.url.trim() == res.group.url.trim() }
        val updatedGroup = res.group.copy(nodeCount = merged.size)
        if (subIdx != -1) {
            subscriptions[subIdx] = updatedGroup
        } else {
            subscriptions.add(0, updatedGroup)
        }
        store.saveSubscriptions(subscriptions)

        if (newActiveId == null || profiles.none { it.id == newActiveId }) {
            newActiveId = merged.firstOrNull()?.id ?: profiles.firstOrNull()?.id
        }
        if (newLastId != null && profiles.none { it.id == newLastId }) {
            newLastId = null
        }
        prefs = prefs.copy(activeProfileId = newActiveId, lastConnectedProfileId = newLastId)
        store.savePrefs(prefs)
        expandedGroupIds.add(updatedGroup.id)
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            toast("Clipboard is empty.")
            return
        }

        if (ShareLinkParser.isHttpUrl(text)) {
            val existing = subscriptions.firstOrNull { it.url.trim() == text }
            toast(if (existing != null) "Updating ${existing.name}..." else "Syncing subscription...")
            scope.launch {
                runCatching {
                    SubscriptionFetcher.fetch(text, existing?.name.orEmpty(), existing?.id)
                }.onSuccess { res ->
                    mergeSubscriptionResult(res)
                    renderAll()
                    toast("Synced ${res.profiles.size} XHTTP/WS node(s) in ${res.group.name}")
                }.onFailure {
                    toast("Sub failed: ${it.message}")
                }
            }
        } else {
            val res = ShareLinkParser.parseMany(text, "manual")
            if (res.profiles.isNotEmpty()) {
                profiles.addAll(0, res.profiles)
                store.saveProfiles(profiles)
                if (prefs.activeProfileId == null) {
                    prefs = prefs.copy(activeProfileId = res.profiles.first().id)
                    store.savePrefs(prefs)
                }
                expandedGroupIds.add("manual")
                renderAll()
                toast("Imported ${res.profiles.size} node(s) (${res.skipped} skipped)")
            } else {
                toast("No valid XHTTP/WS link found.")
            }
        }
    }

    private fun refreshSingleSubscription(sub: SubscriptionGroup) {
        toast("Updating ${sub.name}...")
        scope.launch {
            runCatching {
                SubscriptionFetcher.fetch(sub.url, "", sub.id)
            }.onSuccess { res ->
                mergeSubscriptionResult(res)
                renderAll()
                toast("Updated ${res.group.name} (${res.profiles.size} nodes)")
            }.onFailure {
                toast("Update failed (${sub.name}): ${it.message}")
            }
        }
    }

    private fun refreshAllSubscriptions() {
        if (subscriptions.isEmpty()) {
            toast("No subscriptions yet.")
            return
        }
        btnUpdateAllSubs.text = "Updating..."
        btnUpdateAllSubs.isEnabled = false
        scope.launch {
            var ok = 0
            var fail = 0
            val copy = subscriptions.toList()
            for (sub in copy) {
                runCatching {
                    SubscriptionFetcher.fetch(sub.url, "", sub.id)
                }.onSuccess {
                    mergeSubscriptionResult(it)
                    ok++
                }.onFailure { fail++ }
            }
            btnUpdateAllSubs.text = "↻ Update Subs"
            btnUpdateAllSubs.isEnabled = true
            renderAll()
            toast("Updated $ok sub(s)" + if (fail > 0) ", $fail failed" else "")
        }
    }

    private fun confirmDeleteSubscription(sub: SubscriptionGroup) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${sub.name}?")
            .setMessage("Removes this subscription and its ${sub.nodeCount} node(s).")
            .setPositiveButton("Delete") { _, _ ->
                subscriptions.removeAll { it.id == sub.id }
                profiles.removeAll { it.groupId == sub.id }
                expandedGroupIds.remove(sub.id)
                store.saveSubscriptions(subscriptions)
                store.saveProfiles(profiles)
                if (prefs.activeProfileId != null && profiles.none { it.id == prefs.activeProfileId }) {
                    prefs = prefs.copy(activeProfileId = profiles.firstOrNull()?.id)
                    store.savePrefs(prefs)
                }
                renderAll()
                toast("Deleted ${sub.name}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pingAllNodesTcp() {
        if (profiles.isEmpty()) return
        if (delayJob?.isActive == true) {
            delayJob?.cancel()
            btnPingAll.text = "TCP Ping All"
            btnRealDelayAll.text = "Real Delay All"
            toast("Ping cancelled.")
            return
        }
        btnPingAll.text = "TCP: 0/${profiles.size}"
        delayJob = scope.launch {
            val sem = Semaphore(8)
            val snapshot = profiles.toList()
            var done = 0
            val results = snapshot.map { node ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val ms = runCatching {
                            val t0 = System.currentTimeMillis()
                            Socket().use { s ->
                                s.connect(InetSocketAddress(node.address, node.port), 3000)
                            }
                            (System.currentTimeMillis() - t0).toInt().coerceAtLeast(1)
                        }.getOrDefault(-1)
                        node.id to ms
                    }
                }
            }
            val map = mutableMapOf<String, Int>()
            for (d in results) {
                val (id, ms) = d.await()
                map[id] = ms
                done++
                btnPingAll.text = "TCP: $done/${snapshot.size}"
            }
            profiles = profiles.map { p -> map[p.id]?.let { p.copy(lastPingMs = it) } ?: p }.toMutableList()
            store.saveProfiles(profiles)
            btnPingAll.text = "TCP Ping All"
            renderAll()
            toast("TCP Ping finished.")
        }
    }

    private fun testAllNodesRealDelay() {
        if (profiles.isEmpty()) return
        if (delayJob?.isActive == true) {
            delayJob?.cancel()
            btnPingAll.text = "TCP Ping All"
            btnRealDelayAll.text = "Real Delay All"
            toast("Delay test cancelled.")
            return
        }
        btnRealDelayAll.text = "Real: 0/${profiles.size}"
        toast("Running real Xray delay (HTTPS 204)...")
        delayJob = scope.launch {
            val sem = Semaphore(4)
            val snapshot = profiles.toList()
            var done = 0
            val map = mutableMapOf<String, Int>()
            val jobs = snapshot.map { node ->
                async {
                    sem.withPermit {
                        val ms = RealDelayTester.measure(this@MainActivity, node, prefs)
                        map[node.id] = ms
                        done++
                        btnRealDelayAll.text = "Real: $done/${snapshot.size}"
                    }
                }
            }
            jobs.awaitAll()
            profiles = profiles.map { p -> map[p.id]?.let { p.copy(lastRealDelayMs = it) } ?: p }.toMutableList()
            store.saveProfiles(profiles)
            btnRealDelayAll.text = "Real Delay All"
            renderAll()
            val ok = map.values.count { it > 0 }
            toast("Real Delay: $ok/${snapshot.size} reachable")
        }
    }

    private fun testSingleRealDelay(node: ProxyProfile) {
        toast("Testing real delay: ${node.name}...")
        scope.launch {
            val ms = RealDelayTester.measure(this@MainActivity, node, prefs)
            val idx = profiles.indexOfFirst { it.id == node.id }
            if (idx != -1) {
                profiles[idx] = profiles[idx].copy(lastRealDelayMs = ms)
                store.saveProfiles(profiles)
            }
            renderAll()
            toast(if (ms > 0) "Real delay: ${ms} ms" else "Real delay timeout / error")
        }
    }

    private fun sampleTraffic() {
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

        dlHistory.addLast(dlRate)
        if (dlHistory.size > 20) dlHistory.removeFirst()
        ulHistory.addLast(ulRate)
        if (ulHistory.size > 20) ulHistory.removeFirst()

        tvDlRate.text = formatRate(dlRate)
        tvUlRate.text = formatRate(ulRate)
        dlSpark.setSeries(dlHistory.toList(), "#67E8F9")
        ulSpark.setSeries(ulHistory.toList(), "#A78BFA")
        teleDlSpark.setSeries(dlHistory.toList(), "#67E8F9")
        teleUlSpark.setSeries(ulHistory.toList(), "#A78BFA")
        if (vpnSnapshot.connectedSinceMs > 0L) {
            tvUptime.text = "UPTIME: ${formatDuration(now - vpnSnapshot.connectedSinceMs)}"
        }
        tvTraffic.text = "TRAFFIC: ${formatBytes(rx + tx)}"
        renderStatusOnly()
    }

    private fun renderStatusOnly() {
        val isConn = vpnSnapshot.connected
        val err = vpnSnapshot.lastError
        val dotColor: Int
        when {
            isConn -> {
                tvStatus.text = "STATUS: CONNECTED // SECURE •"
                tvStatus.setTextColor(0xFF34D399.toInt())
                tvConnectLabel.text = "DISCONNECT"
                tvConnectLabel.setTextColor(0xFFFFFFFF.toInt())
                saturnStatusPill.setBackgroundResource(R.drawable.bg_saturn_pill_on)
                dotColor = 0xFF9BF2BE.toInt()
                tvSubCue.visibility = View.GONE
                saturnStatsBlock.alpha = 1f
                saturnHero.setVisualState(SaturnHeroView.VisualState.CONNECTED)
                ivSignalWave.alpha = 1f
            }
            isConnecting -> {
                tvStatus.text = "STATUS: CONNECTING..."
                tvStatus.setTextColor(0xFFFFD37A.toInt())
                tvConnectLabel.text = "CONNECTING..."
                tvConnectLabel.setTextColor(0xFFFFF6E0.toInt())
                saturnStatusPill.setBackgroundResource(R.drawable.bg_saturn_pill_connecting)
                dotColor = 0xFFFFD37A.toInt()
                tvSubCue.visibility = View.GONE
                saturnStatsBlock.alpha = 0.68f
                saturnHero.setVisualState(SaturnHeroView.VisualState.CONNECTING)
                ivSignalWave.alpha = 0.72f
            }
            !err.isNullOrBlank() -> {
                val tail = err.substringAfterLast('>').trim().ifBlank { err }
                tvStatus.text = "ERR (tap): ${tail.take(30)}"
                tvStatus.setTextColor(0xFFFB7185.toInt())
                tvConnectLabel.text = "CONNECT"
                tvConnectLabel.setTextColor(0xFFEBEFF8.toInt())
                saturnStatusPill.setBackgroundResource(R.drawable.bg_saturn_pill_off)
                dotColor = 0xFFFB7185.toInt()
                tvSubCue.visibility = View.VISIBLE
                saturnStatsBlock.alpha = 0.46f
                saturnHero.setVisualState(SaturnHeroView.VisualState.DISCONNECTED)
                ivSignalWave.alpha = 0.4f
            }
            else -> {
                tvStatus.text = "STATUS: STANDBY // OFFLINE"
                tvStatus.setTextColor(0xFF94A3B8.toInt())
                tvConnectLabel.text = "CONNECT"
                tvConnectLabel.setTextColor(0xFFEBEFF8.toInt())
                saturnStatusPill.setBackgroundResource(R.drawable.bg_saturn_pill_off)
                dotColor = 0x99A8B8D0.toInt()
                tvSubCue.visibility = View.VISIBLE
                saturnStatsBlock.alpha = 0.46f
                saturnHero.setVisualState(SaturnHeroView.VisualState.DISCONNECTED)
                ivSignalWave.alpha = 0.45f
            }
        }
        saturnStatusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
    }

    private fun renderAll() {
        val active = activeProfile()
        renderStatusOnly()
        tvProtoPill.text = active?.let { "${it.protocol.name} • ${it.network.name}" } ?: "XHTTP • WS"
        tvNodeHost.text = "HOST: ${active?.address ?: "—"}"

        val activeReal = active?.lastRealDelayMs
        val activeTcp = active?.lastPingMs
        val heroPingText = when {
            activeReal != null && activeReal > 0 -> "REAL: ${activeReal} ms ↻"
            activeReal == -1 -> "REAL: err ↻"
            activeTcp != null && activeTcp > 0 -> "TCP: ${activeTcp} ms ↻"
            activeTcp == -1 -> "TCP: err ↻"
            else -> "PING: -- ms ↻"
        }
        val heroPingVal = activeReal ?: activeTcp
        tvPing.text = heroPingText
        tvPing.setTextColor(pingColor(heroPingVal))

        btnUploadFix.text = "UPLOAD FIX: ${prefs.uploadFixMode.name}"
        btnPowerProfile.text = "POWER: ${prefs.powerProfile.label}"
        btnNotifTapAction.text = "TAP NOTIF: ${prefs.notifTapAction.label.uppercase()}"
        btnNotifSpeed.text = if (prefs.showNotifSpeed) "NOTIF SPEED: ON (minimal)" else "NOTIF SPEED: OFF"
        btnNotifSpeed.setBackgroundResource(if (prefs.showNotifSpeed) R.drawable.bg_card_active else R.drawable.bg_card)
        btnNotifSpeed.setTextColor(if (prefs.showNotifSpeed) 0xFF34D399.toInt() else 0xFFCBD5E1.toInt())

        btnModeRule.setBackgroundResource(if (prefs.routingMode == RoutingMode.RULE) R.drawable.bg_card_active else R.drawable.bg_card)
        btnModeGlobal.setBackgroundResource(if (prefs.routingMode == RoutingMode.GLOBAL) R.drawable.bg_card_active else R.drawable.bg_card)
        btnModeDirect.setBackgroundResource(if (prefs.routingMode == RoutingMode.DIRECT) R.drawable.bg_card_active else R.drawable.bg_card)
        btnModeRule.setTextColor(if (prefs.routingMode == RoutingMode.RULE) 0xFFFFFFFF.toInt() else 0xFF94A3B8.toInt())
        btnModeGlobal.setTextColor(if (prefs.routingMode == RoutingMode.GLOBAL) 0xFFFFFFFF.toInt() else 0xFF94A3B8.toInt())
        btnModeDirect.setTextColor(if (prefs.routingMode == RoutingMode.DIRECT) 0xFFFFFFFF.toInt() else 0xFF94A3B8.toInt())

        tvEngineInfo.text = buildString {
            appendLine("Engine: ${vpnSnapshot.coreVersion}")
            appendLine("TUN: hev-socks5-tunnel 2.21.0 (:vpn)")
            appendLine("Mode: ${prefs.routingMode.name} | Upload Fix: ${prefs.uploadFixMode.name}")
            append("Node: ${active?.name ?: "none"}")
        }
        tvCoreStatus.text = buildString {
            appendLine("SOCKS5: 127.0.0.1:${prefs.socksPort}")
            appendLine("HTTP:   127.0.0.1:${prefs.httpPort}")
            appendLine("Subs:   ${subscriptions.size} | Nodes: ${profiles.size} (XHTTP/WS)")
            appendLine("Memory: :vpn exits completely on disconnect")
            append("Eco:    0 Hz polling when screen off / bg")
        }

        populateDashboardNodes(active?.id)
        populateGroupedSubscriptions(active?.id)
    }

    private fun populateDashboardNodes(activeId: String?) {
        nodesContainer.removeAllViews()
        val items = sortedForDashboard()
        if (items.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Tap + Paste to import a subscription URL or XHTTP/WS link."
                setTextColor(0xFF94A3B8.toInt())
                textSize = 12f
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setBackgroundResource(R.drawable.bg_card)
            }
            nodesContainer.addView(empty)
            return
        }
        for (node in items) {
            nodesContainer.addView(buildNodeRow(node, activeId, showLastBadge = node.id == prefs.lastConnectedProfileId, allowDelete = false))
        }
    }

    private fun populateGroupedSubscriptions(activeId: String?) {
        allNodesContainer.removeAllViews()
        if (profiles.isEmpty() && subscriptions.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No subscriptions or nodes yet. Tap + Paste Sub / Link above."
                setTextColor(0xFF94A3B8.toInt())
                textSize = 12f
                setPadding(dp(14), dp(14), dp(14), dp(14))
                setBackgroundResource(R.drawable.bg_card)
            }
            allNodesContainer.addView(empty)
            return
        }

        val activeGroupId = profiles.firstOrNull { it.id == activeId }?.groupId
            ?: subscriptions.firstOrNull()?.id
            ?: "manual"
        if (!groupExpandInitialized) {
            expandedGroupIds.add(activeGroupId)
            if (subscriptions.size <= 1) {
                subscriptions.forEach { expandedGroupIds.add(it.id) }
            }
            groupExpandInitialized = true
        }

        for (sub in subscriptions) {
            val groupNodes = profiles.filter { it.groupId == sub.id }
                .sortedWith(compareBy<ProxyProfile> { if (it.isStarred) 0 else 1 }
                    .thenBy { effectivePingMs(it) }
                    .thenBy { it.name.lowercase() })
            allNodesContainer.addView(buildSubscriptionCard(sub, groupNodes, activeId))
        }

        val manualNodes = profiles.filter { it.groupId == "manual" }
            .sortedWith(compareBy<ProxyProfile> { if (it.isStarred) 0 else 1 }
                .thenBy { effectivePingMs(it) }
                .thenBy { it.name.lowercase() })
        if (manualNodes.isNotEmpty()) {
            allNodesContainer.addView(buildManualGroupCard(manualNodes, activeId))
        }
    }

    private fun buildSubscriptionCard(
        sub: SubscriptionGroup,
        nodes: List<ProxyProfile>,
        activeId: String?
    ): LinearLayout {
        val isExpanded = sub.id in expandedGroupIds
        val containsActive = nodes.any { it.id == activeId }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF070C16.toInt())
                setStroke(dp(1), if (containsActive) 0xFF38BDF8.toInt() else 0xFF1E293B.toInt())
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        // Header Row
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                if (sub.id in expandedGroupIds) expandedGroupIds.remove(sub.id) else expandedGroupIds.add(sub.id)
                populateGroupedSubscriptions(activeId)
            }
        }

        header.addView(TextView(this).apply {
            text = if (isExpanded) "▾ " else "▸ "
            setTextColor(0xFF67E8F9.toInt())
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
        })

        header.addView(TextView(this).apply {
            text = sub.name
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        header.addView(TextView(this).apply {
            text = "${nodes.size}"
            setTextColor(0xFFCBD5E1.toInt())
            textSize = 10.5f
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = GradientDrawable().apply {
                setColor(0xFF111C2E.toInt())
                cornerRadius = dp(8).toFloat()
            }
        })

        header.addView(TextView(this).apply {
            text = "↻"
            setTextColor(0xFF67E8F9.toInt())
            textSize = 16f
            setPadding(dp(10), dp(2), dp(6), dp(2))
            setOnClickListener { refreshSingleSubscription(sub) }
        })

        header.addView(TextView(this).apply {
            text = "✕"
            setTextColor(0xFFFB7185.toInt())
            textSize = 14f
            setPadding(dp(6), dp(2), dp(2), dp(2))
            setOnClickListener { confirmDeleteSubscription(sub) }
        })
        card.addView(header)

        // Quota & Days Left Row
        val quotaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(6), dp(2), dp(4))
        }

        val trafficText = if (sub.totalBytes > 0L) {
            val remaining = (sub.totalBytes - sub.usedBytes).coerceAtLeast(0L)
            "${formatBytes(remaining)} left / ${formatBytes(sub.totalBytes)}"
        } else if (sub.usedBytes > 0L) {
            "Used ${formatBytes(sub.usedBytes)} • ∞"
        } else {
            "Traffic: Unlimited"
        }

        quotaRow.addView(TextView(this).apply {
            text = trafficText
            setTextColor(0xFF94A3B8.toInt())
            textSize = 10.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        val (daysText, daysColor) = formatDaysRemaining(sub.expireAtMs)
        quotaRow.addView(TextView(this).apply {
            text = daysText
            setTextColor(daysColor)
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
        })
        card.addView(quotaRow)

        // Thin usage progress bar when total quota is known
        if (sub.totalBytes > 0L) {
            val pct = ((sub.usedBytes.toDouble() / sub.totalBytes.toDouble()) * 100.0).toInt().coerceIn(0, 100)
            val fillColor = when {
                pct >= 90 -> 0xFFFB7185.toInt()
                pct >= 75 -> 0xFFFBBF24.toInt()
                else -> 0xFF38BDF8.toInt()
            }
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = pct
                val bg = GradientDrawable().apply {
                    setColor(0xFF172033.toInt())
                    cornerRadius = dp(2).toFloat()
                }
                val fg = ClipDrawable(
                    GradientDrawable().apply {
                        setColor(fillColor)
                        cornerRadius = dp(2).toFloat()
                    },
                    Gravity.START,
                    ClipDrawable.HORIZONTAL
                )
                progressDrawable = LayerDrawable(arrayOf(bg, fg)).apply {
                    setId(0, android.R.id.background)
                    setId(1, android.R.id.progress)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(3)
                ).apply { topMargin = dp(2); bottomMargin = dp(3) }
            }
            card.addView(bar)
        }

        if (sub.lastUpdatedMs > 0L) {
            card.addView(TextView(this).apply {
                text = "Updated ${formatRelativeAge(sub.lastUpdatedMs)}"
                setTextColor(0xFF64748B.toInt())
                textSize = 9.5f
                setPadding(dp(2), 0, 0, if (isExpanded) dp(8) else 0)
            })
        }

        if (isExpanded) {
            val listBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(2), 0, 0)
            }
            if (nodes.isEmpty()) {
                listBox.addView(TextView(this).apply {
                    text = "No supported XHTTP/WS nodes in this subscription."
                    setTextColor(0xFF64748B.toInt())
                    textSize = 11f
                    setPadding(dp(4), dp(6), dp(4), dp(4))
                })
            } else {
                for (node in nodes) {
                    listBox.addView(buildNodeRow(node, activeId, showLastBadge = false, allowDelete = true))
                }
            }
            card.addView(listBox)
        }

        return card
    }

    private fun buildManualGroupCard(nodes: List<ProxyProfile>, activeId: String?): LinearLayout {
        val isExpanded = "manual" in expandedGroupIds
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF070C16.toInt())
                setStroke(dp(1), 0xFF1E293B.toInt())
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                if ("manual" in expandedGroupIds) expandedGroupIds.remove("manual") else expandedGroupIds.add("manual")
                populateGroupedSubscriptions(activeId)
            }
        }
        header.addView(TextView(this).apply {
            text = if (isExpanded) "▾ " else "▸ "
            setTextColor(0xFF94A3B8.toInt())
            textSize = 14f
        })
        header.addView(TextView(this).apply {
            text = "Manual Nodes"
            setTextColor(0xFFE2E8F0.toInt())
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(this).apply {
            text = "${nodes.size}"
            setTextColor(0xFFCBD5E1.toInt())
            textSize = 10.5f
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = GradientDrawable().apply {
                setColor(0xFF111C2E.toInt())
                cornerRadius = dp(8).toFloat()
            }
        })
        card.addView(header)

        if (isExpanded) {
            val listBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            for (node in nodes) {
                listBox.addView(buildNodeRow(node, activeId, showLastBadge = false, allowDelete = true))
            }
            card.addView(listBox)
        }
        return card
    }

    private fun buildNodeRow(
        node: ProxyProfile,
        activeId: String?,
        showLastBadge: Boolean,
        allowDelete: Boolean
    ): LinearLayout {
        val selected = node.id == activeId
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(9), dp(8), dp(9))
            setBackgroundResource(if (selected) R.drawable.bg_card_active else R.drawable.bg_card)
            setOnClickListener { selectNode(node) }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }

        // Star button
        row.addView(TextView(this).apply {
            text = if (node.isStarred) "★" else "☆"
            setTextColor(if (node.isStarred) 0xFFFBBF24.toInt() else 0xFF64748B.toInt())
            textSize = 16f
            setPadding(dp(2), dp(2), dp(8), dp(2))
            setOnClickListener { toggleStar(node) }
        })

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = node.name
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (showLastBadge) {
            titleRow.addView(TextView(this).apply {
                text = "LAST"
                setTextColor(0xFF34D399.toInt())
                textSize = 8.5f
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(5), dp(1), dp(5), dp(1))
                background = GradientDrawable().apply {
                    setColor(0x2234D399)
                    cornerRadius = dp(4).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(4) }
            })
        }
        left.addView(titleRow)

        left.addView(TextView(this).apply {
            text = "[${node.protocol.name} • ${node.network.name}]  ${node.address}"
            setTextColor(0xFF94A3B8.toInt())
            textSize = 10f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(left)

        val displayPing = node.lastRealDelayMs ?: node.lastPingMs
        val pingPrefix = when {
            node.lastRealDelayMs != null -> "R "
            node.lastPingMs != null -> "T "
            else -> ""
        }
        val pingText = when (displayPing) {
            null -> "• --"
            -1 -> "${pingPrefix}err"
            else -> "${pingPrefix}${displayPing}ms"
        }

        row.addView(TextView(this).apply {
            text = pingText
            textSize = 10.5f
            setPadding(dp(6), dp(4), if (allowDelete) dp(6) else dp(2), dp(4))
            setTextColor(pingColor(displayPing))
            setOnClickListener { testSingleRealDelay(node) }
        })

        if (allowDelete) {
            row.addView(TextView(this).apply {
                text = "✕"
                setTextColor(0xFFFB7185.toInt())
                textSize = 13f
                setPadding(dp(6), dp(2), dp(2), dp(2))
                setOnClickListener {
                    profiles.removeAll { it.id == node.id }
                    store.saveProfiles(profiles)
                    reconcileOrphanNodes()
                    renderAll()
                }
            })
        }
        return row
    }

    private fun pingColor(ms: Int?): Int = when (ms) {
        null -> 0xFF64748B.toInt()
        in 1..179 -> 0xFF34D399.toInt()
        in 180..479 -> 0xFFFBBF24.toInt()
        else -> 0xFFFB7185.toInt()
    }

    private fun formatDaysRemaining(expireAtMs: Long): Pair<String, Int> {
        if (expireAtMs <= 0L) return "No expiry" to 0xFF64748B.toInt()
        val diffMs = expireAtMs - System.currentTimeMillis()
        if (diffMs < 0L) return "Expired" to 0xFFFB7185.toInt()
        val days = ceil(diffMs / 86_400_000.0).toInt()
        return when {
            days <= 1 -> "${days}d left" to 0xFFFBBF24.toInt()
            days <= 7 -> "${days}d left" to 0xFFFCD34D.toInt()
            else -> "${days}d left" to 0xFF34D399.toInt()
        }
    }

    private fun formatRelativeAge(tsMs: Long): String {
        val diffSec = ((System.currentTimeMillis() - tsMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60 -> "just now"
            diffSec < 3600 -> "${diffSec / 60}m ago"
            diffSec < 86_400 -> "${diffSec / 3600}h ago"
            else -> "${diffSec / 86_400}d ago"
        }
    }

    private fun formatRate(bytesPerSec: Long): String {
        val bits = bytesPerSec * 8.0
        return when {
            bits >= 1_000_000 -> String.format("%.1f Mbps", bits / 1_000_000.0)
            bits >= 1_000 -> String.format("%.1f Kbps", bits / 1_000.0)
            else -> "${bits.toInt()} bps"
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_073_741_824 -> String.format("%.1f GB", bytes / 1_073_741_824.0)
        bytes >= 1_048_576 -> String.format("%.1f MB", bytes / 1_048_576.0)
        bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun formatDuration(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return String.format("%02d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_VPN = 4201
        private const val REQ_NOTIF = 4202
    }
}
