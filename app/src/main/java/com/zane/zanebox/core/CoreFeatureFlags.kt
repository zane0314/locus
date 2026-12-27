package com.zane.zanebox.core

import com.zane.zanebox.data.AppData
import java.io.File
import java.nio.file.Files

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

    private val LEGACY_ROOT_TEMP_REGEX = Regex("^\\.tmp-sing-box-[A-Za-z0-9._-]+\\.(so|so\\.xz|tmp)$")
    private val LEGACY_ROOT_SO_REGEX = Regex("^liblocus_singbox([._-][A-Za-z0-9._-]+)?\\.so$")
    private val LEGACY_STAGING_REGEX = Regex("^sing-box-[0-9a-f]{12}\\.so(\\.xz)?$")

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

    private fun deleteDirectoryNoFollow(dir: File): Boolean {
        val path = dir.toPath()
        if (Files.isSymbolicLink(path)) {
            return runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
        }
        val children = dir.listFiles() ?: return false
        for (child in children) {
            val childPath = child.toPath()
            if (Files.isSymbolicLink(childPath)) {
                runCatching { Files.deleteIfExists(childPath) }
            } else if (child.isDirectory) {
                deleteDirectoryNoFollow(child)
            } else {
                runCatching { Files.deleteIfExists(childPath) }
            }
        }
        return runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
    }

    /**
     * Safely removes legacy external `sing-box` A/B slot directories, root temp files, and
     * `.staging/sing-box-<12hex>.so[.xz]` artifacts left over from older versions.
     * Never follows symlinks and never touches `xray` or `mihomo` directories/files.
     */
    fun cleanupLegacySingBoxExternalFiles(coresDir: File): Int {
        if (!coresDir.exists() || !coresDir.isDirectory || Files.isSymbolicLink(coresDir.toPath())) return 0
        var removed = 0

        val singBoxDir = File(coresDir, MultiCorePlanner.CORE_SING_BOX)
        val singBoxPath = singBoxDir.toPath()
        if (Files.isSymbolicLink(singBoxPath)) {
            // Do not follow or delete targets outside coresDir.
        } else if (singBoxDir.isDirectory) {
            if (deleteDirectoryNoFollow(singBoxDir)) removed++
        }

        val stagingDir = File(coresDir, ".staging")
        val stagingPath = stagingDir.toPath()
        if (stagingDir.isDirectory && !Files.isSymbolicLink(stagingPath)) {
            stagingDir.listFiles()?.forEach { child ->
                val childPath = child.toPath()
                if (!Files.isSymbolicLink(childPath) && child.isFile && LEGACY_STAGING_REGEX.matches(child.name)) {
                    if (runCatching { Files.deleteIfExists(childPath) }.getOrDefault(false)) removed++
                }
            }
        }

        val children = coresDir.listFiles() ?: return removed
        for (child in children) {
            val name = child.name
            val isLegacyFile = name == "sing-box.json" ||
                name == "sing-box-state.json" ||
                LEGACY_ROOT_TEMP_REGEX.matches(name) ||
                LEGACY_ROOT_SO_REGEX.matches(name)
            val childPath = child.toPath()
            if (isLegacyFile && child.isFile && !Files.isSymbolicLink(childPath)) {
                if (runCatching { Files.deleteIfExists(childPath) }.getOrDefault(false)) removed++
            }
        }
        return removed
    }
}
