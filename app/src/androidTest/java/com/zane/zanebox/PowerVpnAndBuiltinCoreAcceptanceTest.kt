package com.zane.zanebox

import android.net.VpnService
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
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
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class PowerVpnAndBuiltinCoreAcceptanceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val ins get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = ins.targetContext

    private fun shell(command: String): String =
        ins.uiAutomation.executeShellCommand(command).use { p ->
            FileInputStream(p.fileDescriptor).bufferedReader().use { it.readText() }
        }

    private fun waitFor(label: String, timeoutMs: Long = 30_000L, onTimeout: (() -> String)? = null, predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() > until) fail("超时: $label" + (onTimeout?.invoke()?.let { " | $it" } ?: ""))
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

    private fun bgCpuTicks(pid: String): Long {
        assertTrue(":bg 进程不存在", pid.isNotBlank())
        val stat = shell("cat /proc/$pid/stat").trim()
        val fields = stat.substringAfterLast(')').trim().split(Regex("\\s+"))
        return fields[11].toLong() + fields[12].toLong()
    }

    private data class ActiveVpnRecord(val iface: String, val raw: String)

    /** Parses individual NetworkAgentInfo header lines so NOT_VPN NetworkRequests can never cause a false match/miss. */
    private fun findConnectedVpnRecord(dumpsysConnectivity: String, expectedUid: Int? = null): ActiveVpnRecord? {
        val blocks = dumpsysConnectivity.split("NetworkAgentInfo{")
        val ifaceRegex = Regex("InterfaceName:\\s*(tun\\d+)")
        val vpnTransportRegex = Regex("Transports:[^\\]]*\\bVPN\\b")
        val niConnectedRegex = Regex("ni\\{VPN\\s+CONNECTED\\b")
        for (block in blocks.drop(1)) {
            val header = block.lineSequence().firstOrNull().orEmpty()
            val hasVpnTransport = vpnTransportRegex.containsMatchIn(header) && !header.contains("NOT_VPN")
            val isConnected = niConnectedRegex.containsMatchIn(header)
            val iface = ifaceRegex.find(header)?.groupValues?.get(1)
            val uidMatches = expectedUid == null || header.contains("OwnerUid: $expectedUid")
            if (hasVpnTransport && isConnected && !iface.isNullOrBlank() && uidMatches) {
                return ActiveVpnRecord(iface = iface, raw = header.take(600))
            }
        }
        return null
    }

    private fun findNonVpnDefaultInterface(dumpsysConnectivity: String): String? {
        val blocks = dumpsysConnectivity.split("NetworkAgentInfo{")
        val ifaceRegex = Regex("InterfaceName:\\s*([a-zA-Z0-9._-]+)")
        val niConnectedRegex = Regex("ni\\{[^}]*\\bCONNECTED\\b")
        for (block in blocks.drop(1)) {
            val header = block.lineSequence().firstOrNull().orEmpty()
            if (header.contains("NOT_VPN") && niConnectedRegex.containsMatchIn(header)) {
                val iface = ifaceRegex.find(header)?.groupValues?.get(1)
                if (!iface.isNullOrBlank()) return iface
            }
        }
        return null
    }

    private fun logLines(tag: String): List<String> = shell("logcat -d -s $tag").lines()

    private fun assertNoExtraCoreLaunched(label: String, amBefore: Set<String>) {
        val spawned = logLines("ActivityManager:I").filter {
            it !in amBefore && it.contains("Start proc") && (it.contains(":extraMain") || it.contains(":extraTest"))
        }
        assertTrue("$label 不应拉起外核进程: $spawned", spawned.isEmpty())
        assertTrue("$label :extraMain 不应存活", shell("pidof ${context.packageName}:extraMain").trim().isEmpty())
        assertTrue("$label :extraTest 不应存活", shell("pidof ${context.packageName}:extraTest").trim().isEmpty())
    }

    private fun probeViaFixture(urlStr: String): String {
        val conn = URL(urlStr).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            assertEquals("HTTP 响应应为 200 ($urlStr)", 200, conn.responseCode)
            conn.inputStream.bufferedReader().use { it.readText().trim() }
        } finally {
            conn.disconnect()
        }
    }

    private fun clashProxyJson(tag: String): JSONObject {
        val secret = File(context.noBackupFilesDir, "clash-api.secret").readText()
        val c = URL("http://127.0.0.1:9090/proxies/$tag").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            c.connectTimeout = 3000
            c.readTimeout = 3000
            c.setRequestProperty("Authorization", "Bearer $secret")
            JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    private fun clashProxyNow(tag: String): String = clashProxyJson(tag).optString("now")

    private fun probeHistoryCount(tag: String): Int =
        clashProxyJson(tag).optJSONArray("history")?.length() ?: 0

    private fun latestProbeTime(tag: String): String {
        val history = clashProxyJson(tag).optJSONArray("history") ?: return ""
        if (history.length() == 0) return ""
        return history.optJSONObject(history.length() - 1)?.optString("time").orEmpty()
    }

    private fun killBgAndWaitGone(): String {
        val oldPid = bgPid()
        if (oldPid.isNotBlank()) {
            val pidInt = oldPid.toIntOrNull()
            if (pidInt != null && pidInt > 0) {
                runCatching { android.os.Process.killProcess(pidInt) }
            }
            if (bgPid() == oldPid) {
                runCatching { shell("run-as ${context.packageName} kill -9 $oldPid") }
            }
            waitFor("old :bg ($oldPid) exited", 10_000L) { bgPid().isEmpty() }
        }
        return oldPid
    }

    private class LocalHttpServer(private val responseBody: String = "OK_PROBE") : AutoCloseable {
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
                        val bytes = responseBody.toByteArray(Charsets.UTF_8)
                        val out = s.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun url(path: String): String = "http://127.0.0.1:$port$path"

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            runCatching { thread.join(1000) }
        }
    }

    @Test
    fun legacyXrayColdStartFallsBackRunsMainAndTestWithoutExtraProcesses() {
        assertLegacyProxyCoreColdStart("xray")
    }

    @Test
    fun legacyMihomoColdStartFallsBackRunsMainAndTestWithoutExtraProcesses() {
        assertLegacyProxyCoreColdStart("mihomo")
    }

    private fun assertLegacyProxyCoreColdStart(legacyCore: String) {
        screenOn()
        runCatching { shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS") }
        val previousBgPid = killBgAndWaitGone()
        val amBefore = logLines("ActivityManager:I").toSet()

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

        val manifestServer = LocalHttpServer("404")
        val store = ZaneStore(context)
        val client = ServiceClient(context)
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            // Prepare legacy config & manifest URL strictly BEFORE cold-launching MainActivity.
            val legacyData = AppData(
                nodes = listOf(
                    Node(801, 801, "Fixture SOCKS A", """{"type":"socks","server":"10.0.2.2","server_port":19081}"""),
                ),
                groups = listOf(Group(801, "Legacy Group")),
                settings = mapOf(
                    "proxyCore" to legacyCore,
                    "coreManifestUrl" to manifestServer.url("/cores-manifest.json"),
                    "selectedNodeId" to "801",
                    "selectedGroupId" to "801",
                    "serviceMode" to "proxy",
                    "sniff" to "false",
                    "dnsRemote" to "local",
                    "dnsDirect" to "local",
                    "testUrl" to "http://203.0.113.9:19080/test",
                    "testTimeout" to "4000",
                    "rulesUpdateInterval" to "off",
                ),
            )
            store.replace(legacyData)
            assertEquals(
                "持久化 proxyCore 回读必须匹配 $legacyCore",
                legacyCore,
                store.reload().settings["proxyCore"],
            )

            // Cold launch MainActivity after legacy config is persisted and old :bg is stopped.
            scenario = ActivityScenario.launch(MainActivity::class.java)
            compose.waitUntil(15_000L) {
                runCatching { compose.onAllNodesWithTag("home_header").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            }
            // Wait past the old 3.5s delayed foreground manifest check.
            Thread.sleep(4_200L)
            assertTrue("冷启动与前台不应请求 cores-manifest.json: ${manifestServer.requestedPaths}", manifestServer.requestedPaths.isEmpty())

            // Verify home UI hides core switcher and update banner
            compose.onNodeWithTag("core_switcher").assertDoesNotExist()
            compose.onNodeWithTag("home_core_update_banner").assertDoesNotExist()

            // Navigate to Settings -> General and verify multi-core UI and update banner are hidden
            compose.waitUntil(10_000L) {
                runCatching { compose.onAllNodesWithTag("tab_2").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            }
            compose.onNodeWithTag("tab_2").performClick()
            compose.waitUntil(5_000L) {
                runCatching { compose.onAllNodesWithTag("settings_general").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            }
            compose.onNodeWithTag("settings_core_update_banner").assertDoesNotExist()
            compose.onNodeWithTag("settings_general").performClick()
            compose.waitUntil(5_000L) {
                runCatching { compose.onAllNodesWithTag("setting_serviceMode").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            }
            compose.onNodeWithTag("setting_proxyCore").assertDoesNotExist()
            compose.onNodeWithTag("setting_extraCoreMirrorUrl").assertDoesNotExist()
            compose.onNodeWithTag("managed_core_row_sing-box").assertDoesNotExist()

            // Connect to a fresh :bg process and verify coreInfo forces BUILTIN & cleans legacy sing-box slots.
            client.connect()
            waitFor("fresh :bg spawned for proxyCore=$legacyCore", 15_000L) { bgPid().isNotBlank() }
            val freshBgPid = bgPid()
            assertTrue(
                "冷启动必须拉起全新 :bg 进程 ($legacyCore): prev=$previousBgPid fresh=$freshBgPid",
                previousBgPid.isEmpty() || freshBgPid != previousBgPid,
            )

            client.queryCoreInfo()
            waitFor("coreInfo 返回 BUILTIN ($legacyCore)") { client.coreInfo.value.isNotBlank() }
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

            // Actually start main core AND run real latency test (assert status==3 && ping>0).
            val prevGen = client.snapshot.value.generation
            client.start()
            waitFor("start under legacy proxyCore=$legacyCore", 25_000L) {
                if (client.snapshot.value.state == 4) fail("启动失败 ($legacyCore): ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > prevGen
            }
            client.testNodes(listOf(801L))
            waitFor("latency test succeeds under legacy proxyCore=$legacyCore", 20_000L) {
                val n = store.reload().nodes.firstOrNull { it.id == 801L }
                n != null && n.status == 3 && n.ping > 0
            }
            val measured = store.reload().nodes.first { it.id == 801L }
            android.util.Log.i(
                "PowerVpnAcceptance",
                "legacy proxyCore=$legacyCore cold-start prevBgPid=${previousBgPid.ifEmpty { "none" }} freshBgPid=$freshBgPid source=${info.optString("source")} status=${measured.status} ping=${measured.ping}ms",
            )
            assertNoExtraCoreLaunched("proxyCore=$legacyCore", amBefore)
            client.stop()
            waitFor("stop after legacy proxyCore=$legacyCore") { client.snapshot.value.state !in 1..3 }

            assertFalse(CoreFeatureFlags.MULTI_CORE_UI_ENABLED)
            assertFalse(CoreFeatureFlags.CORE_UPDATE_ENABLED)
        } finally {
            runCatching { client.stop() }
            client.close()
            runCatching { scenario?.close() }
            manifestServer.close()
            store.close()
        }
    }

    @Test
    fun vpnModeBindsRealTunInterfaceAndStaysLowCpuFor32sScreenOffThenPassesTraffic() {
        screenOn()
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        assertTrue("VPN 权限未就绪", VpnService.prepare(context) == null)
        val amBefore = logLines("ActivityManager:I").toSet()

        val baseSettings = com.zane.zanebox.config.builtinSmartRuleFiles.keys.associate { "smart.$it.target" to "off" } + mapOf(
            "serviceMode" to "vpn",
            "proxyCore" to "mihomo",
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
                Node(901, 901, "VPN SOCKS A Fixture", """{"type":"socks","server":"10.0.2.2","server_port":19081}"""),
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
            val runtimeBefore = logLines("LinksRuntime:I").toSet()
            store.replace(data)
            val prevGen = client.snapshot.value.generation
            client.start()
            waitFor("vpn connected", 30_000L) {
                if (client.snapshot.value.state == 4) fail("VPN 启动失败: ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > prevGen
            }

            // Require a single NetworkAgentInfo block owned by our UID with Transports: WIFI|VPN, !NOT_VPN, CONNECTED, tunN,
            // AND a real non-null non-tunN underlying physical interface.
            val myUid = context.applicationInfo.uid
            var activeVpn: ActiveVpnRecord? = null
            var underlyingIface: String? = null
            var lastDiag = ""
            waitFor("真实 VPN tun 接口绑定与非 null 非自身物理出口", 15_000L, onTimeout = { "lastDiag=$lastDiag" }) {
                val dump = shell("dumpsys connectivity")
                val found = findConnectedVpnRecord(dump, expectedUid = myUid)
                val physical = findNonVpnDefaultInterface(dump)
                if (found != null && !physical.isNullOrBlank() && physical != found.iface && !physical.startsWith("tun")) {
                    activeVpn = found
                    underlyingIface = physical
                    true
                } else {
                    lastDiag = "found=${found?.iface} physical=$physical"
                    false
                }
            }
            val vpnRec = activeVpn!!
            val physIface = underlyingIface!!
            assertTrue("物理出口不应为空或 tun: $physIface", physIface.isNotBlank() && !physIface.startsWith("tun"))
            android.util.Log.i("PowerVpnAcceptance", "verified real vpn iface=${vpnRec.iface} underlying=$physIface info=${vpnRec.raw}")

            assertNoExtraCoreLaunched("vpn proxyCore=mihomo", amBefore)

            // Non-loopback traffic MUST traverse tun0 -> sing-box -> SOCKS5 10.0.2.2:19081 -> EXIT_A fixture.
            val beforeBody = probeViaFixture("http://203.0.113.9:19080/vpn-before-sleep")
            assertEquals("EXIT_A", beforeBody)

            // 32-second screen-off long window soak on real VPN with strict same-PID check.
            screenOff()
            waitFor("VPN 熄屏进入 idle=true", 10_000L) {
                logLines("LinksRuntime:I").any { it !in runtimeBefore && it.contains("idle=true") }
            }
            Thread.sleep(3_000L)
            val pidBefore = bgPid()
            val ticksBefore = bgCpuTicks(pidBefore)
            Thread.sleep(32_000L)
            val pidAfter = bgPid()
            val ticksAfter = bgCpuTicks(pidAfter)
            assertEquals(":bg PID 在 32s 熄屏窗口内不应重启", pidBefore, pidAfter)
            val ticksDelta = ticksAfter - ticksBefore
            android.util.Log.i("PowerVpnAcceptance", "vpn ${vpnRec.iface} underlying=$physIface screen-off 32s pid=$pidBefore bgCpuTicksDelta=$ticksDelta")
            assertTrue("CPU ticks 增量不应为负: $ticksDelta", ticksDelta >= 0L)
            assertTrue("VPN 熄屏 32s CPU 异常偏高: ticksDelta=$ticksDelta", ticksDelta < 400L)

            // Wake screen, verify VPN stays connected AND non-loopback HTTP request traverses tun0 to EXIT_A.
            screenOn()
            Thread.sleep(1_500L)
            assertEquals(2, client.snapshot.value.state)
            val vpnAfterWake = findConnectedVpnRecord(shell("dumpsys connectivity"), expectedUid = myUid)
            assertTrue("亮屏后真实 VPN tun 接口应保持连接", vpnAfterWake != null && vpnAfterWake.iface == vpnRec.iface)
            val afterBody = probeViaFixture("http://203.0.113.9:19080/vpn-after-wake")
            assertEquals("EXIT_A", afterBody)
            android.util.Log.i("PowerVpnAcceptance", "vpn ${vpnRec.iface} non-loopback traffic PASS before=$beforeBody after=$afterBody")
        } finally {
            screenOn()
            client.stop()
            runCatching { waitFor("stop after vpn", 10_000L) { client.snapshot.value.state !in 1..3 } }
            client.close()
            store.close()
        }
    }

    @Test
    fun wireGuardMixedUrlTestEntersDevicePauseOnScreenOffAndResumesOnWake() {
        screenOn()
        val mixedSettings = com.zane.zanebox.config.builtinSmartRuleFiles.keys.associate { "smart.$it.target" to "off" } + mapOf(
            "serviceMode" to "proxy",
            "selectedNodeId" to "951",
            "selectedGroupId" to "951",
            "homeAutoSelect" to "true",
            "sniff" to "false",
            "dnsRemote" to "local",
            "dnsDirect" to "local",
            "clashApi" to "true",
            "statsEnabled" to "false",
            "rulesUpdateInterval" to "off",
            "autoTestPowerMode" to "normal",
            "testUrl" to "http://203.0.113.9:19080/test",
            "testTimeout" to "2000",
            "urlTestInterval" to "4s",
            "urlTestTolerance" to "50",
        )
        val wgOutbound = """{"type":"wireguard","address":["10.0.0.2/32"],"private_key":"aW52YWxpZHRlc3RrZXkxMjM0NTY3ODkwMTIzNDU2Nzg=","peers":[{"address":"203.0.113.10","port":51820,"public_key":"bW9ja3B1YmxpY2tleTEyMzQ1Njc4OTAxMjM0NTY3ODk=","allowed_ips":["0.0.0.0/0"]}]}"""
        val data = AppData(
            nodes = listOf(
                Node(951, 951, "SOCKS A", """{"type":"socks","server":"10.0.2.2","server_port":19081}"""),
                Node(952, 951, "WG Endpoint", wgOutbound),
            ),
            groups = listOf(Group(951, "Mixed WG Group")),
            settings = mixedSettings,
        )
        val store = ZaneStore(context)
        val client = ServiceClient(context)
        client.connect()
        try {
            client.stop()
            waitFor("stop before wg mixed") { client.snapshot.value.state !in 1..3 }
            val runtimeBefore = logLines("LinksRuntime:I").toSet()
            store.replace(data)
            val prevGen = client.snapshot.value.generation
            client.start()
            waitFor("wg mixed connected", 25_000L) {
                if (client.snapshot.value.state == 4) fail("WG 混合组启动失败: ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > prevGen
            }
            waitFor("WG 混合 urltest 亮屏初始选择 SOCKS A", 15_000L) {
                clashProxyNow("home-auto") == "node-951"
            }
            val groupMembers = clashProxyJson("home-auto").optJSONArray("all")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }
            }.orEmpty()
            assertTrue("混合组应包含 SOCKS A (node-951): $groupMembers", groupMembers.contains("node-951"))
            assertTrue("混合组应包含 WireGuard 出站 (node-952): $groupMembers", groupMembers.contains("node-952"))
            waitFor("WG 混合 urltest 亮屏阶段应产生真实探测", 15_000L) {
                probeHistoryCount("node-951") > 0 && latestProbeTime("node-951").isNotBlank()
            }
            val screenOnCount = probeHistoryCount("node-951")
            val screenOnTime = latestProbeTime("node-951")
            assertTrue("亮屏阶段探测计数应 > 0: $screenOnCount", screenOnCount > 0)

            screenOff()
            waitFor("WG 混合 urltest 熄屏应进入 idle=true", 15_000L) {
                logLines("LinksRuntime:I").any { it !in runtimeBefore && it.contains("idle=true") }
            }
            // Allow any in-flight screen-on probe to settle before measuring the stable screen-off window.
            Thread.sleep(600L)
            val offStartCount = probeHistoryCount("node-951")
            val offStartTime = latestProbeTime("node-951")
            val pidBefore = bgPid()
            val ticksBefore = bgCpuTicks(pidBefore)
            // 10s = 2.5x urlTestInterval (4s) screen-off soak
            Thread.sleep(10_000L)
            val offEndCount = probeHistoryCount("node-951")
            val offEndTime = latestProbeTime("node-951")
            val pidAfter = bgPid()
            val ticksDelta = bgCpuTicks(pidAfter) - ticksBefore
            assertEquals(pidBefore, pidAfter)
            assertTrue("WG 混合组熄屏 10s CPU 应保持低位: delta=$ticksDelta", ticksDelta in 0L..150L)
            assertEquals("熄屏期间混合组不应错误切换", "node-951", clashProxyNow("home-auto"))
            assertEquals("稳定熄屏窗口内不应产生新增探测计数", offStartCount, offEndCount)
            assertEquals("稳定熄屏窗口内最新探测时间戳不应变化", offStartTime, offEndTime)

            val wakeBefore = logLines("LinksRuntime:I").toSet()
            screenOn()
            waitFor("WG 混合组亮屏应恢复 idle=false", 15_000L) {
                logLines("LinksRuntime:I").any { it !in wakeBefore && it.contains("idle=false") }
            }
            waitFor("WG 混合组唤醒后应产生新增 urltest 探测", 15_000L) {
                val t = latestProbeTime("node-951")
                t.isNotBlank() && t != offEndTime
            }
            val wakeCount = probeHistoryCount("node-951")
            val wakeTime = latestProbeTime("node-951")
            android.util.Log.i(
                "PowerVpnAcceptance",
                "wg mixed urltest (4s interval) members=$groupMembers screenOn=($screenOnCount,$screenOnTime) offStart=($offStartCount,$offStartTime) offEnd=($offEndCount,$offEndTime) wake=($wakeCount,$wakeTime) pid=$pidBefore bgCpuTicksDelta=$ticksDelta",
            )
        } finally {
            screenOn()
            client.stop()
            runCatching { waitFor("stop after wg mixed", 10_000L) { client.snapshot.value.state !in 1..3 } }
            client.close()
            store.close()
        }
    }
}
