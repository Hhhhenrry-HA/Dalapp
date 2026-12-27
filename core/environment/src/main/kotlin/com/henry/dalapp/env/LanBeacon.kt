package com.henry.dalapp.env

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/*
 * Finding a paired device again after its LAN address changed. The UDP port equals the device's TLS
 * port. A reply is only an address hint: the caller keeps the pinned certificate and accepts an
 * address only after a TLS handshake proves it. A forged reply can at most cost one failed attempt.
 */

private const val FIND = "DALAPP-FIND/1 "
private const val HERE = "DALAPP-HERE/1 "
private const val DATAGRAM_BYTES = 128

private fun Inet4Address.privateSource() = isSiteLocalAddress || isLoopbackAddress

/** Private IPv4 addresses that answered for [serverId] within [timeoutMs]. */
suspend fun findLanDevice(serverId: String, port: Int, timeoutMs: Int = 1_500): Set<String> = withContext(Dispatchers.IO) {
    val probe = (FIND + serverId).encodeToByteArray()
    val expected = HERE + serverId
    val targets = buildSet<InetAddress> {
        add(InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1)))
        for (network in NetworkInterface.getNetworkInterfaces().toList()) {
            if (!network.isUp || network.isLoopback) continue
            for (address in network.interfaceAddresses) {
                if ((address.address as? Inet4Address)?.isSiteLocalAddress == true) address.broadcast?.let(::add)
            }
        }
    }
    DatagramSocket().use { socket ->
        socket.broadcast = true
        for (target in targets) {
            try { socket.send(DatagramPacket(probe, probe.size, target, port)) } catch (_: IOException) { /* Interface went away. */ }
        }
        val found = linkedSetOf<String>()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val buffer = ByteArray(DATAGRAM_BYTES)
        while (true) {
            val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (left <= 0) break
            socket.soTimeout = left
            val packet = DatagramPacket(buffer, buffer.size)
            try { socket.receive(packet) } catch (_: SocketTimeoutException) { break }
            val source = packet.address as? Inet4Address ?: continue
            if (source.privateSource() && packet.port == port &&
                buffer.decodeToString(0, packet.length) == expected) found += source.hostAddress
        }
        found
    }
}

/**
 * The first address in [candidates], other than [current], that presents the pinned certificate.
 * Connecting proves nothing beyond the TLS handshake; no request is sent.
 */
suspend fun confirmLanAddress(candidates: Set<String>, current: String, port: Int, fingerprint: String): String? {
    for (address in candidates) {
        if (address == current) continue
        val host = try { DalappLanHost(address, port, fingerprint) } catch (_: IllegalArgumentException) { continue }
        if (host.presentsPin()) return address
    }
    return null
}

/** Host side: answers probes for this device on one bound private address. */
class LanBeaconResponder(address: Inet4Address, port: Int, serverId: String) : Closeable {
    private val socket = DatagramSocket(null).apply {
        reuseAddress = false
        bind(InetSocketAddress(address, port))
    }
    private val probe = FIND + serverId
    private val reply = (HERE + serverId).encodeToByteArray()

    /** Blocks until [close]. Replies are the size of the probe and at most one per 50 ms. */
    fun serve() {
        val buffer = ByteArray(DATAGRAM_BYTES)
        var last = 0L
        while (!socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try { socket.receive(packet) } catch (_: IOException) { if (socket.isClosed) return else continue }
            val source = packet.address as? Inet4Address ?: continue
            if (!source.privateSource() || buffer.decodeToString(0, packet.length) != probe) continue
            val now = System.nanoTime()
            if (now - last < 50_000_000L) continue
            last = now
            try { socket.send(DatagramPacket(reply, reply.size, source, packet.port)) } catch (_: IOException) { /* Sender left. */ }
        }
    }

    override fun close() = socket.close()
}
