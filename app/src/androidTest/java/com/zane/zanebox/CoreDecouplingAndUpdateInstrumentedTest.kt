package com.zane.zanebox

import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.core.CoreManifestV2
import com.zane.zanebox.core.CoreSlotStore
import com.zane.zanebox.core.CoreSourceKind
import com.zane.zanebox.core.CoreUpdateManager
import com.zane.zanebox.core.ExtraCoreManager
import com.zane.zanebox.core.MultiCorePlanner
import com.zane.zanebox.core.SingBoxNative
import com.zane.zanebox.data.AppData
import com.zane.zanebox.data.Group
import com.zane.zanebox.data.Node
import com.zane.zanebox.data.ZaneStore
import com.zane.zanebox.runtime.ServiceClient
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * End-to-end S25+ emulator verification for Phase 2 + Phase 3:
 * 1. Main UI process NEVER maps `liblocus_singbox.so` (`/proc/self/maps` + guard check).
 * 2. Local dual-source HTTP drill (primary 503 -> backup 200 failover) downloads real freshly-built
 *    `1.14.10-locus.test` `liblocus_singbox.so.xz`, verifies Ed25519 + SHA-256 + ELF 16 KiB + 0444,
 *    restarts `:bg` WITHOUT restarting UI process, verifies new version + live proxy forwarding.
 * 3. Fault injection: tampered sig, tampered SHA-256, manifestSeq downgrade, ABI mismatch, and
 *    simulated crashing pending slot auto-rollback to previous slot & reset to built-in fallback.
 */
@RunWith(AndroidJUnit4::class)
class CoreDecouplingAndUpdateInstrumentedTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val context get() = ins.targetContext

    private fun waitFor(label: String, timeoutMs: Long = 30_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() > deadline) {
                throw AssertionError("Timeout waiting for: $label")
            }
            Thread.sleep(100)
        }
    }

    @Test
    fun uiProcessZeroLoadsSingBoxNative() {
        val client = ServiceClient(context)
        try {
            client.connect()
            client.queryCoreInfo()
            waitFor("bg coreInfo", 15_000) { client.coreInfo.value.isNotBlank() }
            val info = JSONObject(client.coreInfo.value)
            assertTrue("Expected sing-box version from :bg, got $info", info.optString("version").contains("sing-box:"))

            // Verify UI process /proc/self/maps contains ZERO liblocus_singbox.so
            val maps = File("/proc/self/maps").readText()
            assertFalse("Main UI process must NEVER load liblocus_singbox.so", maps.contains("liblocus_singbox.so"))
            assertFalse("Main UI process must NEVER load legacy libgojni.so", maps.contains("libgojni.so"))

            // Direct load attempt from main process must be rejected by guard.
            assertTrue("Test must run in main process", ZaneApplication.mainProcess)
            assertThrows(IllegalStateException::class.java) {
                SingBoxNative.ensureLoaded(context)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun inAppSingBoxHotSwapDualSourceFailoverAndAutoRollback() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val manifestUrl = args.getString("drillManifestUrl")
            ?: return@runBlocking // Skipped unless invoked by tests/drill_core_update_e2e.sh
        val pubKeyHex = args.getString("drillPublicKeyHex").orEmpty().trim()
        val expectedNewVer = args.getString("drillExpectedVersion") ?: "1.14.10-locus.test"
        val badSigUrl = args.getString("drillBadSigUrl") ?: ""
        val oldTestKeyUrl = args.getString("drillOldTestKeyUrl") ?: ""
        val badShaUrl = args.getString("drillBadShaUrl") ?: ""
        val badAbiUrl = args.getString("drillBadAbiUrl") ?: ""
        val downgradeUrl = args.getString("drillDowngradeUrl") ?: ""

        val uiPidBefore = Process.myPid()
        val coresDir = ExtraCoreManager.coresDir(context)
        // Use the app's real built-in production public key by default (no test-key injection!).
        val effectiveKeys = if (pubKeyHex.isNotEmpty()) mapOf("v1" to pubKeyHex) else CoreManifestV2.BUILTIN_PUBLIC_KEYS
        assertTrue("Built-in production Ed25519 key must be present", effectiveKeys.containsKey("v1"))
        val updater = CoreUpdateManager(
            coresDir = coresDir,
            publicKeys = effectiveKeys,
            supportedAbiVersion = CoreManifestV2.APP_SUPPORTED_ABI_VERSION,
            appVersionCode = BuildConfig.VERSION_CODE,
            requireElf16k = true,
        )
        // Start clean on builtin
        updater.slotStore.resetToBuiltin(MultiCorePlanner.CORE_SING_BOX)

        val store = ZaneStore(context)
        val client = ServiceClient(context)
        try {
            client.connect()
            client.restartBgProcess()
            Thread.sleep(1500)
            client.queryCoreInfo()
            waitFor("initial builtin coreInfo", 20_000) {
                client.coreInfo.value.isNotBlank() && JSONObject(client.coreInfo.value).optString("source") == CoreSourceKind.BUILTIN.name
            }
            val bgPidBuiltin = JSONObject(client.coreInfo.value).optInt("pid", 0)
            assertTrue("Expected positive :bg PID", bgPidBuiltin > 0)

            // 1. Fault injection: tampered signature AND old all-zero test key must both be rejected
            if (badSigUrl.isNotBlank()) {
                val secErr = runCatching { updater.checkForUpdates(listOf(badSigUrl)) }.exceptionOrNull()
                assertTrue("Tampered signature must throw SecurityException, got $secErr", secErr is SecurityException)
            }
            if (oldTestKeyUrl.isNotBlank()) {
                val oldKeyErr = runCatching { updater.checkForUpdates(listOf(oldTestKeyUrl)) }.exceptionOrNull()
                assertTrue("Old all-zero test key manifest MUST be rejected by production built-in key, got $oldKeyErr", oldKeyErr is SecurityException)
            }

            // 2. Fault injection: ABI mismatch must be flagged incompatible and refused
            if (badAbiUrl.isNotBlank()) {
                val abiManifest = updater.checkForUpdates(listOf(badAbiUrl), forceReinstall = true)
                val badSpec = abiManifest.cores.getValue(MultiCorePlanner.CORE_SING_BOX)
                assertFalse("ABI mismatch must be marked incompatible", badSpec.isCompatible())
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { updater.downloadAndStage(badSpec) }
                }
            }

            // 3. Valid signed manifest + dual-source download (primary returns 503 -> backup returns 200)
            val manifest = updater.checkForUpdates(listOf(manifestUrl), forceReinstall = true)
            val spec = manifest.cores.getValue(MultiCorePlanner.CORE_SING_BOX)
            assertEquals(expectedNewVer, spec.coreVersion)

            // 4. Fault injection: manifestSeq downgrade must be rejected now that seq is persisted
            if (downgradeUrl.isNotBlank()) {
                val dgErr = runCatching { updater.checkForUpdates(listOf(downgradeUrl), forceReinstall = false) }.exceptionOrNull()
                assertTrue("manifestSeq downgrade must throw SecurityException, got $dgErr", dgErr is SecurityException)
            }

            // 5. Fault injection: tampered compressed SHA-256 must be rejected
            if (badShaUrl.isNotBlank()) {
                val badShaSpec = spec.copy(urls = listOf(badShaUrl))
                val shaErr = runCatching { updater.downloadAndStage(badShaSpec) }.exceptionOrNull()
                assertTrue("Tampered archive SHA-256 must throw SecurityException, got $shaErr", shaErr is SecurityException)
            }

            // 6. Real download (primary 503 -> backup 200) + Rust unxz + 0444 + ELF 16 KiB + stage to slot_a
            val staged = updater.downloadAndStage(spec)
            assertEquals(CoreSlotStore.SLOT_A, staged.pendingSlot)

            // 7. Hot-swap :bg WITHOUT restarting UI process!
            client.restartBgProcess()
            Thread.sleep(1500)
            assertEquals("UI process PID must NOT change during :bg hot-swap", uiPidBefore, Process.myPid())

            client.queryCoreInfo()
            waitFor("hot-swapped external coreInfo", 25_000) {
                val raw = client.coreInfo.value
                raw.isNotBlank() && JSONObject(raw).optString("version").contains(expectedNewVer)
            }
            val newInfo = JSONObject(client.coreInfo.value)
            assertEquals(CoreSourceKind.EXTERNAL_SLOT.name, newInfo.optString("source"))
            assertEquals(CoreSlotStore.SLOT_A, newInfo.optString("slot"))
            val bgPidSlotA = newInfo.optInt("pid", 0)
            assertTrue("Expected :bg PID to change after hot-swap ($bgPidBuiltin -> $bgPidSlotA)", bgPidSlotA > 0 && bgPidSlotA != bgPidBuiltin)

            // 8. Verify live proxy traffic works on the hot-updated sing-box!
            store.replace(
                AppData(
                    groups = listOf(Group(9601, "热更验证组")),
                    nodes = listOf(Node(9601, 9601, "出口 A", """{"type":"socks","server":"10.0.2.2","server_port":19081}""")),
                    settings = mapOf(
                        "serviceMode" to "proxy",
                        "proxyCore" to "sing-box",
                        "selectedNodeId" to "9601",
                        "selectedGroupId" to "9601",
                        "mixedPort" to "2080",
                        "dnsRemote" to "local",
                        "dnsDirect" to "local",
                        "sniff" to "false",
                        "statsEnabled" to "false",
                        "rulesUpdateInterval" to "off",
                    ),
                ),
            )
            client.start()
            waitFor("hot-swapped proxy connected", 25_000) { client.snapshot.value.state == 2 }
            fun fetchExit(): String {
                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", client.snapshot.value.mixedPort))
                val conn = URL("http://10.0.2.2:19080/ping").openConnection(proxy) as HttpURLConnection
                conn.connectTimeout = 5000; conn.readTimeout = 5000
                return try { conn.inputStream.bufferedReader().readText().trim() } finally { conn.disconnect() }
            }
            assertEquals("EXIT_A", fetchExit())

            // 8b. STRICT CONNECTED-STATE normal hot-swap (NO client.stop(), NO client.start()!):
            //     While CONNECTED on slot_a, stage slot_b, call ONLY client.restartBgProcess(),
            //     and verify new :bg PID, slot_b committed, automatic CONNECTED recovery, and EXIT_A!
            val connectedOkSpec = spec.copy(coreVersion = "1.14.10-locus.connected-ok")
            val stagedConnectedOk = updater.downloadAndStage(connectedOkSpec, forceReinstall = true)
            assertEquals(CoreSlotStore.SLOT_B, stagedConnectedOk.pendingSlot)
            client.restartBgProcess()
            waitFor("connected-state hot-swap auto-commit & auto-reconnect", 35_000) {
                val s = updater.slotStore.readState(MultiCorePlanner.CORE_SING_BOX)
                val raw = client.coreInfo.value
                val pid = if (raw.isNotBlank()) JSONObject(raw).optInt("pid", 0) else 0
                client.snapshot.value.state == 2 &&
                    s.pendingSlot == null &&
                    s.activeSlot == CoreSlotStore.SLOT_B &&
                    s.activeVersion == "1.14.10-locus.connected-ok" &&
                    pid > 0 && pid != bgPidSlotA
            }
            val bgPidSlotB = JSONObject(client.coreInfo.value).optInt("pid", 0)
            assertTrue("Expected :bg PID to change on connected hot-swap ($bgPidSlotA -> $bgPidSlotB)", bgPidSlotB > 0 && bgPidSlotB != bgPidSlotA)
            assertEquals("Live proxy must auto-recover EXIT_A after connected hot-swap", "EXIT_A", fetchExit())

            // 9. STRICT CONNECTED-STATE health-probe failure rollback (NO client.stop(), NO client.start()!):
            //    While CONNECTED on slot_b, stage pending slot_a, inject real probe failure in :bg,
            //    call ONLY client.restartBgProcess() -> :bg MUST reject slot_a, kill itself,
            //    auto-rollback to slot_b, auto-reconnect CONNECTED, and serve live EXIT_A traffic!
            val probeFailSpec = spec.copy(coreVersion = "1.14.10-locus.probe-fail")
            val stagedProbeFail = updater.downloadAndStage(probeFailSpec, forceReinstall = true)
            assertEquals(CoreSlotStore.SLOT_A, stagedProbeFail.pendingSlot)
            val faultMarker = File(coresDir, "${MultiCorePlanner.CORE_SING_BOX}/force_probe_fail_once")
            faultMarker.writeText("1")
            client.restartBgProcess()
            waitFor("connected-state probe-failure auto-rollback & auto-reconnect", 35_000) {
                val s = updater.slotStore.readState(MultiCorePlanner.CORE_SING_BOX)
                client.snapshot.value.state == 2 &&
                    s.pendingSlot == null &&
                    s.activeSlot == CoreSlotStore.SLOT_B &&
                    "1.14.10-locus.probe-fail" in s.blockedVersions
            }
            waitFor("coreInfo after connected probe rollback", 20_000) {
                val raw = client.coreInfo.value
                raw.isNotBlank() &&
                    JSONObject(raw).optString("slot") == CoreSlotStore.SLOT_B &&
                    JSONObject(raw).optString("lastRollbackReason").contains("健康探针失败")
            }
            val afterProbeRollback = JSONObject(client.coreInfo.value)
            val bgPidAfterProbeRollback = afterProbeRollback.optInt("pid", 0)
            assertTrue(
                "Expected new :bg PID after health-probe failure rollback ($bgPidSlotB -> $bgPidAfterProbeRollback)",
                bgPidAfterProbeRollback > 0 && bgPidAfterProbeRollback != bgPidSlotB,
            )
            assertTrue(afterProbeRollback.optString("version").contains(expectedNewVer))
            assertEquals("Live proxy must auto-recover EXIT_A after connected probe rollback", "EXIT_A", fetchExit())
            client.stop()
            waitFor("proxy stopped after probe rollback", 15_000) { client.snapshot.value.state == 0 }

            // 9b. P1-06 DISCONNECTED-STATE health-probe failure: restart while STOPPED ->
            //     probe failure triggers rollback and proxy MUST remain strictly STOPPED (state == 0)!
            val discSpec = spec.copy(coreVersion = "1.14.10-locus.probe-disconnected")
            updater.downloadAndStage(discSpec, forceReinstall = true)
            faultMarker.writeText("1")
            client.restartBgProcess()
            val amBg = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val bgProcName = "${context.packageName}:bg"
            waitFor("disconnected probe rollback recorded", 25_000) {
                val s = updater.slotStore.readState(MultiCorePlanner.CORE_SING_BOX)
                s.pendingSlot == null &&
                    "1.14.10-locus.probe-disconnected" in s.blockedVersions &&
                    s.lastRollbackReason.contains("健康探针失败")
            }
            waitFor("rebound :bg after disconnected probe rollback", 20_000) {
                val raw = client.coreInfo.value
                val livePid = amBg.runningAppProcesses.orEmpty().firstOrNull { it.processName == bgProcName }?.pid ?: 0
                raw.isNotBlank() &&
                    livePid > 0 &&
                    livePid != bgPidAfterProbeRollback &&
                    JSONObject(raw).optInt("pid", 0) == livePid
            }
            Thread.sleep(1000)
            assertEquals("Disconnected probe rollback must NEVER auto-start proxy", 0, client.snapshot.value.state)

            // 10. Crash-loop counter rollback (pendingBootAttempts >= 1 -> auto-rollback to current activeSlot)
            val curState = updater.slotStore.readState(MultiCorePlanner.CORE_SING_BOX)
            val expectedActiveAfterCrash = requireNotNull(curState.activeSlot)
            val crashPendingSlot = CoreSlotStore.inactiveSlot(expectedActiveAfterCrash)
            updater.slotStore.writeState(
                MultiCorePlanner.CORE_SING_BOX,
                curState.copy(
                    pendingSlot = crashPendingSlot,
                    pendingVersion = "1.14.99-crash",
                    pendingSha256 = "0".repeat(64),
                    pendingSoName = "liblocus_singbox.so",
                    pendingSoBytes = 1234L,
                    pendingBootAttempts = 1,
                ),
            )
            client.restartBgProcess()
            waitFor("auto-rollback back to $expectedActiveAfterCrash", 25_000) {
                val s = updater.slotStore.readState(MultiCorePlanner.CORE_SING_BOX)
                val infoRaw = client.coreInfo.value
                val reason = if (infoRaw.isNotBlank()) JSONObject(infoRaw).optString("lastRollbackReason") else ""
                s.pendingSlot == null && "1.14.99-crash" in s.blockedVersions && reason.contains("1.14.99-crash")
            }
            val afterRollback = JSONObject(client.coreInfo.value)
            assertEquals(expectedActiveAfterCrash, afterRollback.optString("slot"))
            assertTrue(afterRollback.optString("lastRollbackReason").contains("1.14.99-crash"))

            // 11. Reset back to builtin fallback and verify!
            updater.slotStore.resetToBuiltin(MultiCorePlanner.CORE_SING_BOX)
            client.restartBgProcess()
            Thread.sleep(1500)
            var lastQuery = 0L
            waitFor("reset to builtin", 30_000) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastQuery >= 1500L) {
                    lastQuery = now
                    client.queryCoreInfo()
                }
                val raw = client.coreInfo.value
                raw.isNotBlank() && JSONObject(raw).optString("source") == CoreSourceKind.BUILTIN.name
            }

            // Re-verify UI process still has ZERO liblocus_singbox.so mapped!
            val mapsAfter = File("/proc/self/maps").readText()
            assertFalse("UI process must still have zero liblocus_singbox.so after hot-swap", mapsAfter.contains("liblocus_singbox.so"))
        } finally {
            runCatching { client.stop() }
            client.close()
            store.close()
        }
    }

    @Test
    fun extraCoreHotRecycleReplacesRunningProcessAndVerifiesVersion() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val extraV1Url = args.getString("drillExtraV1Url").orEmpty()
        val extraV2Url = args.getString("drillExtraV2Url").orEmpty()
        val coresDir = ExtraCoreManager.coresDir(context)
        val updater = CoreUpdateManager(
            coresDir = coresDir,
            publicKeys = CoreManifestV2.BUILTIN_PUBLIC_KEYS,
            supportedAbiVersion = CoreManifestV2.APP_SUPPORTED_ABI_VERSION,
            appVersionCode = BuildConfig.VERSION_CODE,
            requireElf16k = true,
        )
        val store = ZaneStore(context)
        val client = ServiceClient(context)
        val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val extraMainName = "${context.packageName}:extraMain"

        fun fetchExit(): String {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", client.snapshot.value.mixedPort))
            val conn = URL("http://10.0.2.2:19080/ping").openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = 5000; conn.readTimeout = 5000
            conn.setRequestProperty("Connection", "close")
            return try { conn.inputStream.bufferedReader().readText().trim() } finally { conn.disconnect() }
        }

        try {
            client.connect()
            if (extraV1Url.isNotBlank() && extraV2Url.isNotBlank()) {
                // Full cross-version A/B update, P1-05 mismatch rejection, and rollback for BOTH Xray & mihomo!
                val mV1 = updater.checkForUpdates(listOf(extraV1Url), forceReinstall = true)
                val mV2 = updater.checkForUpdates(listOf(extraV2Url), forceReinstall = true)
                val pairs = listOf(
                    Triple(MultiCorePlanner.CORE_XRAY, "26.11.9", "26.11.8"),
                    Triple(MultiCorePlanner.CORE_MIHOMO, "v1.19.34", "v1.19.35"),
                )
                for ((kind, ver1, ver2) in pairs) {
                    updater.slotStore.resetToBuiltin(kind)
                    val spec1 = mV1.cores.getValue(kind)
                    val spec2 = mV2.cores.getValue(kind)

                    // 1. Install V1 via signed manifest -> slot_a, start connected proxy, verify V1 + EXIT_A
                    updater.downloadAndStage(spec1, forceReinstall = true)
                    store.replace(
                        AppData(
                            groups = listOf(Group(9602, "外核跨版本验证组")),
                            nodes = listOf(Node(9602, 9602, "出口 A", """{"type":"socks","server":"10.0.2.2","server_port":19081}""")),
                            settings = mapOf(
                                "serviceMode" to "proxy",
                                "proxyCore" to kind,
                                "selectedNodeId" to "9602",
                                "selectedGroupId" to "9602",
                                "mixedPort" to "2080",
                                "dnsRemote" to "local",
                                "dnsDirect" to "local",
                                "sniff" to "false",
                                "statsEnabled" to "false",
                                "rulesUpdateInterval" to "off",
                            ),
                        ),
                    )
                    client.start()
                    waitFor("$kind V1 connected", 25_000) { client.snapshot.value.state == 2 }
                    val pidV1 = am.runningAppProcesses.orEmpty().firstOrNull { it.processName == extraMainName }?.pid ?: 0
                    assertTrue("Expected live :extraMain for $kind V1", pidV1 > 0)
                    assertEquals("EXIT_A", fetchExit())

                    // 2. P1-05A + P1-05B negative check: stage a pending slot claiming a prefix-colliding
                    //    or wrong upstreamVersion (e.g. xray 26.11.80 vs actual 26.11.8, mihomo v1.19.3 vs v1.19.35).
                    //    It MUST be rejected BEFORE commitPendingSlot, activeSlot MUST remain slot_a (V1),
                    //    bad version MUST be blocklisted, and connected proxy MUST recover on V1 (EXIT_A)!
                    val badClaimVer = if (kind == MultiCorePlanner.CORE_XRAY) "26.11.80" else "v1.19.3"
                    val badSpec = spec2.copy(coreVersion = "$badClaimVer-bad", upstreamVersion = badClaimVer)
                    updater.downloadAndStage(badSpec, forceReinstall = true)
                    val mismatchErr = runCatching {
                        client.recycleExtraCores(kind, expectedVersion = badClaimVer, requireInstalled = true)
                    }.exceptionOrNull()
                    assertNotNull("Wrong-version pending install for $kind MUST fail", mismatchErr)
                    assertTrue(
                        "Expected version mismatch error for $kind, got: ${mismatchErr?.message}",
                        mismatchErr?.message.orEmpty().contains("版本不匹配"),
                    )
                    val stateAfterMismatch = updater.slotStore.readState(kind)
                    assertNull("Mismatched pendingSlot MUST be rejected and cleared", stateAfterMismatch.pendingSlot)
                    assertEquals("activeSlot MUST remain slot_a (V1) after rejected install", CoreSlotStore.SLOT_A, stateAfterMismatch.activeSlot)
                    assertEquals("activeVersion MUST remain V1 after rejected install", ver1, stateAfterMismatch.activeVersion)
                    assertTrue("Rejected bad version MUST be blocklisted", "$badClaimVer-bad" in stateAfterMismatch.blockedVersions)
                    waitFor("$kind V1 restored after rejected pending install", 25_000) { client.snapshot.value.state == 2 }
                    assertEquals("Live proxy must recover EXIT_A on V1 after rejected install", "EXIT_A", fetchExit())

                    // 3. Install V2 via signed manifest -> slot_b, recycle with expectedVersion=ver2
                    updater.downloadAndStage(spec2, forceReinstall = true)
                    val loadedV2 = client.recycleExtraCores(kind, expectedVersion = ver2, requireInstalled = true)
                    assertEquals("Expected exact $kind V2 version", ver2, loadedV2)
                    waitFor("$kind V2 connected", 25_000) { client.snapshot.value.state == 2 }
                    val pidV2 = am.runningAppProcesses.orEmpty().firstOrNull { it.processName == extraMainName }?.pid ?: 0
                    assertTrue("Expected :extraMain PID change on $kind V1->V2 ($pidV1 -> $pidV2)", pidV2 > 0 && pidV2 != pidV1)
                    assertEquals("EXIT_A", fetchExit())

                    // 4. Rollback to V1 (previousSlot=slot_a), recycle with expectedVersion=ver1
                    assertTrue("Rollback to previous slot must succeed for $kind", updater.slotStore.rollbackToPreviousSlot(kind))
                    val loadedBackV1 = client.recycleExtraCores(kind, expectedVersion = ver1, requireInstalled = true)
                    assertEquals("Expected exact $kind V1 version after rollback", ver1, loadedBackV1)
                    waitFor("$kind V1 connected after rollback", 25_000) { client.snapshot.value.state == 2 }
                    val pidRollback = am.runningAppProcesses.orEmpty().firstOrNull { it.processName == extraMainName }?.pid ?: 0
                    assertTrue("Expected :extraMain PID change on $kind rollback ($pidV2 -> $pidRollback)", pidRollback > 0 && pidRollback != pidV2)
                    assertEquals("EXIT_A", fetchExit())

                    client.stop()
                    waitFor("$kind stopped", 15_000) { client.snapshot.value.state == 0 }
                    updater.slotStore.resetToBuiltin(kind)
                }
            } else {
                val extraMgr = ExtraCoreManager(context)
                assertTrue("Xray must be pre-staged for non-drill recycle test", extraMgr.isInstalled(MultiCorePlanner.CORE_XRAY))
                store.replace(
                    AppData(
                        groups = listOf(Group(9602, "外核热切验证组")),
                        nodes = listOf(Node(9602, 9602, "出口 A", """{"type":"socks","server":"10.0.2.2","server_port":19081}""")),
                        settings = mapOf(
                            "serviceMode" to "proxy",
                            "proxyCore" to MultiCorePlanner.CORE_XRAY,
                            "selectedNodeId" to "9602",
                            "selectedGroupId" to "9602",
                            "mixedPort" to "2080",
                            "dnsRemote" to "local",
                            "dnsDirect" to "local",
                            "sniff" to "false",
                            "statsEnabled" to "false",
                            "rulesUpdateInterval" to "off",
                        ),
                    ),
                )
                client.start()
                waitFor("xray connected before recycle", 25_000) { client.snapshot.value.state == 2 }
                val pidBefore = am.runningAppProcesses.orEmpty().firstOrNull { it.processName == extraMainName }?.pid ?: 0
                assertTrue("Expected live :extraMain process before recycle", pidBefore > 0)
                val loadedVer = client.recycleExtraCores(MultiCorePlanner.CORE_XRAY, expectedVersion = "26.11.9", requireInstalled = true)
                assertEquals("26.11.9", loadedVer)
                waitFor("xray reconnected after recycle", 25_000) { client.snapshot.value.state == 2 }
                val pidAfter = am.runningAppProcesses.orEmpty().firstOrNull { it.processName == extraMainName }?.pid ?: 0
                assertTrue("Expected :extraMain PID to change after recycle ($pidBefore -> $pidAfter)", pidAfter > 0 && pidAfter != pidBefore)
                assertEquals("EXIT_A", fetchExit())
            }
        } finally {
            runCatching { client.stop() }
            client.close()
            store.close()
        }
    }
}
