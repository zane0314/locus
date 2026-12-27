package com.zane.zanebox

import com.zane.zanebox.core.CoreFeatureFlags
import com.zane.zanebox.core.MultiCorePlanner
import com.zane.zanebox.data.AppData
import com.zane.zanebox.runtime.RuntimeTraffic
import com.zane.zanebox.subscription.SubscriptionScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Batch4PowerAndBuiltinCoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun featureFlagsDisableMultiCoreUiAndCoreUpdates() {
        assertFalse(CoreFeatureFlags.MULTI_CORE_UI_ENABLED)
        assertFalse(CoreFeatureFlags.CORE_UPDATE_ENABLED)
    }

    @Test
    fun legacyProxyCoreSettingsNormalizeToBuiltinSingBox() {
        assertEquals(MultiCorePlanner.CORE_SING_BOX, CoreFeatureFlags.effectiveProxyCore("xray"))
        assertEquals(MultiCorePlanner.CORE_SING_BOX, CoreFeatureFlags.effectiveProxyCore("mihomo"))
        assertEquals(MultiCorePlanner.CORE_SING_BOX, CoreFeatureFlags.effectiveProxyCore("MIHOMO"))
        assertEquals(MultiCorePlanner.CORE_SING_BOX, CoreFeatureFlags.effectiveProxyCore(null))

        val xrayData = AppData(settings = mapOf("proxyCore" to "xray", "routeMode" to "rule"))
        val normalizedXray = CoreFeatureFlags.normalizeRuntimeData(xrayData)
        assertEquals(MultiCorePlanner.CORE_SING_BOX, normalizedXray.settings["proxyCore"])
        assertEquals("rule", normalizedXray.settings["routeMode"])

        val mihomoData = AppData(settings = mapOf("proxyCore" to "mihomo"))
        assertEquals(
            MultiCorePlanner.CORE_SING_BOX,
            CoreFeatureFlags.normalizeRuntimeData(mihomoData).settings["proxyCore"],
        )
    }

    @Test
    fun cleanupLegacySingBoxRemovesOnlySingBoxArtifacts() {
        val coresDir = tempFolder.newFolder("cores")
        val sbDir = File(coresDir, "sing-box/slot_a").apply { mkdirs() }
        File(sbDir, "liblocus_singbox.so").writeText("legacy-sb")
        val sbTmp = File(coresDir, ".tmp-sing-box-abc.so.xz").apply { writeText("tmp") }
        val sbRootSo = File(coresDir, "liblocus_singbox_old.so").apply { writeText("old") }
        val sbState = File(coresDir, "sing-box-state.json").apply { writeText("{}") }

        val xrayDir = File(coresDir, "xray/slot_a").apply { mkdirs() }
        val xrayFile = File(xrayDir, "libextra_xray.so").apply { writeText("keep-xray") }
        val mihomoDir = File(coresDir, "mihomo").apply { mkdirs() }
        val mihomoFile = File(mihomoDir, "libextra_mihomo.so").apply { writeText("keep-mihomo") }

        val removed = CoreFeatureFlags.cleanupLegacySingBoxExternalFiles(coresDir)
        assertTrue(removed >= 4)
        assertFalse(File(coresDir, "sing-box").exists())
        assertFalse(sbTmp.exists())
        assertFalse(sbRootSo.exists())
        assertFalse(sbState.exists())
        assertTrue(xrayFile.exists())
        assertTrue(mihomoFile.exists())
    }

    @Test
    fun sampleConnectionsReportsTrueOnlyWhenBytesIncrease() {
        var savedCount = 0
        val traffic = RuntimeTraffic(snapshot = { AppData() }, save = { savedCount++ })
        val zeroJson = """{"connections":[{"id":"c1","upload":0,"download":0,"metadata":{"host":"example.com","processPath":"com.demo"}}]}"""
        assertFalse(traffic.sampleConnections(zeroJson))

        val movedJson = """{"connections":[{"id":"c1","upload":128,"download":512,"metadata":{"host":"example.com","processPath":"com.demo"}}]}"""
        assertTrue(traffic.sampleConnections(movedJson))

        // Identical cumulative byte totals must not mark traffic dirty.
        assertFalse(traffic.sampleConnections(movedJson))
        assertEquals(0, savedCount)
    }

    @Test
    fun subscriptionRetryBackoffFollows5m15m30m60mAndClampsLaggingNextAt() {
        assertEquals(5 * 60_000L, SubscriptionScheduler.backoffDelayMs(1))
        assertEquals(15 * 60_000L, SubscriptionScheduler.backoffDelayMs(2))
        assertEquals(30 * 60_000L, SubscriptionScheduler.backoffDelayMs(3))
        assertEquals(60 * 60_000L, SubscriptionScheduler.backoffDelayMs(4))
        assertEquals(60 * 60_000L, SubscriptionScheduler.backoffDelayMs(99))

        val testGroupId = 987654321L
        SubscriptionScheduler.resetRetryBackoff(testGroupId)
        assertEquals(5 * 60_000L, SubscriptionScheduler.nextRetryDelayMs(testGroupId))
        assertEquals(15 * 60_000L, SubscriptionScheduler.nextRetryDelayMs(testGroupId))
        SubscriptionScheduler.resetRetryBackoff(testGroupId)
        assertEquals(5 * 60_000L, SubscriptionScheduler.nextRetryDelayMs(testGroupId))

        val now = 1_000_000L
        assertEquals(now + 60_000L, SubscriptionScheduler.clampNextAttempt(now - 5_000L, now, 60_000L))
        assertEquals(now + 120_000L, SubscriptionScheduler.clampNextAttempt(now + 120_000L, now, 60_000L))
    }
}
