package com.example.tailscaleautoexit

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object TailscaleNetworkUtils {

    fun isTailscaleIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        // Tailscale uses the 100.64.0.0/10 CGNAT block (100.64.0.0 - 100.127.255.255)
        return first == 100 && second in 64..127
    }

    fun isTailscaleIpv4(address: InetAddress): Boolean {
        return address is Inet4Address && isTailscaleIpv4(address.address)
    }

    fun isTailscaleIpv4String(ip: String): Boolean {
        val trimmed = ip.trim()
        val parts = trimmed.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) {
                return false
            }
            val value = part.toIntOrNull() ?: return false
            if (value !in 0..255) return false
            octets[i] = value
        }
        return octets[0] == 100 && octets[1] in 64..127
    }

    fun isTailscaleInterfaceName(name: String): Boolean {
        return name.startsWith("tun", ignoreCase = true) ||
            name.startsWith("tailscale", ignoreCase = true)
    }

    fun isAllowedPeerAddress(address: InetAddress, allowLoopback: Boolean = false): Boolean {
        if (isTailscaleIpv4(address)) return true
        return allowLoopback && address.isLoopbackAddress
    }

    fun selectTailscaleIpv4(candidates: List<Pair<String, InetAddress>>): String? {
        for ((ifaceName, addr) in candidates) {
            if (isTailscaleInterfaceName(ifaceName) && isTailscaleIpv4(addr)) {
                return addr.hostAddress
            }
        }
        return null
    }

    fun findTailscaleIpv4(connectivityManager: ConnectivityManager?): String? {
        if (connectivityManager != null) {
            try {
                @Suppress("DEPRECATION")
                for (network in connectivityManager.allNetworks) {
                    val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                    val linkProps = connectivityManager.getLinkProperties(network) ?: continue
                    for (linkAddr in linkProps.linkAddresses) {
                        val addr = linkAddr.address ?: continue
                        if (isTailscaleIpv4(addr)) {
                            return addr.hostAddress
                        }
                    }
                }
            } catch (_: Exception) {
                // Fall back to interface enumeration below
            }
        }

        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            val candidates = mutableListOf<Pair<String, InetAddress>>()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    candidates.add(iface.name to addresses.nextElement())
                }
            }
            selectTailscaleIpv4(candidates)
        } catch (_: Exception) {
            null
        }
    }
}
