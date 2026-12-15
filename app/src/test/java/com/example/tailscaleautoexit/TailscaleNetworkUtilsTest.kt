package com.example.tailscaleautoexit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class TailscaleNetworkUtilsTest {

    @Test
    fun tailscaleIpv4RangeBoundariesMatchCgnatOnly() {
        assertTrue(TailscaleNetworkUtils.isTailscaleIpv4String("100.64.0.0"))
        assertTrue(TailscaleNetworkUtils.isTailscaleIpv4String("100.64.0.1"))
        assertTrue(TailscaleNetworkUtils.isTailscaleIpv4String("100.100.55.12"))
        assertTrue(TailscaleNetworkUtils.isTailscaleIpv4String("100.127.255.255"))

        assertFalse(TailscaleNetworkUtils.isTailscaleIpv4String("100.63.255.255"))
        assertFalse(TailscaleNetworkUtils.isTailscaleIpv4String("100.128.0.0"))
        assertFalse(TailscaleNetworkUtils.isTailscaleIpv4String("192.168.1.10"))
        assertFalse(TailscaleNetworkUtils.isTailscaleIpv4String("10.0.0.1"))
        assertFalse(TailscaleNetworkUtils.isTailscaleIpv4String("127.0.0.1"))
        assertFalse(TailscaleNetworkUtils.isTailscaleIpv4String("0.0.0.0"))
        assertFalse(TailscaleNetworkUtils.isTailscaleIpv4String("100.64.0.256"))
        assertFalse(TailscaleNetworkUtils.isTailscaleIpv4String("not-an-ip"))
    }

    @Test
    fun rejectsCellularCgnatInterfaceAndSelectsTunInterface() {
        val carrierIp = InetAddress.getByAddress(byteArrayOf(100, 64, 10, 5))
        val wifiIp = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 20))
        val tailscaleIp = InetAddress.getByAddress(byteArrayOf(100, 99, 12, 34))

        val selected = TailscaleNetworkUtils.selectTailscaleIpv4(
            listOf(
                "rmnet_data0" to carrierIp,
                "wlan0" to wifiIp,
                "tun0" to tailscaleIp
            )
        )
        assertEquals("100.99.12.34", selected)

        val onlyCarrier = TailscaleNetworkUtils.selectTailscaleIpv4(
            listOf("rmnet_data0" to carrierIp, "ccmni0" to carrierIp)
        )
        assertNull(onlyCarrier)
    }

    @Test
    fun allowedPeerAddressRejectsWifiAndAllowsTailscaleOrLoopbackTestMode() {
        val tsPeer = InetAddress.getByAddress(byteArrayOf(100, 80, 1, 2))
        val wifiPeer = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 50))
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        assertTrue(TailscaleNetworkUtils.isAllowedPeerAddress(tsPeer, allowLoopback = false))
        assertFalse(TailscaleNetworkUtils.isAllowedPeerAddress(wifiPeer, allowLoopback = false))
        assertFalse(TailscaleNetworkUtils.isAllowedPeerAddress(loopback, allowLoopback = false))
        assertTrue(TailscaleNetworkUtils.isAllowedPeerAddress(loopback, allowLoopback = true))
    }
}
