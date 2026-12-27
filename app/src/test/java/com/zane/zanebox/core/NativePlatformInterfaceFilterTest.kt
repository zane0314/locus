package com.zane.zanebox.core

import org.junit.Assert.assertFalse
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
}
