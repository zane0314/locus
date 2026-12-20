package com.zane.zanebox

import com.zane.zanebox.core.CoreManifestV2
import com.zane.zanebox.core.CoreReleaseSpec
import com.zane.zanebox.core.CoreSlotStore
import com.zane.zanebox.core.CoreUpdateManager
import com.zane.zanebox.core.ExtraCoreInstallState
import com.zane.zanebox.core.ExtraCoreManager
import com.zane.zanebox.core.MultiCorePlanner
import com.zane.zanebox.core.RustCore
import com.zane.zanebox.core.sha256FileHex
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64

class CoreUpdatePhase1Test {
    private fun generateEd25519Pair(): Pair<java.security.PrivateKey, String> {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        // X.509 SPKI for Ed25519 is 44 bytes: 12-byte header + 32-byte raw public key.
        val spki = kp.public.encoded
        val rawPub = spki.copyOfRange(spki.size - 32, spki.size)
        val hexPub = rawPub.joinToString("") { "%02x".format(it) }
        return kp.private to hexPub
    }

    private fun signEd25519(privateKey: java.security.PrivateKey, data: ByteArray): String {
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(privateKey)
        sig.update(data)
        return Base64.getEncoder().encodeToString(sig.sign())
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildMinimalArm64Elf(pAlign: Long): ByteArray {
        val buf = ByteArray(256)
        // ELF magic
        buf[0] = 0x7F; buf[1] = 'E'.code.toByte(); buf[2] = 'L'.code.toByte(); buf[3] = 'F'.code.toByte()
        buf[4] = 2 // ELFCLASS64
        buf[5] = 1 // ELFDATA2LSB
        buf[6] = 1 // EV_CURRENT
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(16, 3) // ET_DYN
        bb.putShort(18, 183) // EM_AARCH64
        bb.putInt(20, 1) // e_version
        bb.putLong(32, 64L) // e_phoff
        bb.putShort(52, 64) // e_ehsize
        bb.putShort(54, 56) // e_phentsize
        bb.putShort(56, 1) // e_phnum
        // Program header at offset 64: PT_LOAD with p_align
        bb.putInt(64, 1) // PT_LOAD
        bb.putLong(64 + 48, pAlign)
        return buf
    }

    private fun compressXzWithCli(raw: ByteArray): ByteArray {
        val proc = ProcessBuilder("xz", "-6", "-c").start()
        proc.outputStream.use { it.write(raw) }
        val out = proc.inputStream.readBytes()
        assertEquals(0, proc.waitFor())
        return out
    }

    private fun makeManifestJson(
        seq: Long,
        urls: List<String>,
        xzBytes: ByteArray,
        soBytes: ByteArray,
        version: String = "1.14.11-locus.1",
        abiVersion: Int = 1,
        minAppVersionCode: Int = 26,
        keyId: String = "v1",
    ): ByteArray {
        val core = JSONObject()
            .put("coreVersion", version)
            .put("upstreamVersion", "1.14.11")
            .put("abiVersion", abiVersion)
            .put("minAppVersionCode", minAppVersionCode)
            .put("soName", "libextra_xray.so")
            .put("assetName", "locus-core-xray-arm64-v8a.so.xz")
            .put("compressedSha256", sha256Hex(xzBytes))
            .put("compressedBytes", xzBytes.size.toLong())
            .put("soSha256", sha256Hex(soBytes))
            .put("soBytes", soBytes.size.toLong())
            .put("releaseNotes", "Test release $version")
            .put("urls", JSONArray(urls))
        val root = JSONObject()
            .put("schema", 2)
            .put("manifestSeq", seq)
            .put("publishedAt", "2026-12-20T10:00:00Z")
            .put("abi", "arm64-v8a")
            .put("keyId", keyId)
            .put("cores", JSONObject().put("xray", core))
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    @Test
    fun rustUnxzNormalOverflowAndCorrupt() {
        val dir = Files.createTempDirectory("locus-kt-unxz").toFile()
        try {
            val payload = ByteArray(16384) { (it and 0xFF).toByte() }
            val xz = compressXzWithCli(payload)
            val src = File(dir, "in.xz").apply { writeBytes(xz) }
            val dst = File(dir, "out.bin")

            val written = RustCore.unxz(src.absolutePath, dst.absolutePath, 1024 * 1024L)
            assertEquals(payload.size.toLong(), written)
            assertArrayEquals(payload, dst.readBytes())

            // Overflow beyond maxBytes fails and removes partial file.
            val dstOver = File(dir, "over.bin")
            assertThrows(IllegalArgumentException::class.java) {
                RustCore.unxz(src.absolutePath, dstOver.absolutePath, 1024L)
            }
            assertFalse(dstOver.exists())

            // Corrupt stream fails and removes partial file.
            val corrupt = File(dir, "corrupt.xz").apply { writeBytes("not-xz".toByteArray()) }
            val dstCorrupt = File(dir, "corrupt.bin")
            assertThrows(IllegalArgumentException::class.java) {
                RustCore.unxz(corrupt.absolutePath, dstCorrupt.absolutePath, 1024 * 1024L)
            }
            assertFalse(dstCorrupt.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestV2Ed25519AntiDowngradeAndAbiGates() {
        val (priv, pubHex) = generateEd25519Pair()
        val keys = mapOf("v1" to pubHex)
        val elf = buildMinimalArm64Elf(16384L)
        val xz = compressXzWithCli(elf)
        val manifestBytes = makeManifestJson(2026122005L, listOf("https://example.invalid/core.so.xz"), xz, elf)
        val sig = signEd25519(priv, manifestBytes)

        // 1. Valid signature passes.
        val parsed = CoreManifestV2.verifyAndParse(manifestBytes, sig, persistedMaxSeq = 2026122001L, publicKeys = keys)
        assertEquals(2026122005L, parsed.manifestSeq)
        val xray = parsed.cores.getValue(MultiCorePlanner.CORE_XRAY)
        assertTrue(xray.isCompatible(supportedAbiVersion = 1, appVersionCode = 27))

        // 2. Tampered manifest fails Ed25519 verification.
        val tampered = manifestBytes.toString(Charsets.UTF_8).replace("Test release", "Evil release").toByteArray()
        assertThrows(SecurityException::class.java) {
            CoreManifestV2.verifyAndParse(tampered, sig, publicKeys = keys)
        }

        // 3. Downgrade manifestSeq rejected unless forceReinstall=true.
        assertThrows(SecurityException::class.java) {
            CoreManifestV2.verifyAndParse(manifestBytes, sig, persistedMaxSeq = 2026122010L, forceReinstall = false, publicKeys = keys)
        }
        val forced = CoreManifestV2.verifyAndParse(manifestBytes, sig, persistedMaxSeq = 2026122010L, forceReinstall = true, publicKeys = keys)
        assertEquals(2026122005L, forced.manifestSeq)

        // 4. ABI mismatch & minAppVersionCode mismatch flagged cleanly.
        val incompatBytes = makeManifestJson(2026122006L, listOf("https://example.invalid/core.so.xz"), xz, elf, abiVersion = 2, minAppVersionCode = 99)
        val incompatSig = signEd25519(priv, incompatBytes)
        val incompat = CoreManifestV2.verifyAndParse(incompatBytes, incompatSig, publicKeys = keys)
        val spec = incompat.cores.getValue(MultiCorePlanner.CORE_XRAY)
        assertFalse(spec.isCompatible(supportedAbiVersion = 1, appVersionCode = 27))
        assertTrue(spec.compatibilityError(supportedAbiVersion = 1, appVersionCode = 27)!!.contains("更新 Locus 主程序"))
    }

    @Test
    fun elf16kVerifierAccepts16kAndRejects4k() {
        val dir = Files.createTempDirectory("locus-elf-test").toFile()
        try {
            val ok16k = File(dir, "ok.so").apply { writeBytes(buildMinimalArm64Elf(16384L)) }
            val bad4k = File(dir, "bad4k.so").apply { writeBytes(buildMinimalArm64Elf(4096L)) }
            val notElf = File(dir, "junk.so").apply { writeBytes(ByteArray(128)) }

            assertNull(CoreSlotStore.verifyElfArm6416k(ok16k))
            assertNotNull(CoreSlotStore.verifyElfArm6416k(bad4k))
            assertNotNull(CoreSlotStore.verifyElfArm6416k(notElf))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dualSourceFailoverProxyFallbackAndAbCrashRollback() = runBlocking {
        val dir = Files.createTempDirectory("locus-core-updater").toFile()
        val server = MockWebServer()
        server.start()
        try {
            val (priv, pubHex) = generateEd25519Pair()
            val keys = mapOf("v1" to pubHex)
            val elfV1 = buildMinimalArm64Elf(16384L).also { it[200] = 1 }
            val xzV1 = compressXzWithCli(elfV1)
            val elfV2 = buildMinimalArm64Elf(16384L).also { it[200] = 2 }
            val xzV2 = compressXzWithCli(elfV2)

            val primaryUrl = server.url("/primary/xray.so.xz").toString()
            val backupUrl = server.url("/backup/xray.so.xz").toString()
            val manifestBytesV1 = makeManifestJson(100L, listOf(primaryUrl, backupUrl), xzV1, elfV1, version = "26.1.0")
            val sigV1 = signEd25519(priv, manifestBytesV1)

            // Queue responses for manifest check (direct fallback from dead proxy port) + primary 503 + backup 200.
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(manifestBytesV1)))
            server.enqueue(MockResponse().setResponseCode(200).setBody(sigV1))
            server.enqueue(MockResponse().setResponseCode(503)) // primary fails
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(xzV1))) // backup succeeds

            val mgr = CoreUpdateManager(
                coresDir = dir,
                publicKeys = keys,
                supportedAbiVersion = 1,
                appVersionCode = 27,
                requireElf16k = true,
            )

            // Use an unreachable proxy port (1) to verify automatic fallback to direct connection.
            val manifest = mgr.checkForUpdates(
                manifestUrls = listOf(server.url("/cores-manifest.json").toString()),
                proxyPort = 1,
            )
            assertEquals(100L, manifest.manifestSeq)
            val specV1 = manifest.cores.getValue(MultiCorePlanner.CORE_XRAY)
            val stagedV1 = mgr.downloadAndStage(specV1, proxyPort = null)
            assertEquals(CoreSlotStore.SLOT_A, stagedV1.pendingSlot)
            assertEquals(0, stagedV1.pendingBootAttempts)

            // Simulate first boot of V1: prepareLoadCandidate increments pendingBootAttempts to 1, then commit promotes to active.
            val candV1 = mgr.slotStore.prepareLoadCandidate(MultiCorePlanner.CORE_XRAY)!!
            assertTrue(candV1.isPending)
            assertEquals(CoreSlotStore.SLOT_A, candV1.slot)
            assertEquals(1, mgr.slotStore.readState(MultiCorePlanner.CORE_XRAY).pendingBootAttempts)
            assertEquals(sha256Hex(elfV1), sha256FileHex(candV1.file))
            val committedV1 = mgr.slotStore.commitPendingSlot(MultiCorePlanner.CORE_XRAY)
            assertEquals(CoreSlotStore.SLOT_A, committedV1.activeSlot)
            assertNull(committedV1.pendingSlot)

            // Stage V2 into inactive slot_b.
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(xzV2)))
            val specV2 = CoreReleaseSpec(
                kind = MultiCorePlanner.CORE_XRAY,
                coreVersion = "26.2.0-bad",
                upstreamVersion = "26.2.0",
                abiVersion = 1,
                minAppVersionCode = 27,
                soName = "libextra_xray.so",
                assetName = "locus-core-xray-arm64-v8a.so.xz",
                compressedSha256 = sha256Hex(xzV2),
                compressedBytes = xzV2.size.toLong(),
                soSha256 = sha256Hex(elfV2),
                soBytes = elfV2.size.toLong(),
                releaseNotes = "Bad build",
                urls = listOf(backupUrl),
            )
            val stagedV2 = mgr.downloadAndStage(specV2)
            assertEquals(CoreSlotStore.SLOT_B, stagedV2.pendingSlot)

            // Simulate native crash during V2 boot: prepareLoadCandidate returns slot_b and persists attempt=1,
            // process crashes BEFORE commitPendingSlot -> next prepareLoadCandidate auto-rollbacks to slot_a & blocklists 26.2.0-bad!
            val crashAttempt = mgr.slotStore.prepareLoadCandidate(MultiCorePlanner.CORE_XRAY)!!
            assertTrue(crashAttempt.isPending)
            assertEquals(CoreSlotStore.SLOT_B, crashAttempt.slot)

            val afterCrash = mgr.slotStore.prepareLoadCandidate(MultiCorePlanner.CORE_XRAY)!!
            assertFalse("must fall back to active slot_a after pending crash", afterCrash.isPending)
            assertEquals(CoreSlotStore.SLOT_A, afterCrash.slot)
            assertEquals("26.1.0", afterCrash.version)
            val finalState = mgr.slotStore.readState(MultiCorePlanner.CORE_XRAY)
            assertTrue("bad version must be blocklisted", "26.2.0-bad" in finalState.blockedVersions)
            assertTrue(finalState.lastRollbackReason.contains("26.2.0-bad"))
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun builtinProductionKeyRejectsOldAllZeroTestKey() {
        val zeroPrivHex = "00".repeat(32)
        val zeroSeed = ByteArray(32)
        val kf = java.security.KeyFactory.getInstance("Ed25519")
        val pkcs8Prefix = byteArrayOf(
            0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06,
            0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20,
        )
        val priv = kf.generatePrivate(java.security.spec.PKCS8EncodedKeySpec(pkcs8Prefix + zeroSeed))
        val elf = buildMinimalArm64Elf(16384L)
        val xz = compressXzWithCli(elf)
        val manifestBytes = makeManifestJson(500L, listOf("https://example.invalid/a.xz"), xz, elf)
        val sigByZeroKey = signEd25519(priv, manifestBytes)

        assertTrue("Built-in key v1 must be configured", CoreManifestV2.BUILTIN_PUBLIC_KEYS.containsKey("v1"))
        assertNotEquals(
            "Built-in key must NEVER be the all-zero test public key",
            "3b6a27bcceb6a42d62a3a8d02a6f0d73653215771de243a63ac048a18b59da29",
            CoreManifestV2.BUILTIN_PUBLIC_KEYS["v1"],
        )
        assertNotEquals(zeroPrivHex, CoreManifestV2.BUILTIN_PUBLIC_KEYS["v1"])
        assertThrows(SecurityException::class.java) {
            CoreManifestV2.verifyAndParse(manifestBytes, sigByZeroKey)
        }
    }

    @Test
    fun failedStagePreservesPreviousRollbackSlotAndOverwriteClearsPreviousMeta() {
        val dir = createTempDir("locus-slot-tx")
        try {
            val store = CoreSlotStore(dir)
            val elfV1 = buildMinimalArm64Elf(16384L).also { it[200] = 0x41 }
            val elfV2 = buildMinimalArm64Elf(16384L).also { it[200] = 0x42 }
            val elfV3 = buildMinimalArm64Elf(16384L).also { it[200] = 0x43 }

            fun makeSpec(ver: String, elf: ByteArray) = CoreReleaseSpec(
                kind = MultiCorePlanner.CORE_XRAY,
                coreVersion = ver,
                upstreamVersion = ver,
                abiVersion = 1,
                minAppVersionCode = 27,
                soName = "libextra_xray.so",
                assetName = "xray.so.xz",
                compressedSha256 = "0".repeat(64),
                compressedBytes = 100L,
                soSha256 = sha256Hex(elf),
                soBytes = elf.size.toLong(),
                releaseNotes = ver,
                urls = listOf("https://example.invalid/xray.so.xz"),
            )

            // Install & commit V1 into slot_a, then V2 into slot_b -> active=slot_b, previous=slot_a
            val s1 = File(dir, "stage1.so").apply { writeBytes(elfV1) }
            store.stageToInactiveSlot(MultiCorePlanner.CORE_XRAY, s1, makeSpec("1.0.0", elfV1))
            store.commitPendingSlot(MultiCorePlanner.CORE_XRAY)
            val s2 = File(dir, "stage2.so").apply { writeBytes(elfV2) }
            store.stageToInactiveSlot(MultiCorePlanner.CORE_XRAY, s2, makeSpec("2.0.0", elfV2))
            val afterV2 = store.commitPendingSlot(MultiCorePlanner.CORE_XRAY)
            assertEquals(CoreSlotStore.SLOT_B, afterV2.activeSlot)
            assertEquals(CoreSlotStore.SLOT_A, afterV2.previousSlot)

            // Attempt to stage a corrupted (non-ELF) file into inactive slot_a -> MUST fail AND keep slot_a intact!
            val badStaged = File(dir, "bad.so").apply { writeBytes("not-an-elf".toByteArray()) }
            assertThrows(SecurityException::class.java) {
                store.stageToInactiveSlot(MultiCorePlanner.CORE_XRAY, badStaged, makeSpec("3.0.0-bad", "not-an-elf".toByteArray()))
            }
            val afterFailed = store.readState(MultiCorePlanner.CORE_XRAY)
            assertEquals(CoreSlotStore.SLOT_A, afterFailed.previousSlot)
            val prevFile = store.slotFile(MultiCorePlanner.CORE_XRAY, CoreSlotStore.SLOT_A, "libextra_xray.so")
            assertTrue("Previous rollback slot binary must remain untouched", prevFile.isFile)
            assertEquals(sha256Hex(elfV1), sha256FileHex(prevFile))

            // Now stage valid V3 into inactive slot_a -> overwrites previousSlot, so previousSlot meta MUST be cleared
            val s3 = File(dir, "stage3.so").apply { writeBytes(elfV3) }
            val afterV3 = store.stageToInactiveSlot(MultiCorePlanner.CORE_XRAY, s3, makeSpec("3.0.0", elfV3))
            assertEquals(CoreSlotStore.SLOT_A, afterV3.pendingSlot)
            assertNull("Overwriting previousSlot must clear previousSlot metadata", afterV3.previousSlot)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extraCoreManagerRecognizesAbSlotInstallation() {
        val dir = createTempDir("locus-unified-install")
        try {
            val mgr = ExtraCoreManager(
                coresDir = dir,
                manifestProvider = { emptyMap() },
                autoRefresh = false,
            )
            assertFalse("Uninstalled xray must return false", mgr.isInstalled(MultiCorePlanner.CORE_XRAY))

            val elf = buildMinimalArm64Elf(16384L).also { it[200] = 0x55 }
            val staged = File(dir, "xray.so").apply { writeBytes(elf) }
            val spec = CoreReleaseSpec(
                kind = MultiCorePlanner.CORE_XRAY,
                coreVersion = "26.3.0",
                upstreamVersion = "26.3.0",
                abiVersion = 1,
                minAppVersionCode = 27,
                soName = "libextra_xray.so",
                assetName = "xray.so.xz",
                compressedSha256 = "0".repeat(64),
                compressedBytes = 100L,
                soSha256 = sha256Hex(elf),
                soBytes = elf.size.toLong(),
                releaseNotes = "slot install",
                urls = listOf("https://example.invalid/xray.so.xz"),
            )
            val slotStore = CoreSlotStore(dir)
            slotStore.stageToInactiveSlot(MultiCorePlanner.CORE_XRAY, staged, spec)

            assertTrue("Pending A/B slot must be recognized as installed", mgr.isInstalled(MultiCorePlanner.CORE_XRAY, verifyHash = true))
            val statuses = mgr.refreshStatuses()
            assertEquals(ExtraCoreInstallState.INSTALLED, statuses[MultiCorePlanner.CORE_XRAY]?.state)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extraCoreVersionMatcherDetectsMatchesAndMismatches() {
        assertTrue(CoreUpdateManager.matchesLoadedVersion("v1.19.35", "v1.19.35"))
        assertTrue(CoreUpdateManager.matchesLoadedVersion("1.19.35", "v1.19.35"))
        assertTrue(CoreUpdateManager.matchesLoadedVersion("26.11.8", "26.11.8"))
        assertTrue(CoreUpdateManager.matchesLoadedVersion("26.11.8", "Xray 26.11.8 (Xray, Penetrates Everything.)"))
        assertTrue(CoreUpdateManager.matchesLoadedVersion("v1.19.34", "mihomo v1.19.34"))
        // P1-05A: prefix collisions MUST be rejected (no substring matching!)
        assertFalse("Prefix collision 26.11.8 vs 26.11.80 MUST fail", CoreUpdateManager.matchesLoadedVersion("26.11.8", "26.11.80"))
        assertFalse("Prefix collision 26.11.80 vs 26.11.8 MUST fail", CoreUpdateManager.matchesLoadedVersion("26.11.80", "26.11.8"))
        assertFalse("Prefix collision v1.19.3 vs v1.19.35 MUST fail", CoreUpdateManager.matchesLoadedVersion("v1.19.3", "v1.19.35"))
        // P2-01: non-blank malformed expected versions that normalize to empty MUST fail
        assertFalse("Malformed expected 'v' MUST fail", CoreUpdateManager.matchesLoadedVersion("v", "26.11.80"))
        assertFalse("Malformed expected 'Xray:' MUST fail", CoreUpdateManager.matchesLoadedVersion("Xray:", "26.11.80"))
        assertFalse("Malformed expected 'mihomo ' MUST fail", CoreUpdateManager.matchesLoadedVersion("mihomo ", "v1.19.35"))
        assertFalse("Old version must NOT match new target", CoreUpdateManager.matchesLoadedVersion("26.11.8", "26.11.9"))
        assertFalse("Old mihomo must NOT match new target", CoreUpdateManager.matchesLoadedVersion("v1.19.35", "v1.19.34"))
        assertFalse("Empty loaded version must always fail", CoreUpdateManager.matchesLoadedVersion("", ""))
        assertFalse("Empty loaded version must fail expected check", CoreUpdateManager.matchesLoadedVersion("26.11.8", ""))
    }

    @Test
    fun coreSlotStorePersistsUpstreamVersionAcrossCommitAndRollback() {
        val dir = Files.createTempDirectory("locus-slot-upstream").toFile()
        try {
            val store = CoreSlotStore(dir)
            val elfV1 = buildMinimalArm64Elf(16384L).also { it[200] = 0x61 }
            val elfV2 = buildMinimalArm64Elf(16384L).also { it[200] = 0x62 }

            fun makeSpec(coreVer: String, upstreamVer: String, elf: ByteArray) = CoreReleaseSpec(
                kind = MultiCorePlanner.CORE_XRAY,
                coreVersion = coreVer,
                upstreamVersion = upstreamVer,
                abiVersion = 1,
                minAppVersionCode = 29,
                soName = "libextra_xray.so",
                assetName = "xray.so.xz",
                compressedSha256 = "0".repeat(64),
                compressedBytes = 100L,
                soSha256 = sha256Hex(elf),
                soBytes = elf.size.toLong(),
                releaseNotes = coreVer,
                urls = listOf("https://example.invalid/xray.so.xz"),
            )

            val s1 = File(dir, "s1.so").apply { writeBytes(elfV1) }
            store.stageToInactiveSlot(MultiCorePlanner.CORE_XRAY, s1, makeSpec("26.11.9-locus.1", "26.11.9", elfV1))
            val cand1 = store.prepareLoadCandidate(MultiCorePlanner.CORE_XRAY)!!
            assertEquals("26.11.9", cand1.expectedRuntimeVersion)
            store.commitPendingSlot(MultiCorePlanner.CORE_XRAY)

            val s2 = File(dir, "s2.so").apply { writeBytes(elfV2) }
            store.stageToInactiveSlot(MultiCorePlanner.CORE_XRAY, s2, makeSpec("26.11.8-locus.2", "26.11.8", elfV2))
            val cand2 = store.prepareLoadCandidate(MultiCorePlanner.CORE_XRAY)!!
            assertEquals("26.11.8", cand2.expectedRuntimeVersion)
            val afterV2 = store.commitPendingSlot(MultiCorePlanner.CORE_XRAY)
            assertEquals("26.11.8-locus.2", afterV2.activeVersion)
            assertEquals("26.11.8", afterV2.activeUpstreamVersion)
            assertEquals("26.11.9-locus.1", afterV2.previousVersion)
            assertEquals("26.11.9", afterV2.previousUpstreamVersion)

            assertTrue(store.rollbackToPreviousSlot(MultiCorePlanner.CORE_XRAY))
            val afterRollback = store.readState(MultiCorePlanner.CORE_XRAY)
            assertEquals("26.11.9-locus.1", afterRollback.activeVersion)
            assertEquals("26.11.9", afterRollback.activeUpstreamVersion)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extraCoreExitTimeoutFailsClosed() {
        val neverExited = java.util.concurrent.CountDownLatch(1)
        val exited = com.zane.zanebox.core.ExtraCoreClient.awaitProcessDeath(neverExited, 50L)
        assertFalse("Un-signaled death latch must time out", exited)
        assertThrows(IllegalStateException::class.java) {
            com.zane.zanebox.core.ExtraCoreClient.requireProcessExited(exited)
        }
        val exitedLatch = java.util.concurrent.CountDownLatch(0)
        assertTrue(com.zane.zanebox.core.ExtraCoreClient.awaitProcessDeath(exitedLatch, 50L))
    }
}
