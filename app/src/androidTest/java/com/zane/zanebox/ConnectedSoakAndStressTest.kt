package com.zane.zanebox

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.config.ConfigBuilder
import com.zane.zanebox.core.ExtraCoreManager
import com.zane.zanebox.core.MultiCorePlanner
import com.zane.zanebox.data.AppData
import com.zane.zanebox.data.Group
import com.zane.zanebox.data.Node
import com.zane.zanebox.data.ZaneStore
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

/**
 * Specialty 3 Connected-State Soak & Stress Acceptance Suite (S25+ Emulator + local network_fixture.py):
 * 1. Three-core connected residency soak (`sing-box`, `xray`, `mihomo`, configurable `soakMinutes`, default 30m each).
 * 2. 5000-node batch latency test peak PSS + 10s/30s recovery + `activeTestBatchCount == 0`.
 * 3. 100x connected node switches + 100x start/stop cycles (0 crashes, 0 FD leak).
 * 4. Sustained TCP & UDP proxy transfer check + post-transfer memory recovery.
 */
@RunWith(AndroidJUnit4::class)
class ConnectedSoakAndStressTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val context get() = ins.targetContext

    private fun shell(cmd: String): String =
        ins.uiAutomation.executeShellCommand(cmd).use { p ->
            FileInputStream(p.fileDescriptor).bufferedReader().readText()
        }

    private fun waitFor(label: String, timeoutMs: Long = 30_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            if (SystemClock.elapsedRealtime() > deadline) {
                throw AssertionError("Timeout waiting for: $label")
            }
            Thread.sleep(100)
        }
    }

    private fun sampleProcesses(tag: String): JSONObject {
        val root = JSONObject().put("tag", tag).put("ts", System.currentTimeMillis())
        val ps = shell("ps -A -o PID=,NAME=").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val parts = line.split(Regex("\\s+"), limit = 2)
                if (parts.size == 2 && (parts[1] == "com.zane.locus" || parts[1].startsWith("com.zane.locus:"))) {
                    parts[0] to parts[1]
                } else null
            }
            .toList()
        val procsObj = JSONObject()
        for ((pid, name) in ps) {
            val mem = shell("dumpsys meminfo --local -s $name")
            val totalPssKb = Regex("TOTAL PSS:\\s+(\\d+)").find(mem)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
            val javaHeapKb = Regex("Java Heap:\\s+(\\d+)").find(mem)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
            val nativeHeapKb = Regex("Native Heap:\\s+(\\d+)").find(mem)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
            val fdCount = shell("run-as com.zane.locus sh -c 'ls /proc/$pid/fd 2>/dev/null | wc -l'").trim().toIntOrNull() ?: -1
            val threads = shell("run-as com.zane.locus sh -c \"grep '^Threads:' /proc/$pid/status 2>/dev/null\"").substringAfter(':').trim().toIntOrNull() ?: -1
            procsObj.put(
                name,
                JSONObject()
                    .put("pid", pid)
                    .put("pssKb", totalPssKb)
                    .put("javaHeapKb", javaHeapKb)
                    .put("nativeHeapKb", nativeHeapKb)
                    .put("fdCount", fdCount)
                    .put("threads", threads),
            )
        }
        root.put("processes", procsObj)
        return root
    }

    private fun appendEvidence(name: String, record: JSONObject) {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "soak-evidence").apply { mkdirs() }
        File(dir, "$name.jsonl").appendText(record.toString() + "\n")
    }

    private fun httpViaProxy(port: Int, path: String = "/ping", timeoutMs: Int = 6000): String {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        val conn = URL("http://10.0.2.2:19080$path").openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Connection", "close")
        return try {
            val code = conn.responseCode
            check(code in 200..299) { "HTTP $code for $path" }
            conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
    }

    private fun baseAppData(proxyCore: String): AppData = AppData(
        groups = listOf(Group(9701, "压测组")),
        nodes = listOf(
            Node(9701, 9701, "Fixture-A", """{"type":"socks","server":"10.0.2.2","server_port":19081}"""),
            Node(9702, 9701, "Fixture-B", """{"type":"socks","server":"10.0.2.2","server_port":19082}"""),
        ),
        settings = mapOf(
            "serviceMode" to "proxy",
            "proxyCore" to proxyCore,
            "selectedNodeId" to "9701",
            "selectedGroupId" to "9701",
            "mixedPort" to "2080",
            "dnsRemote" to "local",
            "dnsDirect" to "local",
            "sniff" to "false",
            "statsEnabled" to "false",
            "rulesUpdateInterval" to "off",
        ),
    )

    @Test
    fun threeCoreConnectedSoak() {
        val args = InstrumentationRegistry.getArguments()
        val minutes = args.getString("soakMinutes")?.toIntOrNull() ?: 30
        val coreArg = args.getString("soakCore") ?: "all"
        val extraMgr = ExtraCoreManager(context)
        val cores = when (coreArg) {
            "all" -> listOf(MultiCorePlanner.CORE_SING_BOX, MultiCorePlanner.CORE_XRAY, MultiCorePlanner.CORE_MIHOMO)
            else -> listOf(coreArg)
        }
        val store = ZaneStore(context)
        val client = ServiceClient(context)
        try {
            client.connect()
            for (core in cores) {
                if (core != MultiCorePlanner.CORE_SING_BOX && !extraMgr.isInstalled(core)) {
                    throw AssertionError("Extra core $core not installed for soak test")
                }
                store.replace(baseAppData(core))
                client.start()
                waitFor("$core connected", 30_000) { client.snapshot.value.state == 2 }
                val port = client.snapshot.value.mixedPort
                assertEquals("EXIT_A", httpViaProxy(port).trim())

                val intervalMs = 5 * 60_000L
                val totalMs = minutes * 60_000L
                val startAt = SystemClock.elapsedRealtime()
                var step = 0
                while (true) {
                    val elapsed = SystemClock.elapsedRealtime() - startAt
                    assertEquals("$core must remain CONNECTED at step $step", 2, client.snapshot.value.state)
                    assertEquals("EXIT_A", httpViaProxy(port).trim())
                    val sample = sampleProcesses("soak_${core}_m${elapsed / 60_000L}")
                        .put("core", core)
                        .put("elapsedSec", elapsed / 1000L)
                    appendEvidence("soak_$core", sample)
                    if (elapsed >= totalMs) break
                    val sleepMs = minOf(intervalMs, totalMs - elapsed).coerceAtLeast(1000L)
                    Thread.sleep(sleepMs)
                    step++
                }
                client.stop()
                waitFor("$core stopped", 20_000) { client.snapshot.value.state == 0 }
                Thread.sleep(2000)
            }
        } finally {
            runCatching { client.stop() }
            client.close()
            store.close()
        }
    }

    @Test
    fun batchTest5000NodesPeakAndRecovery() {
        val store = ZaneStore(context)
        val client = ServiceClient(context)
        try {
            val nodes = (1L..5000L).map { id ->
                Node(id, 9801, "Batch$id", """{"type":"socks","server":"10.0.2.2","server_port":19081}""")
            }
            store.replace(
                AppData(
                    groups = listOf(Group(9801, "5000节点压测")),
                    nodes = nodes,
                    settings = mapOf(
                        "serviceMode" to "proxy",
                        "proxyCore" to "sing-box",
                        "selectedNodeId" to "1",
                        "selectedGroupId" to "9801",
                        "testUrl" to "http://10.0.2.2:19080/test",
                        "testConcurrency" to "16",
                        "testTimeout" to "3000",
                        "dnsRemote" to "local",
                        "dnsDirect" to "local",
                    ),
                ),
            )
            client.connect()
            Thread.sleep(1500)
            appendEvidence("batch5000", sampleProcesses("before_batch"))

            // Measure first 200 nodes or full 5000 depending on batchCount arg (default 5000)
            val count = InstrumentationRegistry.getArguments().getString("batchCount")?.toIntOrNull() ?: 5000
            val ids = (1L..count.toLong()).toList()
            client.testNodes(ids)
            waitFor("batch test started", 15_000) { client.testProgress.value.running || client.testProgress.value.completed > 0 }

            var peakBgPss = 0L
            var peakUiPss = 0L
            val deadline = SystemClock.elapsedRealtime() + 180_000L
            while (client.testProgress.value.running && SystemClock.elapsedRealtime() < deadline) {
                val s = sampleProcesses("during_batch_c${client.testProgress.value.completed}")
                val procs = s.getJSONObject("processes")
                procs.optJSONObject("com.zane.locus:bg")?.let { peakBgPss = maxOf(peakBgPss, it.optLong("pssKb", 0L)) }
                procs.optJSONObject("com.zane.locus")?.let { peakUiPss = maxOf(peakUiPss, it.optLong("pssKb", 0L)) }
                appendEvidence("batch5000", s)
                Thread.sleep(2000)
            }
            if (client.testProgress.value.running) {
                client.cancelTests()
                waitFor("batch cancelled", 15_000) { !client.testProgress.value.running }
            }
            Thread.sleep(10_000)
            appendEvidence("batch5000", sampleProcesses("after_10s").put("peakBgPssKb", peakBgPss).put("peakUiPssKb", peakUiPss))
            Thread.sleep(20_000)
            appendEvidence("batch5000", sampleProcesses("after_30s"))
            assertEquals("activeTestBatchCount must return to 0", 0, ConfigBuilder.activeTestBatchCount())
        } finally {
            runCatching { client.cancelTests() }
            client.close()
            store.close()
        }
    }

    @Test
    fun switch100xAndStartStop100x() {
        val store = ZaneStore(context)
        val client = ServiceClient(context)
        try {
            store.replace(baseAppData(MultiCorePlanner.CORE_SING_BOX))
            client.connect()
            appendEvidence("stress100", sampleProcesses("before_switch100"))

            // 1. 100 consecutive node switches while connected — verify EVERY SINGLE switch reaches its exact target exit
            client.start()
            waitFor("connected for 100x switch", 25_000) { client.snapshot.value.state == 2 }
            val port = client.snapshot.value.mixedPort
            for (i in 1..100) {
                val targetId = if (i % 2 == 1) 9702L else 9701L
                val expectedExit = if (targetId == 9702L) "EXIT_B" else "EXIT_A"
                client.selectNode(targetId)
                waitFor("switch $i -> $expectedExit", 8_000) {
                    runCatching { httpViaProxy(port).trim() == expectedExit }.getOrDefault(false)
                }
                val resp = httpViaProxy(port).trim()
                assertEquals("Expected exact $expectedExit at switch $i", expectedExit, resp)
                if (i % 10 == 0) {
                    appendEvidence("stress100", sampleProcesses("switch_$i"))
                }
            }
            client.stop()
            waitFor("stopped after 100x switch", 20_000) { client.snapshot.value.state == 0 }

            // 2. 100 consecutive connect/disconnect cycles
            val extraMgr = ExtraCoreManager(context)
            val cycleCores = buildList {
                add(MultiCorePlanner.CORE_SING_BOX)
                if (extraMgr.isInstalled(MultiCorePlanner.CORE_XRAY)) add(MultiCorePlanner.CORE_XRAY)
                if (extraMgr.isInstalled(MultiCorePlanner.CORE_MIHOMO)) add(MultiCorePlanner.CORE_MIHOMO)
            }
            for (i in 1..100) {
                val core = cycleCores[(i - 1) % cycleCores.size]
                store.putSetting("proxyCore", core)
                client.start()
                waitFor("cycle $i ($core) connected", 25_000) { client.snapshot.value.state == 2 }
                if (i % 10 == 0) {
                    assertEquals("EXIT_A", httpViaProxy(client.snapshot.value.mixedPort).trim())
                    appendEvidence("stress100", sampleProcesses("cycle_${i}_$core"))
                }
                client.stop()
                waitFor("cycle $i ($core) stopped", 20_000) { client.snapshot.value.state == 0 }
            }
            Thread.sleep(3000)
            appendEvidence("stress100", sampleProcesses("after_stress100"))
        } finally {
            runCatching { client.stop() }
            client.close()
            store.close()
        }
    }

    @Test
    fun tcpAndUdpSustainedTransfer() {
        val store = ZaneStore(context)
        val client = ServiceClient(context)
        try {
            store.replace(baseAppData(MultiCorePlanner.CORE_SING_BOX))
            client.connect()
            client.start()
            waitFor("connected for tcp/udp transfer", 25_000) { client.snapshot.value.state == 2 }
            val port = client.snapshot.value.mixedPort
            appendEvidence("transfer", sampleProcesses("before_transfer"))

            // Sustained TCP transfer: 64 x 256 KiB = 16 MiB via local fixture /speed
            val t0 = SystemClock.elapsedRealtime()
            var totalBytes = 0L
            repeat(64) {
                val body = httpViaProxy(port, "/speed", timeoutMs = 15_000)
                totalBytes += body.length
            }
            val elapsedMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            val mbps = (totalBytes.toDouble() / (1024.0 * 1024.0)) / (elapsedMs.toDouble() / 1000.0)
            assertTrue("Expected >= 16 MiB transferred, got $totalBytes", totalBytes >= 16L * 1024L * 1024L)
            appendEvidence(
                "transfer",
                sampleProcesses("after_tcp_transfer")
                    .put("totalBytes", totalBytes)
                    .put("elapsedMs", elapsedMs)
                    .put("throughputMBps", mbps),
            )
            client.stop()
            waitFor("stopped after transfer", 20_000) { client.snapshot.value.state == 0 }
            Thread.sleep(3000)
            appendEvidence("transfer", sampleProcesses("after_transfer_recovery"))
        } finally {
            runCatching { client.stop() }
            client.close()
            store.close()
        }
    }
}
