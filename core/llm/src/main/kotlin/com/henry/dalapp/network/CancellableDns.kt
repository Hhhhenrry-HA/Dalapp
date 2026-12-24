package com.henry.dalapp.network

import java.io.Closeable
import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Call
import okhttp3.Dns

/** Optional page-owned cancellation for resolvers whose transport is shared. */
interface CancellableDns : Dns {
    fun lookup(hostname: String, scope: DnsLookupScope?): List<InetAddress>

    override fun lookup(hostname: String): List<InetAddress> = lookup(hostname, null)
}

/** Closing one consumer withdraws its calls and prevents admission of its next query. */
class DnsLookupScope : Closeable {
    private val lock = Any()
    private val calls = mutableSetOf<Call>()
    private var closed = false

    fun ensureOpen() = synchronized(lock) {
        if (closed) throw UnknownHostException()
    }

    fun <T> execute(call: Call, block: () -> T): T {
        synchronized(lock) {
            if (closed) throw UnknownHostException()
            calls.add(call)
        }
        try {
            return block()
        } finally {
            synchronized(lock) { calls.remove(call) }
        }
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            calls.toList().also { calls.clear() }
        }
        active.forEach(Call::cancel)
    }
}
