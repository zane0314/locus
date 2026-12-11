package com.zane.zanebox.core

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Android 14/15 Safer Dynamic Code Loading facade for on-demand Xray & mihomo shared libraries.
 * Never invokes `System.loadLibrary("extra_cores")`; enforces existence, non-writable 0444 mode,
 * and SHA-256 match against `extra-cores-manifest.json` before calling `System.load(absolutePath)`.
 */
object ExtraCoreNative {
    @Volatile
    private var activeLoadedKind: String? = null

    private data class VerifiedFileStamp(
        val size: Long,
        val lastModifiedMillis: Long,
        val fileKey: Any?,
        val expectedSha256: String,
    )

    private val verifiedFileCache = ConcurrentHashMap<String, VerifiedFileStamp>()

    internal fun clearVerificationCache() {
        verifiedFileCache.clear()
    }

    internal fun displayName(kind: String): String = when (kind.lowercase(Locale.ROOT)) {
        MultiCorePlanner.CORE_XRAY -> "Xray"
        MultiCorePlanner.CORE_MIHOMO -> "mihomo"
        else -> kind
    }

    internal fun verifyCoreFile(soFile: File, spec: ExtraCorePackSpec): String? {
        if (!soFile.exists() || !soFile.isFile) {
            return "${displayName(spec.kind)} 内核尚未下载，请先下载后再使用"
        }
        val path = soFile.toPath()
        if (Files.isSymbolicLink(path)) {
            return "${displayName(spec.kind)} 内核文件路径不安全，请重新下载"
        }
        if (!isReadOnly0444(soFile)) {
            return "${displayName(spec.kind)} 内核文件权限不安全（非只读），请重新下载"
        }
        val attrs = runCatching {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()
        val size = attrs?.size() ?: soFile.length()
        if (spec.soBytes > 0L && size != spec.soBytes) {
            return "${displayName(spec.kind)} 内核文件大小校验失败，请重新下载"
        }
        val cacheKey = runCatching { soFile.canonicalPath }.getOrDefault(soFile.absolutePath)
        val expectedSha = spec.soSha256.lowercase(Locale.ROOT)
        val currentStamp = attrs?.let {
            VerifiedFileStamp(
                size = size,
                lastModifiedMillis = it.lastModifiedTime().toMillis(),
                fileKey = it.fileKey(),
                expectedSha256 = expectedSha,
            )
        }
        if (currentStamp != null && verifiedFileCache[cacheKey] == currentStamp) {
            return null
        }
        val actualSha = runCatching { sha256FileHex(soFile) }.getOrElse {
            verifiedFileCache.remove(cacheKey)
            return "${displayName(spec.kind)} 内核校验读取失败：${it.message ?: "IO 错误"}"
        }
        if (!actualSha.equals(expectedSha, ignoreCase = true)) {
            verifiedFileCache.remove(cacheKey)
            return "${displayName(spec.kind)} 内核 SHA-256 校验失败，请重新下载"
        }
        if (currentStamp != null) {
            verifiedFileCache[cacheKey] = currentStamp
        }
        return null
    }

    internal fun isReadOnly0444(file: File): Boolean {
        if (!file.isFile) return false
        val posix = runCatching { Files.getPosixFilePermissions(file.toPath()) }.getOrNull()
        if (posix != null) {
            val hasWrite = PosixFilePermission.OWNER_WRITE in posix ||
                PosixFilePermission.GROUP_WRITE in posix ||
                PosixFilePermission.OTHERS_WRITE in posix
            val hasRead = PosixFilePermission.OWNER_READ in posix
            return !hasWrite && hasRead
        }
        return !file.canWrite() && file.canRead()
    }

    fun verifyCoreReady(context: Context, kind: String): String? {
        val normalized = kind.lowercase(Locale.ROOT)
        val manifest = runCatching { ExtraCoreManifest.load(context) }.getOrElse {
            return "内核清单读取失败：${it.message ?: "未知错误"}"
        }
        val spec = manifest[normalized] ?: return "不支持的附加内核：$kind"
        val soFile = File(ExtraCoreManager.coresDir(context), spec.soName)
        return verifyCoreFile(soFile, spec)
    }

    @Synchronized
    private fun ensureLoaded(context: Context, kind: String): Pair<String?, String?> {
        val normalized = kind.lowercase(Locale.ROOT)
        val manifest = runCatching { ExtraCoreManifest.load(context) }.getOrElse {
            return null to "内核清单读取失败：${it.message ?: "未知错误"}"
        }
        val spec = manifest[normalized] ?: return null to "不支持的附加内核：$kind"
        val soFile = File(ExtraCoreManager.coresDir(context), spec.soName)
        verifyCoreFile(soFile, spec)?.let { return null to it }
        return try {
            when (normalized) {
                MultiCorePlanner.CORE_XRAY -> ExtraCoreXrayNative.loadFrom(soFile)
                MultiCorePlanner.CORE_MIHOMO -> ExtraCoreMihomoNative.loadFrom(soFile)
                else -> return null to "不支持的附加内核：$kind"
            }
            activeLoadedKind = normalized
            normalized to null
        } catch (e: UnsatisfiedLinkError) {
            null to "${displayName(normalized)} 内核加载失败：${e.message ?: "动态库不兼容"}"
        } catch (e: SecurityException) {
            null to "${displayName(normalized)} 内核被系统拒绝加载：${e.message ?: "权限受限"}"
        } catch (t: Throwable) {
            null to "${displayName(normalized)} 内核加载异常：${t.message ?: t.javaClass.simpleName}"
        }
    }

    fun start(context: Context, kind: String, config: String, protector: ExtraCoreProtect?): String {
        val (loaded, err) = ensureLoaded(context, kind)
        if (err != null || loaded == null) return err ?: "内核未就绪"
        return try {
            when (loaded) {
                MultiCorePlanner.CORE_XRAY -> ExtraCoreXrayNative.start(loaded, config, protector)
                MultiCorePlanner.CORE_MIHOMO -> ExtraCoreMihomoNative.start(loaded, config, protector)
                else -> "不支持的附加内核：$kind"
            }
        } catch (t: Throwable) {
            "${displayName(loaded)} 启动异常：${t.message ?: t.javaClass.simpleName}"
        }
    }

    fun stop(): String {
        val kind = activeLoadedKind ?: return ""
        return try {
            when (kind) {
                MultiCorePlanner.CORE_XRAY -> if (ExtraCoreXrayNative.isLoaded) ExtraCoreXrayNative.stop() else ""
                MultiCorePlanner.CORE_MIHOMO -> if (ExtraCoreMihomoNative.isLoaded) ExtraCoreMihomoNative.stop() else ""
                else -> ""
            }
        } catch (t: Throwable) {
            "${displayName(kind)} 停止异常：${t.message ?: t.javaClass.simpleName}"
        }
    }

    fun validate(context: Context, kind: String, config: String): String {
        val (loaded, err) = ensureLoaded(context, kind)
        if (err != null || loaded == null) return err ?: "内核未就绪"
        return try {
            when (loaded) {
                MultiCorePlanner.CORE_XRAY -> ExtraCoreXrayNative.validate(loaded, config)
                MultiCorePlanner.CORE_MIHOMO -> ExtraCoreMihomoNative.validate(loaded, config)
                else -> "不支持的附加内核：$kind"
            }
        } catch (t: Throwable) {
            "${displayName(loaded)} 配置校验异常：${t.message ?: t.javaClass.simpleName}"
        }
    }

    fun version(context: Context, kind: String): String {
        val (loaded, err) = ensureLoaded(context, kind)
        if (err != null || loaded == null) return ""
        return try {
            when (loaded) {
                MultiCorePlanner.CORE_XRAY -> ExtraCoreXrayNative.version(loaded)
                MultiCorePlanner.CORE_MIHOMO -> ExtraCoreMihomoNative.version(loaded)
                else -> ""
            }
        } catch (_: Throwable) {
            ""
        }
    }
}
