package com.henry.dalapp.network

import java.net.Inet6Address
import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChinaRulesTest {
    private val domains = "D example.cn\nF relay.example.com\nD xn--fiqs8s\n"
    private val cidrs = "198.51.100.128/25\n203.0.113.7/32\n2001:db8:8000::/33\n2001:db8:7::1/128\n"

    @Test fun exactSuffixAndIdnUseDnsLabelBoundaries() {
        val rules = ChinaRules.parse(domains, cidrs)
        for (host in listOf("example.cn", "A.B.Example.Cn.", "relay.example.com", "网站.中国", "x.XN--FIQS8S")) {
            assertTrue(host, rules.matchesDomain(host))
        }
        for (host in listOf("notexample.cn", "a.relay.example.com", "example.cn.evil.test", " a.example.cn",
            "-a.example.cn", "a..example.cn", "a.example.cn..", "https://example.cn", "中国", "198.51.100.129", "[2001:db8::1]")) {
            assertFalse(host, rules.matchesDomain(host))
        }
    }

    @Test fun cidrsRespectPartialBytesAndDoNotMatchOtherFamiliesOrAdjacentRanges() {
        val rules = ChinaRules.parse(domains, cidrs)
        assertTrue(rules.matchesAddress(v4(198, 51, 100, 128)))
        assertTrue(rules.matchesAddress(v4(198, 51, 100, 255)))
        assertTrue(rules.matchesAddress(v4(203, 0, 113, 7)))
        assertFalse(rules.matchesAddress(v4(203, 0, 113, 8)))
        assertFalse(rules.matchesAddress(v4(198, 51, 100, 127)))
        assertFalse(rules.matchesAddress(v4(198, 51, 101, 0)))
        assertTrue(rules.matchesAddress(v6(0x8000, 0)))
        assertTrue(rules.matchesAddress(v6(0xffff, 0xffff)))
        assertTrue(rules.matchesAddress(v6(7, 1)))
        assertFalse(rules.matchesAddress(v6(7, 2)))
        assertFalse(rules.matchesAddress(v6(0x7fff, 0xffff)))
    }

    @Test fun explicitlyMappedIpv4IsClassifiedByTheIpv4Table() {
        val rules = ChinaRules.parse(domains, cidrs)
        val mapped = ByteArray(16)
        mapped[10] = 0xff.toByte()
        mapped[11] = 0xff.toByte()
        v4(198, 51, 100, 128).address.copyInto(mapped, 12)
        assertTrue(rules.matchesAddress(Inet6Address.getByAddress(null, mapped, 0)))
        mapped[15] = 127
        assertFalse(rules.matchesAddress(Inet6Address.getByAddress(null, mapped, 0)))
    }

    @Test fun corruptUnsupportedAndIncompleteAssetsAreNotPartiallyAccepted() {
        assertThrows(IllegalArgumentException::class.java) { ChinaRules.parse("X example.cn", cidrs) }
        assertThrows(IllegalArgumentException::class.java) { ChinaRules.parse("D *.example.cn", cidrs) }
        assertThrows(IllegalArgumentException::class.java) { ChinaRules.parse(domains, "2001:db8::/32") }
        for (bad in listOf("0.0.0.0/0", "198.51.100.129/25", "256.0.0.0/24", "2001::db8::/32",
            "2001:db8:8000::/129", "2001:db8:8001::/33", "2001:db8:0:0:0:0:0:0::/32")) {
            assertThrows(bad, IllegalArgumentException::class.java) { ChinaRules.parse(domains, "$cidrs$bad\n") }
        }
    }

    private fun v4(vararg bytes: Int) = InetAddress.getByAddress(ByteArray(bytes.size) { bytes[it].toByte() })

    private fun v6(third: Int, last: Int): Inet6Address {
        val words = intArrayOf(0x2001, 0x0db8, third, 0, 0, 0, 0, last)
        return Inet6Address.getByAddress(null, ByteArray(16) { i ->
            (words[i / 2] ushr (if (i % 2 == 0) 8 else 0)).toByte()
        }, 0)
    }
}
