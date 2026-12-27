package com.zane.zanebox

import com.zane.zanebox.core.CoreFeatureFlags
import com.zane.zanebox.core.MultiCorePlanner
import com.zane.zanebox.data.AppData
import com.zane.zanebox.data.Group
import com.zane.zanebox.runtime.RuntimeTraffic
import com.zane.zanebox.subscription.SubscriptionScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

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
        val stagingDir = File(coresDir, ".staging").apply { mkdirs() }
        val sbStageXz = File(stagingDir, "sing-box-0123456789ab.so.xz").apply { writeText("legacy-stage-xz") }
        val sbStageSo = File(stagingDir, "sing-box-abcdef012345.so").apply { writeText("legacy-stage-so") }
        val xrayStage = File(stagingDir, "xray-0123456789ab.so.xz").apply { writeText("keep-xray-stage") }
        val mihomoStage = File(stagingDir, "mihomo-abcdef012345.so").apply { writeText("keep-mihomo-stage") }
        val samePrefixDir = File(coresDir, "liblocus_singbox_keepdir").apply { mkdirs() }
        val samePrefixFile = File(samePrefixDir, "keep.txt").apply { writeText("do-not-delete") }

        val outsideDir = tempFolder.newFolder("outside")
        val outsideTarget = File(outsideDir, "secret.txt").apply { writeText("safe") }
        val symlinkPath = File(coresDir, "sing-box/link_out").toPath()
        Files.createSymbolicLink(symlinkPath, outsideDir.toPath())

        val xrayDir = File(coresDir, "xray/slot_a").apply { mkdirs() }
        val xrayFile = File(xrayDir, "libextra_xray.so").apply { writeText("keep-xray") }
        val mihomoDir = File(coresDir, "mihomo").apply { mkdirs() }
        val mihomoFile = File(mihomoDir, "libextra_mihomo.so").apply { writeText("keep-mihomo") }

        val removed = CoreFeatureFlags.cleanupLegacySingBoxExternalFiles(coresDir)
        assertTrue(removed >= 6)
        assertFalse(File(coresDir, "sing-box").exists())
        assertFalse(sbTmp.exists())
        assertFalse(sbRootSo.exists())
        assertFalse(sbState.exists())
        assertFalse(sbStageXz.exists())
        assertFalse(sbStageSo.exists())
        assertTrue(xrayStage.exists())
        assertTrue(mihomoStage.exists())
        assertTrue(samePrefixFile.exists())
        assertTrue(outsideTarget.exists())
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

    @Test
    fun schedulerRespectsBgOwnershipAndBackoffNextAttempt() {
        assertTrue(SubscriptionScheduler.shouldDeferToBg(bgActive = true, pendingApply = false))
        assertTrue(SubscriptionScheduler.shouldDeferToBg(bgActive = true, pendingApply = true))
        assertFalse(SubscriptionScheduler.shouldDeferToBg(bgActive = false, pendingApply = false))
        assertFalse(SubscriptionScheduler.shouldDeferToBg(bgActive = false, pendingApply = true))

        val now = 10_000_000L
        val backedOff = Group(
            id = 77L,
            name = "sub",
            subscriptionUrl = "https://example.com/sub",
            enabled = true,
            updatedAt = now - 48 * 3600_000L,
            options = """{"autoUpdate":true,"updateIntervalMinutes":60,"subscriptionRuntime":{"state":"error","nextAttempt":${now + 300_000L}}}""",
        )
        assertTrue(SubscriptionScheduler.shouldSkipEarlyRun(backedOff, pendingApply = false, now = now))
        assertTrue(SubscriptionScheduler.shouldSkipEarlyRun(backedOff, pendingApply = true, now = now))
        assertFalse(SubscriptionScheduler.canRunOnConnectionChange(backedOff, now = now))
        assertFalse(SubscriptionScheduler.shouldSkipEarlyRun(backedOff, pendingApply = false, now = now + 300_001L))
        assertTrue(SubscriptionScheduler.canRunOnConnectionChange(backedOff, now = now + 300_001L))
    }
}
