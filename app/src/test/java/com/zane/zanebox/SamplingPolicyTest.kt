package com.zane.zanebox
import com.zane.zanebox.runtime.SamplingPolicy
import com.zane.zanebox.runtime.TrafficSamples
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class SamplingPolicyTest {
    @Test fun screenAndObserversControlRateButAllRouteTargetsAreCounted() {
        assertEquals(1000L,SamplingPolicy.interval(true,true))
        assertEquals(10000L,SamplingPolicy.interval(false,true));assertEquals(10000L,SamplingPolicy.interval(true,false))
        assertEquals(300_000L,SamplingPolicy.interval(false,false))
        assertEquals(5000L,SamplingPolicy.controllerPollInterval(true,true))
        assertEquals(30000L,SamplingPolicy.controllerPollInterval(true,false))
        assertEquals(30000L,SamplingPolicy.controllerPollInterval(false,true))
        assertEquals(600_000L,SamplingPolicy.controllerPollInterval(false,false))
        assertEquals(60000L,SamplingPolicy.persistInterval(true,true))
        assertEquals(60000L,SamplingPolicy.persistInterval(true,false))
        assertEquals(60000L,SamplingPolicy.persistInterval(false,true))
        assertEquals(900_000L,SamplingPolicy.persistInterval(false,false))
        assertTrue(SamplingPolicy.shouldPollControllers(interactive=true,observed=false,deviceIdle=false,hasRecentTraffic=false))
        assertFalse(SamplingPolicy.shouldPollControllers(interactive=false,observed=false,deviceIdle=false,hasRecentTraffic=false))
        assertTrue(SamplingPolicy.shouldPollControllers(interactive=false,observed=false,deviceIdle=false,hasRecentTraffic=true))
        assertFalse(SamplingPolicy.shouldPollControllers(interactive=false,observed=false,deviceIdle=true,hasRecentTraffic=true))
        assertEquals(12000L,SamplingPolicy.coalescedAutoTestDelay(listOf(1000L,12000L,90000L),300_000L))
        assertEquals(1000L,SamplingPolicy.coalescedAutoTestDelay(listOf(1000L,12000L),30_000L))
        assertEquals(42_000L,SamplingPolicy.coalescedAutoTestDelay(listOf(42_000L),300_000L))
        assertNull(SamplingPolicy.coalescedAutoTestDelay(listOf(-1L),300_000L))
        val config=JSONObject("""{"route":{"final":"proxy","rules":[{"outbound":"direct"},{"type":"logical","rules":[{"outbound":"smart-google"}]}]},"outbounds":[{"tag":"node-1"},{"tag":"node-2"}]}""")
        assertEquals(listOf("proxy","direct","smart-google"),SamplingPolicy.trackedTags(config))
    }
    @Test fun idleAndScreenOffPauseAutoTestAndRespectActiveWireGuard() {
        assertTrue(SamplingPolicy.pauseCore(true,false,false))
        assertTrue(SamplingPolicy.pauseCore(true,false,true))
        assertFalse(SamplingPolicy.pauseCore(true,true,false));assertFalse(SamplingPolicy.pauseCore(false,false,false))
        assertTrue(SamplingPolicy.pauseCore(deviceIdle=false,interactive=false,subscriptionBusy=false,activeWireGuard=false))
        assertTrue(SamplingPolicy.pauseCore(deviceIdle=false,interactive=false,subscriptionBusy=false,activeWireGuard=true))
        assertFalse(SamplingPolicy.pauseCore(deviceIdle=false,interactive=false,subscriptionBusy=true,activeWireGuard=true))
        assertFalse(SamplingPolicy.pauseCore(deviceIdle=false,interactive=true,subscriptionBusy=false,activeWireGuard=false))
        assertTrue(SamplingPolicy.allowBackgroundAutoTest(interactive=true,deviceIdle=false))
        assertFalse(SamplingPolicy.allowBackgroundAutoTest(interactive=false,deviceIdle=false))
        assertFalse(SamplingPolicy.allowBackgroundAutoTest(interactive=true,deviceIdle=true))
        assertFalse(SamplingPolicy.allowBackgroundAutoTest(interactive=false,deviceIdle=true))
        assertTrue(SamplingPolicy.shouldMeasureSubscriptionImmediately(interactive=true,deviceIdle=false))
        assertFalse(SamplingPolicy.shouldMeasureSubscriptionImmediately(interactive=false,deviceIdle=false))
        assertFalse(SamplingPolicy.shouldMeasureSubscriptionImmediately(interactive=true,deviceIdle=true))
        assertTrue(SamplingPolicy.shouldContinueTestBatch(pauseOnScreenOff=false,interactive=false,deviceIdle=true))
        assertTrue(SamplingPolicy.shouldContinueTestBatch(pauseOnScreenOff=true,interactive=true,deviceIdle=false))
        assertFalse(SamplingPolicy.shouldContinueTestBatch(pauseOnScreenOff=true,interactive=false,deviceIdle=false))
        assertFalse(SamplingPolicy.shouldContinueTestBatch(pauseOnScreenOff=true,interactive=true,deviceIdle=true))
        assertEquals(8 * 60_000L, SamplingPolicy.subscriptionApplyWakeLockTimeoutMs(interactive=true,deviceIdle=false))
        assertEquals(60_000L, SamplingPolicy.subscriptionApplyWakeLockTimeoutMs(interactive=false,deviceIdle=false))
        assertEquals(60_000L, SamplingPolicy.subscriptionApplyWakeLockTimeoutMs(interactive=true,deviceIdle=true))

        val idleWgConfig = """
            {
              "route": {"final": "proxy", "rules": [{"outbound": "direct"}]},
              "outbounds": [
                {"type": "selector", "tag": "proxy", "default": "node-1", "outbounds": ["node-1", "node-2", "node-3"]},
                {"type": "socks", "tag": "node-1"},
                {"type": "socks", "tag": "node-3", "detour": "node-2"},
                {"type": "direct", "tag": "direct"}
              ],
              "endpoints": [
                {"type": "wireguard", "tag": "node-2"}
              ]
            }
        """.trimIndent()
        assertFalse(SamplingPolicy.hasActiveWireGuard(idleWgConfig))
        assertTrue(SamplingPolicy.hasActiveWireGuard(idleWgConfig, JSONObject("""{"proxy":{"now":"node-2"}}""")))
        assertTrue(SamplingPolicy.hasActiveWireGuard(idleWgConfig, JSONObject("""{"proxy":{"now":"node-3"}}""")))
        assertFalse(SamplingPolicy.hasActiveWireGuard(idleWgConfig, JSONObject("""{"proxy":{"now":"node-1"}}""")))

        val routedWgConfig = """
            {
              "route": {"final": "proxy", "rules": [{"domain": ["chatgpt.com"], "outbound": "node-3"}]},
              "outbounds": [
                {"type": "selector", "tag": "proxy", "default": "node-1", "outbounds": ["node-1", "node-3"]},
                {"type": "socks", "tag": "node-1"},
                {"type": "socks", "tag": "node-3", "detour": "wg-warp"}
              ],
              "endpoints": [
                {"type": "wireguard", "tag": "wg-warp"}
              ]
            }
        """.trimIndent()
        assertTrue(SamplingPolicy.hasActiveWireGuard(routedWgConfig))

        val urltestUdpWgConfig = """
            {
              "route": {"final": "proxy", "rules": [{"domain": ["udp.example"], "outbound": "smart-auto"}]},
              "outbounds": [
                {"type": "selector", "tag": "proxy", "default": "node-1", "outbounds": ["node-1"]},
                {"type": "urltest", "tag": "smart-auto", "outbounds": ["node-1", "wg-udp"]},
                {"type": "socks", "tag": "node-1"}
              ],
              "endpoints": [
                {"type": "wireguard", "tag": "wg-udp"}
              ]
            }
        """.trimIndent()
        assertFalse(SamplingPolicy.hasActiveWireGuard(urltestUdpWgConfig, JSONObject("""{"smart-auto":{"now":"node-1"}}""")))
        assertTrue(SamplingPolicy.hasActiveWireGuard(urltestUdpWgConfig, JSONObject("""{"smart-auto":{"now":"wg-udp"}}""")))
        assertTrue(SamplingPolicy.hasActiveWireGuard(urltestUdpWgConfig, null))

        val ruleSetDownloadWgConfig = """
            {
              "route": {
                "final": "proxy",
                "rule_set": [{"type": "remote", "tag": "rs-1", "download_detour": "wg-rs"}]
              },
              "outbounds": [
                {"type": "selector", "tag": "proxy", "default": "node-1", "outbounds": ["node-1"]},
                {"type": "socks", "tag": "node-1"}
              ],
              "endpoints": [
                {"type": "wireguard", "tag": "wg-rs"}
              ]
            }
        """.trimIndent()
        assertTrue(SamplingPolicy.hasActiveWireGuard(ruleSetDownloadWgConfig))
    }
    @Test fun statisticsKeepMoreThan512ConnectionsAnd256KiB() {
        val rows=(1..600).joinToString(","){"""{"id":"$it","upload":1,"metadata":{"host":"example.com","processPath":"${"a".repeat(450)}"}}"""}
        val text="{\"connections\":[$rows]}";assertTrue(text.length>256*1024)
        assertEquals(600,TrafficSamples.parse(text).size)
    }
}
