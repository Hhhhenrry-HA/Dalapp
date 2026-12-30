package com.henry.dalapp.agent

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Classifies the configured address without a DNS lookup or any modification of the input. */
enum class ApiHttpRisk {
    LOOPBACK,
    NETWORK;

    companion object {
        fun of(address: String): ApiHttpRisk? {
            val url = address.trim().toHttpUrlOrNull() ?: return null
            if (url.isHttps) return null
            val host = url.host
            if (host == "localhost" || host == "::1") return LOOPBACK
            val octets = host.split('.')
            if (octets.size == 4 && octets.first() == "127" && octets.all {
                    val number = it.toIntOrNull()
                    number != null && number in 0..255 && it == number.toString()
                }
            ) return LOOPBACK
            return NETWORK
        }
    }
}
