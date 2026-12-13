// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.util.Log
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.nio.charset.StandardCharsets

/**
 * Publishes active IPv4 routes and non-private DNS servers to ikernel across reconnections.
 */
class NetworkLink private constructor(home: File) : ConnectivityManager.NetworkCallback() {
    private val file = File(home, "network-v4")
    private var active: Network? = null

    override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
        synchronized(NetworkLink::class.java) {
            if (current !== this) return
            active = network
            write(properties)
        }
    }

    override fun onLost(network: Network) {
        synchronized(NetworkLink::class.java) {
            if (current !== this || network != active) return
            active = null
            write(null)
        }
    }

    private fun write(properties: LinkProperties?) {
        val parent = file.parentFile ?: return
        val tmp = File(parent, "network-v4.tmp")
        try {
            DataOutputStream(FileOutputStream(tmp)).use { out ->
                if (properties != null) {
                    var gateway = ByteArray(4)
                    var hasDefault = false
                    for (r in properties.routes) {
                        if (r.isDefaultRoute && r.destination.address is Inet4Address) {
                            hasDefault = true
                            val gw = r.gateway
                            if (gw is Inet4Address) gateway = gw.address
                            break
                        }
                    }
                    for (a in properties.linkAddresses) {
                        if (a.address !is Inet4Address) continue
                        out.write(a.address.address)
                        val prefix = a.prefixLength
                        out.writeInt(if (prefix == 0) 0 else -1 shl (32 - prefix))
                        out.write(gateway)
                        out.writeInt(if (hasDefault) 1 else 0)
                    }
                }
            }
            if (!tmp.renameTo(file)) throw IOException("Cannot publish IPv4 routes")
            writeDns(properties)
        } catch (e: IOException) {
            tmp.delete()
            file.delete()
            writeDns(null)
            Log.w("iDroid", "Cannot update network-v4", e)
        }
    }

    private fun writeDns(properties: LinkProperties?) {
        val parent = file.parentFile ?: return
        val dns = File(parent, "network-dns")
        val tmp = File(parent, "network-dns.tmp")
        try {
            DataOutputStream(FileOutputStream(tmp)).use { out ->
                if (properties != null && !privateDnsActive(properties)) {
                    for (a in properties.dnsServers) {
                        val host = a.hostAddress ?: continue
                        out.write("$host\n".toByteArray(StandardCharsets.UTF_8))
                    }
                }
            }
            if (!tmp.renameTo(dns)) throw IOException("Cannot publish DNS servers")
        } catch (e: IOException) {
            tmp.delete()
            dns.delete()
            Log.w("iDroid", "Cannot update network-dns", e)
        }
    }

    companion object {
        private var current: NetworkLink? = null

        @Synchronized
        fun start(context: Context, home: File) {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
            if (current != null && current!!.file.parentFile == home) return
            try {
                current?.let { cm.unregisterNetworkCallback(it) }
                val next = NetworkLink(home)
                next.active = cm.activeNetwork
                next.write(next.active?.let { cm.getLinkProperties(it) })
                cm.registerDefaultNetworkCallback(next)
                current = next
            } catch (e: RuntimeException) {
                current = null
                Log.w("iDroid", "Default network unavailable", e)
            }
        }

        private fun privateDnsActive(properties: LinkProperties): Boolean =
            Build.VERSION.SDK_INT >= 28 && properties.isPrivateDnsActive
    }
}
