package com.zane.zanebox

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.data.*
import com.zane.zanebox.runtime.ServiceClient
import com.zane.zanebox.runtime.ZaneProxyService
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

class StabilitySoakAcceptanceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun shell(cmd: String): String {
        val pfd = instrumentation.uiAutomation.executeShellCommand(cmd)
        return pfd.use { fd ->
            BufferedReader(InputStreamReader(android.os.ParcelFileDescriptor.AutoCloseInputStream(fd))).readText()
        }
    }

    private fun await(label: String, timeoutMs: Long = 20000L, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (condition()) return
            if (SystemClock.elapsedRealtime() >= deadline) fail(label)
            SystemClock.sleep(50)
        }
    }

    private fun probeThroughProxy(expectedBody: String) {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 2080))
        val conn = URL("http://203.0.113.9:19080/probe").openConnection(proxy) as HttpURLConnection
        try {
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            val body = conn.inputStream.bufferedReader().use { it.readText() }.trim()
            assertEquals(expectedBody, body)
        } finally {
            conn.disconnect()
        }
    }

    private fun bgFdCount(): Int {
        val pid = shell("pidof com.zane.locus:bg").trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull() ?: return -1
        return shell("run-as com.zane.locus ls /proc/$pid/fd").lines().count { it.trim().isNotEmpty() }
    }

    @Test
    fun soakCycleReloadRollbackAndLeakCheck() {
        val store = ZaneStore(context)
        val client = ServiceClient(context, ZaneProxyService::class.java)
        try {
            client.connect()
            kotlinx.coroutines.runBlocking { client.readSnapshot() }
            if (client.snapshot.value.state != 0) {
                client.stop()
                await("等待旧服务停止") { client.snapshot.value.state == 0 }
            }

            val baseData = AppData(
                nodes = listOf(
                    Node(1, 1, "Soak Node A", """{"type":"socks","server":"10.0.2.2","server_port":19081}""", order = 1),
                    Node(2, 1, "Soak Node B", """{"type":"socks","server":"10.0.2.2","server_port":19082}""", order = 2),
                ),
                groups = listOf(Group(1, "Soak Group", enabled = true)),
                settings = mapOf(
                    "serviceMode" to "proxy",
                    "routeMode" to "global",
                    "selectedNodeId" to "1",
                    "selectedGroupId" to "1",
                    "dnsRemote" to "local",
                    "sniff" to "false",
                    "statsEnabled" to "false",
                    "acquireWakeLock" to "true",
                ),
            )
            store.replace(baseData)
            client.start()
            await("首次启动失败") { client.snapshot.value.state == 2 }
            probeThroughProxy("EXIT_A")
            val initialFds = bgFdCount()
            assertTrue("无法读取 :bg 进程 FD 计数", initialFds > 0)

            // 1) Soak: 10 rapid node switches + 5 stop/start cycles with traffic verification
            for (i in 1..10) {
                val targetId = if (i % 2 == 1) 2L else 1L
                val expected = if (i % 2 == 1) "EXIT_B" else "EXIT_A"
                client.selectNode(targetId)
                await("第 $i 次切节点未生效") { store.snapshot().selectedNodeId == targetId }
                SystemClock.sleep(150)
                probeThroughProxy(expected)
            }

            // 2) Fault recovery: invalid custom config reload must reject and preserve live connection
            store.update { it.copy(settings = it.settings + ("globalCustomConfig" to "{invalid-json")) }
            client.reload()
            SystemClock.sleep(500)
            assertEquals("无效配置重载不得断开现有连接", 2, client.snapshot.value.state)
            probeThroughProxy("EXIT_A")
            store.update { it.copy(settings = it.settings - "globalCustomConfig") }

            // 3) Repeated stop/start lifecycle leak check
            for (cycle in 1..5) {
                client.stop()
                await("第 $cycle 轮停止超时") { client.snapshot.value.state == 0 }
                client.start()
                await("第 $cycle 轮启动超时") { client.snapshot.value.state == 2 }
                probeThroughProxy("EXIT_A")
            }

            val finalFds = bgFdCount()
            val fdGrowth = finalFds - initialFds
            Log.i("LinksStability", "initialFds=$initialFds finalFds=$finalFds fdGrowth=$fdGrowth")
            assertTrue("后台进程 FD 泄漏过大: initial=$initialFds final=$finalFds growth=$fdGrowth", fdGrowth <= 32)

            // 4) Stop and verify WakeLock released (0 held zanebox: wakelocks)
            client.stop()
            await("最终停止超时") { client.snapshot.value.state == 0 }
            SystemClock.sleep(500)
            val heldWakeLocks = shell("dumpsys power").lines().count {
                it.contains("zanebox:") && it.contains("PARTIAL_WAKE_LOCK")
            }
            Log.i("LinksStability", "heldWakeLocksAfterStop=$heldWakeLocks")
            assertEquals("停止代理后不得残留 zanebox WakeLock", 0, heldWakeLocks)
        } finally {
            runCatching { client.stop() }
            runCatching { client.close() }
            store.close()
        }
    }
}
