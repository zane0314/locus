package com.zane.zanebox.core

import android.content.Context
import android.util.Log
import com.zane.zanebox.config.writeAssetCommittedChecksum
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream

/**
 * Extracts APK-bundled `sing-box/geoip.db.xz`, `sing-box/geosite.db.xz`, and `yacd.zip`
 * into `filesDir/core-assets/` using `RustCore.unxz` and standard `ZipInputStream`,
 * replacing the legacy gomobile `golang.org/x/mobile/asset` extractor.
 */
object BundledAssetsExtractor {
    private const val TAG = "LinksAssets"
    private const val MAX_GEO_BYTES = 64L * 1024L * 1024L

    @Synchronized
    fun ensureExtracted(context: Context) {
        val assetsDir = File(context.filesDir, "core-assets").apply { mkdirs() }
        extractGeoIfMissing(context, assetsDir, "geoip")
        extractGeoIfMissing(context, assetsDir, "geosite")
        extractYacdIfNeeded(context, assetsDir)
    }

    private fun readApkAssetText(context: Context, path: String): String =
        context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }

    private fun extractGeoIfMissing(context: Context, assetsDir: File, kind: String) {
        val dst = File(assetsDir, "$kind.db")
        if (dst.isFile && dst.length() >= 16L) return
        val versionName = "$kind.version.txt"
        val assetVersion = runCatching { readApkAssetText(context, "sing-box/$versionName") }.getOrDefault("")
        val tmpXz = File(assetsDir, ".$kind.bundled.xz.tmp")
        val tmpDb = File(assetsDir, ".$kind.bundled.db.tmp")
        try {
            context.assets.open("sing-box/$kind.db.xz").use { input ->
                tmpXz.outputStream().use { output ->
                    input.copyTo(output, 65536)
                    output.fd.sync()
                }
            }
            RustCore.unxz(tmpXz.absolutePath, tmpDb.absolutePath, MAX_GEO_BYTES)
            Files.move(
                tmpDb.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            writeAssetCommittedChecksum(dst)
            if (assetVersion.isNotEmpty()) {
                File(assetsDir, versionName).writeText(assetVersion, Charsets.UTF_8)
            }
            Log.i(TAG, "extracted bundled $kind.db (version=$assetVersion)")
        } finally {
            tmpXz.delete()
            tmpDb.delete()
        }
    }

    private fun extractYacdIfNeeded(context: Context, assetsDir: File) {
        val yacdDir = File(assetsDir, "yacd")
        val indexFile = File(yacdDir, "index.html")
        val versionFile = File(assetsDir, "yacd.version.txt")
        val assetVersion = runCatching { readApkAssetText(context, "yacd.version.txt") }.getOrDefault("")
        val localVersion = if (versionFile.isFile) runCatching { versionFile.readText(Charsets.UTF_8).trim() }.getOrDefault("") else ""
        if (indexFile.isFile && assetVersion.isNotEmpty() && assetVersion == localVersion) return

        val staging = File(assetsDir, ".yacd-staging-${System.nanoTime()}").apply { mkdirs() }
        val unpacked = File(staging, "content").apply { mkdirs() }
        try {
            val canonicalRoot = unpacked.canonicalFile
            context.assets.open("yacd.zip").use { raw ->
                ZipInputStream(raw.buffered(65536)).use { zis ->
                    val buf = ByteArray(32768)
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val outFile = File(unpacked, entry.name)
                        val canonicalOut = outFile.canonicalFile
                        if (!canonicalOut.path.startsWith(canonicalRoot.path + File.separator)) {
                            throw SecurityException("yacd.zip 路径越界：${entry.name}")
                        }
                        if (entry.isDirectory) {
                            canonicalOut.mkdirs()
                        } else {
                            canonicalOut.parentFile?.mkdirs()
                            canonicalOut.outputStream().use { out ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        zis.closeEntry()
                    }
                }
            }
            val entries = unpacked.listFiles().orEmpty()
            val rootDir = if (entries.size == 1 && entries[0].isDirectory) entries[0] else unpacked
            check(File(rootDir, "index.html").isFile) { "yacd.zip 缺少 index.html" }
            val oldBackup = File(staging, "previous")
            val hadOld = yacdDir.exists()
            if (hadOld) {
                check(yacdDir.renameTo(oldBackup)) { "无法备份旧 yacd 目录" }
            }
            if (!rootDir.renameTo(yacdDir)) {
                if (hadOld) oldBackup.renameTo(yacdDir)
                error("无法替换 yacd 目录")
            }
            if (assetVersion.isNotEmpty()) {
                versionFile.writeText(assetVersion, Charsets.UTF_8)
            }
            Log.i(TAG, "extracted bundled yacd (version=$assetVersion)")
        } finally {
            staging.deleteRecursively()
        }
    }
}
