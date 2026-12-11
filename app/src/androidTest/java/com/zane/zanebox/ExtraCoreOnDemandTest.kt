package com.zane.zanebox

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.core.ExtraCoreClient
import com.zane.zanebox.core.ExtraCoreManager
import com.zane.zanebox.core.ExtraCoreManifest
import com.zane.zanebox.core.ExtraCoreNative
import com.zane.zanebox.core.ExtraCoreTestService
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * Android 15 (API 35) instrumentation test for on-demand dynamic code loading of `libextra_xray.so`
 * and `libextra_mihomo.so` (0444 read-only enforcement, SHA-256 verification, and isolated process load).
 */
@RunWith(AndroidJUnit4::class)
class ExtraCoreOnDemandTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun manifestLoadsAndMissingOrWritableCoreFailsClosedWithoutCrashing() {
        val manifest = ExtraCoreManifest.load(context)
        assertEquals(setOf("xray", "mihomo"), manifest.keys)

        val manager = ExtraCoreManager(context)
        val xraySpec = manifest.getValue("xray")
        val coresDir = ExtraCoreManager.coresDir(context)
        val target = File(coresDir, xraySpec.soName)

        // Ensure clean state when missing.
        manager.delete("xray")
        assertFalse(target.exists())
        assertNotNull("missing core must fail verifyCoreReady", ExtraCoreNative.verifyCoreReady(context, "xray"))
        assertEquals("", ExtraCoreNative.version(context, "xray"))
        assertTrue(ExtraCoreNative.validate(context, "xray", "{}").isNotBlank())

        // Writable file must be rejected before System.load (Android 14/15 Safer Dynamic Code Loading).
        coresDir.mkdirs()
        target.writeBytes("not-a-valid-elf".toByteArray())
        target.setWritable(true, true)
        try {
            val err = ExtraCoreNative.verifyCoreReady(context, "xray")
            assertNotNull(err)
            assertTrue("expected read-only rejection, got: $err", err!!.contains("只读"))
            assertEquals("", ExtraCoreNative.version(context, "xray"))
        } finally {
            target.delete()
        }
    }

    @Test
    fun stagedPacksInstallAs0444AndLoadInIsolatedProcessOnAndroid15() = runBlocking {
        val manifest = ExtraCoreManifest.load(context)
        val stageDirs = listOfNotNull(
            context.getExternalFilesDir("extra-core-packs"),
            File("/data/local/tmp/locus-extra-packs"),
        )
        val manager = ExtraCoreManager(context)

        val available = listOf("xray", "mihomo").mapNotNull { kind ->
            val spec = manifest.getValue(kind)
            val stagedXz = stageDirs.map { File(it, spec.assetName) }.firstOrNull { it.isFile }
            stagedXz?.let { Triple(kind, spec, it) }
        }
        Assume.assumeTrue(
            "未检测到预置测试内核包（请先推送 locus-core-{xray,mihomo}-arm64-v8a.so.xz 到 /data/local/tmp/locus-extra-packs）",
            available.isNotEmpty(),
        )

        val testedKinds = mutableListOf<String>()
        for ((kind, spec, stagedXz) in available) {
            val server = ServerSocket(0)
            val exec = Executors.newSingleThreadExecutor()
            try {
                val port = server.localPort
                exec.execute {
                    runCatching {
                        server.accept().use { sock ->
                            val req = sock.getInputStream().bufferedReader().readLine().orEmpty()
                            val body = stagedXz.readBytes()
                            val header = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Length: ${body.size}\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                            if (req.contains(spec.assetName)) {
                                sock.getOutputStream().write(header.toByteArray())
                                sock.getOutputStream().write(body)
                                sock.getOutputStream().flush()
                            }
                        }
                    }
                }

                val installed = manager.download(kind, mirrorUrl = "http://127.0.0.1:$port")
                assertTrue(installed.isFile)
                assertTrue("installed $kind must be 0444 read-only", ExtraCoreNative.isReadOnly0444(installed))
                assertNull(ExtraCoreNative.verifyCoreReady(context, kind))

                ExtraCoreClient(context, ExtraCoreTestService::class.java).use { client ->
                    val ver = client.version(kind)
                    if (kind == "xray") {
                        assertEquals("26.11.9", ver)
                        val validCfg = """{"dnsServer":"127.0.0.1:1053","coreConfig":{"log":{"loglevel":"warning"},"inbounds":[{"tag":"socks-in","listen":"127.0.0.1","port":10808,"protocol":"socks","settings":{"udp":true,"ip":"127.0.0.1"}}],"outbounds":[{"tag":"direct","protocol":"freedom"}]}}"""
                        client.validate("xray", validCfg)
                    } else {
                        assertEquals("v1.19.34", ver)
                        val validCfg = """{"dnsServer":"127.0.0.1:1053","coreConfig":{"mode":"global","log-level":"warning","listeners":[{"name":"socks-in","type":"socks","port":10809,"listen":"127.0.0.1","udp":true,"proxy":"DIRECT"}]}}"""
                        client.validate("mihomo", validCfg)
                    }
                }
                testedKinds.add(kind)
            } finally {
                runCatching { server.close() }
                exec.shutdownNow()
                manager.delete(kind)
            }
        }
        assertTrue("至少应完成 1 个预置内核的动态加载验证", testedKinds.isNotEmpty())
    }
}
