package com.zane.zanebox

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.data.*
import com.zane.zanebox.runtime.ServiceClient
import com.zane.zanebox.runtime.ZaneProxyService
import com.zane.zanebox.runtime.ZaneVpnService
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

class ThroughputAcceptanceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun await(label: String, timeoutMs: Long = 20000L, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (condition()) return
            if (SystemClock.elapsedRealtime() >= deadline) fail(label)
            SystemClock.sleep(50)
        }
    }

    private fun downloadOnceMBps(urlStr: String, proxy: Proxy = Proxy.NO_PROXY): Double {
        val buf = ByteArray(65536)
        val conn = URL(urlStr).openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 15000
        val t0 = SystemClock.elapsedRealtimeNanos()
        var total = 0L
        conn.inputStream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
            }
        }
        val elapsedSec = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9
        conn.disconnect()
        assertEquals(16L * 1024L * 1024L, total)
        return (total / (1024.0 * 1024.0)) / elapsedSec
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    @Test
    fun proxyThroughputMatchesDirectSocksBaseline() {
        val store = ZaneStore(context)
        val proxyClient = ServiceClient(context, ZaneProxyService::class.java)
        try {
            proxyClient.connect()
            kotlinx.coroutines.runBlocking { proxyClient.readSnapshot() }
            if (proxyClient.snapshot.value.state != 0) {
                proxyClient.stop()
                await("等待旧服务停止") { proxyClient.snapshot.value.state == 0 }
            }

            val directSocks = Proxy(Proxy.Type.SOCKS, InetSocketAddress("10.0.2.2", 19181))
            val node = Node(1, 1, "Local Fast", """{"type":"socks","server":"10.0.2.2","server_port":19181}""", order = 1)
            store.replace(
                AppData(
                    nodes = listOf(node),
                    groups = listOf(Group(1, "Bench", enabled = true)),
                    settings = mapOf(
                        "serviceMode" to "proxy",
                        "routeMode" to "global",
                        "selectedNodeId" to "1",
                        "selectedGroupId" to "1",
                        "dnsRemote" to "local",
                        "sniff" to "true",
                        "statsEnabled" to "false",
                    ),
                )
            )
            proxyClient.start()
            await("等待本地代理启动") { proxyClient.snapshot.value.state == 2 }
            val locusProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 2080))

            // Warm up both paths once so ART JIT and emulator SLiRP buffers stabilize
            downloadOnceMBps("http://203.0.113.10:19180/stream", directSocks)
            downloadOnceMBps("http://203.0.113.10:19180/stream", locusProxy)

            // Interleaved A/B sampling across 5 rounds to eliminate background CPU drift
            val refSamples = mutableListOf<Double>()
            val proxySamples = mutableListOf<Double>()
            repeat(5) {
                refSamples += downloadOnceMBps("http://203.0.113.10:19180/stream", directSocks)
                proxySamples += downloadOnceMBps("http://203.0.113.10:19180/stream", locusProxy)
            }
            val refMBps = median(refSamples)
            val proxyMBps = median(proxySamples)
            val ratio = proxyMBps / refMBps
            proxyClient.stop()
            await("等待本地代理停止") { proxyClient.snapshot.value.state == 0 }

            Log.i("LinksThroughput", "ref_socks_MBps=%.2f locus_proxy_MBps=%.2f ratio=%.3f".format(refMBps, proxyMBps, ratio))

            // Measure VPN TUN stack/MTU matrix with warm-up
            val vpnClient = ServiceClient(context, ZaneVpnService::class.java)
            var bestVpnMBps = 0.0
            try {
                vpnClient.connect()
                kotlinx.coroutines.runBlocking { vpnClient.readSnapshot() }
                for ((stack, mtu) in listOf("mixed" to "1500", "mixed" to "4064", "mixed" to "9000", "system" to "9000", "gvisor" to "9000")) {
                    store.replace(
                        AppData(
                            nodes = listOf(node),
                            groups = listOf(Group(1, "Bench", enabled = true)),
                            settings = mapOf(
                                "serviceMode" to "vpn",
                                "routeMode" to "global",
                                "tunStack" to stack,
                                "mtu" to mtu,
                                "selectedNodeId" to "1",
                                "selectedGroupId" to "1",
                                "dnsRemote" to "local",
                                "sniff" to "true",
                                "statsEnabled" to "false",
                            ),
                        )
                    )
                    vpnClient.start()
                    await("等待 VPN ($stack/$mtu) 启动") { vpnClient.snapshot.value.state == 2 }
                    SystemClock.sleep(400)
                    downloadOnceMBps("http://203.0.113.10:19180/stream", Proxy.NO_PROXY)
                    val vpnSamples = (1..3).map { downloadOnceMBps("http://203.0.113.10:19180/stream", Proxy.NO_PROXY) }
                    val vpnMBps = median(vpnSamples)
                    if (vpnMBps > bestVpnMBps) bestVpnMBps = vpnMBps
                    Log.i("LinksThroughput", "vpn_${stack}_mtu${mtu}_MBps=%.2f ratio=%.3f".format(vpnMBps, vpnMBps / refMBps))
                    vpnClient.stop()
                    await("等待 VPN 停止") { vpnClient.snapshot.value.state == 0 }
                }
            } finally {
                runCatching { vpnClient.stop() }
                runCatching { vpnClient.close() }
            }

            assertTrue(
                "Locus proxy throughput (%.2f MB/s) must be >= 90%% of direct SOCKS5 reference (%.2f MB/s), ratio=%.3f".format(proxyMBps, refMBps, ratio),
                ratio >= 0.90,
            )
            assertTrue(
                "Best VPN throughput (%.2f MB/s) must be >= 75%% of direct SOCKS5 reference (%.2f MB/s), ratio=%.3f".format(bestVpnMBps, refMBps, bestVpnMBps / refMBps),
                bestVpnMBps / refMBps >= 0.75,
            )
        } finally {
            runCatching { proxyClient.stop() }
            runCatching { proxyClient.close() }
            store.close()
        }
    }
}
