package org.homeassistant.voicebridge.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Discovers Home Assistant instances announced with the standard local mDNS service. */
class HomeAssistantDiscovery(context: Context) {
    private val manager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    fun discover(): Flow<ConnectionProfile> = callbackFlow {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                close(IllegalStateException("mDNS discovery failed: $errorCode"))
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.startsWith("_home-assistant._tcp")) {
                    @Suppress("DEPRECATION")
                    manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(found: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(found: NsdServiceInfo) {
                            val host = found.host?.hostAddress ?: return
                            val url = normalizeBaseUrl("http://$host:${found.port}") ?: return
                            trySend(ConnectionProfile(found.serviceName, url, internalUrl = url))
                        }
                    })
                }
            }
        }
        manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        awaitClose { runCatching { manager.stopServiceDiscovery(listener) } }
    }

    companion object {
        private const val SERVICE_TYPE = "_home-assistant._tcp."
    }
}

/** Checks server reachability without probing the authenticated API or generating auth warnings. */
class UrlReachability {
    private val client = OkHttpClient.Builder()
        .connectTimeout(1400, TimeUnit.MILLISECONDS)
        .readTimeout(1400, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .build()

    suspend fun firstReachable(urls: List<String>): String? = withContext(Dispatchers.IO) {
        for (base in urls) {
            val request = Request.Builder().url("${base.trimEnd('/')}/").get().build()
            val reachable = runCatching { client.newCall(request).execute().use { it.code in 200..499 } }.getOrDefault(false)
            if (reachable) return@withContext base
        }
        null
    }
}
