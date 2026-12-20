package com.zane.zanebox

import com.zane.zanebox.config.AssetRecoveryResult
import com.zane.zanebox.config.StartupAssetHealth
import com.zane.zanebox.config.createAssetRollbackBackup
import com.zane.zanebox.config.geoAssetCode
import com.zane.zanebox.config.recoverOrFallbackAssetOnStartup
import com.zane.zanebox.config.recoverPendingAssetRollback
import com.zane.zanebox.runtime.NetworkRefreshCoordinator
import com.zane.zanebox.runtime.RefreshOutcome
import com.zane.zanebox.runtime.RuntimeState
import com.zane.zanebox.runtime.commitFixedSmartNodeStatus
import com.zane.zanebox.runtime.commitNetworkRefreshStatus
import com.zane.zanebox.runtime.shouldReportSamplerError
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class RuntimeStateMachineFaultTest {
    private fun validGeositeBytes(code: String = "cn"): ByteArray {
        val codeBytes = code.toByteArray(Charsets.UTF_8)
        val domain = "example.test".toByteArray(Charsets.UTF_8)
        return byteArrayOf(0x00, 0x01, codeBytes.size.toByte()) +
            codeBytes +
            byteArrayOf(0x00, 0x01, 0x00, domain.size.toByte()) +
            domain
    }

    @Test
    fun commitNetworkRefreshStatusDoesNotMisreportOnPreCommitFailure() {
        var changedNotified = false
        var errorCaptured: Throwable? = null
        var committedSucceeded = -1
        val outcome = commitNetworkRefreshStatus(
            hasUpdates = true,
            commit = { onValidatedPositive, _ ->
                // Simulate validate callback approving a positive ping, then SQLite commit throwing.
                onValidatedPositive()
                throw IllegalStateException("injected sqlite commit failure")
            },
            onChanged = { changedNotified = true },
            onCommitError = { errorCaptured = it },
            onCommittedSucceeded = { committedSucceeded = it },
        )
        assertEquals(RefreshOutcome.ALL_FAILED, outcome)
        assertEquals("failed commit must report 0 committed succeeded", 0, committedSucceeded)
        assertFalse("must not fire UI change event on failed commit", changedNotified)
        assertNotNull(errorCaptured)
    }

    @Test
    fun commitNetworkRefreshStatusDistinguishesUnchangedDeferredAndUnreachable() {
        var changedCount = 0
        val unchanged = commitNetworkRefreshStatus(
            hasUpdates = true,
            commit = { onValidatedPositive, _ ->
                onValidatedPositive()
                0 // Value identical to existing stored ping; transaction still succeeded.
            },
            onChanged = { changedCount += it },
        )
        assertEquals(RefreshOutcome.SUCCEEDED, unchanged)
        assertEquals(0, changedCount)

        val deferred = commitNetworkRefreshStatus(
            hasUpdates = true,
            commit = { _, onRejectedPositive ->
                onRejectedPositive()
                0
            },
            onChanged = { changedCount += it },
        )
        assertEquals(RefreshOutcome.DEFERRED, deferred)

        val unreachable = commitNetworkRefreshStatus(
            hasUpdates = true,
            commit = { _, _ -> 0 },
            onChanged = { changedCount += it },
        )
        assertEquals(RefreshOutcome.ALL_FAILED, unreachable)
    }

    @Test
    fun networkRefreshRetriesOnceAfterCommitFailureAndStopsOnNetworkSwitch() = runBlocking {
        val attempts = AtomicInteger(0)
        val coordinator = NetworkRefreshCoordinator(
            scope = this,
            debounceMs = 10L,
            retryDelayMs = 20L,
        ) {
            val n = attempts.incrementAndGet()
            commitNetworkRefreshStatus(
                hasUpdates = true,
                commit = { onValidatedPositive, _ ->
                    onValidatedPositive()
                    if (n == 1) throw RuntimeException("transient db busy")
                    1
                },
                onChanged = {},
            )
        }
        coordinator.onNetworkChanged("wifi-1", validated = true)
        delay(120L)
        assertEquals("must retry once after commit failure and stop after recovery", 2, attempts.get())
        coordinator.cancelAndJoin()
    }

    @Test
    fun assetRollbackRecoveryProtectsLastValidDataAndNeverOverwritesOnNormalRestart() {
        val dir = Files.createTempDirectory("locus-asset-recovery").toFile()
        try {
            val target = File(dir, "geosite.db")
            val backup = File(dir, "geosite.db.rollback")
            val validOld = validGeositeBytes("cn")
            val validNew = validGeositeBytes("us")
            val corrupt = "<html>not a geosite db</html>".toByteArray()

            // 1. Normal restart without .rollback must do nothing.
            target.writeBytes(validNew)
            assertEquals(AssetRecoveryResult.NONE, recoverPendingAssetRollback(dir, "geosite"))
            assertEquals("us", geoAssetCode("geosite", target))

            // 2. Crash after replacing target with corrupt bytes before validation/cleanup -> restores .rollback.
            backup.writeBytes(validOld)
            com.zane.zanebox.config.writeAssetRollbackChecksum(backup)
            target.writeBytes(corrupt)
            assertEquals(AssetRecoveryResult.RESTORED, recoverPendingAssetRollback(dir, "geosite"))
            assertEquals("cn", geoAssetCode("geosite", target))
            assertFalse("rollback sentinel must be removed after successful restore", backup.exists())
            assertFalse("rollback checksum must be removed after successful restore", File(dir, "geosite.db.rollback.sha256").exists())
            // Subsequent normal restart is a no-op.
            assertEquals(AssetRecoveryResult.NONE, recoverPendingAssetRollback(dir, "geosite"))

            // 3. Corrupt leftover .rollback without committed checksum: preserves files and returns FAILED.
            target.writeBytes(validNew)
            File(dir, "geosite.db.sha256").delete()
            backup.writeBytes(corrupt)
            assertEquals(AssetRecoveryResult.FAILED, recoverPendingAssetRollback(dir, "geosite"))
            assertEquals("us", geoAssetCode("geosite", target))
            assertTrue("must not delete backup when target is not cryptographically committed", backup.exists())
            backup.delete()

            // 4. Valid header with tampered/truncated body fails SHA-256 checksum; if target is committed, cleans stale backup safely.
            target.writeBytes(validNew)
            com.zane.zanebox.config.writeAssetCommittedChecksum(target)
            backup.writeBytes(validOld)
            com.zane.zanebox.config.writeAssetRollbackChecksum(backup)
            val tampered = validOld.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
            backup.writeBytes(tampered)
            assertEquals(AssetRecoveryResult.CLEANED_COMMITTED_BACKUP, recoverPendingAssetRollback(dir, "geosite"))
            assertEquals("us", geoAssetCode("geosite", target))
            assertFalse(backup.exists())
            assertFalse(File(dir, "geosite.db.rollback.sha256").exists())

            // 5. Missing .rollback.sha256 + uncommitted target with valid header but corrupt body:
            //    must NOT delete the last backup and must return FAILED.
            val headerOkCorruptBody = validNew.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
            target.writeBytes(headerOkCorruptBody)
            backup.writeBytes(validOld)
            File(dir, "geosite.db.sha256").delete()
            assertEquals(AssetRecoveryResult.FAILED, recoverPendingAssetRollback(dir, "geosite"))
            assertTrue("backup must be preserved when target is not cryptographically committed", backup.exists())
            backup.delete()

            // 6. Committed digest matches but target format is invalid -> must return FAILED and never revert to old backup.
            target.writeBytes(corrupt)
            com.zane.zanebox.config.writeAssetCommittedChecksum(target)
            backup.writeBytes(validOld)
            com.zane.zanebox.config.writeAssetRollbackChecksum(backup)
            assertEquals(AssetRecoveryResult.FAILED, recoverPendingAssetRollback(dir, "geosite"))
            assertArrayEquals("committed target must never be overwritten by old backup", corrupt, target.readBytes())
            assertTrue(backup.exists())
            com.zane.zanebox.config.deleteAssetRollbackFiles(backup)

            // 7. Committed target with leftover valid .rollback:
            //    - when cleanup fails, returns FAILED (blocks subsequent install) and does not revert target;
            //    - when cleanup succeeds, returns CLEANED_COMMITTED_BACKUP and preserves new target.
            val checksumFile = File(dir, "geosite.db.rollback.sha256")
            target.writeBytes(validNew)
            com.zane.zanebox.config.writeAssetCommittedChecksum(target)
            backup.writeBytes(validOld)
            com.zane.zanebox.config.writeAssetRollbackChecksum(backup)
            assertEquals(
                AssetRecoveryResult.FAILED,
                recoverPendingAssetRollback(dir, "geosite", deleteRollback = { false }),
            )
            assertEquals("us", geoAssetCode("geosite", target))
            assertTrue(backup.exists())
            assertEquals(AssetRecoveryResult.CLEANED_COMMITTED_BACKUP, recoverPendingAssetRollback(dir, "geosite"))
            assertEquals("us", geoAssetCode("geosite", target))
            assertFalse("stale rollback should be cleaned on restart", backup.exists())
            assertFalse("stale rollback checksum should be cleaned on restart", checksumFile.exists())

            // 8. P2-01: Legacy interrupted backup where target and .rollback are byte-identical
            //    and valid, but .rollback.sha256 is missing -> must self-heal instead of deadlocking FAILED.
            target.writeBytes(validNew)
            backup.writeBytes(validNew)
            File(dir, "geosite.db.sha256").delete()
            checksumFile.delete()
            assertEquals(AssetRecoveryResult.CLEANED_COMMITTED_BACKUP, recoverPendingAssetRollback(dir, "geosite"))
            assertEquals("us", geoAssetCode("geosite", target))
            assertFalse("self-healed backup must be removed", backup.exists())
            assertTrue("committed checksum must be persisted", File(dir, "geosite.db.sha256").isFile)

            // 9. Atomic backup creation writes .rollback.sha256 before .rollback; orphan checksum without .rollback cleans cleanly.
            File(dir, "geosite.db.sha256").delete()
            createAssetRollbackBackup(target, backup)
            assertTrue(backup.isFile)
            assertTrue(checksumFile.isFile)
            assertFalse(File(dir, "geosite.db.rollback.tmp").exists())
            // Simulate crash before final move (checksum exists, no .rollback) -> NONE and cleans orphan checksum.
            backup.delete()
            assertEquals(AssetRecoveryResult.NONE, recoverPendingAssetRollback(dir, "geosite"))
            assertFalse(checksumFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun startupAssetHealthDistinguishesCleanupFailureFromCorruptFallback() {
        val dir = Files.createTempDirectory("locus-startup-health").toFile()
        try {
            val target = File(dir, "geosite.db")
            val backup = File(dir, "geosite.db.rollback")
            val validOld = validGeositeBytes("cn")
            val validBundled = validGeositeBytes("bundled")
            val corrupt = "<html>corrupt</html>".toByteArray()

            // Case A: Active target is committed and valid, only rollback cleanup fails -> CLEANUP_ONLY_FAILED (no re-extract).
            target.writeBytes(validOld)
            com.zane.zanebox.config.writeAssetCommittedChecksum(target)
            backup.writeBytes(validOld)
            com.zane.zanebox.config.writeAssetRollbackChecksum(backup)
            var extracted = false
            val cleanupOnly = recoverOrFallbackAssetOnStartup(
                assetsDir = dir,
                kind = "geosite",
                extractBundled = { extracted = true },
                deleteRollback = { false },
            )
            assertEquals(StartupAssetHealth.CLEANUP_ONLY_FAILED, cleanupOnly)
            assertFalse("must not re-extract bundled db when active committed db is valid", extracted)
            com.zane.zanebox.config.deleteAssetRollbackFiles(backup)

            // Case B: Both target and backup are corrupt -> quarantines corrupt file and restores bundled fallback.
            target.writeBytes(corrupt)
            backup.writeBytes(corrupt)
            File(dir, "geosite.db.sha256").delete()
            File(dir, "geosite.db.rollback.sha256").delete()
            val restored = recoverOrFallbackAssetOnStartup(
                assetsDir = dir,
                kind = "geosite",
                extractBundled = { dst -> dst.writeBytes(validBundled) },
            )
            assertEquals(StartupAssetHealth.RESTORED_BUNDLED, restored)
            assertEquals("bundled", geoAssetCode("geosite", target))
            assertTrue("corrupt file should be quarantined", File(dir, "geosite.db.corrupt").isFile)
            assertFalse(backup.exists())
            assertTrue(File(dir, "geosite.db.sha256").isFile)

            // Case C: Corrupt target + bundled extraction fails -> UNRECOVERABLE (blocks core init).
            target.writeBytes(corrupt)
            backup.writeBytes(corrupt)
            File(dir, "geosite.db.sha256").delete()
            val unrecoverable = recoverOrFallbackAssetOnStartup(
                assetsDir = dir,
                kind = "geosite",
                extractBundled = { throw java.io.IOException("disk full") },
            )
            assertEquals(StartupAssetHealth.UNRECOVERABLE, unrecoverable)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun samplerErrorReportingSilencesExpectedCoreTransitions() {
        // Real runtime failure while active, same generation, CONNECTED, and Clash API active -> report.
        assertTrue(shouldReportSamplerError(isActive = true, sameGeneration = true, state = RuntimeState.CONNECTED, clashApiActive = true))
        // Core restarting / generation changed -> silent.
        assertFalse(shouldReportSamplerError(isActive = true, sameGeneration = false, state = RuntimeState.CONNECTED, clashApiActive = true))
        // Core stopping or stopped -> silent.
        assertFalse(shouldReportSamplerError(isActive = true, sameGeneration = true, state = RuntimeState.STOPPING, clashApiActive = true))
        assertFalse(shouldReportSamplerError(isActive = true, sameGeneration = true, state = RuntimeState.STOPPED, clashApiActive = true))
        // Clash API already torn down -> silent.
        assertFalse(shouldReportSamplerError(isActive = true, sameGeneration = true, state = RuntimeState.CONNECTED, clashApiActive = false))
        // Coroutine cancelled -> silent.
        assertFalse(shouldReportSamplerError(isActive = false, sameGeneration = true, state = RuntimeState.CONNECTED, clashApiActive = true))
    }

    @Test
    fun fixedSmartNodeCommitDoesNotAdvanceTimestampOnWriteFailure() {
        var lastTestMs = 100L
        var notified = 0
        var capturedError: Throwable? = null

        val failed = commitFixedSmartNodeStatus(
            commit = { throw IllegalStateException("sqlite write failed") },
            onChanged = { notified += it },
            onCommitError = { capturedError = it },
        )
        if (failed) lastTestMs = 200L
        assertFalse(failed)
        assertEquals(100L, lastTestMs)
        assertEquals(0, notified)
        assertNotNull(capturedError)

        // Transaction succeeded with 0 changed rows (identical ping / concurrent edit) -> still succeeded.
        val unchanged = commitFixedSmartNodeStatus(
            commit = { 0 },
            onChanged = { notified += it },
        )
        if (unchanged) lastTestMs = 300L
        assertTrue(unchanged)
        assertEquals(300L, lastTestMs)
        assertEquals(0, notified)

        // Transaction succeeded with updated rows -> notifies and advances timestamp.
        val updated = commitFixedSmartNodeStatus(
            commit = { 2 },
            onChanged = { notified += it },
        )
        if (updated) lastTestMs = 400L
        assertTrue(updated)
        assertEquals(400L, lastTestMs)
        assertEquals(2, notified)
    }
}
