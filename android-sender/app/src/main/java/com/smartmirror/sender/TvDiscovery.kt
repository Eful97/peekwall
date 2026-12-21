package com.smartmirror.sender

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address

data class FoundTv(val name: String, val host: String, val port: Int)

/**
 * Lists the TVs announcing themselves on this Wi-Fi (protocol §7.2). Only a hint: some
 * routers block multicast, and then QR and manual address still work.
 */
class TvDiscovery(context: Context, private val onChanged: (List<FoundTv>) -> Unit) {

    private companion object {
        const val TAG = "TvDiscovery"
        const val SERVICE_TYPE = "_smartmirror._tcp"
    }

    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val found = sortedMapOf<String, FoundTv>()

    /** NsdManager resolves one service at a time before API 34. */
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (listener != null) return
        found.clear()
        onChanged(emptyList())
        val created = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
            override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                Log.w(TAG, "discovery failed: $errorCode")
            }

            override fun onServiceFound(info: NsdServiceInfo) = ifCurrent(this) {
                queue += info
                resolveNext()
            }

            override fun onServiceLost(info: NsdServiceInfo) = ifCurrent(this) {
                queue.removeAll { it.serviceName == info.serviceName }
                if (found.remove(info.serviceName) != null) publish()
            }
        }
        try {
            nsd?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, created)
            listener = created
        } catch (exception: RuntimeException) {
            Log.w(TAG, "discovery unavailable", exception)
        }
    }

    fun stop() {
        val active = listener ?: return
        listener = null
        queue.clear()
        // Throws if the discovery had failed to start.
        runCatching { nsd?.stopServiceDiscovery(active) }
    }

    private fun ifCurrent(owner: NsdManager.DiscoveryListener, block: () -> Unit) {
        main.post { if (listener === owner) block() }
    }

    @Suppress("DEPRECATION") // The replacements need API 34.
    private fun resolveNext() {
        if (resolving) return
        val next = queue.removeFirstOrNull() ?: return
        resolving = true
        nsd?.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = done(null)
            override fun onServiceResolved(info: NsdServiceInfo) = done(info)

            private fun done(info: NsdServiceInfo?) {
                main.post {
                    resolving = false
                    val address = info?.host as? Inet4Address
                    if (listener != null && address != null) {
                        found[info.serviceName] = FoundTv(info.serviceName, address.hostAddress.orEmpty(), info.port)
                        publish()
                    }
                    resolveNext()
                }
            }
        })
    }

    private fun publish() = onChanged(found.values.toList())
}
