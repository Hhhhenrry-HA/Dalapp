package com.henry.dalapp.network

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttp
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DomesticDnsTest {
    @Before fun initializeHttp() {
        OkHttp.initialize(ApplicationProvider.getApplicationContext<Application>())
    }

    @Test fun packagedRulesLoadAsOneVerifiedSnapshotAndDoNotTakeOverTheProxyResolver() {
        val rules = ChinaRules.load(ApplicationProvider.getApplicationContext<Application>())
        assertTrue(rules.matchesDomain("www.baidu.com"))
        assertTrue(rules.matchesDomain("api.deepseek.com"))
        assertTrue(rules.matchesAddress(java.net.InetAddress.getByName("223.5.5.5")))
        assertTrue(rules.matchesAddress(java.net.InetAddress.getByName("2400:3200::1")))
        assertFalse(rules.matchesAddress(java.net.InetAddress.getByName("1.1.1.1")))
        assertFalse(rules.matchesDomain("www.baidu.com.example.org"))
    }

    @Test fun queriesBothFamiliesAndReturnsOnlyTheAddressesAtTheEndOfTheAliasChain() {
        val requests = mutableListOf<Int>()
        withResolver { chain, type ->
            assertEquals("https", chain.request().url.scheme)
            assertEquals("dns.alidns.com", chain.request().url.host)
            assertEquals("/resolve", chain.request().url.encodedPath)
            assertEquals(host, chain.request().url.queryParameter("name"))
            assertEquals(java.net.Proxy.NO_PROXY, chain.proxy)
            assertFalse(chain.followRedirects)
            assertFalse(chain.followSslRedirects)
            assertEquals(listOf("223.5.5.5", "2400:3200::1").map { InetAddress.getByName(it) },
                chain.dns.lookup("dns.alidns.com"))
            assertThrows(UnknownHostException::class.java) { chain.dns.lookup("other.example.cn") }
            assertNull(chain.request().header("Cookie"))
            assertNull(chain.request().header("Authorization"))
            requests += type
            val address = if (type == 1) "223.6.6.6" else "2400:3200::1"
            response(chain, reply(type, """[${record("edge.example.cn", type, address)},${record(host, 5, "edge.example.cn.")}]"""))
        }.use { dns ->
            val result = dns.lookup("EXAMPLE.CN.")
            assertEquals(listOf(4, 16), result.map { it.address.size })
            assertArrayEquals(byteArrayOf(223.toByte(), 6, 6, 6), result[0].address)
            assertArrayEquals(byteArrayOf(0x24, 0, 0x32, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1), result[1].address)
            assertEquals(listOf(1, 28), requests)
        }
    }

    @Test fun refusedBootstrapConnectionTriesTheOtherFamilyWithoutSystemDns() {
        val attempts = ConcurrentLinkedQueue<InetSocketAddress>()
        val sockets = object : javax.net.SocketFactory() {
            override fun createSocket(): Socket = object : Socket() {
                override fun connect(endpoint: SocketAddress?, timeout: Int) {
                    attempts.add(endpoint as InetSocketAddress)
                    throw ConnectException()
                }
            }
            override fun createSocket(host: String, port: Int): Socket = error("Unexpected hostname dial")
            override fun createSocket(host: InetAddress, port: Int): Socket = error("Unexpected direct dial")
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = error("Unexpected hostname dial")
            override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = error("Unexpected direct dial")
        }
        DomesticDns(socketFactory = sockets).use { dns ->
            assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        }
        val expected = setOf("223.5.5.5", "2400:3200::1").map { InetSocketAddress(InetAddress.getByName(it), 443) }.toSet()
        assertEquals(expected, attempts.toSet())
    }

    @Test fun anAbsentAnswerSectionIsNoDataButTwoEmptyFamiliesAreNotSuccess() {
        withResolver { chain, type ->
            response(chain, if (type == 1) reply(type, "[${record(host, 1, "223.6.6.6")}]" ) else reply(type))
        }.use { assertEquals(1, it.lookup(host).size) }
        withResolver { chain, type -> response(chain, reply(type, "[]")) }.use { dns ->
            assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        }
    }

    @Test fun anyPrivateSyntheticOrMismatchedAddressRejectsTheWholeLookup() {
        val cases = listOf(
            1 to "10.10.0.1", 1 to "100.64.0.1", 1 to "198.19.0.1", 1 to "168.63.129.16",
            1 to "f.example.cn", 1 to "0223.6.6.6", 28 to "::ffff:127.0.0.1", 28 to "fc00::1",
            28 to "64:ff9b::a00:1", 28 to "2001:db8::1", 28 to "3fff::1", 28 to "223.6.6.6",
        )
        for ((badType, bad) in cases) {
            withResolver { chain, type ->
                val good = if (type == 1) "223.6.6.6" else "2400:3200::1"
                val mixed = if (type == badType) ",${record(host, type, bad)}" else ""
                response(chain, reply(type, "[${record(host, type, good)}$mixed]"))
            }.use { dns -> assertThrows(bad, UnknownHostException::class.java) { dns.lookup(host) } }
        }
    }

    @Test fun wrongQuestionUnrelatedOwnerAliasLoopAndResolverErrorsCannotYieldPartialResults() {
        val a = reply(1, "[${record(host, 1, "223.6.6.6")}]" )
        val invalid = listOf(
            reply(1), reply(28, question = "other.example.cn"), reply(28, truncated = true), reply(28, status = 2),
            reply(28, "[${record("other.example.cn", 28, "2400:3200::1")}]"),
            reply(28, "[${record(host, 5, "edge.example.cn")},${record("edge.example.cn", 5, host)}]"),
            " ".repeat(33_000),
        )
        for (failure in invalid) {
            withResolver { chain, type -> response(chain, if (type == 1) a else failure) }.use { dns ->
                val error = assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
                assertNull(error.message)
                assertNull(error.cause)
            }
        }
    }

    @Test fun httpRedirectErrorIsNotAnAnswerOrAReasonToTryAnotherResolver() {
        var requests = 0
        withResolver { chain, _ ->
            requests++
            response(chain, "", code = 302)
        }.use { dns -> assertThrows(UnknownHostException::class.java) { dns.lookup(host) } }
        assertEquals(1, requests)
    }

    @Test fun closeCancelsInFlightWorkAndDoesNotPermitFurtherQueries() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        var cancelled = false
        val dns = withResolver { chain, type ->
            entered.countDown()
            assertTrue(release.await(3, TimeUnit.SECONDS))
            cancelled = chain.call().isCanceled()
            response(chain, reply(type))
        }
        try {
            val future = executor.submit<Boolean> { runCatching { dns.lookup(host) }.exceptionOrNull() is UnknownHostException }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            dns.close()
            release.countDown()
            assertTrue(future.get(3, TimeUnit.SECONDS))
            assertTrue(cancelled)
            assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        } finally {
            release.countDown()
            dns.close()
            executor.shutdownNow()
        }
    }

    @Test fun closingOneLookupScopeCancelsOnlyItsCallsAndNeverStartsItsAaaa() {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val requests = ConcurrentLinkedQueue<Pair<String, Int>>()
        val calls = java.util.concurrent.ConcurrentHashMap<String, okhttp3.Call>()
        val first = DnsLookupScope()
        val second = DnsLookupScope()
        val other = "other.example.cn"
        val dns = withResolver { chain, type ->
            val name = checkNotNull(chain.request().url.queryParameter("name"))
            requests.add(name to type)
            if (type == 1) {
                calls[name] = chain.call()
                entered.countDown()
                assertTrue(release.await(3, TimeUnit.SECONDS))
            }
            response(chain, reply(type, if (type == 1) "[${record(name, type, "223.6.6.6")}]" else null, question = name))
        }
        try {
            val cancelled = executor.submit<Boolean> {
                runCatching { dns.lookup(host, first) }.exceptionOrNull() is UnknownHostException
            }
            val ongoing = executor.submit<List<InetAddress>> { dns.lookup(other, second) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            first.close()
            assertTrue(calls.getValue(host).isCanceled())
            assertFalse(calls.getValue(other).isCanceled())
            release.countDown()
            assertTrue(cancelled.get(3, TimeUnit.SECONDS))
            assertEquals(listOf(InetAddress.getByName("223.6.6.6")), ongoing.get(3, TimeUnit.SECONDS))
            assertThrows(UnknownHostException::class.java) { dns.lookup(host, first) }
            assertEquals(listOf(1), requests.filter { it.first == host }.map { it.second })
            assertEquals(listOf(1, 28), requests.filter { it.first == other }.map { it.second })
        } finally {
            release.countDown()
            first.close()
            second.close()
            dns.close()
            executor.shutdownNow()
        }
    }

    private fun withResolver(reply: (Interceptor.Chain, Int) -> Response) = DomesticDns(Interceptor { chain ->
        reply(chain, checkNotNull(chain.request().url.queryParameter("type")).toInt())
    })

    private fun response(chain: Interceptor.Chain, json: String, code: Int = 200): Response = Response.Builder()
        .request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("response")
        .header("Location", "https://other.example.cn/")
        .body(json.toResponseBody("application/json".toMediaType())).build()

    // AliDNS /resolve uses a Question object and omits Answer for NOERROR/NODATA.
    private fun reply(type: Int, records: String? = null, question: String = host, truncated: Boolean = false, status: Int = 0): String {
        val answer = records?.let { ",\"Answer\":$it" }.orEmpty()
        return """{"Status":$status,"TC":$truncated,"Question":{"name":"$question.","type":$type}$answer}"""
    }

    private fun record(owner: String, type: Int, data: String) = """{"name":"$owner","type":$type,"TTL":60,"data":"$data"}"""
    private val host = "example.cn"
}
