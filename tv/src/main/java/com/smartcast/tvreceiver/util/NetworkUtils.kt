package com.smartcast.tvreceiver.util

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {

    /**
     * Finds the best local LAN IPv4 address (preferring wlan0 / eth0 / p2p0 non-loopback site-local).
     */
    fun getLocalIpv4Address(): String {
        return try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            var fallback: String? = null
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val addrs = Collections.list(nif.inetAddresses)
                for (addr in addrs) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val name = nif.name.lowercase()
                        if (name.startsWith("wlan") || name.startsWith("eth")) {
                            return ip
                        }
                        if (addr.isSiteLocalAddress && fallback == null) {
                            fallback = ip
                        }
                    }
                }
            }
            fallback ?: "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    /**
     * Returns the primary multicast-capable NetworkInterface for SSDP UDP group join.
     */
    fun findMulticastInterface(): NetworkInterface? {
        return try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            var fallback: NetworkInterface? = null
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback || !nif.supportsMulticast()) continue
                val hasIpv4 = Collections.list(nif.inetAddresses).any {
                    it is Inet4Address && !it.isLoopbackAddress
                }
                if (!hasIpv4) continue
                val name = nif.name.lowercase()
                if (name.startsWith("wlan") || name.startsWith("eth")) {
                    return nif
                }
                if (fallback == null) fallback = nif
            }
            fallback
        } catch (_: Exception) {
            null
        }
    }
}
