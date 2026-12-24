package com.henry.dalapp.network

import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.serialization.encodeToString
import okhttp3.Dns
import org.junit.Assert.*
import org.junit.Test

class DomesticRouteTest {
    private val china = lazy { ChinaRules.parse(
        "D example.cn\nD gstatic.com\n", "223.5.5.0/24\n2400:3200::/32\n",
    ) }
    private val queries = mutableListOf<String>()
    private val outside = InetAddress.getByName("93.184.216.34")
    private val resolver = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            queries += hostname
            return when (hostname) {
                "edge.example.cn" -> listOf(outside)
                "nas.local" -> listOf(InetAddress.getByName("192.168.5.1"))
                "public.local", "bad.example.cn" -> listOf(outside, InetAddress.getByName("192.168.1.1"))
                else -> throw UnknownHostException()
            }
        }
    }
    private val route = DomesticRoute(china, resolver, resolver)

    @Test fun unknownNamesAndProbeRemainOnTheNodeWithoutLocalLookup() {
        for (host in listOf("unlisted.example.org", "example.cn.org", "www.gstatic.com", "1.1.1.1", "198.18.0.7",
            "127.0.0.1", "169.254.169.254", "fd00:ec2::254", "100.100.100.200", "2400:3201::1")) {
            assertNull(host, route.addresses(host))
            assertNull(host, route.browserDns(host))
        }
        assertTrue(queries.isEmpty())
    }

    @Test fun domesticNamesUseDedicatedDnsButRecognizedIpAddressesNeedNoLookup() {
        assertSame(resolver, route.browserDns("edge.example.cn"))
        assertEquals(listOf(outside), route.addresses("edge.example.cn"))
        for (host in listOf("223.5.5.5", "2400:3200::1", "192.168.1.3", "fd12::1")) {
            assertEquals(listOf(InetAddress.getByName(host)), route.addresses(host))
        }
        assertEquals(listOf(InetAddress.getByName("192.168.5.1")), route.addresses("nas.local"))
        assertEquals(listOf("edge.example.cn", "nas.local"), queries)
    }

    @Test fun browserLanPreflightUsesTheSameLanOnlyResolverAsGatewayAdmission() {
        val expected = listOf(InetAddress.getByName("192.168.5.1"))
        val local = checkNotNull(route.browserDns("nas.local."))
        assertEquals(expected, local.lookup("nas.local."))
        assertEquals(expected, route.addresses("nas.local."))
        assertThrows(UnknownHostException::class.java) { local.lookup("public.local") }
        assertThrows(UnknownHostException::class.java) { local.lookup("edge.example.cn") }
        assertNull(DomesticRoute(lazyOf(null), resolver, resolver).browserDns("nas.local"))
        assertEquals(listOf("nas.local", "nas.local", "public.local"), queries)
    }

    @Test fun neitherDnsFailureNorPrivateRebindingReturnsAProxyOrDirectAlternative() {
        for (host in listOf("failed.example.cn", "bad.example.cn", "public.local")) {
            assertThrows(UnknownHostException::class.java) { route.addresses(host) }
        }
        val damaged = DomesticRoute(lazyOf(null), resolver, resolver)
        assertNull(damaged.addresses("edge.example.cn"))
        assertNull(damaged.addresses("223.5.5.5"))
        assertNull(damaged.browserDns("edge.example.cn"))
        assertEquals(listOf("failed.example.cn", "bad.example.cn", "public.local"), queries)
    }

    @Test fun pinnedBrowserDecisionsSurviveSharedCdnIpsAndNeverResolveAgain() {
        assertEquals(listOf(outside), route.addresses("93.184.216.34", "edge.example.cn"))
        assertNull(route.addresses("223.5.5.5", "unlisted.example.org"))
        assertThrows(IOException::class.java) { route.addresses("192.168.1.1", "edge.example.cn") }
        assertThrows(IOException::class.java) { route.addresses("edge.example.cn", "edge.example.cn") }
        assertTrue(queries.isEmpty())
    }

    @Test fun setupBudgetClassificationNeverQueriesEitherResolver() {
        assertEquals(true, route.needsDomesticDns("edge.example.cn."))
        for (host in listOf("223.5.5.5", "[2400:3200::1]", "fd12::1", "nas.local.")) {
            assertEquals(host, false, route.needsDomesticDns(host))
        }
        for (host in listOf("unlisted.example.org", "www.gstatic.com", "fd00:ec2::254", "93.184.216.34")) {
            assertNull(host, route.needsDomesticDns(host))
        }
        assertNull(DomesticRoute(lazyOf(null), resolver, resolver).needsDomesticDns("edge.example.cn"))
        assertTrue(queries.isEmpty())
    }

    @Test fun settingDefaultsOffAndOnlyAnActiveModeChangeReplacesTheGateway() {
        val saved = networkJson.decodeFromString<NetworkState>("""{"enabled":true}""")
        assertFalse(saved.domesticDirect)
        val split = saved.copy(domesticDirect = true)
        assertTrue(split.requiresRouteSwitch(saved))
        assertTrue(saved.requiresRouteSwitch(split))
        val disabled = split.copy(enabled = false)
        assertTrue(disabled.requiresRouteSwitch(split))
        assertFalse(disabled.copy(domesticDirect = false).requiresRouteSwitch(disabled))
        val restored = networkJson.decodeFromString<NetworkState>(networkJson.encodeToString(disabled))
        assertTrue(restored.domesticDirect)
        assertFalse(restored.enabled)
        assertFalse(split.copy(error = "temporary").requiresRouteSwitch(split))
    }
}
