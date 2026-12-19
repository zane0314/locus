package com.zane.zanebox

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.data.*
import com.zane.zanebox.runtime.ServiceClient
import com.zane.zanebox.ui.smartPanelSummary
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

@RunWith(AndroidJUnit4::class)
class SmartAutoTestScheduleTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun waitFor(label: String, timeoutMs: Long = 30_000L, predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() > until) fail("超时: $label")
            Thread.sleep(150)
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

    @Test
    fun smartGroupAutoAndFixedNodeRetestOnInterval() {
        fun node(id: Long, group: Long, port: Int) = Node(
            id = id,
            groupId = group,
            name = "节点 $id",
            outbound = """{"type":"socks","server":"10.0.2.2","server_port":$port}""",
        )

        val baseSettings = com.zane.zanebox.config.builtinSmartRuleFiles.keys.associate { "smart.$it.target" to "off" } + mapOf(
            "serviceMode" to "proxy",
            "selectedNodeId" to "701",
            "selectedGroupId" to "701",
            "homeAutoSelect" to "false",
            "appLanguage" to "zh-CN",
            "smartRules.youtube" to "IP-CIDR,203.0.113.9/32",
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

        val autoData = AppData(
            nodes = listOf(node(701, 701, 19081), node(702, 702, 19082)),
            groups = listOf(
                Group(701, "订阅 A", "https://example.test/a"),
                Group(702, "订阅 B", "https://example.test/b"),
            ),
            settings = baseSettings + ("smart.youtube.target" to "auto"),
        )

        val groupData = AppData(
            nodes = listOf(node(701, 701, 19081), node(702, 701, 19082)),
            groups = listOf(Group(701, "混合组", "https://example.test/mix")),
            settings = baseSettings + ("smart.youtube.target" to "group:701"),
        )

        // 固定节点场景：youtube -> 可达固定节点 node:701 (19081)，telegram -> 失效固定节点 node:703 (未监听端口 19099)
        // 同时存在更快的 node:702 (19082) 验证绝不切换节点
        val fixedNodeData = AppData(
            nodes = listOf(
                node(701, 701, 19081),
                node(702, 701, 19082),
                node(703, 701, 19099),
            ),
            groups = listOf(Group(701, "固定测试组", "https://example.test/fixed")),
            settings = baseSettings + mapOf(
                "smart.youtube.target" to "node:701",
                "smart.telegram.target" to "node:703",
            ),
        )

        val store = ZaneStore(context)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val client = ServiceClient(context)
        client.connect()
        val report = JSONObject()

        fun startWith(data: AppData, label: String) {
            client.stop()
            waitFor("stop before $label") { client.snapshot.value.state !in 1..3 }
            store.replace(data)
            val prevGen = client.snapshot.value.generation
            client.start()
            waitFor("start $label") {
                if (client.snapshot.value.state == 4) fail("启动失败($label): ${client.snapshot.value.error}")
                client.snapshot.value.state == 2 && client.snapshot.value.generation > prevGen
            }
        }

        try {
            // 1) 智能分流 = auto：先 B 快(10ms) A 慢(300ms)，再翻转 A 快(10ms) B 慢(300ms)
            setFixtureDelay(300, 10)
            startWith(autoData, "smart-auto")
            waitFor("auto 初次选 B") { clashProxyNow("smart-youtube") == "node-702" }
            assertEquals("EXIT_B", exit())

            val tFlipAuto = SystemClock.elapsedRealtime()
            setFixtureDelay(10, 300)
            waitFor("auto 定时重测切 A", timeoutMs = 20_000L) { clashProxyNow("smart-youtube") == "node-701" }
            val autoSwitchMs = SystemClock.elapsedRealtime() - tFlipAuto
            assertEquals("EXIT_A", exit())
            report.put("autoInitial", "node-702/EXIT_B")
                .put("autoSwitchedTo", "node-701/EXIT_A")
                .put("autoSwitchElapsedMs", autoSwitchMs)

            // 2) 智能分流 = group:701：先 A 快(10ms) B 慢(300ms)，再翻转 B 快(10ms) A 慢(300ms)
            setFixtureDelay(10, 300)
            startWith(groupData, "smart-group")
            waitFor("group 初次选 A") { clashProxyNow("smart-group-701") == "node-701" }
            assertEquals("EXIT_A", exit())

            val tFlipGroup = SystemClock.elapsedRealtime()
            setFixtureDelay(300, 10)
            waitFor("group 定时重测切 B", timeoutMs = 20_000L) { clashProxyNow("smart-group-701") == "node-702" }
            val groupSwitchMs = SystemClock.elapsedRealtime() - tFlipGroup
            assertEquals("EXIT_B", exit())
            report.put("groupInitial", "node-701/EXIT_A")
                .put("groupSwitchedTo", "node-702/EXIT_B")
                .put("groupSwitchElapsedMs", groupSwitchMs)

            // 3) 智能分流 = 固定节点（node:701 可达 + node:703 失效）
            // 初始 A=120ms, B=10ms（B 明显更快），验证按 4s 周期测速但不切节点，且失效节点显示"失败"也不切节点
            setFixtureDelay(120, 10)
            val fixedStartWall = System.currentTimeMillis()
            startWith(fixedNodeData, "smart-fixed-node")

            // 3a) 等待首轮固定节点测速落库
            waitFor("固定节点 701 首轮测速成功且 703 测速失败", timeoutMs = 15_000L) {
                val snap = store.reload()
                val n701 = snap.nodes.firstOrNull { it.id == 701L }
                val n703 = snap.nodes.firstOrNull { it.id == 703L }
                n701 != null && n701.status == 3 && n701.ping in 80..299 &&
                    n703 != null && n703.status == 1 && n703.ping == -1
            }
            val snapInitial = store.reload()
            val n701Initial = snapInitial.nodes.first { it.id == 701L }
            val n703Initial = snapInitial.nodes.first { it.id == 703L }
            val summaryInitial = smartPanelSummary(snapInitial, emptySet())
            assertEquals("${n701Initial.ping} ms", summaryInitial.policies["youtube"]?.latencyLabel)
            assertEquals("失败", summaryInitial.policies["telegram"]?.latencyLabel)
            assertEquals("node:701", snapInitial.setting("smart.youtube.target"))
            assertEquals("node:703", snapInitial.setting("smart.telegram.target"))
            assertEquals("固定节点首轮后出口仍必须是 EXIT_A", "EXIT_A", exit())

            // 3b) 把 A 延迟从 120ms 调高到 360ms（B 仍保持 10ms），等待下一轮 4s 周期自动重测刷新延迟，仍不切节点
            val tFlipFixed = SystemClock.elapsedRealtime()
            setFixtureDelay(360, 10)
            waitFor("固定节点 701 定时重测更新延迟 >= 320ms", timeoutMs = 15_000L) {
                val snap = store.reload()
                val n701 = snap.nodes.firstOrNull { it.id == 701L }
                n701 != null && n701.status == 3 && n701.ping >= 320
            }
            val fixedRetestMs = SystemClock.elapsedRealtime() - tFlipFixed
            val snapAfter = store.reload()
            val n701After = snapAfter.nodes.first { it.id == 701L }
            val n703After = snapAfter.nodes.first { it.id == 703L }
            val summaryAfter = smartPanelSummary(snapAfter, emptySet())
            assertEquals("${n701After.ping} ms", summaryAfter.policies["youtube"]?.latencyLabel)
            assertEquals("失败", summaryAfter.policies["telegram"]?.latencyLabel)
            assertEquals(1, n703After.status)
            assertEquals(-1, n703After.ping)
            assertEquals("node:701", snapAfter.setting("smart.youtube.target"))
            assertEquals("node:703", snapAfter.setting("smart.telegram.target"))
            assertEquals("固定节点定时重测后仍绝不切节点，出口必须为 EXIT_A", "EXIT_A", exit())

            val fixedEndWall = System.currentTimeMillis()
            report.put("fixedNodeInitialPing", n701Initial.ping)
                .put("fixedNodeInitialLabel", summaryInitial.policies["youtube"]?.latencyLabel)
                .put("fixedNodeRetestedPing", n701After.ping)
                .put("fixedNodeRetestedLabel", summaryAfter.policies["youtube"]?.latencyLabel)
                .put("fixedNodeRetestElapsedMs", fixedRetestMs)
                .put("fixedNodeExit", "EXIT_A")
                .put("fixedDeadNodeStatus", n703After.status)
                .put("fixedDeadNodePing", n703After.ping)
                .put("fixedDeadNodeLabel", summaryAfter.policies["telegram"]?.latencyLabel)
                .put("fixedDeadNodeTargetUnchanged", snapAfter.setting("smart.telegram.target"))
                .put("fixedNodeObservedMs", fixedEndWall - fixedStartWall)
                .put("fixedNodeWindowStartEpochMs", fixedStartWall)
                .put("fixedNodeWindowEndEpochMs", fixedEndWall)

            File(context.getExternalFilesDir(null), "smart-autotest-schedule-result.json").writeText(report.toString(2))
        } finally {
            runCatching { setFixtureDelay(0, 0) }
            client.stop()
            waitFor("final stop") { client.snapshot.value.state !in 1..3 }
            client.close()
            scenario.close()
            store.close()
        }
    }
}
