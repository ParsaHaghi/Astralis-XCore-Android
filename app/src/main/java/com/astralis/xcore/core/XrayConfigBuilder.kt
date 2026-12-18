package com.astralis.xcore.core

import com.astralis.xcore.model.AppPrefs
import com.astralis.xcore.model.ProxyProfile
import com.astralis.xcore.model.ProxyProtocol
import com.astralis.xcore.model.RoutingMode
import com.astralis.xcore.model.SecurityType
import com.astralis.xcore.model.TransportType
import com.astralis.xcore.model.UploadFixMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * Generates strict Xray-core v26 JSON tuned for minimal Android RAM & battery usage.
 * - Forces loglevel="warning" to eliminate continuous disk logging I/O.
 * - Never emits removed allowInsecure in tlsSettings.
 * - Keeps wsSettings.host top-level (v26 compliant).
 * - Applies non-destructive UploadFixMode overrides (routeOnly + tcpNoDelay + ordered packet-up + compatible ALPN).
 */
object XrayConfigBuilder {

    private val PRIVATE_CIDRS = listOf(
        "127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
        "169.254.0.0/16", "::1/128", "fc00::/7", "fe80::/10"
    )

    fun buildDelayConfig(profile: ProxyProfile, prefs: AppPrefs): String {
        val full = JSONObject(build(profile, prefs))
        full.put("log", JSONObject().put("loglevel", "error").put("access", "none"))
        full.remove("dns")
        full.put("inbounds", JSONArray())
        full.put("routing", JSONObject().put("domainStrategy", "AsIs").put("rules", JSONArray()))
        return full.toString()
    }

    fun build(profile: ProxyProfile, prefs: AppPrefs): String {
        val uploadFix = prefs.uploadFixMode != UploadFixMode.OFF

        val streamSettings = JSONObject().apply {
            put("network", if (profile.network == TransportType.XHTTP) "xhttp" else "ws")

            if (profile.network == TransportType.XHTTP) {
                val xhttp = JSONObject().apply {
                    put("path", normalizePath(profile.path))
                    val mode = when (prefs.uploadFixMode) {
                        UploadFixMode.PACKET_UP -> "packet-up"
                        UploadFixMode.STREAM_UP -> "stream-up"
                        UploadFixMode.OFF -> profile.xhttpMode.ifBlank { "auto" }
                    }
                    put("mode", mode)
                    if (profile.host.isNotBlank()) put("host", profile.host.trim())

                    if (uploadFix) {
                        if (prefs.uploadFixMode == UploadFixMode.PACKET_UP) {
                            // Smaller 256KB packets keep mobile RAM spikes low (Go HTTP/2 buffer bloat mitigation)
                            put("scMaxEachPostBytes", 262144)
                            put("scMinPostsIntervalMs", 30)
                        }
                        put("xmux", JSONObject().put("maxConnections", 1))
                    }
                    if (profile.xhttpExtraJson.isNotBlank()) {
                        runCatching { JSONObject(profile.xhttpExtraJson) }.getOrNull()?.let { extra ->
                            if (uploadFix && extra.has("xmux")) {
                                extra.optJSONObject("xmux")?.let { extraXmux ->
                                    if (extraXmux.has("maxConnections") && extraXmux.has("maxConcurrency")) {
                                        extraXmux.remove("maxConcurrency")
                                    }
                                }
                            }
                            put("extra", extra)
                        }
                    }
                }
                put("xhttpSettings", xhttp)
            } else {
                val ws = JSONObject().apply {
                    put("path", normalizePath(profile.path))
                    if (profile.host.isNotBlank()) put("host", profile.host.trim())
                    if (profile.wsEarlyData > 0) put("ed", profile.wsEarlyData)
                    val hb = if (uploadFix && profile.wsHeartbeatSec <= 0) 20 else profile.wsHeartbeatSec
                    if (hb > 0) put("heartbeatPeriod", hb)
                }
                put("wsSettings", ws)
            }

            if (uploadFix) {
                put("sockopt", JSONObject().apply {
                    put("tcpNoDelay", true)
                    put("tcpKeepAliveInterval", 20)
                })
            }

            when (profile.security) {
                SecurityType.TLS -> {
                    put("security", "tls")
                    val tls = JSONObject().apply {
                        val sni = profile.sni.ifBlank { profile.host }.ifBlank { profile.address }
                        put("serverName", sni)
                        val alpnList = when {
                            uploadFix && profile.network == TransportType.WS -> listOf("http/1.1")
                            uploadFix -> listOf("h2", "http/1.1")
                            profile.alpn.isNotEmpty() -> profile.alpn
                            profile.network == TransportType.WS -> listOf("http/1.1")
                            else -> listOf("h2", "http/1.1")
                        }
                        put("alpn", JSONArray(alpnList))
                        if (profile.fingerprint.isNotBlank()) put("fingerprint", profile.fingerprint)
                        if (profile.pinnedPeerCertSha256.isNotBlank()) {
                            put("pinnedPeerCertSha256", profile.pinnedPeerCertSha256)
                        }
                        if (profile.verifyPeerCertByName.isNotBlank()) {
                            put("verifyPeerCertByName", profile.verifyPeerCertByName)
                        }
                    }
                    put("tlsSettings", tls)
                }
                SecurityType.REALITY -> {
                    put("security", "reality")
                    put("realitySettings", JSONObject().apply {
                        put("serverName", profile.sni.ifBlank { profile.address })
                        put("fingerprint", profile.fingerprint.ifBlank { "chrome" })
                        put("publicKey", profile.realityPublicKey)
                        put("shortId", profile.realityShortId)
                        put("spiderX", profile.realitySpiderX.ifBlank { "/" })
                    })
                }
                SecurityType.NONE -> put("security", "none")
            }
        }

        val outboundSettings = when (profile.protocol) {
            ProxyProtocol.VLESS -> JSONObject().put(
                "vnext", JSONArray().put(
                    JSONObject()
                        .put("address", profile.address.trim())
                        .put("port", profile.port)
                        .put("users", JSONArray().put(
                            JSONObject()
                                .put("id", profile.uuid.trim())
                                .put("encryption", profile.vlessEncryption.trim().ifBlank { "none" })
                                .put("flow", "")
                        ))
                )
            )
            ProxyProtocol.VMESS -> JSONObject().put(
                "vnext", JSONArray().put(
                    JSONObject()
                        .put("address", profile.address.trim())
                        .put("port", profile.port)
                        .put("users", JSONArray().put(
                            JSONObject()
                                .put("id", profile.uuid.trim())
                                .put("security", profile.vmessSecurity.trim().ifBlank { "auto" })
                        ))
                )
            )
            ProxyProtocol.TROJAN -> JSONObject().put(
                "servers", JSONArray().put(
                    JSONObject()
                        .put("address", profile.address.trim())
                        .put("port", profile.port)
                        .put("password", profile.password)
                )
            )
        }

        val protoName = when (profile.protocol) {
            ProxyProtocol.VLESS -> "vless"
            ProxyProtocol.VMESS -> "vmess"
            ProxyProtocol.TROJAN -> "trojan"
        }

        val sniffing = JSONObject().apply {
            put("enabled", true)
            put("destOverride", JSONArray(listOf("http", "tls")))
            // Always routeOnly on mobile to avoid upload session breakage & extra remote DNS cost
            put("routeOnly", true)
        }

        val rules = JSONArray().apply {
            if (prefs.routingMode == RoutingMode.DIRECT) {
                put(JSONObject().put("type", "field").put("network", "tcp,udp").put("outboundTag", "direct"))
            } else {
                // Scoped to inboundTag so Xray's own dns client queries never loop back into dns-out
                put(
                    JSONObject()
                        .put("type", "field")
                        .put("inboundTag", JSONArray(listOf("socks-in", "http-in")))
                        .put("port", 53)
                        .put("network", "udp,tcp")
                        .put("outboundTag", "dns-out")
                )
                put(
                    JSONObject()
                        .put("type", "field")
                        .put("ip", JSONArray(listOf("1.1.1.1/32", "8.8.8.8/32")))
                        .put("outboundTag", "proxy")
                )
                if (prefs.routingMode == RoutingMode.RULE && prefs.bypassLan) {
                    put(
                        JSONObject()
                            .put("type", "field")
                            .put("ip", JSONArray(PRIVATE_CIDRS))
                            .put("outboundTag", "direct")
                    )
                }
                put(
                    JSONObject()
                        .put("type", "field")
                        .put("inboundTag", JSONArray(listOf("socks-in", "http-in")))
                        .put("outboundTag", "proxy")
                )
            }
        }

        return JSONObject().apply {
            // Minimal flash & CPU overhead: warning level only, no access logs
            put("log", JSONObject().put("loglevel", "warning").put("access", "none"))
            if (prefs.routingMode != RoutingMode.DIRECT) {
                // Resolve direct UDP/53 queries over TCP through proxy (prevents XHTTP/WS UDP DNS drops)
                put("dns", JSONObject().put("servers", JSONArray(listOf("tcp://1.1.1.1", "tcp://8.8.8.8"))))
            }
            put("inbounds", JSONArray()
                .put(JSONObject()
                    .put("tag", "socks-in")
                    .put("listen", "127.0.0.1")
                    .put("port", prefs.socksPort)
                    .put("protocol", "socks")
                    .put("settings", JSONObject().put("auth", "noauth").put("udp", true))
                    .put("sniffing", sniffing))
                .put(JSONObject()
                    .put("tag", "http-in")
                    .put("listen", "127.0.0.1")
                    .put("port", prefs.httpPort)
                    .put("protocol", "http")
                    .put("sniffing", sniffing))
            )
            put("outbounds", JSONArray()
                .put(JSONObject()
                    .put("tag", "proxy")
                    .put("protocol", protoName)
                    .put("settings", outboundSettings)
                    .put("streamSettings", streamSettings))
                .put(JSONObject()
                    .put("tag", "direct")
                    .put("protocol", "freedom")
                    .put("settings", JSONObject()
                        .put("domainStrategy", "AsIs")
                        .put("finalRules", JSONArray().put(JSONObject().put("action", "allow")))))
                .put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
                .put(JSONObject()
                    .put("tag", "dns-out")
                    .put("protocol", "dns")
                    .put("settings", JSONObject()
                        .put("rewriteNetwork", "tcp")
                        .put("rewriteAddress", "1.1.1.1")
                        .put("rewritePort", 53)))
            )
            put("routing", JSONObject().put("domainStrategy", "AsIs").put("rules", rules))
        }.toString(2)
    }

    private fun normalizePath(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "/"
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }
}
