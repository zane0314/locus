package com.zane.zanebox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePlatformInterfaceFilterTest {
    @Test
    fun filtersLoopbackAndTunInterfacesAndKeepsPhysicalInterfaces() {
        assertFalse(shouldIncludePlatformInterface("lo", isLoopback = true))
        assertFalse(shouldIncludePlatformInterface("lo", isLoopback = false))
        assertFalse(shouldIncludePlatformInterface("LO", isLoopback = false))
        assertFalse(shouldIncludePlatformInterface("wlan0", isLoopback = true))
        assertFalse(shouldIncludePlatformInterface("", isLoopback = false))
        assertFalse(shouldIncludePlatformInterface("tun", isLoopback = false))
        assertFalse(shouldIncludePlatformInterface("tun0", isLoopback = false))
        assertFalse(shouldIncludePlatformInterface("tun12", isLoopback = false))
        assertFalse(shouldIncludePlatformInterface("TUN0", isLoopback = false))

        assertTrue(shouldIncludePlatformInterface("wlan0", isLoopback = false))
        assertTrue(shouldIncludePlatformInterface("rmnet_data0", isLoopback = false))
        assertTrue(shouldIncludePlatformInterface("eth0", isLoopback = false))
        assertTrue(shouldIncludePlatformInterface("dummy0", isLoopback = false))
    }

    @Test
    fun stableNetworkKeyIgnoresLinkLocalAndOrderChangesButDetectsRealChanges() {
        val k1 = buildStableNetworkKey(
            networkHandle = 100L,
            interfaceName = "wlan0",
            interfaceIndex = 12,
            addresses = listOf("192.168.1.20", "fe80::1%wlan0", "2001:db8::1"),
            dnsServers = listOf("1.1.1.1", "8.8.8.8"),
            notMetered = true,
            validated = true,
            isWifi = true,
        )
        val k2 = buildStableNetworkKey(
            networkHandle = 100L,
            interfaceName = "wlan0",
            interfaceIndex = 12,
            addresses = listOf("2001:db8::1", "fe80::9999%wlan0", "192.168.1.20", "192.168.1.20"),
            dnsServers = listOf("8.8.8.8", "1.1.1.1"),
            notMetered = true,
            validated = true,
            isWifi = true,
        )
        assertEquals("Link-local IPv6 RA churn and ordering must not alter network key", k1, k2)

        val k3 = buildStableNetworkKey(
            networkHandle = 100L,
            interfaceName = "wlan0",
            interfaceIndex = 12,
            addresses = listOf("192.168.1.20", "2001:db8::2"),
            dnsServers = listOf("1.1.1.1", "8.8.8.8"),
            notMetered = true,
            validated = true,
            isWifi = true,
        )
        assertNotEquals("Global address change must alter network key", k1, k3)
    }
}
