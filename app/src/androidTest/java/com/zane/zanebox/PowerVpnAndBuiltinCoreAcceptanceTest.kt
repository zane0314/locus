package com.zane.zanebox

import android.net.VpnService
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.core.CoreFeatureFlags
import com.zane.zanebox.core.ExtraCoreManager
import com.zane.zanebox.data.AppData
import com.zane.zanebox.data.Group
import com.zane.zanebox.data.Node
import com.zane.zanebox.data.ZaneStore
import com.zane.zanebox.runtime.SamplingPolicy
import com.zane.zanebox.runtime.ServiceClient
import com.zane.zanebox.ui.AppViewModel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class PowerVpnAndBuiltinCoreAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val ins get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = ins.targetContext
    private val vm get() = ViewModelProvider(compose.activity)[AppViewModel::class.java]

    private fun shell(command: String): String =
        ins.uiAutomation.executeShellCommand(command).use { p ->
            FileInputStream(p.fileDescriptor).bufferedReader().use { it.readText() }
        }

    private fun waitFor(label: String, timeoutMs: Long = 30_000L, predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() > until) fail("超时: $label")
            Thread.sleep(150)
        }
    }

    private fun screenOn() {
        shell("input keyevent 224")
        shell("wm dismiss-keyguard")
        waitFor("screen interactive=true", 10_000L) {
            context.getSystemService(android.os.PowerManager::class.java).isInteractive
        }
    }

    private fun screenOff() {
        shell("input keyevent 223")
        waitFor("screen interactive=false", 10_000L) {
            !context.getSystemService(android.os.PowerManager::class.java).isInteractive
        }
    }

    private fun bgPid(): String =
        shell("pidof ${context.packageName}:bg").trim().split(Regex("\\s+")).firstOrNull().orEmpty()

    private fun bgCpuTicks(): Long {
        val pid = bgPid()
        assertTrue(":bg 进程不存在", pid.isNotBlank())
        val stat = shell("cat /proc/$pid/stat").trim()
        val fields = stat.substringAfterLast(')').trim().split(Regex("\\s+"))
        return fields[11].toLong() + fields[12].toLong()
    }

    private class LocalManifestServer : AutoCloseable {
        val requestedPaths = CopyOnWriteArrayList<String>()
        private val running = AtomicBoolean(true)
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort

        private val thread = Thread {
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Throwable) {
                    break
                }
                runCatching {
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        val firstLine = reader.readLine().orEmpty()
                        requestedPaths.add(firstLine.split(' ').getOrNull(1).orEmpty())
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                        }
                        val out = s.getOutputStream()
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun manifestUrl(): String = "http://127.0.0.1:$port/cores-manifest.json"

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(1000) }
        }
    }

    @Test
    fun legacyProxyCoreFallsBackCleansSlotsHidesUiAndSkipsManifest() {
        screenOn()
        val coresDir = ExtraCoreManager.coresDir(context).apply { mkdirs() }
        val legacySbDir = File(coresDir, "sing-box/slot_a").apply { mkdirs() }
        File(legacySbDir, "liblocus_singbox.so").writeText("legacy-sb")
        val legacySbState = File(coresDir, "sing-box-state.json").apply { writeText("{}") }
        val stagingDir = File(coresDir, ".staging").apply { mkdirs() }
        val legacyStage = File(stagingDir, "sing-box-0123456789ab.so.xz").apply { writeText("legacy-xz") }
        val keptXrayStage = File(stagingDir, "xray-0123456789ab.so.xz").apply { writeText("keep-xray-xz") }
        val keptXrayDir = File(coresDir, "xray/slot_a").apply { mkdirs() }
        val keptXraySo = File(keptXrayDir, "libextra_xray.so").apply { writeText("keep-xray") }
        val keptMihomoDir = File(coresDir, "mihomo").apply { mkdirs() }
        val keptMihomoSo = File(keptMihomoDir, "libextra_mihomo.so").apply { writeText("keep-mihomo") }

        val server = LocalManifestServer()
        val store = ZaneStore(context)
        val client = ServiceClient(context)
        try {
            val legacyData = AppData(
                nodes = listOf(
                    Node(801, 801, "Direct Node", """{"type":"direct"}"""),
                ),
                groups = listOf(Group(801, "Legacy Group")),
                settings = mapOf(
                    "proxyCore" to "xray",
                    "coreManifestUrl" to server.manifestUrl(),
                    "selectedNodeId" to "801",
                    "selectedGroupId" to "801",
                    "serviceMode" to "proxy",
                ),
            )
            store.replace(legacyData)

            // Ensure notification permission is granted so system dialog doesn't obscure Compose.
            runCatching { shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS") }
            // Trigger foreground check and assert zero requests to cores-manifest.json
            compose.waitUntil(15_000L) {
                runCatching { compose.onAllNodesWithTag("home_header").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            }
            compose.runOnUiThread { vm.onForeground() }
            Thread.sleep(4_200L)
            assertTrue("不应请求 cores-manifest.json: ${server.requestedPaths}", server.requestedPaths.isEmpty())

            // Verify home UI hides core switcher and update banner
            compose.onNodeWithTag("core_switcher").assertDoesNotExist()
            compose.onNodeWithTag("home_core_update_banner").assertDoesNotExist()

            // Navigate to Settings -> General and verify multi-core UI and update banner are hidden
            compose.waitUntil(10_000L) {
                compose.onAllNodesWithTag("tab_2").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("tab_2").performClick()
            compose.waitUntil(5_000L) {
                compose.onAllNodesWithTag("settings_general").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("settings_core_update_banner").assertDoesNotExist()
            compose.onNodeWithTag("settings_general").performClick()
            compose.waitUntil(5_000L) {
                compose.onAllNodesWithTag("setting_serviceMode").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("setting_proxyCore").assertDoesNotExist()
            compose.onNodeWithTag("setting_extraCoreMirrorUrl").assertDoesNotExist()
            compose.onNodeWithTag("managed_core_row_sing-box").assertDoesNotExist()

            // Query :bg coreInfo: must force-clean legacy sing-box slots and load BUILTIN liblocus_singbox.so
            client.connect()
            client.queryCoreInfo()
            waitFor("coreInfo 返回 BUILTIN") {
                client.coreInfo.value.isNotBlank()
            }
            val info = JSONObject(client.coreInfo.value)
            assertEquals("BUILTIN", info.optString("source"))
            assertEquals("", info.optString("slot"))
            assertTrue("内置 sing-box 版本不应为空", info.optString("version").isNotBlank())

            assertFalse(File(coresDir, "sing-box").exists())
            assertFalse(legacySbState.exists())
            assertFalse(legacyStage.exists())
            assertTrue(keptXrayStage.exists())
            assertTrue(keptXraySo.exists())
            assertTrue(keptMihomoSo.exists())

            // Ensure no :extraMain / :extraTest process was spawned for legacy proxyCore=xray
            assertTrue(shell("pidof ${context.packageName}:extraMain").trim().isEmpty())
            assertTrue(shell("pidof ${context.packageName}:extraTest").trim().isEmpty())
            assertFalse(CoreFeatureFlags.MULTI_CORE_UI_ENABLED)
            assertFalse(CoreFeatureFlags.CORE_UPDATE_ENABLED)
        } finally {
            server.close()
            client.close()
            store.close()
        }
    }

    @Test
    fun vpnModeStartsTun0AndStaysLowCpuFor30sScreenOffThenRecovers() {
        screenOn()
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        assertTrue("VPN 权限未就绪", VpnService.prepare(context) == null)

        val baseSettings = com.zane.zanebox.config.builtinSmartRuleFiles.keys.associate { "smart.$it.target" to "off" } + mapOf(
            "serviceMode" to "vpn",
            "proxyCore" to "mihomo", // Legacy setting must still fall back to builtin sing-box
            "selectedNodeId" to "901",
            "selectedGroupId" to "901",
            "homeAutoSelect" to "false",
            "tunStack" to "mixed",
            "mtu" to "9000",
            "sniff" to "false",
            "dnsRemote" to "local",
            "dnsDirect" to "local",
            "clashApi" to "false",
            "statsEnabled" to "false",
            "rulesUpdateInterval" to "off",
            "autoTestPowerMode" to "normal",
            "urlTestInterval" to "5m",
            "urlTestTolerance" to "50",
        )
        val data = AppData(
            nodes = listOf(
                Node(901, 901, "VPN Direct Fixture", """{"type":"direct"}"""),
            ),
            groups = listOf(Group(901, "VPN Fixture")),
            settings = baseSettings,
        )

        val store = ZaneStore(context)
        val client = ServiceClient(context)
        client.connect()
        try {
            client.stop()
            waitFor("stop before vpn") { client.snapshot.value.state !in 1..3 }
            store.replace(data)
            val prevGen = client.snapshot.value.generation
            client.start()
            waitFor("vpn connected", 30_000L) {
                if (client.snapshot.value.state == 4) fail("VPN 启动失败: ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > prevGen
            }

            // Confirm tun interface exists and is UP in Android network namespace
            val tunRegex = Regex("\\btun\\d+:")
            var matchedTun = ""
            waitFor("tun 接口 UP", 10_000L) {
                val links = shell("ip link show")
                val conn = shell("dumpsys connectivity")
                val line = links.lineSequence().firstOrNull { tunRegex.containsMatchIn(it) }.orEmpty()
                if (line.isNotBlank() && line.contains("UP")) {
                    matchedTun = line.trim()
                    true
                } else if (Regex("VPN|tun\\d+", RegexOption.IGNORE_CASE).containsMatchIn(conn) && conn.contains("CONNECTED")) {
                    matchedTun = "connectivity:VPN_CONNECTED"
                    true
                } else {
                    false
                }
            }
            android.util.Log.i("PowerVpnAcceptance", "verified active vpn interface: $matchedTun")

            // Confirm no :extraMain / :extraTest spawned despite proxyCore=mihomo
            assertTrue(shell("pidof ${context.packageName}:extraMain").trim().isEmpty())
            assertTrue(shell("pidof ${context.packageName}:extraTest").trim().isEmpty())

            // 32-second screen-off long window soak on real VPN (tun0)
            screenOff()
            Thread.sleep(3_000L)
            val ticksBefore = bgCpuTicks()
            Thread.sleep(32_000L)
            val ticksDelta = bgCpuTicks() - ticksBefore
            android.util.Log.i("PowerVpnAcceptance", "vpn tun0 screen-off 32s bgCpuTicksDelta=$ticksDelta")
            // Guard against loopback/spin storm (32s at 100% single core would be ~3200 ticks).
            assertTrue("VPN 熄屏 32s CPU 异常偏高: ticksDelta=$ticksDelta", ticksDelta < 400L)

            // Restore screen and verify service stays cleanly CONNECTED
            screenOn()
            Thread.sleep(1_500L)
            assertEquals(2, client.snapshot.value.state)
            val linksAfter = shell("ip link show")
            val connAfter = shell("dumpsys connectivity")
            assertTrue("亮屏后 tun 接口应保持存在", tunRegex.containsMatchIn(linksAfter) || (connAfter.contains("VPN") && connAfter.contains("CONNECTED")))
        } finally {
            screenOn()
            client.stop()
            runCatching { waitFor("stop after vpn", 10_000L) { client.snapshot.value.state !in 1..3 } }
            client.close()
            store.close()
        }
    }

    @Test
    fun wireGuardMixedUrlTestAndScreenOffSubscriptionGates() {
        val mixedConfig = """
            {
              "outbounds": [
                {"type":"urltest","tag":"proxy","outbounds":["wg-ep","node-1"]},
                {"type":"direct","tag":"node-1"}
              ],
              "endpoints": [
                {"type":"wireguard","tag":"wg-ep","address":["10.0.0.2/32"]}
              ],
              "route": {"final":"proxy"}
            }
        """.trimIndent()
        val hasWg = SamplingPolicy.hasActiveWireGuard(mixedConfig, JSONObject())
        assertTrue(hasWg)
        // Even with WG in an active urltest group, screen-off DevicePause must remain enabled.
        assertTrue(SamplingPolicy.pauseCore(deviceIdle = true, interactive = false, subscriptionBusy = false, activeWireGuard = hasWg))
        assertTrue(SamplingPolicy.pauseCore(deviceIdle = false, interactive = false, subscriptionBusy = false, activeWireGuard = hasWg))
        assertFalse(SamplingPolicy.pauseCore(deviceIdle = false, interactive = true, subscriptionBusy = false, activeWireGuard = hasWg))

        // Screen-off background auto-test / network recovery / subscription measurement gates
        assertFalse(SamplingPolicy.allowBackgroundAutoTest(interactive = false, deviceIdle = false))
        assertFalse(SamplingPolicy.allowBackgroundAutoTest(interactive = true, deviceIdle = true))
        assertFalse(SamplingPolicy.shouldMeasureSubscriptionImmediately(interactive = false, deviceIdle = false))
        assertFalse(SamplingPolicy.shouldContinueTestBatch(pauseOnScreenOff = true, interactive = false, deviceIdle = false))
        // Manual test keeps running on screen-off
        assertTrue(SamplingPolicy.shouldContinueTestBatch(pauseOnScreenOff = false, interactive = false, deviceIdle = false))
        // Screen-off WakeLock budget capped at 60s instead of 8m
        assertEquals(60_000L, SamplingPolicy.subscriptionApplyWakeLockTimeoutMs(interactive = false, deviceIdle = false))
        assertEquals(8 * 60_000L, SamplingPolicy.subscriptionApplyWakeLockTimeoutMs(interactive = true, deviceIdle = false))
    }
}
