package com.zane.zanebox

import com.zane.zanebox.config.*
import com.zane.zanebox.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OptimizationConfigTest {
    private val base=AppData(nodes=listOf(Node(1,1,"fixture","""{"type":"socks","server":"127.0.0.1","server_port":9}""")),groups=listOf(Group(1,"g")),settings=mapOf("selectedNodeId" to "1","smartRules.google" to "DOMAIN,a.example\nDOMAIN,b.example\nDOMAIN-SUFFIX,example.net\nIP-CIDR,203.0.113.0/24\nPROCESS-NAME,fixture","smart.google.target" to "proxy"))
    @Test fun serviceRulesAreCombinedWithoutAndingDifferentMatchers() {
        val route=JSONObject(ConfigBuilder.build(base)).getJSONObject("route").getJSONArray("rules")
        val rules=(0 until route.length()).map{route.getJSONObject(it)}.filter{it.optString("outbound")=="proxy"}
        assertEquals(3,rules.size)
        val domain=rules.first{it.has("domain")}
        assertEquals(2,domain.getJSONArray("domain").length())
        assertTrue(domain.has("domain_suffix"))
        assertFalse(domain.has("ip_cidr"));assertFalse(domain.has("process_name"))
    }
    @Test fun offDisablesPolicyAndFallsThroughToOrdinaryRule() {
        val data=base.copy(settings=base.settings+("smart.google.target" to "off"),rules=listOf(RouteRule(1,"own","a.example",outbound="direct")))
        val rules=JSONObject(ConfigBuilder.build(data)).getJSONObject("route").getJSONArray("rules")
        assertFalse((0 until rules.length()).any{rules.getJSONObject(it).optString("outbound")=="proxy"})
        assertEquals("off",normalizeSmartTarget("off"))
    }
    @Test fun fakeIpPrecedesRealServiceDnsButHostsAndRejectAreKept() {
        val data=base.copy(settings=base.settings+mapOf("dnsHosts" to "127.0.0.1 host.example"),rules=listOf(RouteRule(1,"block","bad.example",outbound="block",prioritize=true)))
        val rules=JSONObject(ConfigBuilder.build(data)).getJSONObject("dns").getJSONArray("rules")
        val values=(0 until rules.length()).map{rules.getJSONObject(it)}
        val fake=values.indexOfFirst{it.optString("server")=="dns-fake"}
        assertTrue(fake>=0)
        assertTrue(values.indexOfFirst{it.optString("server")=="dns-hosts"}<fake)
        assertTrue(values.indexOfFirst{it.optString("action")=="reject"}<fake)
        assertFalse(values.take(fake).any{it.optString("server").startsWith("dns-route-")})
        assertFalse(JSONObject(ConfigBuilder.build(data.copy(settings=data.settings+("fakeDns" to "false")))).getJSONObject("dns").getJSONArray("rules").toString().contains("dns-fake"))
    }
    @Test fun ordinaryRejectKeepsItsPositionAfterTheEarlierServiceFakeIp() {
        val data=base.copy(rules=listOf(RouteRule(1,"ordinary reject","a.example",outbound="block")))
        val array=JSONObject(ConfigBuilder.build(data)).getJSONObject("dns").getJSONArray("rules")
        val rows=(0 until array.length()).map {array.getJSONObject(it)}
        assertTrue(rows.indexOfFirst {it.optString("server")=="dns-fake" && it.has("domain")} < rows.indexOfFirst {it.optString("action")=="reject"})
    }
    @Test fun perServiceFamilyFilteringDoesNotBecomeAGlobalRule() {
        val data=base.copy(settings=base.settings+mapOf("smart.google.target" to "direct","dnsStrategyDirect" to "ipv6_only","dnsStrategyRemote" to "ipv4_only","ipv6" to "true"))
        val array=JSONObject(ConfigBuilder.build(data)).getJSONObject("dns").getJSONArray("rules")
        val rows=(0 until array.length()).map {array.getJSONObject(it)}
        val directFamily=rows.first {it.optString("action")=="predefined" && it.has("domain")}
        assertEquals("A",directFamily.getJSONArray("query_type").getString(0));assertTrue(directFamily.has("inbound"))
        val fake=rows.first {it.optString("server")=="dns-fake" && it.has("domain")}
        assertFalse(fake.has("strategy"))
        val globalFamily=rows.first {it.optString("action")=="predefined" && !it.has("domain")}
        assertEquals("AAAA",globalFamily.getJSONArray("query_type").getString(0))
    }
    @Test fun smartProcessNameMapsAndroidPackagesSeparatelyFromDesktopProcessNames() {
        val data=base.copy(settings=base.settings+("smartRules.google" to "DOMAIN-SUFFIX,gvt1.com\nPROCESS-NAME,com.android.vending\nPROCESS-NAME,com.android.providers.downloads\nPROCESS-NAME,BackupandSync"))
        val route=JSONObject(ConfigBuilder.build(data)).getJSONObject("route")
        assertTrue(route.getBoolean("find_process"))
        val rules=route.getJSONArray("rules").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optString("outbound")=="proxy" } }
        val pkgRule=rules.first { it.has("package_name") }
        val procRule=rules.first { it.has("process_name") }
        assertFalse(pkgRule.has("process_name"))
        assertFalse(procRule.has("package_name"))
        val pkgs=(0 until pkgRule.getJSONArray("package_name").length()).map { pkgRule.getJSONArray("package_name").getString(it) }
        assertEquals(listOf("com.android.vending","com.android.providers.downloads"),pkgs)
        assertEquals("BackupandSync",procRule.getJSONArray("process_name").getString(0))
    }
    @Test fun bundledGoogleListIncludesPlayDomainsWithoutSystemDownloader() {
        val googleList=java.io.File("src/main/assets/anybox-rules/Google.list").readText().lines().map { it.trim() }.toSet()
        assertTrue("DOMAIN-SUFFIX,gvt1.com" in googleList)
        assertTrue("DOMAIN-SUFFIX,gvt2.com" in googleList)
        assertTrue("PROCESS-NAME,com.android.vending" in googleList)
        assertFalse("PROCESS-NAME,com.android.providers.downloads" in googleList)
        assertFalse("PROCESS-NAME,com.android.providers.downloads.ui" in googleList)
    }
    @Test fun bundledSpeedAndAiListsAvoidOverlapAndKeepGeminiOnGoogle() {
        val speedList=java.io.File("src/main/assets/anybox-rules/Speed.list").readText().lines().map { it.trim() }.toSet()
        assertFalse("DOMAIN,challenges.cloudflare.com" in speedList)
        assertFalse("DOMAIN-SUFFIX,workers.dev" in speedList)
        assertFalse("DOMAIN-SUFFIX,l.google.com" in speedList)
        assertFalse("DOMAIN-SUFFIX,fast.com" in speedList)
        val aiList=java.io.File("src/main/assets/anybox-rules/OpenAI.list").readText().lines().map { it.trim() }.toSet()
        assertFalse("DOMAIN,static.cloudflareinsights.com" in aiList)
        assertTrue("DOMAIN-SUFFIX,claude.ai" in aiList)
        assertTrue("DOMAIN-SUFFIX,anthropic.com" in aiList)
        assertFalse("DOMAIN,gemini.google.com" in aiList)
        assertFalse("DOMAIN,aistudio.google.com" in aiList)
    }

    @Test fun blockWebRtcDefaultsOffAndBuildsRejectRulesForRuleAndGlobalModes() {
        assertEquals("false", SettingDefaults.value("blockWebRtc"))
        val pref = com.zane.zanebox.ui.preferenceSections(AppData()).flatMap { it.second }.single { it.key == "blockWebRtc" }
        assertTrue(pref.boolean)
        assertEquals("false", pref.default)
        assertTrue(com.zane.zanebox.ui.preferenceAppearance["blockWebRtc"]?.summary?.isNotBlank() == true)

        val defaultRules = JSONObject(ConfigBuilder.build(base)).getJSONObject("route").getJSONArray("rules")
        assertFalse((0 until defaultRules.length()).any { defaultRules.getJSONObject(it).optString("action") == "reject" })

        for (mode in listOf("rule", "global", "direct")) {
            val enabled = base.copy(settings = base.settings + mapOf("routeMode" to mode, "blockWebRtc" to "true"))
            val rules = JSONObject(ConfigBuilder.build(enabled)).getJSONObject("route").getJSONArray("rules")
            val rows = (0 until rules.length()).map { rules.getJSONObject(it) }
            val loopbackIdx = rows.indexOfFirst {
                it.optString("action") == "route" &&
                    it.optString("outbound") == "direct" &&
                    it.optJSONArray("ip_cidr")?.optString(0) == "127.0.0.0/8"
            }
            val stunIdx = rows.indexOfFirst { it.optString("action") == "reject" && it.optJSONArray("protocol")?.optString(0) == "stun" }
            val udpIdx = rows.indexOfFirst { it.optString("action") == "reject" && it.optString("network") == "udp" && it.optJSONArray("port")?.length() == 3 }
            val regexIdx = rows.indexOfFirst { it.optString("action") == "reject" && it.optJSONArray("domain_regex")?.optString(0) == "^(stun|turn)\\." }
            assertTrue("missing loopback direct exception in $mode", loopbackIdx >= 0)
            assertTrue("missing stun reject in $mode", stunIdx > loopbackIdx)
            assertTrue("missing udp reject in $mode", udpIdx > stunIdx)
            assertTrue("missing domain_regex reject in $mode", regexIdx > udpIdx)
            val firstNonLoopbackRouteIdx = rows.indices.firstOrNull { i -> i != loopbackIdx && rows[i].optString("action") == "route" } ?: -1
            if (firstNonLoopbackRouteIdx >= 0) {
                assertTrue("webrtc reject rules must precede proxy/route rules in $mode", regexIdx < firstNonLoopbackRouteIdx)
            }
        }

        val sniffOff = base.copy(settings = base.settings + mapOf("sniff" to "false", "blockWebRtc" to "true", "routeMode" to "rule"))
        val sniffOffRules = JSONObject(ConfigBuilder.build(sniffOff)).getJSONObject("route").getJSONArray("rules")
        val sniffOffRows = (0 until sniffOffRules.length()).map { sniffOffRules.getJSONObject(it) }
        val targetedSniffIdx = sniffOffRows.indexOfFirst {
            it.optString("action") == "sniff" &&
                it.optString("network") == "udp" &&
                it.optJSONArray("sniffer")?.optString(0) == "stun"
        }
        val stunRejectIdx = sniffOffRows.indexOfFirst { it.optString("action") == "reject" && it.optJSONArray("protocol")?.optString(0) == "stun" }
        assertTrue("missing targeted udp stun sniff when sniff=false", targetedSniffIdx >= 0)
        assertTrue("targeted udp stun sniff must precede stun reject", targetedSniffIdx < stunRejectIdx)
        assertFalse(sniffOffRows.any { it.optString("action") == "sniff" && !it.has("sniffer") })
    }

    @Test fun mtuDefaultsTo9000MigratesLegacy1500OnceAndPreservesCustomOrRevertedValues() {
        assertEquals("9000", SettingDefaults.value("mtu"))
        val mtuSummary = com.zane.zanebox.ui.preferenceAppearance["mtu"]?.summary.orEmpty()
        assertTrue(mtuSummary.contains("9000") && mtuSummary.contains("4064"))
        assertTrue(com.zane.zanebox.ui.translateText(mtuSummary, "en").contains("4064"))
        assertTrue(com.zane.zanebox.ui.translateText(mtuSummary, "zh-TW").contains("4064"))

        // Legacy default 1500 migrates once to 9000.
        val migratedLegacy = SettingDefaults.withMigratedMtuDefault(AppData(settings = mapOf("mtu" to "1500")))
        assertEquals("9000", migratedLegacy.setting("mtu"))
        assertEquals(SettingDefaults.MTU_MIGRATION_VERSION, migratedLegacy.settings[SettingDefaults.MTU_MIGRATION_KEY])

        // Unset MTU migrates once to 9000 and persists marker.
        val migratedUnset = SettingDefaults.withMigratedMtuDefault(AppData())
        assertEquals("9000", migratedUnset.setting("mtu"))
        assertEquals(SettingDefaults.MTU_MIGRATION_VERSION, migratedUnset.settings[SettingDefaults.MTU_MIGRATION_KEY])

        // Custom user values remain untouched while setting the migration marker.
        for (custom in listOf("1400", "4064", "1280")) {
            val migratedCustom = SettingDefaults.withMigratedMtuDefault(AppData(settings = mapOf("mtu" to custom)))
            assertEquals(custom, migratedCustom.setting("mtu"))
            assertEquals(SettingDefaults.MTU_MIGRATION_VERSION, migratedCustom.settings[SettingDefaults.MTU_MIGRATION_KEY])
        }

        // After migration, manually reverting back to 1500 is never overwritten again.
        val reverted = migratedLegacy.copy(settings = migratedLegacy.settings + ("mtu" to "1500"))
        val afterSecondRun = SettingDefaults.withMigratedMtuDefault(reverted)
        assertEquals("1500", afterSecondRun.setting("mtu"))
        assertEquals(SettingDefaults.MTU_MIGRATION_VERSION, afterSecondRun.settings[SettingDefaults.MTU_MIGRATION_KEY])
    }

    @Test fun restoredMtuMigrationStatePreservesDeviceMarkerAndNormalizesUnmigratedBackups() {
        val migratedDeviceSettings = mapOf(
            "mtu" to "9000",
            SettingDefaults.MTU_MIGRATION_KEY to SettingDefaults.MTU_MIGRATION_VERSION,
        )
        val legacyBackup1500 = AppData(settings = mapOf("mtu" to "1500"))

        // Migrated device restoring legacy backup with mtu=1500 and no marker keeps 1500 + device marker,
        // and subsequent UI/:bg startup migration never overwrites it back to 9000.
        val restoredOnMigrated = SettingDefaults.withRestoredMtuMigrationState(legacyBackup1500, migratedDeviceSettings)
        assertEquals("1500", restoredOnMigrated.setting("mtu"))
        assertEquals(SettingDefaults.MTU_MIGRATION_VERSION, restoredOnMigrated.settings[SettingDefaults.MTU_MIGRATION_KEY])
        // Idempotent across UI pre-stage and :bg restore boundary.
        assertEquals(restoredOnMigrated, SettingDefaults.withRestoredMtuMigrationState(restoredOnMigrated, migratedDeviceSettings))
        val afterSubsequentInit = SettingDefaults.withMigratedMtuDefault(restoredOnMigrated)
        assertEquals("1500", afterSubsequentInit.setting("mtu"))
        assertEquals(SettingDefaults.MTU_MIGRATION_VERSION, afterSubsequentInit.settings[SettingDefaults.MTU_MIGRATION_KEY])

        // Unmigrated device restoring legacy backup with mtu=1500 and no marker normalizes to 9000 + marker,
        // staying stable across subsequent UI/:bg init.
        val restoredOnUnmigrated = SettingDefaults.withRestoredMtuMigrationState(legacyBackup1500, emptyMap())
        assertEquals("9000", restoredOnUnmigrated.setting("mtu"))
        assertEquals(SettingDefaults.MTU_MIGRATION_VERSION, restoredOnUnmigrated.settings[SettingDefaults.MTU_MIGRATION_KEY])
        assertEquals(restoredOnUnmigrated, SettingDefaults.withRestoredMtuMigrationState(restoredOnUnmigrated, emptyMap()))
        assertEquals("9000", SettingDefaults.withMigratedMtuDefault(restoredOnUnmigrated).setting("mtu"))

        // Unmigrated device restoring legacy backup with custom MTU preserves custom MTU + marker.
        val legacyBackupCustom = AppData(settings = mapOf("mtu" to "4064"))
        val restoredCustom = SettingDefaults.withRestoredMtuMigrationState(legacyBackupCustom, emptyMap())
        assertEquals("4064", restoredCustom.setting("mtu"))
        assertEquals(SettingDefaults.MTU_MIGRATION_VERSION, restoredCustom.settings[SettingDefaults.MTU_MIGRATION_KEY])
        assertEquals("4064", SettingDefaults.withMigratedMtuDefault(restoredCustom).setting("mtu"))

        // Unmigrated device restoring modern backup carrying explicit marker keeps backup's explicit 1500.
        val modernBackupExplicit1500 = AppData(
            settings = mapOf(
                "mtu" to "1500",
                SettingDefaults.MTU_MIGRATION_KEY to SettingDefaults.MTU_MIGRATION_VERSION,
            ),
        )
        val restoredModern = SettingDefaults.withRestoredMtuMigrationState(modernBackupExplicit1500, emptyMap())
        assertEquals("1500", restoredModern.setting("mtu"))
        assertEquals(SettingDefaults.MTU_MIGRATION_VERSION, restoredModern.settings[SettingDefaults.MTU_MIGRATION_KEY])
        assertEquals("1500", SettingDefaults.withMigratedMtuDefault(restoredModern).setting("mtu"))
    }

    @Test fun stageAConfigUsesMtu9000ScopedTcpSniffAndOmitsDeprecatedDnsCacheFlags() {
        val root = JSONObject(ConfigBuilder.build(base))
        val tun = root.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("tun", tun.getString("type"))
        assertEquals(9000, tun.getInt("mtu"))

        val dns = root.getJSONObject("dns")
        assertFalse(dns.has("independent_cache"))
        val cacheFile = root.getJSONObject("experimental").getJSONObject("cache_file")
        assertTrue(cacheFile.getBoolean("enabled"))
        assertFalse(cacheFile.has("store_rdrc"))

        val rules = root.getJSONObject("route").getJSONArray("rules")
        val udpSniff = rules.getJSONObject(0)
        assertEquals("udp", udpSniff.getString("network"))
        assertEquals("sniff", udpSniff.getString("action"))

        val tcpSniff = rules.getJSONObject(1)
        assertEquals("logical", tcpSniff.getString("type"))
        assertEquals("and", tcpSniff.getString("mode"))
        assertEquals("sniff", tcpSniff.getString("action"))
        assertEquals("100ms", tcpSniff.getString("timeout"))
        val subRules = tcpSniff.getJSONArray("rules")
        assertEquals(2, subRules.length())
        assertEquals("tcp", subRules.getJSONObject(0).getString("network"))
        assertTrue(subRules.getJSONObject(1).getBoolean("invert"))
        val excludedPorts = (0 until subRules.getJSONObject(1).getJSONArray("port").length()).map {
            subRules.getJSONObject(1).getJSONArray("port").getInt(it)
        }
        assertEquals(listOf(22, 25, 110, 143, 465, 587, 993, 995, 3306, 5432, 6379), excludedPorts)
    }

    @Test fun systemTunStackKeepsFakeDnsHijackWebRtcBlockingAndDefaultRemainsMixed() {
        assertEquals("mixed", SettingDefaults.value("tunStack"))
        val data = base.copy(
            settings = base.settings + mapOf(
                "tunStack" to "system",
                "fakeDns" to "true",
                "blockWebRtc" to "true",
                "ipv6Mode" to "prefer_ipv4",
            ),
        )
        val root = JSONObject(ConfigBuilder.build(data))
        val tun = root.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("tun", tun.getString("type"))
        assertEquals("system", tun.getString("stack"))
        assertEquals(9000, tun.getInt("mtu"))
        assertEquals(2, tun.getJSONArray("address").length())

        val dnsServers = root.getJSONObject("dns").getJSONArray("servers")
        val fake = (0 until dnsServers.length()).map { dnsServers.getJSONObject(it) }.single { it.optString("tag") == "dns-fake" }
        assertEquals("fakeip", fake.getString("type"))
        assertTrue(fake.has("inet4_range"))
        assertTrue(fake.has("inet6_range"))

        val rules = root.getJSONObject("route").getJSONArray("rules")
        val rows = (0 until rules.length()).map { rules.getJSONObject(it) }
        assertEquals("udp", rows[0].getString("network"))
        assertEquals("sniff", rows[0].getString("action"))
        assertEquals("logical", rows[1].getString("type"))
        assertEquals("sniff", rows[1].getString("action"))
        assertEquals("hijack-dns", rows[2].getString("action"))

        val loopbackIdx = rows.indexOfFirst {
            it.optString("action") == "route" &&
                it.optString("outbound") == "direct" &&
                it.optJSONArray("ip_cidr")?.optString(0) == "127.0.0.0/8"
        }
        val stunIdx = rows.indexOfFirst { it.optString("action") == "reject" && it.optJSONArray("protocol")?.optString(0) == "stun" }
        val udpIdx = rows.indexOfFirst { it.optString("action") == "reject" && it.optString("network") == "udp" && it.optJSONArray("port")?.length() == 3 }
        val regexIdx = rows.indexOfFirst { it.optString("action") == "reject" && it.optJSONArray("domain_regex")?.optString(0) == "^(stun|turn)\\." }
        assertTrue(loopbackIdx >= 0 && stunIdx > loopbackIdx && udpIdx > stunIdx && regexIdx > udpIdx)
    }

}
