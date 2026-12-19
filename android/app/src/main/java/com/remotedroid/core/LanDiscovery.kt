package com.remotedroid.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

data class LanHost(val name: String, val host: String, val port: Int)

/** mDNS/NSD: Host публикует `_remotedroid._tcp`, Controller видит устройства в списке без ввода IP. */
class LanDiscovery(ctx: Context) {
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())

    companion object { const val TYPE = "_remotedroid._tcp." }

    fun advertise(port: Int): NsdManager.RegistrationListener {
        val info = NsdServiceInfo().apply {
            serviceName = "RD-${Build.MODEL}".take(40)
            serviceType = TYPE
            setPort(port)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        return l
    }

    fun stopAdvertise(l: NsdManager.RegistrationListener) = runCatching { nsd.unregisterService(l) }

    /** Поток актуального списка найденных устройств. */
    @Suppress("DEPRECATION")
    fun discover(): Flow<List<LanHost>> = callbackFlow {
        val found = LinkedHashMap<String, LanHost>()
        fun push() { trySend(found.values.toList()) }

        fun resolve(s: NsdServiceInfo, attempt: Int = 0) {
            nsd.resolveService(s, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) {
                    // FAILURE_ALREADY_ACTIVE — одновременно можно резолвить только один сервис
                    if (attempt < 4) main.postDelayed({ resolve(s, attempt + 1) }, 300L * (attempt + 1))
                }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    val ip = i.host?.hostAddress ?: return
                    found[i.serviceName] = LanHost(i.serviceName, ip, i.port)
                    push()
                }
            })
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceFound(s: NsdServiceInfo) = resolve(s)
            override fun onServiceLost(s: NsdServiceInfo) { found.remove(s.serviceName); push() }
        }
        nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
    }
}
