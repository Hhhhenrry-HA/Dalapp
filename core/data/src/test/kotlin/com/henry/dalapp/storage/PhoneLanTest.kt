package com.henry.dalapp.storage

import com.henry.dalapp.env.DalappLanHost
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.env.lanFingerprint
import com.henry.dalapp.env.readDalappFrame
import com.henry.dalapp.host.ClientActions
import com.henry.dalapp.host.ClientGrant
import com.henry.dalapp.host.ClientIdentity
import com.henry.dalapp.host.ClientInvitation
import com.henry.dalapp.host.FamilySession
import com.henry.dalapp.host.HostReply
import com.henry.dalapp.host.HostRequest
import com.henry.dalapp.host.HostWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class PhoneLanTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun publicAndLoopbackAddressesCannotOpenProductionListener() = runBlocking {
        for (address in listOf("203.0.113.10", "127.0.0.1", "0.0.0.0")) {
            PhoneLan().use { listener ->
                val error = runCatching { listener.open(this, address, HOME, { error("No operation expected") }, {}) }.exceptionOrNull()
                assertTrue(error is IllegalArgumentException)
                listener.close()
                listener.close()
            }
        }
    }

    @Test fun existingFamilySessionPinsAndPingsBeforeUsingItsSigningKey() = runBlocking {
        val tls = testTls()
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val grant = ClientGrant(CLIENT, "Desktop", ClientIdentity.fingerprint(HOME, CLIENT,
            ClientIdentity.encode(keys.public)), emptyMap())
        val reached = ConcurrentLinkedQueue<HostRequest>()
        boundServer().use { server ->
            listen(server, tls, dispatch = { request ->
                reached.add(request)
                when (request.action) {
                    ClientActions.JOIN -> HostReply(true)
                    ClientActions.CHALLENGE -> HostReply(true, clientChallenge = NONCE)
                    "list" -> HostReply(true, clientGrant = grant)
                    else -> error("Unexpected action")
                }
            }).use {
                val pinned = DalappLanHost(LOOPBACK.hostAddress, server.localPort, tls.fingerprint)
                FamilySession(HOME, CLIENT, keys, pinned::openRpc).use { client ->
                    assertTrue(client.join(ClientInvitation(CLIENT, NONCE), "Desktop").ok)
                    assertEquals(grant, client.request(HostRequest("list")).clientGrant)
                }
                val wrong = DalappLanHost(LOOPBACK.hostAddress, server.localPort, "0".repeat(64))
                FamilySession(HOME, CLIENT, keys, wrong::openRpc).use { client ->
                    val error = runCatching { client.request(HostRequest("list")) }.exceptionOrNull()
                    assertTrue(error is LanIdentityChanged)
                }
                assertEquals(listOf(ClientActions.JOIN, ClientActions.CHALLENGE, "list"), reached.map { it.action })
                assertEquals(listOf(NONCE, null, NONCE), reached.map { it.proof?.challenge })
                assertTrue(reached.all { it.token.isEmpty() && it.serverId == HOME && it.version == HostWire.VERSION })
            }
        }
    }

    @Test fun wrongWireEnvelopesAndOverlongPublicFramesNeverReachDispatch() = runBlocking {
        val tls = testTls()
        val calls = AtomicInteger()
        val failures = AtomicInteger()
        boundServer().use { server ->
            listen(server, tls, failures, dispatch = { calls.incrementAndGet(); HostReply(true) }).use {
                val challenge = HostWire.json.encodeToJsonElement(HostRequest.serializer(),
                    HostRequest(ClientActions.CHALLENGE, HOME, itemId = CLIENT)).jsonObject
                tls.connect(server).use { lane -> assertError(lane, challenge.toString(), "INVALID") }
                tls.connect(server).use { lane -> assertError(lane, """{"action":"ping","tag":"unexpected"}""", "INVALID") }
                tls.connect(server).use { lane -> assertError(lane, """{"action":"ping","version":0}""", "UNSUPPORTED") }
                val invalid = listOf(
                    JsonObject(challenge - "version").toString() to "UNSUPPORTED",
                    JsonObject(challenge + ("version" to JsonPrimitive(HostWire.VERSION.toString()))).toString() to "UNSUPPORTED",
                    JsonObject(challenge + ("token" to JsonPrimitive("management-token"))).toString() to "AUTH",
                    JsonObject(challenge + ("serverId" to JsonPrimitive(CLIENT))).toString() to "AUTH",
                    """{"action":"ping"}""" to "INVALID",
                )
                for ((frame, error) in invalid) tls.connect(server).use { lane ->
                    val ping = lane.exchange("""{"action":"ping"}""")
                    assertTrue(ping.ok)
                    assertEquals(HOME, ping.serverId)
                    assertEquals(HostWire.VERSION, ping.version)
                    assertError(lane, frame, error)
                }
                tls.connect(server).use { lane ->
                    lane.writeFrame("x".repeat(8193))
                    lane.assertDisconnected()
                }
                assertEquals(0, calls.get())
                assertEquals(0, failures.get())
            }
        }
    }

    @Test fun cancelledOwnerClosesLiveLaneAndListenerWithoutFailureCallback() = runBlocking {
        val tls = testTls()
        val failures = AtomicInteger()
        val owner = Job(coroutineContext[Job])
        val ownerScope = CoroutineScope(coroutineContext + owner)
        try {
            boundServer().use { server ->
                ownerScope.listen(server, tls, failures).use {
                    tls.connect(server).use { lane ->
                        assertTrue(lane.exchange("""{"action":"ping"}""").ok)
                        owner.cancel()
                        lane.assertDisconnected()
                        withTimeout(5_000) { owner.join() }
                        assertTrue(server.isClosed)
                        assertEquals(0, failures.get())
                    }
                }
            }
        } finally { owner.cancel() }
    }

    @Test fun connectionLimitAndRepeatedCloseCoverEstablishedLanes() = runBlocking {
        val tls = testTls()
        val failures = AtomicInteger()
        boundServer().use { server ->
            listen(server, tls, failures).use { listener ->
                val lanes = mutableListOf<SSLSocket>()
                try {
                    repeat(PhoneLanListener.MAX_CONNECTIONS) { lanes += tls.connect(server) }
                    val rejection = runCatching { tls.connect(server).close() }.exceptionOrNull()
                    assertTrue(rejection is IOException && rejection !is SocketTimeoutException)
                    listener.close()
                    listener.close()
                    assertTrue(server.isClosed)
                    lanes.forEach { it.assertDisconnected() }
                    assertEquals(0, failures.get())
                } finally { lanes.forEach { it.close() } }
            }
        }
    }

    @Test fun unexpectedAcceptFailureRetiresAcceptedConnectionsBeforeCallback() = runBlocking {
        val tls = testTls()
        val failure = CompletableDeferred<Unit>()
        boundServer().use { server ->
            PhoneLanListener(this, server, tls.server, HOME,
                isPeerAllowed = { it.isLoopbackAddress }, isAddressAvailable = { true },
                dispatch = { error("No operation expected") }, onFailure = { failure.complete(Unit) }).apply { start() }.use {
                tls.connect(server).use { lane ->
                    assertTrue(lane.exchange("""{"action":"ping"}""").ok)
                    server.close() // Inject failure independently from the public close path.
                    withTimeout(5_000) { failure.await() }
                    lane.assertDisconnected()
                }
            }
        }
    }

    private fun CoroutineScope.listen(
        server: ServerSocket,
        tls: PhoneTestNetwork.TestTls,
        failures: AtomicInteger = AtomicInteger(),
        dispatch: suspend (HostRequest) -> HostReply = { HostReply(false, error = "AUTH") },
    ) = PhoneLanListener(this, server, tls.server, HOME,
        isPeerAllowed = { it.isLoopbackAddress }, isAddressAvailable = { true },
        dispatch = dispatch, onFailure = { failures.incrementAndGet() }).apply { start() }

    private fun boundServer() = ServerSocket().apply { bind(InetSocketAddress(LOOPBACK, 0)) }

    private fun SSLSocket.exchange(json: String): HostReply {
        writeFrame(json)
        val line = checkNotNull(readDalappFrame(inputStream, 8192)).toByteArray().decodeToString()
        return HostWire.json.decodeFromString(HostReply.serializer(), line)
    }

    private fun SSLSocket.writeFrame(json: String) {
        outputStream.write((json + "\n").encodeToByteArray())
        outputStream.flush()
    }

    private fun assertError(lane: SSLSocket, frame: String, error: String) {
        val reply = lane.exchange(frame)
        assertFalse(reply.ok)
        assertEquals(error, reply.error)
        assertEquals(HostWire.VERSION, reply.version)
        lane.assertDisconnected()
    }

    private fun SSLSocket.assertDisconnected() {
        try { assertEquals(-1, inputStream.read()) }
        catch (timeout: SocketTimeoutException) { throw timeout }
        catch (_: IOException) { /* A raw TCP close may truncate TLS instead of returning EOF. */ }
    }

    private fun testTls() = PhoneTestNetwork.tls(temporary.newFolder())

    companion object {
        private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private const val HOME = "b9187878-559d-4d58-94ba-e8d7b8f1fc2e"
        private const val CLIENT = "eb316d4f-71cb-4b7f-b2a3-8757fa168304"
        private const val NONCE = "f40daeab-4bbb-4ce0-9ac8-c1fa58b374c7"
    }
}

internal object PhoneTestNetwork {
    data class TestTls(val server: SSLContext, val client: SSLContext, val fingerprint: String) {
        fun connect(listener: ServerSocket): SSLSocket = (client.socketFactory.createSocket() as SSLSocket).apply {
            try {
                soTimeout = 5_000
                connect(listener.localSocketAddress, 5_000)
                startHandshake()
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }
    }

    // Use the current JDK's keytool only when the JVM test runs. No platform keystore or persistent secrets.
    fun tls(directory: java.io.File): TestTls {
        val storeFile = directory.resolve("test.p12")
        val javaBin = java.io.File(System.getProperty("java.home"), "bin")
        val keytool = javaBin.resolve("keytool").takeIf { it.isFile } ?: javaBin.resolve("keytool.exe")
        val password = "test-only"
        val diagnostics = directory.resolve("keytool.txt")
        val generate = ProcessBuilder(keytool.path, "-genkeypair", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=PhoneLanTest", "-alias", "test", "-validity", "2", "-keystore", storeFile.path,
            "-storetype", "PKCS12", "-storepass", password, "-noprompt")
            .redirectErrorStream(true).redirectOutput(diagnostics).start()
        try { check(generate.waitFor(30, SECONDS) && generate.exitValue() == 0) { diagnostics.readText() } }
        finally { if (generate.isAlive) generate.destroyForcibly() }
        val keys = KeyStore.getInstance("PKCS12").apply { storeFile.inputStream().use { load(it, password.toCharArray()) } }
        val leaf = keys.getCertificate("test") as X509Certificate
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, password.toCharArray()) }.keyManagers
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("test", leaf) }
        val trusted = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }.trustManagers
        return TestTls(SSLContext.getInstance("TLS").apply { init(managers, null, null) },
            SSLContext.getInstance("TLS").apply { init(null, trusted, null) }, lanFingerprint(leaf))
    }
}
