package com.zane.zanebox

import com.zane.zanebox.data.AppData
import com.zane.zanebox.ui.*
import org.junit.Assert.*
import org.junit.Test

class SettingsApplyTest {
    @Test fun onlyKnownSafeFieldsAutoApplyAndPendingManualChangesBlockThem() {
        for(key in listOf("theme","autoStart","testTimeout","networkReset","showDirectSpeed","acquireWakeLock","sort_group_1","extraCoreMirrorUrl"))assertEquals(SettingsApply.LIVE,settingsApply(key))
        for(key in listOf("routeMode","blockWebRtc","sniff","dnsRemote","ipv6Mode","tunStack","muxEnabled","autoTestPowerMode"))assertEquals(SettingsApply.AUTO,settingsApply(key))
        for(key in listOf("serviceMode","mixedPort","globalCustomConfig","allowLan","perAppPackages","unknownFutureSetting"))assertEquals(SettingsApply.MANUAL,settingsApply(key))
        val applied=AppData()
        assertFalse(hasManualSettingsPending(applied,applied.copy(settings=mapOf("mixedPort" to "2080","serviceMode" to "vpn","sniff" to "false"))))
        assertTrue(hasManualSettingsPending(applied,applied.copy(settings=mapOf("mixedPort" to "2081"))))
        assertTrue(hasManualSettingsPending(applied,applied.copy(settings=mapOf("allowLan" to "true"))))
        assertTrue(hasManualSettingsPending(applied,applied.copy(settings=mapOf("clashApi" to "true"))))
        assertTrue(hasManualSettingsPending(applied,applied.copy(settings=mapOf("smart.google.target" to "node:2"))))
        assertTrue(hasManualSettingsPending(applied,applied.copy(settings=mapOf("smartRules.ai" to "DOMAIN,claude.ai"))))
        assertTrue(hasManualSettingsPending(applied,applied.copy(settings=mapOf("smartCustom.google.packages" to "com.android.vending"))))
        assertTrue(hasManualSettingsPending(applied,applied.copy(settings=mapOf("smartRules.google" to ""))))
        val prev=applied.copy(settings=mapOf("mixedPort" to "2080","smart.google.target" to "proxy","smartRules.google" to "DOMAIN,old.example","smartPolicyOrder" to "speed\ngoogle"))
        val saved=applied.copy(settings=mapOf("mixedPort" to "2081","smart.google.target" to "node:2","smartRules.google" to "DOMAIN,new.example","smartCustom.ai.packages" to "com.example.ai","smartPolicyOrder" to "google\nspeed","sniff" to "false"))
        val merged=preserveManualSettings(prev,saved)
        assertEquals("2080",merged.setting("mixedPort"))
        assertEquals("proxy",merged.setting("smart.google.target"))
        assertEquals("DOMAIN,old.example",merged.setting("smartRules.google"))
        assertEquals("speed\ngoogle",merged.setting("smartPolicyOrder"))
        assertEquals("",merged.setting("smartCustom.ai.packages"))
        assertEquals("false",merged.setting("sniff"))
    }
}
