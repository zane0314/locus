package com.zane.zanebox.ui

import com.zane.zanebox.data.AppData

internal enum class SettingsApply { LIVE, AUTO, MANUAL }

/** These change permissions, service identity or exposed listeners; keep an explicit apply. */
internal val manualApplyDefaults=mapOf(
    "serviceMode" to "vpn","globalCustomConfig" to "","mixedPort" to "2080","apiPort" to "9090",
    "allowLan" to "false","shareEnabled" to "false","sharePort" to "2081","disableMixedInbound" to "false",
    "appendHttpProxy" to "false","httpProxyBypass" to "","globalAllowInsecure" to "false","clashApi" to "false","strictRoute" to "true",
    "perAppEnabled" to "false","perAppMode" to "exclude","perAppPackages" to "")
private val liveSettings=setOf(
    "browseGroupId","theme","uiSkin","launcherIcon","appLanguage","showBottomBar","alwaysShowAddress","hideFromRecentApps","confirmProfileDelete",
    "autoStart","showDirectSpeed","showGroupInNotification","acquireWakeLock","networkReset","wakeResetConnections",
    "testTimeout","testConcurrency","autoTestSelectedNode","rulesProvider","rulesGeoipUrl","rulesGeositeUrl","rulesUpdateInterval","rulesUpdateDelay",
    "allowInsecureOnRequest","appTLSVersion","webdavUrl","webdavUser","webdavPassword","exitProbeUrl","extraCoreMirrorUrl")
private val autoSettings=setOf(
    "proxyCore","routeMode","blockWebRtc","tunStack","mtu","statsEnabled","meteredNetwork","logLevel","bypassLan","bypassLanInCore","concurrentDial","sniff","resolveDestination",
    "ipv6Mode","ipv6","dnsStrategy","dnsRemote","dnsDirect","dnsStrategyRemote","dnsStrategyDirect","dnsStrategyServer","domainStrategy","dnsHosts",
    "enableDnsRouting","fakeDns","testUrl","unifiedDelay","tcpConcurrent","urlTestInterval","urlTestTolerance","autoTestPowerMode","enableTLSFragment","muxEnabled","muxProtocol","muxMaxStreams","muxPadding")
internal fun settingsApply(key:String):SettingsApply=when {
    key in liveSettings || key.startsWith("sort_group_") || key.startsWith("sort_mode_group_") -> SettingsApply.LIVE
    key in autoSettings -> SettingsApply.AUTO
    else -> SettingsApply.MANUAL
}
private fun isSmartSettingKey(key:String)=key.startsWith("smart.") || key.startsWith("smartRules.") || key.startsWith("smartCustom.") || key.startsWith("smartUrl.")

internal fun hasManualSettingsPending(applied:AppData,pending:AppData)=
    manualApplyDefaults.any { (key,default)->applied.setting(key,default)!=pending.setting(key,default) } ||
    (applied.settings.keys+pending.settings.keys).any { key -> isSmartSettingKey(key) && applied.settings[key]!=pending.settings[key] }

internal fun preserveManualSettings(previous:AppData,saved:AppData):AppData {
    val base=saved.settings.filterKeys { !isSmartSettingKey(it) && it!="smartPolicyOrder" }
    val prevSmart=previous.settings.filterKeys { isSmartSettingKey(it) || it=="smartPolicyOrder" }
    val prevManual=manualApplyDefaults.mapValues { (key,default)->previous.setting(key,default) }
    return saved.copy(settings=base+prevSmart+prevManual)
}
