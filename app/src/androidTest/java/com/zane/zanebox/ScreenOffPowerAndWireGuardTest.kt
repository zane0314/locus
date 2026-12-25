package com.zane.zanebox

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.data.*
import com.zane.zanebox.runtime.ServiceClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

@RunWith(AndroidJUnit4::class)
class ScreenOffPowerAndWireGuardTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val context = ins.targetContext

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

    private fun exit(): String {
        val c = URL("http://203.0.113.9:19080/probe").openConnection(
            Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 2080))
        ) as HttpURLConnection
        return try {
            c.connectTimeout = 4000
            c.readTimeout = 4000
            c.inputStream.bufferedReader().use { it.readText().trim() }
        } finally {
            c.disconnect()
        }
    }

    private fun setFixtureDelay(aMs: Int, bMs: Int) {
        val c = URL("http://10.0.2.2:19080/fixture-delay?a=$aMs&b=$bMs").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            c.connectTimeout = 3000
            c.readTimeout = 3000
            c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun clashProxyNow(tag: String): String {
        val secret = File(context.noBackupFilesDir, "clash-api.secret").readText()
        val c = URL("http://127.0.0.1:9090/proxies/$tag").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            c.connectTimeout = 3000
            c.readTimeout = 3000
            c.setRequestProperty("Authorization", "Bearer $secret")
            JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("now")
        } finally {
            c.disconnect()
        }
    }

    private fun pendingAutoTestAlarms(): List<String> {
        val dump = shell("dumpsys alarm")
        val pendingSection = dump
            .substringAfter("Pending alarm batches:", dump)
            .substringBefore("Past-due non-wakeup alarms:")
            .substringBefore("Broadcast ref count:")
            .substringBefore("Alarm Stats:")
        return pendingSection.lineSequence()
            .filter { it.contains("${context.packageName}.AUTO_TEST") }
            .toList()
    }

    private fun bgCpuTicks(): Long {
        val pid = shell("pidof ${context.packageName}:bg").trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        assertTrue(":bg 进程不存在", pid.isNotBlank())
        val stat = shell("cat /proc/$pid/stat").trim()
        val fields = stat.substringAfterLast(')').trim().split(Regex("\\s+"))
        return fields[11].toLong() + fields[12].toLong()
    }

    @Test
    fun screenOffPausesAutoAndFixedTestsAndScreenOnResumes() {
        screenOn()
        val baseSettings = com.zane.zanebox.config.builtinSmartRuleFiles.keys.associate { "smart.$it.target" to "off" } + mapOf(
            "serviceMode" to "proxy",
            "selectedNodeId" to "701",
            "selectedGroupId" to "701",
            "homeAutoSelect" to "false",
            "appLanguage" to "zh-CN",
            "smartRules.youtube" to "IP-CIDR,203.0.113.9/32",
            "smartRules.telegram" to "DOMAIN,telegram.fixture.test",
            "smart.youtube.target" to "auto",
            "smart.telegram.target" to "node:701",
            "sniff" to "false",
            "dnsRemote" to "local",
            "clashApi" to "true",
            "statsEnabled" to "false",
            "rulesUpdateInterval" to "off",
            "autoTestPowerMode" to "normal",
            "testUrl" to "http://10.0.2.2:19080/test",
            "testTimeout" to "2000",
            "urlTestInterval" to "4s",
            "urlTestTolerance" to "50",
        )
        val data = AppData(
            nodes = listOf(
                Node(701, 701, "节点 A", """{"type":"socks","server":"10.0.2.2","server_port":19081}"""),
                Node(702, 702, "节点 B", """{"type":"socks","server":"10.0.2.2","server_port":19082}"""),
            ),
            groups = listOf(
                Group(701, "订阅 A", "https://example.test/a"),
                Group(702, "订阅 B", "https://example.test/b"),
            ),
            settings = baseSettings,
        )

        val store = ZaneStore(context)
        val client = ServiceClient(context)
        client.connect()
        try {
            client.stop()
            waitFor("stop initial") { client.snapshot.value.state !in 1..3 }
            setFixtureDelay(300, 10)
            store.replace(data)
            val prevGen = client.snapshot.value.generation
            client.start()
            waitFor("connect") {
                if (client.snapshot.value.state == 4) fail("启动失败: ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > prevGen
            }

            waitFor("亮屏初始 auto 选 B") { clashProxyNow("smart-youtube") == "node-702" }
            assertEquals("EXIT_B", exit())
            waitFor("亮屏固定节点 701 首轮测速 >= 240ms") {
                val n = store.reload().nodes.first { it.id == 701L }
                n.status == 3 && n.ping >= 240
            }
            val initialFixedPing = store.reload().nodes.first { it.id == 701L }.ping

            // 熄屏：验证内核进入 DevicePause、AUTO_TEST 闹钟取消、10 秒内（2.5x 间隔）无测速与无切换
            shell("logcat -c")
            screenOff()
            waitFor("熄屏后 syncIdle 进入 idle=true") {
                shell("logcat -d -s LinksRuntime:I").contains("idle=true activeWireGuard=false")
            }
            val pendingAlarms = pendingAutoTestAlarms()
            assertTrue("熄屏后不应残留待触发 AUTO_TEST 闹钟: $pendingAlarms", pendingAlarms.isEmpty())

            // 翻转延迟，等待超过 2 倍 urlTestInterval 确认熄屏期间不会触发 URLTest 或固定节点重测
            Thread.sleep(1500)
            shell("logcat -c")
            setFixtureDelay(10, 360)
            Thread.sleep(10_000)

            val screenOffAutoLogs = shell("logcat -d -s LinksAutoTest:I")
            val screenOffProxy = clashProxyNow("smart-youtube")
            val screenOffFixedPing = store.reload().nodes.first { it.id == 701L }.ping
            assertEquals("熄屏期间 auto 组不应切换节点", "node-702", screenOffProxy)
            assertTrue("熄屏期间固定节点不应重测刷新延迟 (got=$screenOffFixedPing)", screenOffFixedPing >= 240)
            assertFalse("熄屏期间不应执行固定节点后台测速: $screenOffAutoLogs", screenOffAutoLogs.contains("fixedSmartNodes="))

            // 亮屏：验证立即唤醒内核并恢复 auto 切 A 与固定节点延迟刷新
            shell("logcat -c")
            val wakeStart = SystemClock.elapsedRealtime()
            screenOn()
            waitFor("亮屏后 syncIdle 恢复 idle=false") {
                shell("logcat -d -s LinksRuntime:I").contains("idle=false activeWireGuard=false")
            }
            waitFor("亮屏后 auto 恢复测速并切回 node-701", 20_000L) {
                clashProxyNow("smart-youtube") == "node-701"
            }
            assertEquals("EXIT_A", exit())
            waitFor("亮屏后固定节点 701 恢复测速并刷新延迟 <= 150ms", 20_000L) {
                val n = store.reload().nodes.first { it.id == 701L }
                n.status == 3 && n.ping in 1..150
            }
            val resumedFixedPing = store.reload().nodes.first { it.id == 701L }.ping
            val resumeElapsedMs = SystemClock.elapsedRealtime() - wakeStart

            val report = JSONObject()
                .put("initialFixedPing", initialFixedPing)
                .put("screenOffAutoProxy", screenOffProxy)
                .put("screenOffFixedPing", screenOffFixedPing)
                .put("resumedAutoProxy", clashProxyNow("smart-youtube"))
                .put("resumedFixedPing", resumedFixedPing)
                .put("resumeElapsedMs", resumeElapsedMs)
            File(context.getExternalFilesDir(null), "screen-off-autotest-result.json").writeText(report.toString(2))

            // 补充验证省电模式（saving）：熄屏期间启动内核使固定节点测速挂起后，亮屏必须唤醒并完成测速
            client.stop()
            waitFor("stop before saving mode") { client.snapshot.value.state !in 1..3 }
            setFixtureDelay(10, 300)
            val savingData = data.copy(
                nodes = data.nodes.map { it.copy(ping = -1, status = 0) },
                settings = data.settings + ("autoTestPowerMode" to "saving"),
            )
            store.replace(savingData)
            screenOff()
            val prevSavingGen = client.snapshot.value.generation
            client.start()
            waitFor("熄屏状态下启动省电模式") {
                if (client.snapshot.value.state == 4) fail("省电模式启动失败: ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > prevSavingGen
            }
            Thread.sleep(3000)
            assertEquals("省电模式熄屏启动时固定节点应挂起未测速", 0, store.reload().nodes.first { it.id == 701L }.status)
            screenOn()
            waitFor("省电模式亮屏后必须唤醒挂起的固定节点测速", 20_000L) {
                val n = store.reload().nodes.first { it.id == 701L }
                n.status == 3 && n.ping > 0
            }
            val savingResumedPing = store.reload().nodes.first { it.id == 701L }.ping
            report.put("savingResumedFixedPing", savingResumedPing)
            File(context.getExternalFilesDir(null), "screen-off-autotest-result.json").writeText(report.toString(2))
        } finally {
            runCatching { setFixtureDelay(0, 0) }
            runCatching { screenOn() }
            client.stop()
            waitFor("final stop") { client.snapshot.value.state !in 1..3 }
            client.close()
            store.close()
        }
    }

    @Test
    fun wireGuardActiveLinkSkipsDevicePauseWhileIdleWireGuardAllowsPause() {
        screenOn()
        val privKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val pubKey = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="
        val baseSettings = com.zane.zanebox.config.builtinSmartRuleFiles.keys.associate { "smart.$it.target" to "off" } + mapOf(
            "serviceMode" to "proxy",
            "selectedNodeId" to "701",
            "selectedGroupId" to "701",
            "homeAutoSelect" to "false",
            "appLanguage" to "zh-CN",
            "sniff" to "false",
            "dnsRemote" to "local",
            "clashApi" to "true",
            "statsEnabled" to "false",
            "rulesUpdateInterval" to "off",
            "autoTestPowerMode" to "normal",
            "autoTestSelectedNode" to "false",
        )
        val data = AppData(
            nodes = listOf(
                Node(701, 701, "常规 SOCKS", """{"type":"socks","server":"10.0.2.2","server_port":19081}""", metadata = """{"sourceTag":"FRONT-SOCKS"}"""),
                Node(
                    710,
                    701,
                    "直连 WARP",
                    """{"type":"wireguard","system":false,"mtu":1280,"address":["172.16.0.2/32"],"private_key":"$privKey","peers":[{"address":"198.51.100.10","port":500,"public_key":"$pubKey","allowed_ips":["0.0.0.0/0"],"reserved":[1,2,3]}]}""",
                    metadata = """{"sourceTag":"WARP-1"}""",
                ),
                Node(
                    711,
                    701,
                    "链式 WARP",
                    """{"type":"socks","server":"203.0.113.10","server_port":10801,"version":"5","detour":"WARP-1"}""",
                ),
                Node(
                    712,
                    701,
                    "前置链式 WireGuard",
                    """{"type":"wireguard","system":false,"mtu":1280,"detour":"FRONT-SOCKS","address":["172.16.0.3/32"],"private_key":"$privKey","peers":[{"address":"198.51.100.12","port":500,"public_key":"$pubKey","allowed_ips":["0.0.0.0/0"],"reserved":[1,2,3]}]}""",
                ),
            ),
            groups = listOf(Group(701, "混合 WireGuard 组")),
            settings = baseSettings,
        )

        val store = ZaneStore(context)
        val client = ServiceClient(context)
        client.connect()
        try {
            client.stop()
            waitFor("stop initial") { client.snapshot.value.state !in 1..3 }
            store.replace(data)
            val g0 = client.snapshot.value.generation
            client.start()
            waitFor("connect non-wg") {
                if (client.snapshot.value.state == 4) fail("启动失败: ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > g0
            }
            assertEquals("EXIT_A", exit())

            // 1) 同组存在未选中的 WireGuard 与链式 WARP，但当前活跃出口是常规 SOCKS -> 必须允许 DevicePause
            shell("logcat -c")
            screenOff()
            waitFor("非活跃 WG 链路应进入 idle=true") {
                shell("logcat -d -s LinksRuntime:I").contains("idle=true activeWireGuard=false")
            }
            screenOn()
            waitFor("亮屏恢复 idle=false") {
                shell("logcat -d -s LinksRuntime:I").contains("idle=false activeWireGuard=false")
            }

            // 2) 切换到直连 WireGuard 节点（验证按需裁剪后热切重启并成功拉起 WG endpoint），熄屏必须跳过 DevicePause
            val g1 = client.snapshot.value.generation
            client.selectNode(710)
            waitFor("切换直连 WireGuard 成功", 20_000L) {
                if (client.snapshot.value.state == 4) fail("切直连 WG 失败: ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > g1 && store.reload().selectedNodeId == 710L
            }
            shell("logcat -c")
            screenOff()
            waitFor("直连 WireGuard 熄屏应记录 activeWireGuard=true 且 idle=false") {
                shell("logcat -d -s LinksRuntime:I").contains("idle=false activeWireGuard=true")
            }
            Thread.sleep(2000)
            val directWgLogs = shell("logcat -d -s LinksRuntime:I")
            assertFalse("活跃直连 WireGuard 不应进入 idle=true: $directWgLogs", directWgLogs.contains("idle=true"))
            screenOn()

            // 2b) 热切回常规 SOCKS（WG 仍驻留当前内核实例），开启前台观察等待控制器真实采样到 proxy=node-701，再热切回 WireGuard 并立刻熄屏
            val wgGen = client.snapshot.value.generation
            client.setUiVisible(true)
            client.selectNode(701)
            waitFor("热切回常规 SOCKS 且内核生效", 15_000L) {
                store.reload().selectedNodeId == 701L && clashProxyNow("proxy") == "node-701"
            }
            assertEquals("710->701 应为同内核热切不重启", wgGen, client.snapshot.value.generation)
            assertEquals("EXIT_A", exit())
            shell("logcat -c")
            waitFor("等待采样器真实轮询并缓存 proxy=node-701", 15_000L) {
                val logs = shell("logcat -d -s LinksRuntime:D")
                logs.contains("controllers=true proxy=node-701")
            }
            client.setUiVisible(false)
            client.selectNode(710)
            waitFor("热切回直连 WireGuard 且内核生效", 15_000L) {
                store.reload().selectedNodeId == 710L && clashProxyNow("proxy") == "node-710"
            }
            assertEquals("701->710 应为同内核热切不重启", wgGen, client.snapshot.value.generation)
            shell("logcat -c")
            screenOff()
            waitFor("热切回 WireGuard 后立即熄屏应记录 activeWireGuard=true 且 idle=false") {
                shell("logcat -d -s LinksRuntime:I").contains("idle=false activeWireGuard=true")
            }
            Thread.sleep(1500)
            val hotSwitchBackWgLogs = shell("logcat -d -s LinksRuntime:I")
            assertFalse("热切回 WireGuard 后不应错误进入 idle=true: $hotSwitchBackWgLogs", hotSwitchBackWgLogs.contains("idle=true"))
            screenOn()

            // 3) 切换到链式 WARP（socks -> detour: wireguard），熄屏同样跳过 DevicePause 且 :bg 空闲 CPU 无空转
            val g2 = client.snapshot.value.generation
            client.selectNode(711)
            waitFor("切换链式 WARP 成功", 20_000L) {
                if (client.snapshot.value.state == 4) fail("切链式 WARP 失败: ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > g2 && store.reload().selectedNodeId == 711L
            }
            shell("logcat -c")
            screenOff()
            waitFor("链式 WARP 熄屏应记录 activeWireGuard=true 且 idle=false") {
                shell("logcat -d -s LinksRuntime:I").contains("idle=false activeWireGuard=true")
            }
            val ticksBefore = bgCpuTicks()
            Thread.sleep(3000)
            val ticksDelta = bgCpuTicks() - ticksBefore
            val chainedWgLogs = shell("logcat -d -s LinksRuntime:I")
            assertFalse("活跃链式 WARP 不应进入 idle=true: $chainedWgLogs", chainedWgLogs.contains("idle=true"))
            assertTrue("链式 WARP 空闲 3s :bg CPU ticks 不应空转 (delta=$ticksDelta)", ticksDelta < 50L)
            screenOn()

            // 4) 切换到应用侧链式 WireGuard（wireguard -> detour: socks，真实走 ClientBind），熄屏跳过 DevicePause 且空闲 CPU 无空转
            val g3 = client.snapshot.value.generation
            client.selectNode(712)
            waitFor("切换前置链式 WireGuard 成功", 20_000L) {
                if (client.snapshot.value.state == 4) fail("切前置链式 WG 失败: ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > g3 && store.reload().selectedNodeId == 712L
            }
            shell("logcat -c")
            screenOff()
            waitFor("前置链式 WireGuard 熄屏应记录 activeWireGuard=true 且 idle=false") {
                shell("logcat -d -s LinksRuntime:I").contains("idle=false activeWireGuard=true")
            }
            val clientBindTicksBefore = bgCpuTicks()
            Thread.sleep(3000)
            val clientBindTicksDelta = bgCpuTicks() - clientBindTicksBefore
            val clientBindLogs = shell("logcat -d -s LinksRuntime:I")
            assertFalse("前置链式 WireGuard 不应进入 idle=true: $clientBindLogs", clientBindLogs.contains("idle=true"))
            assertTrue("ClientBind 空闲 3s :bg CPU ticks 不应空转 (delta=$clientBindTicksDelta)", clientBindTicksDelta < 50L)

            val report = JSONObject()
                .put("idleWgEnteredDevicePause", true)
                .put("activeDirectWgSkippedDevicePause", true)
                .put("activeChainedWgSkippedDevicePause", true)
                .put("chainedWgIdle3sCpuTicks", ticksDelta)
                .put("clientBindWgSkippedDevicePause", true)
                .put("clientBindWgIdle3sCpuTicks", clientBindTicksDelta)
            File(context.getExternalFilesDir(null), "wireguard-device-pause-result.json").writeText(report.toString(2))
        } finally {
            runCatching { client.setUiVisible(false) }
            runCatching { screenOn() }
            client.stop()
            waitFor("final stop") { client.snapshot.value.state !in 1..3 }
            client.close()
            store.close()
        }
    }
}
