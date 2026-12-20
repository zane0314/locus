package com.zane.zanebox

import com.zane.zanebox.core.CoreReleaseSpec
import com.zane.zanebox.core.CoreSlotStore
import com.zane.zanebox.core.CoreSourceKind
import com.zane.zanebox.core.CoreUpdateManager
import com.zane.zanebox.core.ExtraCorePackSpec
import com.zane.zanebox.core.MultiCorePlanner
import com.zane.zanebox.core.enforceReadOnly0444
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class CoreUpdateReminderTest {
    private fun generateEd25519Pair(): Pair<PrivateKey, String> {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        val spki = kp.public.encoded
        val rawPub = spki.copyOfRange(spki.size - 32, spki.size)
        return kp.private to rawPub.joinToString("") { "%02x".format(it) }
    }

    private fun signEd25519(privateKey: PrivateKey, data: ByteArray): String {
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(privateKey)
        sig.update(data)
        return Base64.getEncoder().encodeToString(sig.sign())
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun coreEntry(
        kind: String,
        coreVersion: String,
        upstreamVersion: String = coreVersion,
        soSha256: String = sha256Hex("$kind-$coreVersion".toByteArray()),
        soBytes: Long = 128L,
        abiVersion: Int = 1,
        minAppVersionCode: Int = 31,
    ): JSONObject {
        val soName = when (kind) {
            MultiCorePlanner.CORE_SING_BOX -> "liblocus_singbox.so"
            MultiCorePlanner.CORE_XRAY -> "libextra_xray.so"
            else -> "libextra_mihomo.so"
        }
        return JSONObject()
            .put("coreVersion", coreVersion)
            .put("upstreamVersion", upstreamVersion)
            .put("abiVersion", abiVersion)
            .put("minAppVersionCode", minAppVersionCode)
            .put("soName", soName)
            .put("assetName", "locus-core-$kind-arm64-v8a.so.xz")
            .put("compressedSha256", sha256Hex("xz-$kind-$coreVersion".toByteArray()))
            .put("compressedBytes", 64L)
            .put("soSha256", soSha256)
            .put("soBytes", soBytes)
            .put("releaseNotes", "$kind $coreVersion")
            .put("urls", JSONArray(listOf("https://example.invalid/$kind-$coreVersion.so.xz")))
    }

    private fun buildSignedManifest(
        privateKey: PrivateKey,
        seq: Long,
        cores: Map<String, JSONObject>,
    ): Pair<ByteArray, String> {
        val coresObj = JSONObject()
        cores.forEach { (k, v) -> coresObj.put(k, v) }
        val bytes = JSONObject()
            .put("schema", 2)
            .put("manifestSeq", seq)
            .put("publishedAt", "2026-12-20T12:00:00Z")
            .put("abi", "arm64-v8a")
            .put("keyId", "v1")
            .put("cores", coresObj)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return bytes to signEd25519(privateKey, bytes)
    }

    private fun installActiveSlot(
        slotStore: CoreSlotStore,
        kind: String,
        version: String,
        payload: ByteArray = "$kind-$version".toByteArray(),
    ) {
        val soName = when (kind) {
            MultiCorePlanner.CORE_SING_BOX -> "liblocus_singbox.so"
            MultiCorePlanner.CORE_XRAY -> "libextra_xray.so"
            else -> "libextra_mihomo.so"
        }
        val tmp = Files.createTempFile("stage-$kind-", ".so").toFile().apply { writeBytes(payload) }
        val spec = CoreReleaseSpec(
            kind = kind,
            coreVersion = version,
            upstreamVersion = version,
            abiVersion = 1,
            minAppVersionCode = 1,
            soName = soName,
            assetName = "$kind.so.xz",
            compressedSha256 = sha256Hex(payload),
            compressedBytes = payload.size.toLong(),
            soSha256 = sha256Hex(payload),
            soBytes = payload.size.toLong(),
            releaseNotes = "",
            urls = listOf("https://example.invalid/$kind.so.xz"),
        )
        slotStore.stageToInactiveSlot(kind, tmp, spec, requireElf16k = false)
        slotStore.commitPendingSlot(kind)
    }

    private fun stagePendingOnly(
        slotStore: CoreSlotStore,
        kind: String,
        version: String,
        payload: ByteArray = "$kind-$version".toByteArray(),
    ) {
        val soName = when (kind) {
            MultiCorePlanner.CORE_SING_BOX -> "liblocus_singbox.so"
            MultiCorePlanner.CORE_XRAY -> "libextra_xray.so"
            else -> "libextra_mihomo.so"
        }
        val tmp = Files.createTempFile("pending-$kind-", ".so").toFile().apply { writeBytes(payload) }
        val spec = CoreReleaseSpec(
            kind = kind,
            coreVersion = version,
            upstreamVersion = version,
            abiVersion = 1,
            minAppVersionCode = 1,
            soName = soName,
            assetName = "$kind.so.xz",
            compressedSha256 = sha256Hex(payload),
            compressedBytes = payload.size.toLong(),
            soSha256 = sha256Hex(payload),
            soBytes = payload.size.toLong(),
            releaseNotes = "",
            urls = listOf("https://example.invalid/$kind.so.xz"),
        )
        slotStore.stageToInactiveSlot(kind, tmp, spec, requireElf16k = false)
    }

    private fun serveManifest(
        manifestBytes: ByteArray,
        signature: String,
        delayMs: Long = 0L,
        counter: AtomicInteger? = null,
    ): MockWebServer = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (delayMs > 0L) Thread.sleep(delayMs)
                return when (request.path) {
                    "/cores-manifest.json" -> {
                        counter?.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(String(manifestBytes, Charsets.UTF_8))
                    }
                    "/cores-manifest.json.sig" -> MockResponse().setResponseCode(200).setBody(signature)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        start()
    }

    @Test
    fun fourInstalledCombinationsOnlyRemindInstalledCores() = runBlocking {
        val (priv, pubHex) = generateEd25519Pair()
        val (manifestBytes, sig) = buildSignedManifest(
            privateKey = priv,
            seq = 100L,
            cores = mapOf(
                MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.14.11-locus.1", "1.14.11"),
                MultiCorePlanner.CORE_XRAY to coreEntry(MultiCorePlanner.CORE_XRAY, "26.11.10"),
                MultiCorePlanner.CORE_MIHOMO to coreEntry(MultiCorePlanner.CORE_MIHOMO, "1.19.35"),
            ),
        )
        val server = serveManifest(manifestBytes, sig)
        try {
            val url = server.url("/cores-manifest.json").toString()

            // 1) Builtin only -> sing-box only
            val dir1 = Files.createTempDirectory("locus-comb1").toFile()
            try {
                val mgr = CoreUpdateManager(
                    coresDir = dir1,
                    publicKeys = mapOf("v1" to pubHex),
                    appVersionCode = 31,
                    requireElf16k = false,
                    defaultBuiltinSingBoxVersion = "1.14.10",
                )
                mgr.checkForUpdates(listOf(url))
                assertEquals(listOf("sing-box"), mgr.reminderState.value.updatable.map { it.kind })
                assertTrue(mgr.reminderState.value.showHomeBanner)
                assertTrue(mgr.reminderState.value.showSettingsBanner)
                assertFalse(mgr.statuses.value["xray"]!!.updateAvailable)
                assertFalse(mgr.statuses.value["mihomo"]!!.updateAvailable)
            } finally { dir1.deleteRecursively() }

            // 2) Builtin + Xray -> sing-box, xray
            val dir2 = Files.createTempDirectory("locus-comb2").toFile()
            try {
                val mgr = CoreUpdateManager(
                    coresDir = dir2,
                    publicKeys = mapOf("v1" to pubHex),
                    appVersionCode = 31,
                    requireElf16k = false,
                    defaultBuiltinSingBoxVersion = "1.14.10",
                )
                installActiveSlot(mgr.slotStore, MultiCorePlanner.CORE_XRAY, "26.11.09-676eaf66f8f0")
                mgr.checkForUpdates(listOf(url))
                assertEquals(listOf("sing-box", "xray"), mgr.reminderState.value.updatable.map { it.kind })
            } finally { dir2.deleteRecursively() }

            // 3) Builtin + mihomo -> sing-box, mihomo
            val dir3 = Files.createTempDirectory("locus-comb3").toFile()
            try {
                val mgr = CoreUpdateManager(
                    coresDir = dir3,
                    publicKeys = mapOf("v1" to pubHex),
                    appVersionCode = 31,
                    requireElf16k = false,
                    defaultBuiltinSingBoxVersion = "1.14.10",
                )
                installActiveSlot(mgr.slotStore, MultiCorePlanner.CORE_MIHOMO, "1.19.34")
                mgr.checkForUpdates(listOf(url))
                assertEquals(listOf("sing-box", "mihomo"), mgr.reminderState.value.updatable.map { it.kind })
            } finally { dir3.deleteRecursively() }

            // 4) All three installed -> sing-box, xray, mihomo
            val dir4 = Files.createTempDirectory("locus-comb4").toFile()
            try {
                val mgr = CoreUpdateManager(
                    coresDir = dir4,
                    publicKeys = mapOf("v1" to pubHex),
                    appVersionCode = 31,
                    requireElf16k = false,
                    defaultBuiltinSingBoxVersion = "1.14.10",
                )
                installActiveSlot(mgr.slotStore, MultiCorePlanner.CORE_XRAY, "26.11.09-676eaf66f8f0")
                installActiveSlot(mgr.slotStore, MultiCorePlanner.CORE_MIHOMO, "1.19.34")
                mgr.checkForUpdates(listOf(url))
                assertEquals(listOf("sing-box", "xray", "mihomo"), mgr.reminderState.value.updatable.map { it.kind })
            } finally { dir4.deleteRecursively() }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun builtinSingBoxUpToDateHidesBothBannersEvenWhenExtraCoresHaveUpdates() = runBlocking {
        val (priv, pubHex) = generateEd25519Pair()
        val (manifestBytes, sig) = buildSignedManifest(
            privateKey = priv,
            seq = 101L,
            cores = mapOf(
                MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.14.10", "1.14.10"),
                MultiCorePlanner.CORE_XRAY to coreEntry(MultiCorePlanner.CORE_XRAY, "26.11.12"),
                MultiCorePlanner.CORE_MIHOMO to coreEntry(MultiCorePlanner.CORE_MIHOMO, "1.19.36"),
            ),
        )
        val server = serveManifest(manifestBytes, sig)
        val dir = Files.createTempDirectory("locus-sb-latest").toFile()
        try {
            val mgr = CoreUpdateManager(
                coresDir = dir,
                publicKeys = mapOf("v1" to pubHex),
                appVersionCode = 31,
                requireElf16k = false,
                defaultBuiltinSingBoxVersion = "1.14.10",
            )
            mgr.checkForUpdates(listOf(server.url("/cores-manifest.json").toString()))
            val reminder = mgr.reminderState.value
            assertTrue(reminder.updatable.isEmpty())
            assertTrue(reminder.incompatibleInstalled.isEmpty())
            assertFalse(reminder.showHomeBanner)
            assertFalse(reminder.showSettingsBanner)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyFileUnfinishedPendingAndInvalidFilesAreHandledStrictly() = runBlocking {
        val (priv, pubHex) = generateEd25519Pair()
        val xrayBytes = "legacy-xray-binary-v1".toByteArray()
        val xraySha = sha256Hex(xrayBytes)
        val mihomoBytes = "legacy-mihomo-binary-v1".toByteArray()
        val mihomoSha = sha256Hex(mihomoBytes)

        val legacySpecs = mapOf(
            MultiCorePlanner.CORE_XRAY to ExtraCorePackSpec(
                kind = MultiCorePlanner.CORE_XRAY,
                assetName = "locus-core-xray-arm64-v8a.so.xz",
                soName = "libextra_xray.so",
                compressedSha256 = xraySha,
                soSha256 = xraySha,
                compressedBytes = xrayBytes.size.toLong(),
                soBytes = xrayBytes.size.toLong(),
                releaseTag = "v2.0.0",
                url = "https://example.invalid/xray.so.xz",
            ),
            MultiCorePlanner.CORE_MIHOMO to ExtraCorePackSpec(
                kind = MultiCorePlanner.CORE_MIHOMO,
                assetName = "locus-core-mihomo-arm64-v8a.so.xz",
                soName = "libextra_mihomo.so",
                compressedSha256 = mihomoSha,
                soSha256 = mihomoSha,
                compressedBytes = mihomoBytes.size.toLong(),
                soBytes = mihomoBytes.size.toLong(),
                releaseTag = "v2.0.0",
                url = "https://example.invalid/mihomo.so.xz",
            ),
        )

        val (manifestBytes, sig) = buildSignedManifest(
            privateKey = priv,
            seq = 102L,
            cores = mapOf(
                MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.14.10"),
                // Xray remote has NEW sha -> should remind when legacy file is valid 0444
                MultiCorePlanner.CORE_XRAY to coreEntry(MultiCorePlanner.CORE_XRAY, "26.11.10", soSha256 = sha256Hex("new-xray".toByteArray())),
                // mihomo remote has SAME sha as legacy -> same binary, should NOT remind
                MultiCorePlanner.CORE_MIHOMO to coreEntry(MultiCorePlanner.CORE_MIHOMO, "1.19.34", soSha256 = mihomoSha),
            ),
        )
        val server = serveManifest(manifestBytes, sig)
        val dir = Files.createTempDirectory("locus-legacy").toFile()
        try {
            val mgr = CoreUpdateManager(
                coresDir = dir,
                publicKeys = mapOf("v1" to pubHex),
                appVersionCode = 31,
                requireElf16k = false,
                legacyManifestProvider = { legacySpecs },
                defaultBuiltinSingBoxVersion = "1.14.10",
            )

            // 1) Only temp download files & writable invalid file -> NOT installed
            File(dir, ".tmp-xray-123.so.xz").writeBytes(xrayBytes)
            File(dir, "libextra_xray.so").writeBytes(xrayBytes) // writable (not 0444)
            stagePendingOnly(mgr.slotStore, MultiCorePlanner.CORE_MIHOMO, "1.19.33") // pending only, never activated
            mgr.checkForUpdates(listOf(server.url("/cores-manifest.json").toString()))
            assertTrue(mgr.reminderState.value.updatable.isEmpty())

            // 2) Lock legacy Xray to 0444 & install valid legacy mihomo (same sha as remote)
            enforceReadOnly0444(File(dir, "libextra_xray.so"))
            val legacyMihomo = File(dir, "libextra_mihomo.so").apply { writeBytes(mihomoBytes) }
            enforceReadOnly0444(legacyMihomo)
            mgr.refreshStatuses()
            assertEquals(listOf("xray"), mgr.reminderState.value.updatable.map { it.kind })
            assertEquals(CoreSourceKind.LEGACY_FILE, mgr.statuses.value["xray"]?.source)
            assertEquals("26.11.09-676eaf66f8f0", mgr.reminderState.value.updatable.first().currentVersion)

            // 3) Delete legacy Xray -> reminder disappears immediately
            assertTrue(File(dir, "libextra_xray.so").delete())
            mgr.refreshStatuses()
            assertTrue(mgr.reminderState.value.updatable.isEmpty())
            assertFalse(mgr.reminderState.value.showHomeBanner)
            assertFalse(mgr.reminderState.value.showSettingsBanner)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyFileVersionComparisonRejectsSameVersionRebuildOlderRemoteAndCorruptBytes() = runBlocking {
        val (priv, pubHex) = generateEd25519Pair()
        val xrayBytes = "legacy-xray-valid-bytes-0001".toByteArray()
        val xraySha = sha256Hex(xrayBytes)
        val mihomoBytes = "legacy-mihomo-valid-bytes-01".toByteArray()
        val mihomoSha = sha256Hex(mihomoBytes)

        val legacySpecs = mapOf(
            MultiCorePlanner.CORE_XRAY to ExtraCorePackSpec(
                kind = MultiCorePlanner.CORE_XRAY,
                assetName = "locus-core-xray-arm64-v8a.so.xz",
                soName = "libextra_xray.so",
                compressedSha256 = xraySha,
                soSha256 = xraySha,
                compressedBytes = xrayBytes.size.toLong(),
                soBytes = xrayBytes.size.toLong(),
                releaseTag = "v2.0.0",
                url = "https://example.invalid/xray.so.xz",
                coreVersion = "26.11.09-676eaf66f8f0",
            ),
            MultiCorePlanner.CORE_MIHOMO to ExtraCorePackSpec(
                kind = MultiCorePlanner.CORE_MIHOMO,
                assetName = "locus-core-mihomo-arm64-v8a.so.xz",
                soName = "libextra_mihomo.so",
                compressedSha256 = mihomoSha,
                soSha256 = mihomoSha,
                compressedBytes = mihomoBytes.size.toLong(),
                soBytes = mihomoBytes.size.toLong(),
                releaseTag = "v2.0.0",
                url = "https://example.invalid/mihomo.so.xz",
                coreVersion = "1.19.34",
            ),
        )

        val (manifestBytes, sig) = buildSignedManifest(
            privateKey = priv,
            seq = 109L,
            cores = mapOf(
                MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.14.10"),
                // Same-version rebuild with different SHA -> must NOT remind
                MultiCorePlanner.CORE_XRAY to coreEntry(MultiCorePlanner.CORE_XRAY, "26.11.09-deadbeef", soSha256 = sha256Hex("rebuilt-xray".toByteArray())),
                // Older remote with different SHA -> must NOT remind
                MultiCorePlanner.CORE_MIHOMO to coreEntry(MultiCorePlanner.CORE_MIHOMO, "1.19.33", soSha256 = sha256Hex("older-mihomo".toByteArray())),
            ),
        )
        val server = serveManifest(manifestBytes, sig)
        val dir = Files.createTempDirectory("locus-legacy-strict").toFile()
        try {
            val xrayFile = File(dir, "libextra_xray.so").apply { writeBytes(xrayBytes) }
            enforceReadOnly0444(xrayFile)
            val mihomoFile = File(dir, "libextra_mihomo.so").apply { writeBytes(mihomoBytes) }
            enforceReadOnly0444(mihomoFile)

            val mgr = CoreUpdateManager(
                coresDir = dir,
                publicKeys = mapOf("v1" to pubHex),
                appVersionCode = 31,
                requireElf16k = false,
                legacyManifestProvider = { legacySpecs },
                defaultBuiltinSingBoxVersion = "1.14.10",
            )
            mgr.checkForUpdates(listOf(server.url("/cores-manifest.json").toString()))
            assertEquals("26.11.09-676eaf66f8f0", mgr.statuses.value["xray"]?.installedVersion)
            assertEquals("1.19.34", mgr.statuses.value["mihomo"]?.installedVersion)
            assertTrue("Same-version rebuild & older remote must not remind", mgr.reminderState.value.updatable.isEmpty())

            // Corrupt bytes with SAME length and 0444 permission -> must NOT be treated as installed
            val corruptXray = "CORRUP-xray-valid-bytes-0001".toByteArray()
            assertEquals(xrayBytes.size, corruptXray.size)
            assertTrue(xrayFile.delete())
            xrayFile.writeBytes(corruptXray)
            enforceReadOnly0444(xrayFile)

            val (newerBytes, newerSig) = buildSignedManifest(
                privateKey = priv,
                seq = 110L,
                cores = mapOf(
                    MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.14.10"),
                    MultiCorePlanner.CORE_XRAY to coreEntry(MultiCorePlanner.CORE_XRAY, "26.11.10", soSha256 = sha256Hex("newer-xray".toByteArray())),
                ),
            )
            val newerServer = serveManifest(newerBytes, newerSig)
            try {
                mgr.checkForUpdates(listOf(newerServer.url("/cores-manifest.json").toString()))
                assertEquals(CoreSourceKind.NOT_INSTALLED, mgr.statuses.value["xray"]?.source)
                assertTrue("Corrupt legacy file must not trigger reminder", mgr.reminderState.value.updatable.isEmpty())
            } finally {
                newerServer.shutdown()
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun upgradeInProgressUsesActiveVersionAndBlocklistAndOlderVersionsExcluded() = runBlocking {
        val (priv, pubHex) = generateEd25519Pair()
        val (manifestBytes, sig) = buildSignedManifest(
            privateKey = priv,
            seq = 103L,
            cores = mapOf(
                MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.14.9-locus.2"), // older than 1.14.10
                MultiCorePlanner.CORE_XRAY to coreEntry(MultiCorePlanner.CORE_XRAY, "26.11.10"),
                MultiCorePlanner.CORE_MIHOMO to coreEntry(MultiCorePlanner.CORE_MIHOMO, "1.19.35"),
            ),
        )
        val server = serveManifest(manifestBytes, sig)
        val dir = Files.createTempDirectory("locus-lifecycle").toFile()
        try {
            val mgr = CoreUpdateManager(
                coresDir = dir,
                publicKeys = mapOf("v1" to pubHex),
                appVersionCode = 31,
                requireElf16k = false,
                defaultBuiltinSingBoxVersion = "1.14.10",
            )
            installActiveSlot(mgr.slotStore, MultiCorePlanner.CORE_XRAY, "26.11.09")
            installActiveSlot(mgr.slotStore, MultiCorePlanner.CORE_MIHOMO, "1.19.34")
            // Stage pending upgrade for Xray (not yet activated) -> still judged by active 26.11.09
            stagePendingOnly(mgr.slotStore, MultiCorePlanner.CORE_XRAY, "26.11.10")

            mgr.checkForUpdates(listOf(server.url("/cores-manifest.json").toString()))
            // sing-box older excluded; xray (still active 26.11.09) + mihomo included
            assertEquals(listOf("xray", "mihomo"), mgr.reminderState.value.updatable.map { it.kind })
            assertEquals("26.11.09", mgr.reminderState.value.updatable.first { it.kind == "xray" }.currentVersion)

            // Reject pending Xray -> 26.11.10 blocklisted -> xray excluded immediately
            mgr.slotStore.rejectPendingSlot(MultiCorePlanner.CORE_XRAY, "probe failed")
            mgr.refreshStatuses()
            assertEquals(listOf("mihomo"), mgr.reminderState.value.updatable.map { it.kind })

            // Activate mihomo 1.19.35 -> reminder disappears completely
            installActiveSlot(mgr.slotStore, MultiCorePlanner.CORE_MIHOMO, "1.19.35")
            mgr.refreshStatuses()
            assertTrue(mgr.reminderState.value.updatable.isEmpty())

            // Roll back mihomo to 1.19.34 -> reminder reappears
            assertTrue(mgr.slotStore.rollbackToPreviousSlot(MultiCorePlanner.CORE_MIHOMO, requireElf16k = false))
            mgr.refreshStatuses()
            assertEquals(listOf("mihomo"), mgr.reminderState.value.updatable.map { it.kind })
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun incompatibleInstalledCoreOnlyAppearsOnSettingsAndNotCountedAsUpdatable() = runBlocking {
        val (priv, pubHex) = generateEd25519Pair()
        val (manifestBytes, sig) = buildSignedManifest(
            privateKey = priv,
            seq = 104L,
            cores = mapOf(
                MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.15.0-locus.1", minAppVersionCode = 99),
                MultiCorePlanner.CORE_XRAY to coreEntry(MultiCorePlanner.CORE_XRAY, "26.12.0", minAppVersionCode = 99), // not installed
            ),
        )
        val server = serveManifest(manifestBytes, sig)
        val dir = Files.createTempDirectory("locus-incompat").toFile()
        try {
            val mgr = CoreUpdateManager(
                coresDir = dir,
                publicKeys = mapOf("v1" to pubHex),
                appVersionCode = 31,
                requireElf16k = false,
                defaultBuiltinSingBoxVersion = "1.14.10",
            )
            mgr.checkForUpdates(listOf(server.url("/cores-manifest.json").toString()))
            val r = mgr.reminderState.value
            assertTrue(r.updatable.isEmpty())
            assertFalse(r.showHomeBanner)
            assertTrue(r.showSettingsBanner)
            assertEquals(listOf("sing-box"), r.incompatibleInstalled.map { it.kind })
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun homeDismissPersistsAcrossRestartDoesNotAffectSettingsAndReappearsOnNewVersionOrOtherCore() = runBlocking {
        val (priv, pubHex) = generateEd25519Pair()
        val dir = Files.createTempDirectory("locus-dismiss").toFile()
        val (m1Bytes, m1Sig) = buildSignedManifest(
            privateKey = priv,
            seq = 200L,
            cores = mapOf(
                MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.14.11-locus.1"),
                MultiCorePlanner.CORE_XRAY to coreEntry(MultiCorePlanner.CORE_XRAY, "26.11.10"),
            ),
        )
        val server1 = serveManifest(m1Bytes, m1Sig)
        try {
            val mgr1 = CoreUpdateManager(
                coresDir = dir,
                publicKeys = mapOf("v1" to pubHex),
                appVersionCode = 31,
                requireElf16k = false,
                defaultBuiltinSingBoxVersion = "1.14.10",
            )
            mgr1.checkForUpdates(listOf(server1.url("/cores-manifest.json").toString()))
            assertTrue(mgr1.reminderState.value.showHomeBanner)
            assertTrue(mgr1.reminderState.value.showSettingsBanner)

            // Dismiss on Home -> Home hides, Settings stays visible
            mgr1.dismissHomeReminder()
            assertFalse(mgr1.reminderState.value.showHomeBanner)
            assertTrue(mgr1.reminderState.value.showSettingsBanner)

            // Simulate process restart: restore from cached manifest + persisted dismiss state
            val mgr2 = CoreUpdateManager(
                coresDir = dir,
                publicKeys = mapOf("v1" to pubHex),
                appVersionCode = 31,
                requireElf16k = false,
                defaultBuiltinSingBoxVersion = "1.14.10",
            )
            assertNotNull(mgr2.restoreCachedManifest())
            assertFalse(mgr2.reminderState.value.showHomeBanner)
            assertTrue(mgr2.reminderState.value.showSettingsBanner)

            // Another installed core now has an update (install older Xray) -> Home banner reappears!
            installActiveSlot(mgr2.slotStore, MultiCorePlanner.CORE_XRAY, "26.11.09")
            mgr2.refreshStatuses()
            assertTrue(mgr2.reminderState.value.showHomeBanner)
            assertEquals(listOf("sing-box", "xray"), mgr2.reminderState.value.updatable.map { it.kind })

            // Dismiss again for both targets
            mgr2.dismissHomeReminder()
            assertFalse(mgr2.reminderState.value.showHomeBanner)

            // Newer version of sing-box arrives -> Home banner reappears!
            val (m2Bytes, m2Sig) = buildSignedManifest(
                privateKey = priv,
                seq = 201L,
                cores = mapOf(
                    MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.14.12-locus.1"),
                    MultiCorePlanner.CORE_XRAY to coreEntry(MultiCorePlanner.CORE_XRAY, "26.11.10"),
                ),
            )
            val server2 = serveManifest(m2Bytes, m2Sig)
            try {
                mgr2.checkForUpdates(listOf(server2.url("/cores-manifest.json").toString()))
                assertTrue(mgr2.reminderState.value.showHomeBanner)
            } finally {
                server2.shutdown()
            }
        } finally {
            server1.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun throttle24hManualBypassSignatureFailurePreservesCacheAndDeduplicatesConcurrentChecks() = runBlocking {
        val (priv, pubHex) = generateEd25519Pair()
        val (wrongPriv, _) = generateEd25519Pair()
        val dir = Files.createTempDirectory("locus-throttle").toFile()
        val clockMs = AtomicLong(1_700_000_000_000L)
        val reqCount = AtomicInteger(0)

        val (m1Bytes, m1Sig) = buildSignedManifest(
            privateKey = priv,
            seq = 300L,
            cores = mapOf(MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "1.14.11-locus.1")),
        )
        val server = serveManifest(m1Bytes, m1Sig, delayMs = 80L, counter = reqCount)
        try {
            val url = server.url("/cores-manifest.json").toString()
            val mgr = CoreUpdateManager(
                coresDir = dir,
                publicKeys = mapOf("v1" to pubHex),
                appVersionCode = 31,
                requireElf16k = false,
                defaultBuiltinSingBoxVersion = "1.14.10",
                clock = { clockMs.get() },
            )

            // 1) Concurrent auto checks share ONE HTTP request
            val results = listOf(
                async { mgr.checkForUpdatesIfDue(listOf(url)) },
                async { mgr.checkForUpdatesIfDue(listOf(url)) },
            ).awaitAll()
            assertEquals(1, reqCount.get())
            assertNotNull(results[0])
            assertNotNull(results[1])

            // 2) Within 24h -> auto check makes 0 requests
            clockMs.addAndGet(23L * 60 * 60 * 1000)
            assertNotNull(mgr.checkForUpdatesIfDue(listOf(url)))
            assertEquals(1, reqCount.get())

            // 3) Manual check bypasses 24h throttle
            mgr.checkForUpdates(listOf(url))
            assertEquals(2, reqCount.get())

            // 4) After 24h, signature verification failure fails silently and preserves valid cache
            clockMs.addAndGet(24L * 60 * 60 * 1000 + 1000L)
            val (badBytes, badSig) = buildSignedManifest(
                privateKey = wrongPriv,
                seq = 301L,
                cores = mapOf(MultiCorePlanner.CORE_SING_BOX to coreEntry(MultiCorePlanner.CORE_SING_BOX, "9.9.9")),
            )
            val badServer = serveManifest(badBytes, badSig)
            try {
                val badRes = mgr.checkForUpdatesIfDue(listOf(badServer.url("/cores-manifest.json").toString()))
                assertNull(badRes)
                // Existing valid cache & reminder preserved!
                assertEquals(300L, mgr.currentManifest()?.manifestSeq)
                assertEquals(listOf("sing-box"), mgr.reminderState.value.updatable.map { it.kind })

                // Re-instantiate after failure -> valid cache still restores cleanly
                val restored = CoreUpdateManager(
                    coresDir = dir,
                    publicKeys = mapOf("v1" to pubHex),
                    appVersionCode = 31,
                    requireElf16k = false,
                    defaultBuiltinSingBoxVersion = "1.14.10",
                    clock = { clockMs.get() },
                )
                assertEquals(300L, restored.restoreCachedManifest()?.manifestSeq)
                // Within retry cooldown (30m) -> does not hammer server again
                assertFalse(restored.isAutoCheckDue())
            } finally {
                badServer.shutdown()
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }
}
