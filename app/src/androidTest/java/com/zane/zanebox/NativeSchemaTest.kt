package com.zane.zanebox

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zane.zanebox.runtime.ServiceClient
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import android.os.SystemClock
import java.io.File
import org.json.JSONObject

@RunWith(AndroidJUnit4::class)
class NativeSchemaTest {
    @Test fun migratedConfigurationsUseRealNativeDecoder() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val client=ServiceClient(ins.targetContext)
        client.connect()
        val files=ins.context.assets.list("native-configs").orEmpty().filter { it.endsWith(".json") && it!="synthetic-appdata.json" }
        assertTrue("缺少原序列化迁移配置夹具",files.size>=20)
        try {
            files.forEach { name->client.validateConfig(name,ins.context.assets.open("native-configs/$name").bufferedReader().use { it.readText() }) }
            val advanced=com.zane.zanebox.data.AppData(nodes=listOf(com.zane.zanebox.data.Node(1,1,"TLS","""{"type":"trojan","server":"example.com","server_port":443,"password":"fixture","tls":{"enabled":true}}""")),groups=listOf(com.zane.zanebox.data.Group(1,"fixture")),merges=listOf(com.zane.zanebox.data.MergeGroup(2,"auto",nodeIds=listOf(1),mode="urltest")),settings=mapOf("concurrentDial" to "true","resolveDestination" to "true","enableDnsRouting" to "false","enableTLSFragment" to "true","urlTestInterval" to "12m","urlTestTolerance" to "25","smart.ai.target" to "direct","smartUrl.ai" to "https://example.test/AI.srs","smart.netflix.target" to "direct","smartUrl.netflix" to "https://example.test/Netflix.json","smartRules.netflix" to """{"version":3,"rules":[{"domain":["example.org"]}]}"""))
            client.validateConfig("advanced-ui-preferences",com.zane.zanebox.config.ConfigBuilder.build(advanced))
            val expected=files.size+1
            val until=SystemClock.elapsedRealtime()+60000
            while(client.validationResults.value.size<expected && SystemClock.elapsedRealtime()<until)Thread.sleep(100)
            val result=client.validationResults.value
            File(ins.targetContext.getExternalFilesDir(null),"native-schema-result.json").writeText(JSONObject(result).toString(2))
            assertEquals("原生校验未全部返回",expected,result.size)
            assertEquals("原生校验失败",emptyMap<String,String>(),result.filterValues { it.isNotEmpty() })
            client.validateConfig("malformed","{\"outbounds\":[{\"type\":\"does-not-exist\"}]}")
            val invalidUntil=SystemClock.elapsedRealtime()+10000
            while(!client.validationResults.value.containsKey("malformed") && SystemClock.elapsedRealtime()<invalidUntil)Thread.sleep(100)
            assertTrue("无效协议没有被原生拒绝",client.validationResults.value["malformed"].orEmpty().isNotBlank())
        } finally { client.close() }
    }
    @Test fun assetUpdatesRefreshStateAndInvalidInputPreservesTheInstalledDatabase() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val client=ServiceClient(context);client.connect()
        try {
            client.stop()
            val until=SystemClock.elapsedRealtime()+30000
            while((!File(context.filesDir,"core-assets/yacd/index.html").exists() || client.snapshot.value.state in 1..3) && SystemClock.elapsedRealtime()<until)Thread.sleep(100)
            val file=File(context.filesDir,"core-assets/geoip.db");assertTrue(file.isFile)
            val previous=file.readBytes()
            val stage=File(context.noBackupFilesDir,"asset-${java.util.UUID.randomUUID()}-geoip.db")
            stage.writeBytes(ByteArray(100)+byteArrayOf(0xab.toByte(),0xcd.toByte(),0xef.toByte())+"MaxMind.com".toByteArray()+ByteArray(50))
            client.installAsset(stage.name)
            val deadline=SystemClock.elapsedRealtime()+30000
            while(stage.exists() && SystemClock.elapsedRealtime()<deadline)Thread.sleep(100)
            assertFalse("资源验证未返回",stage.exists())
            assertArrayEquals("失败更新损坏原有资源",previous,file.readBytes())
            val revision=client.assetRevision.value
            val validStage=File(context.noBackupFilesDir,"asset-${java.util.UUID.randomUUID()}-geoip.db")
            validStage.writeBytes(previous);client.installAsset(validStage.name)
            val validDeadline=SystemClock.elapsedRealtime()+30000
            while((validStage.exists() || client.assetRevision.value<=revision) && SystemClock.elapsedRealtime()<validDeadline)Thread.sleep(100)
            assertFalse("有效资源安装未返回",validStage.exists())
            assertTrue("成功安装未通知页面刷新",client.assetRevision.value>revision)
            assertArrayEquals(previous,file.readBytes())
            File(context.getExternalFilesDir(null),"native-asset-result.json").writeText(JSONObject().put("invalidPreservesOriginal",true).put("validInstallRevision",client.assetRevision.value).toString(2))
        } finally { client.close() }
    }
    @Test fun hybridMultiCoreAndNinjaConfigsValidateInRealRuntime() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val client=ServiceClient(context);client.connect()
        try {
            val vless="""{"type":"vless","server":"1.2.3.4","server_port":443,"uuid":"11111111-1111-1111-1111-111111111111","tls":{"enabled":true,"server_name":"vless.example.test"}}"""
            val ninja="""{"type":"ninja","server":"ninja.example.test","server_port":443,"method":"aes-128-gcm","password":"fixture-outer","node_password":"node.example.test","pass":false,"tls":{"enabled":true,"server_name":"ninja.example.test"}}"""
            val base=com.zane.zanebox.data.AppData(
                nodes=listOf(com.zane.zanebox.data.Node(10,1,"VLESS",vless),com.zane.zanebox.data.Node(11,1,"Ninja",ninja)),
                groups=listOf(com.zane.zanebox.data.Group(1,"Hybrid","https://example.test/sub")),
                settings=mapOf("selectedNodeId" to "11","selectedGroupId" to "1","homeAutoSelect" to "true","autoTestPowerMode" to "saving","smart.ai.target" to "group:1","smartRules.ai" to "DOMAIN-SUFFIX,openai.com")
            )
            val names=mutableListOf<String>()
            for(core in listOf("sing-box","xray","mihomo")) {
                val mainName="hybrid-main-$core"
                val testName="pure-ninja-test-$core"
                val d=base.copy(settings=base.settings+("proxyCore" to core))
                client.validateConfig(mainName,com.zane.zanebox.config.ConfigBuilder.build(d,com.zane.zanebox.config.Purpose.MAIN))
                client.validateConfig(testName,com.zane.zanebox.config.ConfigBuilder.build(d,com.zane.zanebox.config.Purpose.TEST,testNodeId=11))
                names+=mainName;names+=testName
            }
            val until=SystemClock.elapsedRealtime()+60000
            while(!names.all { it in client.validationResults.value } && SystemClock.elapsedRealtime()<until)Thread.sleep(100)
            val results=names.associateWith { client.validationResults.value[it].orEmpty() }
            File(context.getExternalFilesDir(null),"hybrid-multicore-ninja-validation.json").writeText(JSONObject(results).toString(2))
            assertEquals("混合多内核与 Ninja 配置校验失败",emptyMap<String,String>(),results.filterValues { it.isNotEmpty() })
        } finally { client.close() }
    }
    @Test fun wireGuardWarpChainedSubscriptionsValidateInRealSingBoxRuntime() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(
            "默认订阅 User-Agent 必须包含 sing-box 以便 Sub-Store 返回原生链式配置",
            com.zane.zanebox.subscription.SubscriptionClient.subscriptionUserAgent.contains("sing-box"),
        )
        assertFalse(
            "通用请求默认 User-Agent 不应包含 sing-box",
            com.zane.zanebox.subscription.SubscriptionClient.defaultUserAgent.contains("sing-box"),
        )
        val client=ServiceClient(context);client.connect()
        try {
            val substoreSingBoxJson="""{
              "outbounds":[
                {"tag":"HK22","type":"socks","server":"203.0.113.10","server_port":10801,"version":"5","username":"u","password":"p","detour":"WARP-1"},
                {"tag":"Tokyo","type":"vless","server":"203.0.113.20","server_port":14443,"uuid":"11111111-1111-4111-8111-111111111111","flow":"xtls-rprx-vision","tls":{"enabled":true,"server_name":"example.test","utls":{"enabled":true,"fingerprint":"chrome"},"reality":{"enabled":true,"public_key":"AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI","short_id":"0123456789abcdef"}},"detour":"WARP-1"}
              ],
              "endpoints":[
                {"system":false,"mtu":1280,"tag":"WARP-1","type":"wireguard","address":["172.16.0.2/32"],"private_key":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","peers":[{"address":"198.51.100.10","port":500,"public_key":"AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=","allowed_ips":["0.0.0.0/0"],"reserved":[1,2,3]}]}
              ]
            }"""
            val warpYamlSingBoxJson="""{
              "outbounds":[
                {"tag":"HK22","type":"socks","server":"203.0.113.10","server_port":10801,"version":"5","username":"u","password":"p","detour":"HK-WARP-GROUP"},
                {"tag":"HK-WARP-GROUP","type":"urltest","outbounds":["HK-WARP-1","HK-WARP-2"]},
                {"tag":"direct","type":"direct"}
              ],
              "endpoints":[
                {"type":"wireguard","tag":"HK-WARP-1","address":["172.16.0.2/32"],"private_key":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","mtu":1280,"peers":[{"address":"198.51.100.11","port":500,"public_key":"AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=","allowed_ips":["0.0.0.0/0","::/0"]}]},
                {"type":"wireguard","tag":"HK-WARP-2","address":["172.16.0.2/32"],"private_key":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","mtu":1280,"peers":[{"address":"198.51.100.12","port":2408,"public_key":"AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=","allowed_ips":["0.0.0.0/0","::/0"]}]}
              ]
            }"""
            val clashYaml="""
proxies:
  - name: "WARP-1"
    type: wireguard
    server: 198.51.100.10
    port: 500
    ip: 172.16.0.2/32
    private-key: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    public-key: "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="
    reserved: [1, 2, 3]
    allowed-ips: ['0.0.0.0/0']
    mtu: 1280
  - name: "HK22"
    type: socks5
    server: 203.0.113.10
    port: 10801
    username: u
    password: p
    dialer-proxy: "HK-WARP-GROUP"
proxy-groups:
  - name: "HK-WARP-GROUP"
    type: url-test
    proxies: ["WARP-1"]
            """.trimIndent()
            val wgUri="wireguard://AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%3D@198.51.100.10:500/?publickey=AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI%3D&reserved=1%2C2%2C3&allowed-ips=0.0.0.0%2F0&mtu=1280&address=172.16.0.2%2F32#WARP-URI"

            val cases=listOf(
                Triple("wg-substore-sb", substoreSingBoxJson, true),
                Triple("wg-warpyaml-sb", warpYamlSingBoxJson, true),
                Triple("wg-clash-yaml", clashYaml, true),
                Triple("wg-uri", wgUri, false),
            )
            val names=mutableListOf<String>()
            for((caseName, raw, expectLanding) in cases) {
                val parsed=com.zane.zanebox.subscription.SubscriptionParser.parse(raw)
                assertTrue("$caseName 解析节点为空", parsed.isNotEmpty())
                val nodes=parsed.mapIndexed { idx, p ->
                    com.zane.zanebox.data.Node(idx+1L, 1L, p.name, p.outbound, p.shareLink, metadata=p.metadata)
                }
                val hkNode=nodes.firstOrNull { it.name=="HK22" }
                if(expectLanding) assertNotNull("$caseName 缺少预期落地节点 HK22", hkNode)
                val targetId=(hkNode ?: nodes.first()).id
                val data=com.zane.zanebox.data.AppData(
                    nodes=nodes,
                    groups=listOf(com.zane.zanebox.data.Group(1L, caseName)),
                    settings=mapOf("selectedNodeId" to targetId.toString(), "selectedGroupId" to "1"),
                )
                val mainCfg=com.zane.zanebox.config.ConfigBuilder.build(data, com.zane.zanebox.config.Purpose.MAIN)
                val testCfg=com.zane.zanebox.config.ConfigBuilder.build(data, com.zane.zanebox.config.Purpose.TEST, testNodeId=targetId)
                val testJson=JSONObject(testCfg)
                val eps=testJson.getJSONArray("endpoints")
                assertTrue("$caseName 缺少 wireguard endpoint", eps.length() >= 1)
                if(expectLanding) {
                    val outs=testJson.getJSONArray("outbounds")
                    val hkOut=(0 until outs.length()).map { outs.getJSONObject(it) }.first { it.getString("tag")=="node-$targetId" }
                    assertEquals("$caseName 落地节点不应降级为 block", "socks", hkOut.getString("type"))
                    assertEquals("$caseName 落地 detour 须指向 WireGuard endpoint", eps.getJSONObject(0).getString("tag"), hkOut.getString("detour"))
                }
                client.validateConfig("$caseName-main", mainCfg)
                client.validateConfig("$caseName-test", testCfg)
                names += "$caseName-main"
                names += "$caseName-test"
            }
            val until=SystemClock.elapsedRealtime()+60000
            while(!names.all { it in client.validationResults.value } && SystemClock.elapsedRealtime()<until)Thread.sleep(100)
            val missing=names.filter { it !in client.validationResults.value }
            assertEquals("原生校验超时缺失结果", emptyList<String>(), missing)
            val results=names.associateWith { client.validationResults.value.getValue(it) }
            File(context.getExternalFilesDir(null),"wireguard-warp-validation.json").writeText(JSONObject(results).toString(2))
            assertEquals("WireGuard / WARP 链式配置原生校验失败",emptyMap<String,String>(),results.filterValues { it.isNotEmpty() })
        } finally { client.close() }
    }
}
