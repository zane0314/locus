package com.zane.zanebox.core

import android.content.Context
import com.zane.zanebox.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class CoreSourceKind {
    BUILTIN,
    EXTERNAL_SLOT,
    NOT_INSTALLED,
}

data class CoreManagedStatus(
    val kind: String,
    val source: CoreSourceKind,
    val installedVersion: String = "",
    val activeSlot: String? = null,
    val previousVersion: String = "",
    val canRollbackPrevious: Boolean = false,
    val remoteVersion: String = "",
    val releaseNotes: String = "",
    val incompatibleReason: String = "",
    val updateAvailable: Boolean = false,
    val downloading: Boolean = false,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val lastRollbackReason: String = "",
    val error: String = "",
) {
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Unified in-app updater for `sing-box`, `xray`, and `mihomo`:
 * - Fetches & verifies Ed25519-signed `cores-manifest.json` v2 (multi-source, proxy-first with direct fallback).
 * - Downloads `.so.xz` from ordered `urls[]` with optional mirror prefix, streaming progress, and cancellation.
 * - Decompresses via Rust `RustCore.unxz` (bounded), verifies dual SHA-256 + ELF 16 KiB + 0444 read-only.
 * - Stages into inactive A/B slot (`CoreSlotStore`) and recycles `:extraMain` + `:extraTest` for Xray/mihomo.
 */
class CoreUpdateManager(
    private val coresDir: File,
    private val unxz: (srcPath: String, dstPath: String, maxBytes: Long) -> Long = RustCore::unxz,
    private val httpClientFactory: (proxyPort: Int?) -> OkHttpClient = ExtraCoreManager::defaultHttpClient,
    private val publicKeys: Map<String, String> = CoreManifestV2.BUILTIN_PUBLIC_KEYS,
    private val supportedAbiVersion: Int = CoreManifestV2.APP_SUPPORTED_ABI_VERSION,
    private val appVersionCode: Int = BuildConfig.VERSION_CODE,
    private val requireElf16k: Boolean = true,
    private val maxCompressedBytes: Long = ExtraCoreManager.MAX_COMPRESSED_BYTES,
    private val maxUncompressedBytes: Long = ExtraCoreManager.MAX_UNCOMPRESSED_BYTES,
) {
    constructor(context: Context) : this(coresDir = ExtraCoreManager.coresDir(context))

    val slotStore = CoreSlotStore(coresDir)

    private class ActiveDownload(
        val token: Long,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val call: AtomicReference<Call?> = AtomicReference(null),
    )

    private val seqGen = AtomicLong(0L)
    private val kindLocks = ConcurrentHashMap<String, Any>()
    private val activeDownloads = ConcurrentHashMap<String, ActiveDownload>()
    @Volatile
    private var latestManifest: SignedCoreManifestV2? = null

    private val _statuses = MutableStateFlow<Map<String, CoreManagedStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, CoreManagedStatus>> = _statuses.asStateFlow()

    private fun kindLock(kind: String): Any = kindLocks.computeIfAbsent(kind) { Any() }

    fun currentManifest(): SignedCoreManifestV2? = latestManifest

    fun refreshStatuses(builtinSingBoxVersion: String = ""): Map<String, CoreManagedStatus> {
        val manifest = latestManifest
        val existing = _statuses.value
        val next = linkedMapOf<String, CoreManagedStatus>()
        for (kind in CoreManifestV2.ALL_KINDS) {
            val prev = existing[kind]
            if (prev != null && prev.downloading && activeDownloads.containsKey(kind)) {
                next[kind] = prev
                continue
            }
            val slotState = slotStore.readState(kind)
            val remote = manifest?.cores?.get(kind)
            val incompat = remote?.compatibilityError(supportedAbiVersion, appVersionCode).orEmpty()
            val hasActiveExternal = slotState.activeSlot != null && slotState.activeVersion.isNotEmpty()
            val source = when {
                hasActiveExternal -> CoreSourceKind.EXTERNAL_SLOT
                kind == MultiCorePlanner.CORE_SING_BOX -> CoreSourceKind.BUILTIN
                else -> CoreSourceKind.NOT_INSTALLED
            }
            val installedVer = when (source) {
                CoreSourceKind.EXTERNAL_SLOT -> slotState.activeVersion
                CoreSourceKind.BUILTIN -> builtinSingBoxVersion.ifBlank { "内置保底" }
                CoreSourceKind.NOT_INSTALLED -> ""
            }
            val updateAvailable = remote != null &&
                incompat.isEmpty() &&
                remote.coreVersion != installedVer &&
                remote.coreVersion !in slotState.blockedVersions
            next[kind] = CoreManagedStatus(
                kind = kind,
                source = source,
                installedVersion = installedVer,
                activeSlot = slotState.activeSlot,
                previousVersion = slotState.previousVersion,
                canRollbackPrevious = slotState.previousSlot != null,
                remoteVersion = remote?.coreVersion.orEmpty(),
                releaseNotes = remote?.releaseNotes.orEmpty(),
                incompatibleReason = incompat,
                updateAvailable = updateAvailable,
                lastRollbackReason = slotState.lastRollbackReason,
            )
        }
        _statuses.value = next
        return next
    }

    suspend fun checkForUpdates(
        manifestUrls: List<String> = CoreManifestV2.DEFAULT_MANIFEST_URLS,
        proxyPort: Int? = null,
        forceReinstall: Boolean = false,
        builtinSingBoxVersion: String = "",
    ): SignedCoreManifestV2 = withContext(Dispatchers.IO) {
        val persistedSeq = slotStore.readMaxManifestSeq()
        val verified = CoreManifestV2.fetchSignedManifest(
            manifestUrls = manifestUrls,
            proxyPort = proxyPort,
            persistedMaxSeq = persistedSeq,
            forceReinstall = forceReinstall,
            publicKeys = publicKeys,
            httpClientFactory = httpClientFactory,
        )
        slotStore.recordManifestSeq(verified.manifestSeq)
        latestManifest = verified
        refreshStatuses(builtinSingBoxVersion)
        verified
    }

    fun cancelDownload(kind: String) {
        val normalized = kind.lowercase(Locale.ROOT)
        val op = synchronized(kindLock(normalized)) {
            activeDownloads[normalized]?.also { it.cancelled.set(true) }
        }
        op?.call?.get()?.cancel()
    }

    /**
     * Downloads, verifies, decompresses, and stages [spec] into the inactive A/B slot.
     * Supports multi-source failover (`urls[]` + optional [mirrorUrl]) and proxy-first with
     * automatic direct fallback.
     */
    suspend fun downloadAndStage(
        spec: CoreReleaseSpec,
        mirrorUrl: String = "",
        proxyPort: Int? = null,
        forceReinstall: Boolean = false,
    ): CoreSlotState = withContext(Dispatchers.IO) {
        val normalized = spec.kind.lowercase(Locale.ROOT)
        spec.compatibilityError(supportedAbiVersion, appVersionCode)?.let { reason ->
            throw IllegalStateException(reason)
        }
        val currentSlotState = slotStore.readState(normalized)
        if (!forceReinstall && spec.coreVersion in currentSlotState.blockedVersions) {
            throw IllegalStateException("版本 ${spec.coreVersion} 曾启动失败并被拉黑，请勾选强制重装或等待新版本")
        }

        val candidateUrls = CoreManifestV2.resolveCandidateUrls(spec, mirrorUrl)
        val channels = if (proxyPort != null && proxyPort in 1..65535) listOf(proxyPort, null) else listOf(null)

        val lock = kindLock(normalized)
        val op = synchronized(lock) {
            if (activeDownloads.containsKey(normalized)) {
                throw IllegalStateException("内核正在下载中")
            }
            val created = ActiveDownload(token = seqGen.incrementAndGet())
            activeDownloads[normalized] = created
            updateDownloadingStatus(normalized, spec, 0L, spec.compressedBytes)
            created
        }

        val nonce = UUID.randomUUID().toString().replace("-", "").take(12)
        val stagingDir = File(coresDir, ".staging").apply { mkdirs() }
        val xzTmp = File(stagingDir, "$normalized-$nonce.so.xz")
        val soTmp = File(stagingDir, "$normalized-$nonce.so")

        try {
            var downloadedOk = false
            var lastErr: Throwable? = null

            outer@ for (url in candidateUrls) {
                for (channelPort in channels) {
                    checkCancelled(op)
                    xzTmp.delete()
                    try {
                        streamDownloadAndVerifySha256(
                            url = url,
                            proxyPort = channelPort,
                            spec = spec,
                            op = op,
                            xzTmp = xzTmp,
                        )
                        downloadedOk = true
                        break@outer
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (sec: SecurityException) {
                        // Tampered archive on this source: try next mirror/source, preserve security error.
                        lastErr = sec
                    } catch (t: Throwable) {
                        if (op.cancelled.get() || op.call.get()?.isCanceled() == true) {
                            throw CancellationException("已取消内核下载")
                        }
                        lastErr = t
                    }
                }
            }

            if (!downloadedOk) {
                throw lastErr ?: IOException("所有下载源均失败")
            }

            checkCancelled(op)
            val writtenBytes = unxz(xzTmp.absolutePath, soTmp.absolutePath, maxUncompressedBytes)
            checkCancelled(op)
            if (!soTmp.isFile || (spec.soBytes > 0L && (writtenBytes != spec.soBytes || soTmp.length() != spec.soBytes))) {
                throw SecurityException("解压后的内核大小与清单不符，已拒绝安装")
            }
            val actualSoSha = sha256FileHex(soTmp)
            if (!actualSoSha.equals(spec.soSha256, ignoreCase = true)) {
                throw SecurityException("解压后的内核 SHA-256 校验失败，已拒绝安装")
            }

            checkCancelled(op)
            val staged = slotStore.stageToInactiveSlot(
                kind = normalized,
                stagedSo = soTmp,
                spec = spec,
                requireElf16k = requireElf16k,
            )
            staged
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (op.cancelled.get() || op.call.get()?.isCanceled() == true) {
                throw CancellationException("已取消内核下载")
            }
            val cur = _statuses.value[normalized]
            if (cur != null) {
                _statuses.value = _statuses.value + (
                    normalized to cur.copy(
                        downloading = false,
                        error = t.message ?: "内核更新失败",
                    )
                    )
            }
            throw t
        } finally {
            runCatching { xzTmp.delete() }
            runCatching { soTmp.delete() }
            synchronized(lock) {
                if (activeDownloads[normalized]?.token == op.token) {
                    activeDownloads.remove(normalized)
                }
            }
            refreshStatuses()
        }
    }

    private fun checkCancelled(op: ActiveDownload) {
        if (op.cancelled.get() || Thread.currentThread().isInterrupted) {
            throw CancellationException("已取消内核下载")
        }
    }

    private fun streamDownloadAndVerifySha256(
        url: String,
        proxyPort: Int?,
        spec: CoreReleaseSpec,
        op: ActiveDownload,
        xzTmp: File,
    ) {
        val client = httpClientFactory(proxyPort)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Locus-CoreUpdater/2.0")
            .build()
        val call = client.newCall(req)
        op.call.set(call)
        if (op.cancelled.get()) {
            call.cancel()
            throw CancellationException("已取消内核下载")
        }
        call.execute().use { resp ->
            checkCancelled(op)
            if (!resp.isSuccessful) {
                throw IOException("下载失败：HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("下载响应为空")
            val declaredLen = body.contentLength()
            if (declaredLen > maxCompressedBytes) {
                throw IllegalStateException("内核压缩包超过 128 MiB 限制")
            }
            val totalForProgress = if (declaredLen > 0L) declaredLen else spec.compressedBytes
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            var written = 0L
            var lastReport = 0L

            body.byteStream().use { input ->
                FileOutputStream(xzTmp).use { output ->
                    while (true) {
                        checkCancelled(op)
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        written += n
                        if (written > maxCompressedBytes) {
                            throw IllegalStateException("内核压缩包超过 128 MiB 限制")
                        }
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        if (written - lastReport >= 128 * 1024 || written == totalForProgress) {
                            lastReport = written
                            updateDownloadingStatus(spec.kind, spec, written, maxOf(totalForProgress, written))
                        }
                    }
                    output.fd.sync()
                }
            }
            checkCancelled(op)
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(spec.compressedSha256, ignoreCase = true)) {
                throw SecurityException("内核压缩包 SHA-256 校验失败，已拒绝安装")
            }
        }
    }

    private fun updateDownloadingStatus(kind: String, spec: CoreReleaseSpec, downloaded: Long, total: Long) {
        val normalized = kind.lowercase(Locale.ROOT)
        val prev = _statuses.value[normalized] ?: CoreManagedStatus(
            kind = normalized,
            source = if (normalized == MultiCorePlanner.CORE_SING_BOX) CoreSourceKind.BUILTIN else CoreSourceKind.NOT_INSTALLED,
        )
        _statuses.value = _statuses.value + (
            normalized to prev.copy(
                remoteVersion = spec.coreVersion,
                releaseNotes = spec.releaseNotes,
                downloading = true,
                downloadedBytes = downloaded,
                totalBytes = total,
                error = "",
            )
            )
    }

    companion object {
        /**
         * Normalizes a runtime or manifest version string (first non-blank line, strips known core
         * prefixes like `Xray `, `mihomo `, `sing-box: `, takes the version token, strips leading `v`).
         */
        fun normalizeVersionToken(raw: String): String {
            var line = raw.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
            val lower = line.lowercase(Locale.ROOT)
            for (prefix in listOf("sing-box:", "sing-box ", "xray:", "xray ", "mihomo:", "mihomo ")) {
                if (lower.startsWith(prefix)) {
                    line = line.substring(prefix.length).trim()
                    break
                }
            }
            val token = line.split(Regex("\\s+")).firstOrNull().orEmpty().trim()
            return token.removePrefix("v").removePrefix("V")
        }

        /**
         * Strictly verifies that the actual version reported by a loaded extra-core process matches
         * the expected target version after normalization (NO arbitrary substring matching).
         */
        fun matchesLoadedVersion(expectedVersion: String, loadedVersion: String): Boolean {
            val normLoaded = normalizeVersionToken(loadedVersion)
            if (normLoaded.isEmpty()) return false
            if (expectedVersion.isBlank()) return true
            val normExpected = normalizeVersionToken(expectedVersion)
            if (normExpected.isEmpty()) return false
            return normLoaded.equals(normExpected, ignoreCase = true)
        }

        /**
         * Synchronously stops and recycles any running `:extraMain` and `:extraTest` child processes
         * so neither retains an old `libextra_xray.so` / `libextra_mihomo.so` mapping across
         * an in-app core update or rollback.
         *
         * Throws `IllegalStateException` if a live extra-core process fails to exit within timeout.
         */
        fun recycleExtraCoreProcesses(context: Context, timeoutMs: Long = 5_000L) {
            val app = context.applicationContext
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val runningProcs = runCatching { am?.runningAppProcesses.orEmpty().map { it.processName }.toSet() }
                .getOrDefault(emptySet())
            val targets = listOf(
                "${app.packageName}:extraMain" to ExtraCoreMainService::class.java,
                "${app.packageName}:extraTest" to ExtraCoreTestService::class.java,
            )
            for ((procName, svcClass) in targets) {
                if (procName in runningProcs) {
                    ExtraCoreClient(app, svcClass).forceStopAndAwaitExit(timeoutMs)
                    runCatching {
                        app.stopService(android.content.Intent(app, svcClass))
                    }
                    // Verify process is no longer listed in ActivityManager after death latch.
                    val deadline = System.currentTimeMillis() + 2_000L
                    while (System.currentTimeMillis() < deadline) {
                        val stillAlive = runCatching {
                            am?.runningAppProcesses.orEmpty().any { it.processName == procName }
                        }.getOrDefault(false)
                        if (!stillAlive) break
                        Thread.sleep(50)
                    }
                    val stillAlive = runCatching {
                        am?.runningAppProcesses.orEmpty().any { it.processName == procName }
                    }.getOrDefault(false)
                    if (stillAlive) {
                        throw IllegalStateException("外核进程 $procName 未能按期退出")
                    }
                }
            }
        }
    }
}
