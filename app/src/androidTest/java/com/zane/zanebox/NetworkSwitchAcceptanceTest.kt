package com.zane.zanebox

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.data.*
import com.zane.zanebox.runtime.ServiceClient
import com.zane.zanebox.runtime.ZaneProxyService
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader

class NetworkSwitchAcceptanceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun shell(cmd: String): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand(cmd)
        return pfd.use { fd ->
            BufferedReader(InputStreamReader(android.os.ParcelFileDescriptor.AutoCloseInputStream(fd))).readText()
        }
    }

    private fun await(label: String, timeoutMs: Long = 15000L, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (condition()) return
            if (SystemClock.elapsedRealtime() >= deadline) fail(label)
            SystemClock.sleep(100)
        }
    }

    @Test
    fun twentyNetworkSwitchesRefreshSmartLatencyWithNetworkResetDisabled() {
        val store = ZaneStore(context)
        val client = ServiceClient(context, ZaneProxyService::class.java)
        try {
            client.connect()
            kotlinx.coroutines.runBlocking { client.readSnapshot() }
            if (client.snapshot.value.state != 0) {
                client.stop()
                await("等待旧服务停止") { client.snapshot.value.state == 0 }
            }
            val nodeA = Node(1, 1, "Switch Node A", """{"type":"socks","server":"10.0.2.2","server_port":19081}""", order = 1)
            val nodeB = Node(2, 1, "Switch Node B", """{"type":"socks","server":"10.0.2.2","server_port":19082}""", order = 2)
            store.replace(
                AppData(
                    nodes = listOf(nodeA, nodeB),
                    groups = listOf(Group(1, "Switch Group", enabled = true)),
                    settings = mapOf(
                        "serviceMode" to "proxy",
                        "routeMode" to "rule",
                        "selectedNodeId" to "1",
                        "selectedGroupId" to "1",
                        "networkReset" to "false",
                        "dnsRemote" to "local",
                        "sniff" to "false",
                        "statsEnabled" to "false",
                        "testUrl" to "http://10.0.2.2:19080/generate_204",
                        "smart.youtube.target" to "group:1",
                    ),
                )
            )
            // Ensure both wifi and cellular data are ready before starting
            shell("svc wifi enable")
            shell("svc data enable")
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            await("等待蜂窝与 Wi-Fi 均就绪", 20000L) {
                @Suppress("DEPRECATION")
                val nets = cm.allNetworks
                val hasWifi = nets.any { n ->
                    cm.getNetworkCapabilities(n)?.let {
                        it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) &&
                            it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    } == true
                }
                val hasCell = nets.any { n ->
                    cm.getNetworkCapabilities(n)?.let {
                        it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) &&
                            it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    } == true
                }
                hasWifi && hasCell
            }

            client.start()
            await("等待代理启动", 25000L) { client.snapshot.value.state == 2 }
            SystemClock.sleep(1000)

            val refreshRegex = Regex("""network-change smart latency refresh total=(\d+) succeeded=(\d+)""")
            var lastCount = 0
            shell("logcat -c")

            for (round in 1..20) {
                // Toggle Wi-Fi off (falls back to cellular) on odd rounds, Wi-Fi on (switches back to Wi-Fi) on even rounds.
                if (round % 2 == 1) {
                    shell("svc wifi disable")
                } else {
                    shell("svc wifi enable")
                }
                val startMs = SystemClock.elapsedRealtime()
                var matchedLine: MatchResult? = null
                await("第 $round 次换网未在 25s 内刷新智能分流延迟", 25000L) {
                    val logs = shell("logcat -d -s LinksNetwork:I")
                    val matches = refreshRegex.findAll(logs).toList()
                    if (matches.size > lastCount) {
                        matchedLine = matches.last()
                        lastCount = matches.size
                        true
                    } else {
                        false
                    }
                }
                val elapsed = SystemClock.elapsedRealtime() - startMs
                val total = matchedLine!!.groupValues[1].toInt()
                val succeeded = matchedLine!!.groupValues[2].toInt()
                assertTrue("第 $round 次换网刷新目标数应 > 0", total > 0)
                assertTrue("第 $round 次换网出现整轮全失败 (succeeded=0/$total, elapsed=${elapsed}ms)", succeeded > 0)
                assertEquals("关闭 networkReset 时连接世代不得重启", 2, client.snapshot.value.state)
            }
            assertEquals(20, lastCount)
        } finally {
            shell("svc wifi enable")
            shell("svc data enable")
            runCatching { client.stop() }
            runCatching { client.close() }
            store.close()
        }
    }
}
