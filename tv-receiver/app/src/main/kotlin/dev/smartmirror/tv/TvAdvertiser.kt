package dev.smartmirror.tv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import dev.smartmirror.protocol.Protocol

/**
 * Announces this TV on the LAN (protocol §7.2) so the phone can list it. Never publishes
 * the PIN or the code: whoever pairs must see the screen.
 */
class TvAdvertiser(context: Context) {

    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val name = BuildInfo.deviceName(context)
    private var registration: NsdManager.RegistrationListener? = null

    fun start() {
        if (registration != null) return
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                // QR and PIN work without it.
                Log.w("TvAdvertiser", "mDNS registration failed: $errorCode")
            }
        }
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = Protocol.MDNS_SERVICE_TYPE
            port = Protocol.SIGNALING_PORT
            setAttribute("v", Protocol.VERSION)
            setAttribute("role", "receiver")
        }
        try {
            nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            registration = listener
        } catch (exception: RuntimeException) {
            Log.w("TvAdvertiser", "mDNS unavailable", exception)
        }
    }

    fun stop() {
        val listener = registration ?: return
        registration = null
        // Throws if the registration had failed.
        runCatching { nsd?.unregisterService(listener) }
    }
}
