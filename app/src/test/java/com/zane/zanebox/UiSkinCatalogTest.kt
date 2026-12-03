package com.zane.zanebox

import com.zane.zanebox.data.AppData
import com.zane.zanebox.ui.SootDark
import com.zane.zanebox.ui.preferenceSections
import com.zane.zanebox.ui.resolvedUiSkin
import com.zane.zanebox.ui.launcherAliasForSkin
import com.zane.zanebox.runtime.skinNotificationIcons
import com.zane.zanebox.runtime.skinNotificationIcon
import org.junit.Assert.*
import org.junit.Test

class UiSkinCatalogTest {
    @Test fun fiveChineseSkinsReplaceIndependentLauncherChoice() {
        val preferences=preferenceSections(AppData()).flatMap { it.second }
        val skins=preferences.single { it.key=="uiSkin" }.choices
        assertEquals(listOf("prism","linear","claude","supabase","miro","soot"),skins.map { it.first })
        assertEquals(listOf("棱镜流光","深夜线条","暖纸陶色","深色翡翠","明黄工作台","灯黑炭色"),skins.map { it.second })
        assertFalse(preferences.any { it.key=="launcherIcon" })
        assertFalse(preferences.any { it.key=="theme" })
        for((id,name) in skins) {
            assertEquals(id,resolvedUiSkin(id.uppercase()))
            for(language in listOf("en","zh-TW","ja","ko"))assertEquals(name,com.zane.zanebox.ui.translateText(name,language))
        }
    }
    @Test fun everySkinHasOneDistinctLauncherAlias() {
        val choices=preferenceSections(AppData()).flatMap { it.second }.single {it.key=="uiSkin"}.choices
        assertEquals(6,choices.map {launcherAliasForSkin(it.first)}.toSet().size)
        assertEquals(choices.map {it.first}.toSet(),skinNotificationIcons.keys)
        assertEquals(6,choices.map {skinNotificationIcon(it.first)}.toSet().size)
        for((skin,_) in choices)assertEquals("launcher.${skin.replaceFirstChar {it.uppercase()}}Alias",launcherAliasForSkin(skin))
        assertEquals("launcher.PrismAlias",launcherAliasForSkin("spectrum"))
    }
    @Test fun retiredOrUnknownSkinsFallBackWithoutChangingStoredSettings() {
        for(skin in listOf("azure","spectrum","unknown","prism",""))assertEquals("prism",resolvedUiSkin(skin))
        assertEquals("linear",resolvedUiSkin("LINEAR"))
        val old=AppData(settings=mapOf("uiSkin" to "spectrum","theme" to "dark"))
        assertEquals("prism",resolvedUiSkin(old.setting("uiSkin")))
        assertEquals("spectrum",old.setting("uiSkin"));assertEquals("dark",old.setting("theme"))
    }
    @Test fun sootPaletteMeetsContrastTargets() {
        fun lum(color: androidx.compose.ui.graphics.Color): Double {
            fun ch(v: Float) = if (v <= 0.03928f) v / 12.92 else Math.pow(((v + 0.055) / 1.055), 2.4)
            return 0.2126 * ch(color.red) + 0.7152 * ch(color.green) + 0.0722 * ch(color.blue)
        }
        fun contrast(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color): Double {
            val l1 = maxOf(lum(a), lum(b)); val l2 = minOf(lum(a), lum(b))
            return (l1 + 0.05) / (l2 + 0.05)
        }
        assertTrue(contrast(SootDark.onSurface, SootDark.background) >= 16.0)
        assertTrue(contrast(SootDark.secondaryText, SootDark.background) >= 7.0)
        assertTrue(contrast(SootDark.onPrimary, SootDark.primary) >= 16.0)
    }
}
