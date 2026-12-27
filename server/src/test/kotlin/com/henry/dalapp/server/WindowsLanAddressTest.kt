package com.henry.dalapp.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class WindowsLanAddressTest {
    private fun ip(value: String) = InetAddress.getByAddress(value.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address
    private val wifi = LanCandidate(ip("192.168.1.120"), 24, 14, 71, hardware = true, up = true,
        interfaceMetric = 40, route = LanDefaultRoute(5, ip("192.168.1.1")))
    private val cable = LanCandidate(ip("172.18.80.1"), 24, 2, 6, hardware = true, up = true,
        interfaceMetric = 10, route = LanDefaultRoute(20, ip("172.18.80.254")))

    @Test fun `WSL virtual Ethernet and a cheaper VPN cannot displace the physical LAN`() {
        val wsl = cable.copy(hardware = false, route = null)
        val vpn = cable.copy(ip = ip("10.8.0.2"), index = 3, type = 131, interfaceMetric = 1)
        val virtualSwitch = cable.copy(index = 4, hardware = false)
        val virtual = listOf(wsl, vpn, virtualSwitch)
        assertEquals(wifi.ip, selectLanAddress(virtual + wifi))
        assertEquals(wifi.ip, selectLanAddress(listOf(wifi) + virtual))
        assertNull(selectLanAddress(virtual))
    }

    @Test fun `Ethernet and wifi follow the combined default route cost rather than a fixed medium or subnet`() {
        assertEquals(cable.ip, selectLanAddress(listOf(wifi, cable)))
        val costly = cable.copy(route = LanDefaultRoute(50, ip("172.18.80.254")))
        assertEquals(wifi.ip, selectLanAddress(listOf(costly, wifi)))
        assertEquals(wifi.ip, selectLanAddress(listOf(cable.copy(route = null), wifi)))
        assertEquals(cable.ip, selectLanAddress(listOf(cable, wifi.copy(up = false))))
        val alias = wifi.copy(ip = ip("10.0.0.4"))
        assertEquals(wifi.ip, selectLanAddress(listOf(alias, wifi)))
    }

    @Test fun `a private LAN needs no internet gateway and no public or link-local fallback`() {
        val offline = wifi.copy(route = null)
        val invalid = listOf(wifi.copy(up = false), wifi.copy(ip = ip("127.0.0.1")),
            wifi.copy(ip = ip("169.254.3.2")), wifi.copy(ip = ip("203.0.113.9")))
        assertEquals(offline.ip, selectLanAddress(invalid + offline))
        assertNull(selectLanAddress(invalid))
        assertNull(selectLanAddress(emptyList()))
    }
}
