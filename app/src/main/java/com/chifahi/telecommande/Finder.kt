package com.chifahi.telecommande

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Cherche la box sur le Wi-Fi (annonces mDNS du débogage sans fil). */
object Finder {

    data class Found(val name: String, val host: String, val port: Int)

    const val CONNECT = "_adb-tls-connect._tcp"
    const val PAIRING = "_adb-tls-pairing._tcp"

    @Suppress("DEPRECATION")
    fun find(ctx: Context, type: String, timeoutMs: Long, stopEarly: (Found) -> Boolean): List<Found> {
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("telecommande").apply { setReferenceCounted(false); acquire() }
        val seen = LinkedBlockingQueue<NsdServiceInfo>()
        val results = mutableListOf<Found>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) { seen.offer(info) }
            override fun onServiceLost(info: NsdServiceInfo) {}
        }
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                val info = seen.poll(end - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ?: break
                val r = resolve(nsd, info) ?: continue
                results.add(r)
                if (stopEarly(r)) break
            }
        } catch (_: Exception) {
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
            lock.release()
        }
        return results
    }

    @Suppress("DEPRECATION")
    private fun resolve(nsd: NsdManager, info: NsdServiceInfo): Found? {
        val q = LinkedBlockingQueue<Any>()
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) { q.offer(e) }
            override fun onServiceResolved(i: NsdServiceInfo) { q.offer(i) }
        })
        val r = q.poll(4, TimeUnit.SECONDS) as? NsdServiceInfo ?: return null
        val host = r.host?.hostAddress ?: return null
        if (host.contains(':')) return null // on garde l'IPv4
        return Found(r.serviceName, host, r.port)
    }
}
