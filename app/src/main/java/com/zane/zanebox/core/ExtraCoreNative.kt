package com.zane.zanebox.core

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.Locale

/**
 * Android 14/15 Safer Dynamic Code Loading facade for on-demand Xray & mihomo shared libraries.
 * Never invokes `System.loadLibrary("extra_cores")`; enforces existence, non-writable 0444 mode,
 * and SHA-256 match against `extra-cores-manifest.json` before calling `System.load(absolutePath)`.
 */
object ExtraCoreNative {
    @Volatile
    private var activeLoadedKind: String? = null
    @Volatile
    private var taintedByPendingMismatch: Boolean = false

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
        if (spec.soBytes > 0L && soFile.length() != spec.soBytes) {
            return "${displayName(spec.kind)} 内核文件大小校验失败，请重新下载"
        }
        val actualSha = runCatching { sha256FileHex(soFile) }.getOrElse {
            return "${displayName(spec.kind)} 内核校验读取失败：${it.message ?: "IO 错误"}"
        }
        if (!actualSha.equals(spec.soSha256, ignoreCase = true)) {
            return "${displayName(spec.kind)} 内核 SHA-256 校验失败，请重新下载"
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
        val slotStore = CoreSlotStore(ExtraCoreManager.coresDir(context))
        val slotState = slotStore.readState(normalized)
        if (slotState.pendingSlot != null || slotState.activeSlot != null) {
            val slot = slotState.pendingSlot ?: slotState.activeSlot!!
            val soName = if (slotState.pendingSlot != null) slotState.pendingSoName else slotState.activeSoName
            val expectedSha = if (slotState.pendingSlot != null) slotState.pendingSha256 else slotState.activeSha256
            val expectedBytes = if (slotState.pendingSlot != null) slotState.pendingSoBytes else slotState.activeSoBytes
            val soFile = slotStore.slotFile(normalized, slot, soName)
            val err = slotStore.verifyInstalledSlotFile(soFile, expectedSha, expectedBytes, requireElf16k = true)
            if (err == null) return null
        }
        val manifest = runCatching { ExtraCoreManifest.load(context) }.getOrElse {
            return "内核清单读取失败：${it.message ?: "未知错误"}"
        }
        val spec = manifest[normalized] ?: return "不支持的附加内核：$kind"
        val soFile = File(ExtraCoreManager.coresDir(context), spec.soName)
        return verifyCoreFile(soFile, spec)
    }

    @Synchronized
    private fun ensureLoaded(context: Context, kind: String): Pair<String?, String?> {
        if (taintedByPendingMismatch) {
            return null to "当前外核进程已因版本校验失败被标记回收，禁止继续使用"
        }
        val normalized = kind.lowercase(Locale.ROOT)
        if (activeLoadedKind == normalized) {
            return normalized to null
        }
        val slotStore = CoreSlotStore(ExtraCoreManager.coresDir(context))
        val candidate = slotStore.prepareLoadCandidate(normalized, requireElf16k = true)
        if (candidate != null) {
            try {
                when (normalized) {
                    MultiCorePlanner.CORE_XRAY -> ExtraCoreXrayNative.loadFrom(candidate.file)
                    MultiCorePlanner.CORE_MIHOMO -> ExtraCoreMihomoNative.loadFrom(candidate.file)
                    else -> return null to "不支持的附加内核：$kind"
                }
                val ver = when (normalized) {
                    MultiCorePlanner.CORE_XRAY -> ExtraCoreXrayNative.version(normalized)
                    MultiCorePlanner.CORE_MIHOMO -> ExtraCoreMihomoNative.version(normalized)
                    else -> ""
                }.trim()
                if (ver.isBlank()) {
                    throw IllegalStateException("内核版本探针返回空")
                }
                if (candidate.isPending) {
                    // Strictly verify exact runtime version BEFORE committing pending -> active!
                    if (candidate.expectedRuntimeVersion.isNotBlank() &&
                        !CoreUpdateManager.matchesLoadedVersion(candidate.expectedRuntimeVersion, ver)
                    ) {
                        slotStore.rejectPendingSlot(
                            normalized,
                            "新内核 ${candidate.version} 版本不匹配（期望 ${candidate.expectedRuntimeVersion}，实际加载 $ver），已自动回退",
                        )
                        taintedByPendingMismatch = true
                        return null to "${displayName(normalized)} 版本不匹配：期望 ${candidate.expectedRuntimeVersion}，实际加载 $ver"
                    }
                    slotStore.commitPendingSlot(normalized)
                }
                activeLoadedKind = normalized
                return normalized to null
            } catch (t: Throwable) {
                if (candidate.isPending) {
                    slotStore.rejectPendingSlot(
                        normalized,
                        "新内核 ${candidate.version} 加载/探针失败（${t.message ?: t.javaClass.simpleName}），已自动回退",
                    )
                    taintedByPendingMismatch = true
                    return null to "${displayName(normalized)} 新内核加载失败：${t.message ?: t.javaClass.simpleName}"
                }
                // Fall through to legacy path if installed, otherwise return error.
                val legacyErr = tryLoadLegacy(context, normalized)
                if (legacyErr == null) return normalized to null
                return null to "${displayName(normalized)} 内核加载失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
        val legacyErr = tryLoadLegacy(context, normalized)
        return if (legacyErr == null) normalized to null else null to legacyErr
    }

    private fun tryLoadLegacy(context: Context, normalized: String): String? {
        val manifest = runCatching { ExtraCoreManifest.load(context) }.getOrElse {
            return "内核清单读取失败：${it.message ?: "未知错误"}"
        }
        val spec = manifest[normalized] ?: return "不支持的附加内核：$normalized"
        val soFile = File(ExtraCoreManager.coresDir(context), spec.soName)
        verifyCoreFile(soFile, spec)?.let { return it }
        return try {
            when (normalized) {
                MultiCorePlanner.CORE_XRAY -> ExtraCoreXrayNative.loadFrom(soFile)
                MultiCorePlanner.CORE_MIHOMO -> ExtraCoreMihomoNative.loadFrom(soFile)
                else -> return "不支持的附加内核：$normalized"
            }
            activeLoadedKind = normalized
            null
        } catch (e: UnsatisfiedLinkError) {
            "${displayName(normalized)} 内核加载失败：${e.message ?: "动态库不兼容"}"
        } catch (e: SecurityException) {
            "${displayName(normalized)} 内核被系统拒绝加载：${e.message ?: "权限受限"}"
        } catch (t: Throwable) {
            "${displayName(normalized)} 内核加载异常：${t.message ?: t.javaClass.simpleName}"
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
