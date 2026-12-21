package com.henry.dalapp.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApiHttpRiskTest {
    @Test fun distinguishesLocalAddressesFromUnencryptedNetworkAddresses() {
        assertNull(ApiHttpRisk.of("https://api.example.test/v1"))
        assertNull(ApiHttpRisk.of(""))
        assertEquals(ApiHttpRisk.LOOPBACK, ApiHttpRisk.of(" HTTP://localhost:8080/v1 "))
        assertEquals(ApiHttpRisk.LOOPBACK, ApiHttpRisk.of("http://127.0.0.42/v1"))
        assertEquals(ApiHttpRisk.LOOPBACK, ApiHttpRisk.of("http://[::1]:8080"))
        assertEquals(ApiHttpRisk.NETWORK, ApiHttpRisk.of("http://192.168.1.20/v1"))
        assertEquals(ApiHttpRisk.NETWORK, ApiHttpRisk.of("http://localhost.example.test/v1"))
        assertEquals(ApiHttpRisk.NETWORK, ApiHttpRisk.of("http://localhost@example.test/v1"))
    }
}
