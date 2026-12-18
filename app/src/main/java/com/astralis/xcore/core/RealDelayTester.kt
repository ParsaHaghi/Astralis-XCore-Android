package com.astralis.xcore.core

import android.content.Context
import android.system.Os
import com.astralis.xcore.model.AppPrefs
import com.astralis.xcore.model.ProxyProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import libv2ray.Libv2ray

/**
 * Real Xray-core HTTP 204 delay tester powered by Libv2ray.measureOutboundDelay().
 * Uses an inbound-free ephemeral config so it never collides with running VPN ports.
 */
object RealDelayTester {
    const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"
    private const val TIMEOUT_MS = 12_000L

    @Volatile
    var coreLoadedInUi: Boolean = false
        private set

    @Volatile
    private var envInitialized: Boolean = false

    @Synchronized
    private fun ensureCoreEnv(context: Context) {
        if (envInitialized) return
        runCatching {
            Os.setenv("GOMEMLIMIT", "40MiB", true)
            Os.setenv("GOGC", "50", true)
        }
        coreLoadedInUi = true
        Libv2ray.initCoreEnv(context.applicationContext.filesDir.absolutePath, "")
        envInitialized = true
    }

    suspend fun measure(
        context: Context,
        profile: ProxyProfile,
        prefs: AppPrefs,
        testUrl: String = DEFAULT_TEST_URL
    ): Int = withContext(Dispatchers.IO) {
        withTimeoutOrNull(TIMEOUT_MS) {
            runCatching {
                ensureCoreEnv(context)
                val cfg = XrayConfigBuilder.buildDelayConfig(profile, prefs)
                val ms = Libv2ray.measureOutboundDelay(cfg, testUrl)
                if (ms > 0L) ms.toInt() else -1
            }.getOrDefault(-1)
        } ?: -1
    }
}
