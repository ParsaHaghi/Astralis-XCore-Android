package com.astralis.xcore.core

import android.util.Base64
import com.astralis.xcore.model.ProxyProfile
import com.astralis.xcore.model.SubscriptionGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Zero-dependency HTTP subscription fetcher (no Retrofit/OkHttp overhead).
 */
object SubscriptionFetcher {

    data class FetchOutcome(
        val group: SubscriptionGroup,
        val profiles: List<ProxyProfile>,
        val skipped: Int
    )

    suspend fun fetch(
        url: String,
        customName: String = "",
        existingGroupId: String? = null
    ): FetchOutcome = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        val conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", "v2rayN/6.60 AstralisAndroid/1.0")
            setRequestProperty("Accept", "text/plain, */*")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("Subscription HTTP $code")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (body.trimStart().startsWith("<!doctype html", ignoreCase = true) ||
                body.trimStart().startsWith("<html", ignoreCase = true)
            ) {
                error("Server returned an HTML page instead of a V2Ray subscription.")
            }

            val groupId = existingGroupId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
            val parsed = ShareLinkParser.parseMany(body, groupId)

            val headerTitle = decodeProfileTitle(findHeader(conn, "profile-title"))
                ?: parseContentDispositionFilename(findHeader(conn, "content-disposition"))
            val title = customName.ifBlank {
                headerTitle ?: runCatching { URL(cleanUrl).host }.getOrDefault("Subscription")
            }
            val (used, total, expireMs) = parseUserInfo(findHeader(conn, "subscription-userinfo"))

            FetchOutcome(
                group = SubscriptionGroup(
                    id = groupId,
                    name = title,
                    url = cleanUrl,
                    nodeCount = parsed.profiles.size,
                    usedBytes = used,
                    totalBytes = total,
                    expireAtMs = expireMs,
                    lastUpdatedMs = System.currentTimeMillis()
                ),
                profiles = parsed.profiles,
                skipped = parsed.skipped
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun findHeader(conn: HttpURLConnection, target: String): String? {
        conn.headerFields.entries.firstOrNull { it.key != null && it.key.equals(target, ignoreCase = true) }
            ?.value?.firstOrNull()?.let { if (it.isNotBlank()) return it }
        return conn.getHeaderField(target)?.takeIf { it.isNotBlank() }
    }

    private fun parseContentDispositionFilename(raw: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        Regex("""filename\*=(?:UTF-8'')?([^;\s]+)""", RegexOption.IGNORE_CASE)
            .find(t)?.groupValues?.getOrNull(1)?.let { enc ->
                return runCatching { java.net.URLDecoder.decode(enc.trim('"', '\''), "UTF-8") }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
            }
        return Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE)
            .find(t)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun decodeProfileTitle(raw: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return null
        return if (t.startsWith("base64:", ignoreCase = true)) {
            runCatching {
                String(Base64.decode(t.substring(7).trim(), Base64.DEFAULT), Charsets.UTF_8).trim()
            }.getOrNull()?.takeIf { it.isNotEmpty() }
        } else t
    }

    private fun parseUserInfo(raw: String?): Triple<Long, Long, Long> {
        var used = 0L
        var total = 0L
        var expireMs = 0L
        raw?.split(";")?.forEach { part ->
            val kv = part.split("=")
            if (kv.size != 2) return@forEach
            val k = kv[0].trim().lowercase()
            val v = kv[1].trim().toLongOrNull() ?: return@forEach
            when (k) {
                "upload", "download" -> used += v
                "total" -> total = v
                "expire" -> if (v > 0L) expireMs = v * 1000L
            }
        }
        return Triple(used, total, expireMs)
    }
}
