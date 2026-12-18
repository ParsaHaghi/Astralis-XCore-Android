package com.astralis.xcore.core

import android.content.Context
import com.astralis.xcore.model.AppPrefs
import com.astralis.xcore.model.NotificationTapAction
import com.astralis.xcore.model.PowerProfile
import com.astralis.xcore.model.ProxyProfile
import com.astralis.xcore.model.ProxyProtocol
import com.astralis.xcore.model.RoutingMode
import com.astralis.xcore.model.SecurityType
import com.astralis.xcore.model.SubscriptionGroup
import com.astralis.xcore.model.TransportType
import com.astralis.xcore.model.UploadFixMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight SharedPreferences JSON store — zero Room/SQLite background threads.
 */
class ProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("astralis_xcore_prefs", Context.MODE_PRIVATE)

    fun loadPrefs(): AppPrefs {
        val ver = prefs.getInt("prefsVersion", 0)
        if (ver < 2) {
            // Migrate v1.0-v1.2 installs off forced PACKET_UP & v2rayNG's 10808 port
            val editor = prefs.edit().putInt("prefsVersion", 2)
            editor.putString("uploadFixMode", UploadFixMode.OFF.name)
            if (prefs.getInt("socksPort", 10808) == 10808) editor.putInt("socksPort", 10828)
            if (prefs.getInt("httpPort", 10809) == 10809) editor.putInt("httpPort", 10829)
            editor.apply()
        }
        return AppPrefs(
            socksPort = prefs.getInt("socksPort", 10828),
            httpPort = prefs.getInt("httpPort", 10829),
            routingMode = runCatching { RoutingMode.valueOf(prefs.getString("routingMode", "RULE")!!) }.getOrDefault(RoutingMode.RULE),
            uploadFixMode = runCatching { UploadFixMode.valueOf(prefs.getString("uploadFixMode", "OFF")!!) }.getOrDefault(UploadFixMode.OFF),
            powerProfile = runCatching { PowerProfile.valueOf(prefs.getString("powerProfile", "ULTRA_ECO")!!) }.getOrDefault(PowerProfile.ULTRA_ECO),
            bypassLan = prefs.getBoolean("bypassLan", true),
            activeProfileId = prefs.getString("activeProfileId", null),
            lastConnectedProfileId = prefs.getString("lastConnectedProfileId", null),
            notifTapAction = runCatching {
                NotificationTapAction.valueOf(prefs.getString("notifTapAction", "DISCONNECT")!!)
            }.getOrDefault(NotificationTapAction.DISCONNECT),
            showNotifSpeed = prefs.getBoolean("showNotifSpeed", false)
        )
    }

    fun savePrefs(p: AppPrefs) {
        prefs.edit()
            .putInt("socksPort", p.socksPort)
            .putInt("httpPort", p.httpPort)
            .putString("routingMode", p.routingMode.name)
            .putString("uploadFixMode", p.uploadFixMode.name)
            .putString("powerProfile", p.powerProfile.name)
            .putBoolean("bypassLan", p.bypassLan)
            .putString("activeProfileId", p.activeProfileId)
            .putString("lastConnectedProfileId", p.lastConnectedProfileId)
            .putString("notifTapAction", p.notifTapAction.name)
            .putBoolean("showNotifSpeed", p.showNotifSpeed)
            .apply()
    }

    fun loadProfiles(): List<ProxyProfile> {
        val raw = prefs.getString("profiles", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                ProxyProfile(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    protocol = ProxyProtocol.valueOf(o.getString("protocol")),
                    address = o.getString("address"),
                    port = o.getInt("port"),
                    uuid = o.optString("uuid"),
                    password = o.optString("password"),
                    vlessEncryption = o.optString("vlessEncryption", "none").ifBlank { "none" },
                    vmessSecurity = o.optString("vmessSecurity", "auto").ifBlank { "auto" },
                    network = TransportType.valueOf(o.getString("network")),
                    host = o.optString("host"),
                    path = o.optString("path", "/"),
                    xhttpMode = o.optString("xhttpMode", "auto"),
                    xhttpExtraJson = o.optString("xhttpExtraJson"),
                    wsEarlyData = o.optInt("wsEarlyData", 0),
                    wsHeartbeatSec = o.optInt("wsHeartbeatSec", 15),
                    security = SecurityType.valueOf(o.optString("security", "TLS")),
                    sni = o.optString("sni"),
                    alpn = o.optJSONArray("alpn")?.let { arrAlpn ->
                        List(arrAlpn.length()) { idx -> arrAlpn.optString(idx) }.filter { it.isNotBlank() }
                    }.orEmpty(),
                    fingerprint = o.optString("fingerprint", "chrome"),
                    realityPublicKey = o.optString("realityPublicKey"),
                    realityShortId = o.optString("realityShortId"),
                    realitySpiderX = o.optString("realitySpiderX", "/"),
                    pinnedPeerCertSha256 = o.optString("pinnedPeerCertSha256"),
                    verifyPeerCertByName = o.optString("verifyPeerCertByName"),
                    lastPingMs = if (o.has("lastPingMs") && !o.isNull("lastPingMs")) o.getInt("lastPingMs") else null,
                    lastRealDelayMs = if (o.has("lastRealDelayMs") && !o.isNull("lastRealDelayMs")) o.getInt("lastRealDelayMs") else null,
                    isStarred = o.optBoolean("isStarred", false),
                    lastConnectedAt = o.optLong("lastConnectedAt", 0L),
                    groupId = o.optString("groupId", "manual")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveProfiles(list: List<ProxyProfile>) {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("protocol", p.protocol.name)
                put("address", p.address)
                put("port", p.port)
                put("uuid", p.uuid)
                put("password", p.password)
                put("vlessEncryption", p.vlessEncryption.ifBlank { "none" })
                put("vmessSecurity", p.vmessSecurity.ifBlank { "auto" })
                put("network", p.network.name)
                put("host", p.host)
                put("path", p.path)
                put("xhttpMode", p.xhttpMode)
                put("xhttpExtraJson", p.xhttpExtraJson)
                put("wsEarlyData", p.wsEarlyData)
                put("wsHeartbeatSec", p.wsHeartbeatSec)
                put("security", p.security.name)
                put("sni", p.sni)
                if (p.alpn.isNotEmpty()) put("alpn", JSONArray(p.alpn))
                put("fingerprint", p.fingerprint)
                put("realityPublicKey", p.realityPublicKey)
                put("realityShortId", p.realityShortId)
                put("realitySpiderX", p.realitySpiderX)
                put("pinnedPeerCertSha256", p.pinnedPeerCertSha256)
                put("verifyPeerCertByName", p.verifyPeerCertByName)
                p.lastPingMs?.let { put("lastPingMs", it) }
                p.lastRealDelayMs?.let { put("lastRealDelayMs", it) }
                put("isStarred", p.isStarred)
                put("lastConnectedAt", p.lastConnectedAt)
                put("groupId", p.groupId)
            })
        }
        prefs.edit().putString("profiles", arr.toString()).apply()
    }

    fun loadSubscriptions(): List<SubscriptionGroup> {
        val raw = prefs.getString("subscriptions", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                SubscriptionGroup(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    url = o.getString("url"),
                    nodeCount = o.optInt("nodeCount", 0),
                    usedBytes = o.optLong("usedBytes", 0L),
                    totalBytes = o.optLong("totalBytes", 0L),
                    expireAtMs = o.optLong("expireAtMs", 0L),
                    lastUpdatedMs = o.optLong("lastUpdatedMs", 0L)
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveSubscriptions(list: List<SubscriptionGroup>) {
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("url", s.url)
                put("nodeCount", s.nodeCount)
                put("usedBytes", s.usedBytes)
                put("totalBytes", s.totalBytes)
                put("expireAtMs", s.expireAtMs)
                put("lastUpdatedMs", s.lastUpdatedMs)
            })
        }
        prefs.edit().putString("subscriptions", arr.toString()).apply()
    }
}
