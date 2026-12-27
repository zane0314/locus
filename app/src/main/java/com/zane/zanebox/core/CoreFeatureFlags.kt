package com.zane.zanebox.core

import com.zane.zanebox.data.AppData
import java.io.File

/**
 * Centralized feature gates for Locus proxy cores and in-app core updates.
 *
 * Product decision (2026-12-27):
 * - Keep Xray / mihomo / CoreUpdateManager source files intact for future restoration.
 * - Hide multi-core UI switching and disable external core updates & manifest polling.
 * - Run strictly on the APK-bundled `liblocus_singbox.so`.
 */
object CoreFeatureFlags {
    const val MULTI_CORE_UI_ENABLED: Boolean = false
    const val CORE_UPDATE_ENABLED: Boolean = false

    fun effectiveProxyCore(raw: String?): String {
        if (!MULTI_CORE_UI_ENABLED) return MultiCorePlanner.CORE_SING_BOX
        return when (raw?.trim()?.lowercase(java.util.Locale.ROOT)) {
            MultiCorePlanner.CORE_XRAY -> MultiCorePlanner.CORE_XRAY
            MultiCorePlanner.CORE_MIHOMO -> MultiCorePlanner.CORE_MIHOMO
            else -> MultiCorePlanner.CORE_SING_BOX
        }
    }

    fun normalizeRuntimeData(data: AppData): AppData {
        if (MULTI_CORE_UI_ENABLED) return data
        val current = data.settings["proxyCore"]
        if (current == null || current == MultiCorePlanner.CORE_SING_BOX) return data
        return data.copy(settings = data.settings + ("proxyCore" to MultiCorePlanner.CORE_SING_BOX))
    }

    /**
     * Safely removes legacy external `sing-box` A/B slot directories and temp files left over from
     * older versions. Never touches `xray` or `mihomo` directories/files.
     */
    fun cleanupLegacySingBoxExternalFiles(coresDir: File): Int {
        if (!coresDir.exists() || !coresDir.isDirectory) return 0
        var removed = 0
        val singBoxDir = File(coresDir, MultiCorePlanner.CORE_SING_BOX)
        if (singBoxDir.exists()) {
            if (runCatching { singBoxDir.deleteRecursively() }.getOrDefault(false)) {
                removed++
            }
        }
        val children = coresDir.listFiles() ?: return removed
        for (child in children) {
            val name = child.name
            val isLegacySingBoxTemp = name.startsWith(".tmp-sing-box-") ||
                name.startsWith("liblocus_singbox") ||
                name == "sing-box.json" ||
                name == "sing-box-state.json"
            if (isLegacySingBoxTemp) {
                val ok = if (child.isDirectory) {
                    runCatching { child.deleteRecursively() }.getOrDefault(false)
                } else {
                    runCatching { child.delete() }.getOrDefault(false)
                }
                if (ok) removed++
            }
        }
        return removed
    }
}
