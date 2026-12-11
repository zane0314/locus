package com.zane.zanebox

import com.zane.zanebox.data.AppData
import com.zane.zanebox.ui.AppleLight
import com.zane.zanebox.ui.RaycastDark
import com.zane.zanebox.ui.SootDark
import com.zane.zanebox.ui.VercelLight
import com.zane.zanebox.ui.allSkinPalettes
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
        assertEquals(listOf("prism","linear","claude","supabase","miro","soot","raycast","vercel","apple"),skins.map { it.first })
        assertEquals(listOf("棱镜流光","深夜线条","暖纸陶色","深色翡翠","明黄工作台","灯黑炭色","深空指令台","极简黑白工程","原生澄净"),skins.map { it.second })
        assertFalse(preferences.any { it.key=="launcherIcon" })
        assertFalse(preferences.any { it.key=="theme" })
        for((id,name) in skins) {
            assertEquals(id,resolvedUiSkin(id.uppercase()))
            for(language in listOf("en","zh-TW","ja","ko"))assertEquals(name,com.zane.zanebox.ui.translateText(name,language))
        }
    }
    @Test fun everySkinHasOneDistinctLauncherAlias() {
        val choices=preferenceSections(AppData()).flatMap { it.second }.single {it.key=="uiSkin"}.choices
        assertEquals(9,choices.map {launcherAliasForSkin(it.first)}.toSet().size)
        assertEquals(choices.map {it.first}.toSet(),skinNotificationIcons.keys)
        assertEquals(9,choices.map {skinNotificationIcon(it.first)}.toSet().size)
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

        assertTrue(RaycastDark.dark)
        assertTrue(contrast(RaycastDark.onSurface, RaycastDark.background) >= 16.0)
        assertTrue(contrast(RaycastDark.secondaryText, RaycastDark.background) >= 7.0)
        assertTrue(contrast(RaycastDark.onPrimary, RaycastDark.primary) >= 16.0)

        assertFalse(VercelLight.dark)
        assertTrue(contrast(VercelLight.onSurface, VercelLight.background) >= 16.0)
        assertTrue(contrast(VercelLight.secondaryText, VercelLight.background) >= 7.0)
        assertTrue(contrast(VercelLight.onPrimary, VercelLight.primary) >= 16.0)

        assertFalse(AppleLight.dark)
        assertTrue(contrast(AppleLight.onSurface, AppleLight.background) >= 14.0)
        assertTrue(contrast(AppleLight.secondaryText, AppleLight.background) >= 6.0)
        assertTrue(contrast(AppleLight.onPrimary, AppleLight.primary) >= 4.5)

        for (skin in listOf(RaycastDark, VercelLight, AppleLight)) {
            for (surface in listOf(skin.background, skin.surface, skin.surfaceElevated)) {
                assertTrue("${skin.name} secondaryText AA >= 4.5", contrast(skin.secondaryText, surface) >= 4.5)
                assertTrue("${skin.name} textTertiary AA >= 4.5", contrast(skin.textTertiary, surface) >= 4.5)
            }
        }

        // Home quick-control pills (route mode switcher & WebRTC toggle) use onSurface on surfaceElevated and chipSelectedBg.
        assertEquals(9, allSkinPalettes.size)
        for (skin in allSkinPalettes) {
            assertTrue("${skin.name} home pill inactive AA >= 4.5", contrast(skin.onSurface, skin.surfaceElevated) >= 4.5)
            assertTrue("${skin.name} home pill active AA >= 4.5", contrast(skin.onSurface, skin.chipSelectedBg) >= 4.5)
        }

        val backgrounds = listOf(
            androidx.compose.ui.graphics.Color(0xFFEAEBF3),
            androidx.compose.ui.graphics.Color(0xFF010102),
            androidx.compose.ui.graphics.Color(0xFFFAF9F5),
            androidx.compose.ui.graphics.Color(0xFF1C1C1C),
            androidx.compose.ui.graphics.Color.White,
            SootDark.background,
            RaycastDark.background,
            VercelLight.background,
            AppleLight.background,
        )
        assertEquals(9, backgrounds.toSet().size)
    }
}
