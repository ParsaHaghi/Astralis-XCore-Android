package com.astralis.xcore.core

import android.net.Uri
import android.util.Base64
import com.astralis.xcore.model.ProxyProfile
import com.astralis.xcore.model.ProxyProtocol
import com.astralis.xcore.model.SecurityType
import com.astralis.xcore.model.TransportType
import org.json.JSONObject
import java.net.URLDecoder
import java.util.UUID

/**
 * Lightweight parser for vless://, vmess://, trojan:// and Base64 subscription payloads.
 * Strictly keeps XHTTP (incl. splithttp alias) and WebSocket (ws) nodes.
 */
object ShareLinkParser {

    data class ParseOutcome(val profiles: List<ProxyProfile>, val skipped: Int)

    fun isHttpUrl(raw: String): Boolean {
        val t = raw.trim()
        return t.startsWith("https://", ignoreCase = true) || t.startsWith("http://", ignoreCase = true)
    }

    fun parseMany(rawInput: String, groupId: String = "manual"): ParseOutcome {
        var text = rawInput.trim()
        if (text.isEmpty()) return ParseOutcome(emptyList(), 0)

        if (!text.contains("://")) {
            decodeBase64(text)?.takeIf { it.contains("://") }?.let { text = it }
        }

        val profiles = mutableListOf<ProxyProfile>()
        var skipped = 0

        for (line in text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
            val parsed = when {
                line.startsWith("vless://", ignoreCase = true) -> parseVlessOrTrojan(line, ProxyProtocol.VLESS, groupId)
                line.startsWith("trojan://", ignoreCase = true) -> parseVlessOrTrojan(line, ProxyProtocol.TROJAN, groupId)
                line.startsWith("vmess://", ignoreCase = true) -> parseVmess(line, groupId)
                else -> null
            }
            if (parsed != null) profiles.add(parsed) else skipped++
        }
        return ParseOutcome(profiles, skipped)
    }

    private fun rawQueryParam(rawQuery: String?, key: String): String? {
        if (rawQuery.isNullOrEmpty()) return null
        for (pair in rawQuery.split('&')) {
            val eq = pair.indexOf('=')
            val k = if (eq == -1) pair else pair.substring(0, eq)
            if (k.equals(key, ignoreCase = true)) {
                val rawVal = if (eq == -1) "" else pair.substring(eq + 1)
                // Preserve literal '+' (unlike getQueryParameter which converts '+' to space)
                return runCatching { Uri.decode(rawVal) }.getOrDefault(rawVal)
            }
        }
        return null
    }

    private fun parseVlessOrTrojan(raw: String, protocol: ProxyProtocol, groupId: String): ProxyProfile? {
        return runCatching {
            val uri = Uri.parse(raw)
            val rq = uri.encodedQuery
            val net = normalizeTransport(rawQueryParam(rq, "type")) ?: return null
            val hostAddr = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val remark = uri.fragment?.let { URLDecoder.decode(it, "UTF-8") }?.takeIf { it.isNotBlank() }
                ?: "$hostAddr:$port"

            val sec = when (rawQueryParam(rq, "security")?.lowercase()) {
                "reality" -> SecurityType.REALITY
                "tls" -> SecurityType.TLS
                else -> SecurityType.NONE
            }

            val rawPath = rawQueryParam(rq, "path") ?: "/"
            val (cleanPath, edFromPath) = extractWsEd(rawPath, rawQueryParam(rq, "ed"))
            val alpn = rawQueryParam(rq, "alpn")
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: if (net == TransportType.XHTTP) listOf("h2", "http/1.1") else listOf("http/1.1")

            val vlessEnc = if (protocol == ProxyProtocol.VLESS) {
                rawQueryParam(rq, "encryption")?.trim()?.ifBlank { "none" } ?: "none"
            } else {
                "none"
            }

            ProxyProfile(
                id = UUID.randomUUID().toString(),
                name = remark,
                protocol = protocol,
                address = hostAddr,
                port = port,
                uuid = if (protocol == ProxyProtocol.VLESS) (uri.userInfo ?: "") else "",
                password = if (protocol == ProxyProtocol.TROJAN) (uri.userInfo ?: "") else "",
                vlessEncryption = vlessEnc,
                network = net,
                host = rawQueryParam(rq, "host") ?: "",
                path = cleanPath,
                xhttpMode = rawQueryParam(rq, "mode") ?: "auto",
                xhttpExtraJson = rawQueryParam(rq, "extra")?.takeIf { it != "null" } ?: "",
                wsEarlyData = edFromPath,
                wsHeartbeatSec = rawQueryParam(rq, "heartbeatPeriod")?.toIntOrNull() ?: 15,
                security = sec,
                sni = rawQueryParam(rq, "sni") ?: "",
                alpn = alpn,
                fingerprint = rawQueryParam(rq, "fp") ?: "chrome",
                realityPublicKey = rawQueryParam(rq, "pbk") ?: "",
                realityShortId = rawQueryParam(rq, "sid") ?: "",
                realitySpiderX = rawQueryParam(rq, "spx") ?: "/",
                pinnedPeerCertSha256 = rawQueryParam(rq, "pcs") ?: "",
                verifyPeerCertByName = rawQueryParam(rq, "vcn") ?: "",
                groupId = groupId
            )
        }.getOrNull()
    }

    private fun parseVmess(raw: String, groupId: String): ProxyProfile? {
        return runCatching {
            val decoded = decodeBase64(raw.substring("vmess://".length)) ?: return null
            val json = JSONObject(decoded)
            val net = normalizeTransport(json.optString("net")) ?: return null
            val addr = json.optString("add").ifBlank { return null }
            val port = json.optString("port").toIntOrNull() ?: 443
            val (cleanPath, ed) = extractWsEd(json.optString("path", "/"), null)

            ProxyProfile(
                id = UUID.randomUUID().toString(),
                name = json.optString("ps").ifBlank { "$addr:$port" },
                protocol = ProxyProtocol.VMESS,
                address = addr,
                port = port,
                uuid = json.optString("id"),
                vmessSecurity = json.optString("scy").ifBlank { "auto" },
                network = net,
                host = json.optString("host"),
                path = cleanPath,
                xhttpMode = json.optString("type").ifBlank { json.optString("mode", "auto") },
                wsEarlyData = ed,
                security = if (json.optString("tls").equals("tls", true)) SecurityType.TLS else SecurityType.NONE,
                sni = json.optString("sni").ifBlank { json.optString("host") },
                fingerprint = json.optString("fp").ifBlank { "chrome" },
                groupId = groupId
            )
        }.getOrNull()
    }

    private fun normalizeTransport(raw: String?): TransportType? = when (raw?.trim()?.lowercase()) {
        "xhttp", "splithttp" -> TransportType.XHTTP
        "ws", "websocket" -> TransportType.WS
        else -> null
    }

    private fun extractWsEd(rawPath: String, explicitEd: String?): Pair<String, Int> {
        var ed = explicitEd?.toIntOrNull() ?: 0
        var path = rawPath.ifBlank { "/" }
        val qIdx = path.indexOf('?')
        if (qIdx != -1) {
            val base = path.substring(0, qIdx).ifBlank { "/" }
            val params = path.substring(qIdx + 1).split("&").filter { item ->
                if (item.startsWith("ed=")) {
                    if (ed == 0) ed = item.substringAfter("ed=").toIntOrNull() ?: 0
                    false
                } else true
            }
            path = if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
        }
        return (if (path.startsWith("/")) path else "/$path") to ed
    }

    private fun decodeBase64(input: String): String? = runCatching {
        val cleaned = input.replace('-', '+').replace('_', '/').replace("\\s+".toRegex(), "")
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }.getOrNull()
}
