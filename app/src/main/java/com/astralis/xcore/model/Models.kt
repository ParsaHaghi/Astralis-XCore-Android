package com.astralis.xcore.model

enum class ProxyProtocol { VLESS, VMESS, TROJAN }
enum class TransportType { XHTTP, WS }
enum class SecurityType { NONE, TLS, REALITY }
enum class UploadFixMode { OFF, PACKET_UP, STREAM_UP }
enum class RoutingMode { RULE, GLOBAL, DIRECT }
enum class NotificationTapAction(val label: String) {
    DISCONNECT("Disconnect VPN"),
    OPEN_APP("Open App")
}
enum class PowerProfile(val pollIntervalMs: Long, val label: String) {
    ULTRA_ECO(3000L, "Ultra Eco (0Hz bg)"),
    BALANCED(1500L, "Balanced")
}

data class ProxyProfile(
    val id: String,
    val name: String,
    val protocol: ProxyProtocol,
    val address: String,
    val port: Int,
    val uuid: String = "",
    val password: String = "",
    val vlessEncryption: String = "none",
    val vmessSecurity: String = "auto",
    val network: TransportType,
    val host: String = "",
    val path: String = "/",
    val xhttpMode: String = "auto",
    val xhttpExtraJson: String = "",
    val wsEarlyData: Int = 0,
    val wsHeartbeatSec: Int = 15,
    val security: SecurityType = SecurityType.TLS,
    val sni: String = "",
    val alpn: List<String> = emptyList(),
    val fingerprint: String = "chrome",
    val realityPublicKey: String = "",
    val realityShortId: String = "",
    val realitySpiderX: String = "/",
    val pinnedPeerCertSha256: String = "",
    val verifyPeerCertByName: String = "",
    val lastPingMs: Int? = null,
    val lastRealDelayMs: Int? = null,
    val isStarred: Boolean = false,
    val lastConnectedAt: Long = 0L,
    val groupId: String = "manual"
)

data class SubscriptionGroup(
    val id: String,
    val name: String,
    val url: String,
    val nodeCount: Int = 0,
    val usedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireAtMs: Long = 0L,
    val lastUpdatedMs: Long = 0L
)

data class AppPrefs(
    val socksPort: Int = 10828,
    val httpPort: Int = 10829,
    val routingMode: RoutingMode = RoutingMode.RULE,
    val uploadFixMode: UploadFixMode = UploadFixMode.OFF,
    val powerProfile: PowerProfile = PowerProfile.ULTRA_ECO,
    val bypassLan: Boolean = true,
    val activeProfileId: String? = null,
    val lastConnectedProfileId: String? = null,
    val notifTapAction: NotificationTapAction = NotificationTapAction.DISCONNECT,
    val showNotifSpeed: Boolean = false
)

data class RuntimeSnapshot(
    val connected: Boolean = false,
    val activeNodeId: String? = null,
    val activeNodeName: String? = null,
    val connectedSinceMs: Long = 0L,
    val downBytesPerSec: Long = 0L,
    val upBytesPerSec: Long = 0L,
    val totalBytes: Long = 0L,
    val lastError: String? = null,
    val coreVersion: String = "v26",
    val pid: Int = 0
)
