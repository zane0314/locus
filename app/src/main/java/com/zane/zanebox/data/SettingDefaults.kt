package com.zane.zanebox.data

/** Shared catalog/runtime defaults. Saved user values always win. */
internal object SettingDefaults {
    const val TEST_TIMEOUT_MS=4000
    const val TEST_CONCURRENCY=6
    const val MTU_MIGRATION_KEY="mtuDefaultMigrationVersion"
    const val MTU_MIGRATION_VERSION="1"
    const val LEGACY_DEFAULT_MTU="1500"
    const val DEFAULT_MTU="9000"
    val values=mapOf(
        "autoStart" to "false",
        "statsEnabled" to "true",
        "showDirectSpeed" to "false",
        "showGroupInNotification" to "false",
        "confirmProfileDelete" to "true",
        "alwaysShowAddress" to "false",
        "meteredNetwork" to "false",
        "acquireWakeLock" to "false",
        "hideFromRecentApps" to "false",
        "bypassLan" to "false",
        "bypassLanInCore" to "false",
        "blockWebRtc" to "false",
        "concurrentDial" to "false",
        "tcpConcurrent" to "false",
        "unifiedDelay" to "true",
        "autoTestSelectedNode" to "true",
        "sniff" to "true",
        "resolveDestination" to "false",
        "enableTLSFragment" to "false",
        "enableDnsRouting" to "true",
        "fakeDns" to "true",
        "allowLan" to "false",
        "shareEnabled" to "false",
        "disableMixedInbound" to "false",
        "appendHttpProxy" to "false",
        "strictRoute" to "true",
        "muxEnabled" to "false",
        "muxPadding" to "false",
        "clashApi" to "false",
        "networkReset" to "true",
        "wakeResetConnections" to "false",
        "globalAllowInsecure" to "false",
        "allowInsecureOnRequest" to "false",
        "showBottomBar" to "true",
        "uiSkin" to "linear",
        "launcherIcon" to "default",
        "theme" to "dark",
        "proxyCore" to "sing-box",
        "extraCoreMirrorUrl" to "",
        "appLanguage" to "",
        "serviceMode" to "vpn",
        "tunStack" to "mixed",
        "mtu" to DEFAULT_MTU,
        "speedInterval" to "1000",
        "logLevel" to "warn",
        "routeMode" to "rule",
        "perAppEnabled" to "false",
        "ipv6Mode" to "ipv4_only",
        "rulesProvider" to "0",
        "rulesGeositeUrl" to "https://github.com/SagerNet/sing-geosite/releases/latest/download/geosite.db",
        "rulesGeoipUrl" to "https://github.com/SagerNet/sing-geoip/releases/latest/download/geoip.db",
        "rulesUpdateInterval" to "24h",
        "urlTestInterval" to "5m",
        "urlTestTolerance" to "50",
        "autoTestPowerMode" to "normal",
        "fragmentLength" to "100-200",
        "fragmentInterval" to "10-20",
        "dnsRemote" to "https://1.1.1.1/dns-query",
        "dnsStrategyRemote" to "",
        "dnsDirect" to "local",
        "dnsStrategyDirect" to "",
        "dnsStrategyServer" to "",
        "sharePort" to "2081",
        "mixedPort" to "2080",
        "muxProtocol" to "h2mux",
        "muxMaxStreams" to "8",
        "testUrl" to "https://www.gstatic.com/generate_204",
        "testTimeout" to TEST_TIMEOUT_MS.toString(),
        "testConcurrency" to TEST_CONCURRENCY.toString(),
        "apiPort" to "9090",
        "appTLSVersion" to "1.2",
    )
    fun value(key:String,fallback:String="")=values[key] ?: fallback
    fun testTimeout(value:String)=(value.toIntOrNull() ?: TEST_TIMEOUT_MS).coerceIn(1000,TEST_TIMEOUT_MS)
    fun testConcurrency(value:String)=(value.toIntOrNull() ?: TEST_CONCURRENCY).coerceIn(1,16)
    /**
     * One-time idempotent migration from legacy default MTU 1500 to 9000.
     * Preserves custom values and never overrides a user who later reverts back to 1500.
     */
    fun withMigratedMtuDefault(data:AppData):AppData {
        if(data.settings[MTU_MIGRATION_KEY]==MTU_MIGRATION_VERSION) return data
        val next=LinkedHashMap(data.settings)
        val savedMtu=next["mtu"]?.trim().orEmpty()
        if(savedMtu.isEmpty() || savedMtu==LEGACY_DEFAULT_MTU) {
            next["mtu"]=DEFAULT_MTU
        }
        next[MTU_MIGRATION_KEY]=MTU_MIGRATION_VERSION
        return data.copy(settings=next)
    }
    /**
     * Normalizes MTU migration state at backup/reset restore boundaries before validation and persistence.
     * Preserves an existing device migration marker so restored explicit MTU values (e.g. 1500) are not
     * later rewritten by UI/:bg startup migration, and normalizes unmigrated devices deterministically.
     */
    fun withRestoredMtuMigrationState(incoming:AppData,currentSettings:Map<String,String>):AppData {
        if(incoming.settings[MTU_MIGRATION_KEY]==MTU_MIGRATION_VERSION) return incoming
        if(currentSettings[MTU_MIGRATION_KEY]==MTU_MIGRATION_VERSION) {
            return incoming.copy(settings=incoming.settings+(MTU_MIGRATION_KEY to MTU_MIGRATION_VERSION))
        }
        return withMigratedMtuDefault(incoming)
    }
}
