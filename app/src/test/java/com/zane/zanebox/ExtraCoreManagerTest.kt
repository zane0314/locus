package com.zane.zanebox

import com.zane.zanebox.core.ExtraCoreInstallState
import com.zane.zanebox.core.ExtraCoreManager
import com.zane.zanebox.core.ExtraCoreManifest
import com.zane.zanebox.core.ExtraCoreNative
import com.zane.zanebox.core.ExtraCorePackSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ExtraCoreManagerTest {
    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun tempDir(): File = Files.createTempDirectory("extra-core-mgr-test").toFile()

    @Test
    fun bundledManifestAssetParsesBothSplitCoreSpecs() {
        val manifestFile = File("src/main/assets/extra-cores-manifest.json")
        assertTrue("missing generated extra-cores-manifest.json", manifestFile.isFile)
        val specs = ExtraCoreManifest.parse(manifestFile.readText(Charsets.UTF_8))
        assertEquals(setOf("xray", "mihomo"), specs.keys)
        val buildScript = File("../native/build-native.sh").readText(Charsets.UTF_8)
        val expectedTag = Regex("""EXTRA_CORES_RELEASE_TAG="\$\{EXTRA_CORES_RELEASE_TAG:-(v[0-9]+\.[0-9]+\.[0-9]+)\}"""")
            .find(buildScript)?.groupValues?.get(1)
            ?: error("missing default EXTRA_CORES_RELEASE_TAG in native/build-native.sh")

        val xray = specs.getValue("xray")
        assertEquals("locus-core-xray-arm64-v8a.so.xz", xray.assetName)
        assertEquals("libextra_xray.so", xray.soName)
        assertEquals(expectedTag, xray.releaseTag)
        assertEquals("https://github.com/zane0314/locus/releases/download/$expectedTag/locus-core-xray-arm64-v8a.so.xz", xray.url)

        val mihomo = specs.getValue("mihomo")
        assertEquals("locus-core-mihomo-arm64-v8a.so.xz", mihomo.assetName)
        assertEquals("libextra_mihomo.so", mihomo.soName)
        assertEquals(expectedTag, mihomo.releaseTag)
        assertEquals("https://github.com/zane0314/locus/releases/download/$expectedTag/locus-core-mihomo-arm64-v8a.so.xz", mihomo.url)
    }

    @Test
    fun mirrorUrlValidationAndResolutionEnforceHttpAndHttpsOnly() {
        val spec = ExtraCorePackSpec(
            kind = "xray",
            assetName = "locus-core-xray-arm64-v8a.so.xz",
            soName = "libextra_xray.so",
            compressedSha256 = "0".repeat(64),
            soSha256 = "1".repeat(64),
            compressedBytes = 100L,
            soBytes = 200L,
            releaseTag = "v1.0.19",
            url = "https://github.com/zane0314/locus/releases/download/v1.0.19/locus-core-xray-arm64-v8a.so.xz",
        )
        assertEquals(spec.url, ExtraCoreManifest.resolveDownloadUrl(spec, ""))
        assertEquals(
            "https://mirror.example.com/locus/v1.0.19/locus-core-xray-arm64-v8a.so.xz",
            ExtraCoreManifest.resolveDownloadUrl(spec, "https://mirror.example.com/locus/v1.0.19/"),
        )
        assertEquals(
            "https://proxy.example.com/https://github.com/zane0314/locus/releases/download/v1.0.19/locus-core-xray-arm64-v8a.so.xz",
            ExtraCoreManifest.resolveDownloadUrl(spec, "https://proxy.example.com/{url}"),
        )
        assertEquals(
            "https://cdn.example.com/dl/locus-core-xray-arm64-v8a.so.xz?raw=1",
            ExtraCoreManifest.resolveDownloadUrl(spec, "https://cdn.example.com/dl/{asset}?raw=1"),
        )

        for (bad in listOf("file:///etc/passwd", "ftp://example.com/a", "https://user:pass@example.com/m", "not a url")) {
            try {
                ExtraCoreManifest.resolveDownloadUrl(spec, bad)
                fail("expected mirror URL rejection for: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun downloadVerifiesHashesInstallsReadOnly0444AndDeletesCleanly() = runBlocking {
        val dir = tempDir()
        val server = MockWebServer()
        try {
            val rawSo = "ELF-SYNTHETIC-XRAY-PAYLOAD-1234567890".toByteArray()
            val fakeArchive = "FAKE-XZ-WRAPPER:".toByteArray() + rawSo
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(fakeArchive)))
            server.start()

            val spec = ExtraCorePackSpec(
                kind = "xray",
                assetName = "locus-core-xray-arm64-v8a.so.xz",
                soName = "libextra_xray.so",
                compressedSha256 = sha256(fakeArchive),
                soSha256 = sha256(rawSo),
                compressedBytes = fakeArchive.size.toLong(),
                soBytes = rawSo.size.toLong(),
                releaseTag = "v1.0.19",
                url = server.url("/locus-core-xray-arm64-v8a.so.xz").toString(),
            )
            val manager = ExtraCoreManager(
                coresDir = dir,
                manifestProvider = { mapOf("xray" to spec) },
                unxz = { archivePath, outPath ->
                    val bytes = File(archivePath).readBytes()
                    File(outPath).writeBytes(bytes.copyOfRange("FAKE-XZ-WRAPPER:".length, bytes.size))
                },
            )

            assertFalse(manager.isInstalled("xray"))
            val installed = manager.download("xray")
            assertEquals("libextra_xray.so", installed.name)
            assertTrue(installed.isFile)
            assertArrayEquals(rawSo, installed.readBytes())
            assertTrue("installed .so must be read-only 0444", ExtraCoreNative.isReadOnly0444(installed))
            assertNull(ExtraCoreNative.verifyCoreFile(installed, spec))
            assertTrue(manager.isInstalled("xray", verifyHash = true))
            assertEquals(ExtraCoreInstallState.INSTALLED, manager.statuses.value.getValue("xray").state)
            assertTrue("no temp files may remain", dir.listFiles().orEmpty().none { it.name.startsWith(".tmp-") })

            // Verify writable file is rejected by pre-load security check.
            installed.setWritable(true, true)
            val permErr = ExtraCoreNative.verifyCoreFile(installed, spec)
            assertNotNull("writable .so must be rejected before System.load", permErr)
            assertTrue(permErr!!.contains("只读"))

            // Uninstall cleans up file and resets status.
            assertTrue(manager.delete("xray"))
            assertFalse(installed.exists())
            assertFalse(manager.isInstalled("xray"))
            assertEquals(ExtraCoreInstallState.NOT_INSTALLED, manager.statuses.value.getValue("xray").state)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun tamperedCompressedOrDecompressedSha256IsRejectedAndCleanedUp() = runBlocking {
        val dir = tempDir()
        val server = MockWebServer()
        try {
            val expectedSo = "EXPECTED-SO-BYTES".toByteArray()
            val expectedArchive = "XZ:".toByteArray() + expectedSo
            val tamperedArchive = "XZ:TAMPERED-BYTES".toByteArray()
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(tamperedArchive)))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(expectedArchive)))
            server.start()

            val spec = ExtraCorePackSpec(
                kind = "mihomo",
                assetName = "locus-core-mihomo-arm64-v8a.so.xz",
                soName = "libextra_mihomo.so",
                compressedSha256 = sha256(expectedArchive),
                soSha256 = sha256(expectedSo),
                compressedBytes = expectedArchive.size.toLong(),
                soBytes = expectedSo.size.toLong(),
                releaseTag = "v1.0.19",
                url = server.url("/locus-core-mihomo-arm64-v8a.so.xz").toString(),
            )
            val manager = ExtraCoreManager(
                coresDir = dir,
                manifestProvider = { mapOf("mihomo" to spec) },
                unxz = { _, outPath ->
                    // Return wrong decompressed bytes on the second call to test post-unxz SHA-256 rejection.
                    File(outPath).writeBytes("CORRUPT-SO-OUTPUT".toByteArray())
                },
            )

            // 1. Compressed archive SHA-256 mismatch
            try {
                manager.download("mihomo")
                fail("expected compressed SHA-256 mismatch to fail")
            } catch (e: SecurityException) {
                assertTrue(e.message.orEmpty().contains("SHA-256"))
            }
            assertFalse(File(dir, spec.soName).exists())
            assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith(".tmp-") })

            // 2. Decompressed .so SHA-256 mismatch
            try {
                manager.download("mihomo")
                fail("expected decompressed .so SHA-256 mismatch to fail")
            } catch (e: SecurityException) {
                assertTrue(e.message.orEmpty().contains("SHA-256"))
            }
            assertFalse(File(dir, spec.soName).exists())
            assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith(".tmp-") })
            assertEquals(ExtraCoreInstallState.NOT_INSTALLED, manager.statuses.value.getValue("mihomo").state)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun oversizedDownloadIsRejectedBeforeDiskExhaustion() = runBlocking {
        val dir = tempDir()
        val server = MockWebServer()
        try {
            val cap = 1024L
            // 1. Declared Content-Length exceeds cap.
            server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(2048)))
            // 2. Chunked stream (no Content-Length) exceeds cap mid-stream.
            server.enqueue(MockResponse().setResponseCode(200).setChunkedBody("y".repeat(2048), 256))
            server.start()

            val spec = ExtraCorePackSpec(
                kind = "xray",
                assetName = "locus-core-xray-arm64-v8a.so.xz",
                soName = "libextra_xray.so",
                compressedSha256 = "0".repeat(64),
                soSha256 = "1".repeat(64),
                compressedBytes = 10L,
                soBytes = 20L,
                releaseTag = "v1.0.19",
                url = server.url("/huge.so.xz").toString(),
            )
            val manager = ExtraCoreManager(
                coresDir = dir,
                manifestProvider = { mapOf("xray" to spec) },
                unxz = { _, _ -> fail("unxz must not run for oversized download") },
                maxCompressedBytes = cap,
            )
            repeat(2) {
                try {
                    manager.download("xray")
                    fail("expected size limit rejection")
                } catch (e: IllegalStateException) {
                    assertTrue(e.message.orEmpty().contains("128 MiB"))
                }
                assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith(".tmp-") })
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun cancelAfterUnxzBeforeCommitAbortsWithoutInstalling() = runBlocking {
        val dir = tempDir()
        val server = MockWebServer()
        try {
            val rawSo = "ELF-CANCEL-AFTER-UNXZ-TEST-BYTES".toByteArray()
            val fakeArchive = "XZ:".toByteArray() + rawSo
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(fakeArchive)))
            server.start()

            val spec = ExtraCorePackSpec(
                kind = "xray",
                assetName = "locus-core-xray-arm64-v8a.so.xz",
                soName = "libextra_xray.so",
                compressedSha256 = sha256(fakeArchive),
                soSha256 = sha256(rawSo),
                compressedBytes = fakeArchive.size.toLong(),
                soBytes = rawSo.size.toLong(),
                releaseTag = "v1.0.19",
                url = server.url("/locus-core-xray-arm64-v8a.so.xz").toString(),
            )
            lateinit var manager: ExtraCoreManager
            manager = ExtraCoreManager(
                coresDir = dir,
                manifestProvider = { mapOf("xray" to spec) },
                unxz = { archivePath, outPath ->
                    val bytes = File(archivePath).readBytes()
                    File(outPath).writeBytes(bytes.copyOfRange("XZ:".length, bytes.size))
                    // Trigger cancel right after unxz completes, before hash check & atomic commit.
                    manager.cancelDownload("xray")
                },
            )

            try {
                manager.download("xray")
                fail("expected CancellationException when canceled after unxz")
            } catch (_: CancellationException) {
            }

            assertFalse("final .so must not be installed after cancel", File(dir, spec.soName).exists())
            assertFalse(manager.isInstalled("xray"))
            assertEquals(ExtraCoreInstallState.NOT_INSTALLED, manager.statuses.value.getValue("xray").state)
            assertTrue("temp files must be cleaned on cancel", dir.listFiles().orEmpty().none { it.name.startsWith(".tmp-") })
            assertFalse(manager.isDownloading("xray"))
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun concurrentDownloadsRejectLosersWithoutClearingWinnerRegistration() = runBlocking {
        val dir = tempDir()
        val server = MockWebServer()
        try {
            val rawSo = "ELF-CONCURRENT-WINNER-PAYLOAD-BYTES".toByteArray()
            val fakeArchive = "XZ:".toByteArray() + rawSo
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(fakeArchive)))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(fakeArchive)))
            server.start()

            val spec = ExtraCorePackSpec(
                kind = "mihomo",
                assetName = "locus-core-mihomo-arm64-v8a.so.xz",
                soName = "libextra_mihomo.so",
                compressedSha256 = sha256(fakeArchive),
                soSha256 = sha256(rawSo),
                compressedBytes = fakeArchive.size.toLong(),
                soBytes = rawSo.size.toLong(),
                releaseTag = "v1.0.19",
                url = server.url("/locus-core-mihomo-arm64-v8a.so.xz").toString(),
            )
            val enteredUnxz = CountDownLatch(1)
            val releaseWinner = CountDownLatch(1)
            val manager = ExtraCoreManager(
                coresDir = dir,
                manifestProvider = { mapOf("mihomo" to spec) },
                unxz = { archivePath, outPath ->
                    enteredUnxz.countDown()
                    assertTrue("timed out waiting to release winner", releaseWinner.await(5, TimeUnit.SECONDS))
                    val bytes = File(archivePath).readBytes()
                    File(outPath).writeBytes(bytes.copyOfRange("XZ:".length, bytes.size))
                },
            )

            val winner = async(Dispatchers.IO) { manager.download("mihomo") }
            assertTrue("winner did not reach unxz", enteredUnxz.await(5, TimeUnit.SECONDS))
            assertTrue(manager.isDownloading("mihomo"))

            // Competitor #2 must fail immediately without clearing winner's active registration.
            try {
                manager.download("mihomo")
                fail("expected second concurrent download to be rejected")
            } catch (e: IllegalStateException) {
                assertEquals("内核正在下载中", e.message)
            }
            assertTrue("winner registration must still be active after loser exits", manager.isDownloading("mihomo"))

            // Competitor #3 arriving after loser #2 exited must STILL be rejected and issue zero extra HTTP requests.
            try {
                manager.download("mihomo")
                fail("expected third download while winner still active to be rejected")
            } catch (e: IllegalStateException) {
                assertEquals("内核正在下载中", e.message)
            }
            assertFalse("delete must be refused while download is active", manager.delete("mihomo"))
            assertEquals("only the winner may hit the network", 1, server.requestCount)

            releaseWinner.countDown()
            val installed = winner.await()
            assertTrue(installed.isFile)
            assertTrue(ExtraCoreNative.isReadOnly0444(installed))
            assertFalse(manager.isDownloading("mihomo"))
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }
}
