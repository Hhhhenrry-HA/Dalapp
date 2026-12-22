package com.henry.dalapp.feature.environment

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNetworkAccessTest {
    @Test fun localDevicesNeedPermissionStartingOnAndroid17() {
        for (host in listOf("192.168.0.85", "10.0.0.1", "172.16.0.1", "172.31.255.254", "orangepi.local", "PI.LOCAL.")) {
            assertFalse(host, needsLocalNetworkPermission(host, 36))
            assertTrue(host, needsLocalNetworkPermission(host, 37))
            assertTrue(host, needsLocalNetworkPermission(host, 38))
        }
    }

    @Test fun doNotPromptForRemoteOrLoopbackHosts() {
        for (host in listOf("127.0.0.1", "::1", "172.15.0.1", "172.32.0.1", "192.169.0.1", "ssh.example.org",
            "10.0.0.1.example.org", "pi.local.example.org", "10.0.0.256", "192.168.00.1")) {
            assertFalse(host, needsLocalNetworkPermission(host, 37))
        }
    }
}
