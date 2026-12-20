package com.zane.zanebox.core

import android.content.Context
import com.zane.zanebox.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import java.nio.file.Files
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
    LEGACY_FILE,
    NOT_INSTALLED,
}

data class CoreUpdateReminderItem(
    val kind: String,
    val displayName: String,
    val currentVersion: String,
    val targetVersion: String,
    val incompatibleReason: String = "",
)

data class CoreUpdateReminderState(
    val updatable: List<CoreUpdateReminderItem> = emptyList(),
    val incompatibleInstalled: List<CoreUpdateReminderItem> = emptyList(),
    val homeDismissed: Boolean = false,
    val lastCheckedAtMs: Long = 0L,
) {
    val showHomeBanner: Boolean get() = updatable.isNotEmpty() && !homeDismissed
    val showSettingsBanner: Boolean get() = updatable.isNotEmpty() || incompatibleInstalled.isNotEmpty()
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
    private val legacyManifestProvider: () -> Map<String, ExtraCorePackSpec> = { emptyMap() },
    private val defaultBuiltinSingBoxVersion: String = BuildConfig.BUILTIN_SINGBOX_VERSION,
    private val clock: () -> Long = System::currentTimeMillis,
    private val autoCheckIntervalMs: Long = AUTO_CHECK_INTERVAL_MS,
    private val autoCheckRetryCooldownMs: Long = AUTO_CHECK_RETRY_COOLDOWN_MS,
) {
    constructor(context: Context) : this(
        coresDir = ExtraCoreManager.coresDir(context),
        legacyManifestProvider = { ExtraCoreManifest.load(context.applicationContext) },
    )

    val slotStore = CoreSlotStore(coresDir)

    private data class InstalledCoreInfo(
        val installed: Boolean,
        val source: CoreSourceKind,
        val displayVersion: String,
        val compareVersion: String,
        val activeSlot: String?,
        val installedSha256: String,
    )

    private class ActiveDownload(
        val token: Long,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val call: AtomicReference<Call?> = AtomicReference(null),
    )

    private data class FileDigestKey(
        val path: String,
        val length: Long,
        val lastModified: Long,
    )

    private val seqGen = AtomicLong(0L)
    private val kindLocks = ConcurrentHashMap<String, Any>()
    private val activeDownloads = ConcurrentHashMap<String, ActiveDownload>()
    private val verifiedLegacyShaCache = ConcurrentHashMap<FileDigestKey, String>()
    private val checkLock = Any()
    @Volatile
    private var inflightCheck: CompletableDeferred<SignedCoreManifestV2>? = null
    @Volatile
    private var latestManifest: SignedCoreManifestV2? = null
    @Volatile
    private var lastCheckedAtMs: Long = 0L
    @Volatile
    private var lastAttemptAtMs: Long = 0L
    @Volatile
    private var lastKnownBuiltinSingBoxVersion: String = ""
    @Volatile
    private var dismissedHomeTargets: Map<String, String> = emptyMap()
    @Volatile
    private var reminderStateLoaded: Boolean = false

    private val _statuses = MutableStateFlow<Map<String, CoreManagedStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, CoreManagedStatus>> = _statuses.asStateFlow()

    private val _reminderState = MutableStateFlow(CoreUpdateReminderState())
    val reminderState: StateFlow<CoreUpdateReminderState> = _reminderState.asStateFlow()

    private fun kindLock(kind: String): Any = kindLocks.computeIfAbsent(kind) { Any() }

    fun currentManifest(): SignedCoreManifestV2? = latestManifest

    private fun ensureReminderPrefsLoaded() {
        if (!reminderStateLoaded) {
            synchronized(checkLock) {
                if (!reminderStateLoaded) {
                    dismissedHomeTargets = slotStore.readDismissedHomeTargets()
                    val cache = slotStore.readManifestCache()
                    if (cache != null) {
                        if (lastCheckedAtMs <= 0L) lastCheckedAtMs = cache.checkedAtMs
                        if (lastAttemptAtMs <= 0L) lastAttemptAtMs = cache.lastAttemptAtMs
                    }
                    reminderStateLoaded = true
                }
            }
        }
    }

    private fun resolveInstalledCore(
        kind: String,
        slotState: CoreSlotState,
        builtinSingBoxVersion: String,
        legacySpecs: Map<String, ExtraCorePackSpec>,
    ): InstalledCoreInfo {
        val activeFile = slotStore.activeSlotFile(kind, verifyHash = false)
        if (activeFile != null && slotState.activeSlot != null && slotState.activeVersion.isNotBlank()) {
            return InstalledCoreInfo(
                installed = true,
                source = CoreSourceKind.EXTERNAL_SLOT,
                displayVersion = slotState.activeVersion,
                compareVersion = slotState.activeVersion,
                activeSlot = slotState.activeSlot,
                installedSha256 = slotState.activeSha256,
            )
        }
        if (kind == MultiCorePlanner.CORE_SING_BOX) {
            val ver = builtinSingBoxVersion.ifBlank { lastKnownBuiltinSingBoxVersion }.ifBlank { defaultBuiltinSingBoxVersion }
            return InstalledCoreInfo(
                installed = true,
                source = CoreSourceKind.BUILTIN,
                displayVersion = ver.ifBlank { "内置保底" },
                compareVersion = ver,
                activeSlot = null,
                installedSha256 = "",
            )
        }
        val legacySpec = legacySpecs[kind]
        if (legacySpec != null) {
            val legacyFile = File(coresDir, legacySpec.soName)
            val basicValid = legacyFile.isFile &&
                !Files.isSymbolicLink(legacyFile.toPath()) &&
                ExtraCoreNative.isReadOnly0444(legacyFile) &&
                (legacySpec.soBytes <= 0L || legacyFile.length() == legacySpec.soBytes)
            if (basicValid) {
                val actualSha = cachedFileSha256(legacyFile)
                val shaValid = actualSha != null && actualSha.equals(legacySpec.soSha256, ignoreCase = true)
                if (shaValid) {
                    val resolvedVer = legacySpec.coreVersion.ifBlank { defaultLegacyCoreVersion(kind) }
                    return InstalledCoreInfo(
                        installed = true,
                        source = CoreSourceKind.LEGACY_FILE,
                        displayVersion = resolvedVer.ifBlank { "已安装" },
                        compareVersion = resolvedVer,
                        activeSlot = null,
                        installedSha256 = legacySpec.soSha256,
                    )
                }
            }
        }
        return InstalledCoreInfo(
            installed = false,
            source = CoreSourceKind.NOT_INSTALLED,
            displayVersion = "",
            compareVersion = "",
            activeSlot = null,
            installedSha256 = "",
        )
    }

    private fun cachedFileSha256(file: File): String? {
        val key = FileDigestKey(file.absolutePath, file.length(), file.lastModified())
        return verifiedLegacyShaCache[key] ?: runCatching { sha256FileHex(file) }.getOrNull()?.also { digest ->
            if (verifiedLegacyShaCache.size > 16) verifiedLegacyShaCache.clear()
            verifiedLegacyShaCache[key] = digest
        }
    }

    private fun defaultLegacyCoreVersion(kind: String): String = when (kind) {
        MultiCorePlanner.CORE_XRAY -> "26.11.09-676eaf66f8f0"
        MultiCorePlanner.CORE_MIHOMO -> "1.19.34"
        else -> ""
    }

    private fun isRemoteVersionNewer(remote: CoreReleaseSpec, installed: InstalledCoreInfo): Boolean {
        if (!installed.installed) return false
        if (installed.installedSha256.isNotEmpty() && installed.installedSha256.equals(remote.soSha256, ignoreCase = true)) {
            return false
        }
        if (installed.compareVersion.isNotBlank()) {
            return compareCoreVersions(remote.coreVersion, installed.compareVersion) > 0
        }
        return false
    }

    private fun coreDisplayName(kind: String): String = when (kind) {
        MultiCorePlanner.CORE_SING_BOX -> "sing-box"
        MultiCorePlanner.CORE_XRAY -> "Xray"
        MultiCorePlanner.CORE_MIHOMO -> "mihomo"
        else -> kind
    }

    fun restoreCachedManifest(builtinSingBoxVersion: String = ""): SignedCoreManifestV2? {
        synchronized(checkLock) {
            dismissedHomeTargets = slotStore.readDismissedHomeTargets()
            reminderStateLoaded = true
        }
        if (builtinSingBoxVersion.isNotBlank()) {
            lastKnownBuiltinSingBoxVersion = builtinSingBoxVersion
        }
        val cache = slotStore.readManifestCache()
        if (cache != null) {
            lastAttemptAtMs = maxOf(lastAttemptAtMs, cache.lastAttemptAtMs)
            if (cache.manifestBytes.isNotEmpty() && cache.signature.isNotEmpty()) {
                val persistedSeq = slotStore.readMaxManifestSeq()
                val verified = runCatching {
                    CoreManifestV2.verifyAndParse(
                        rawManifestBytes = cache.manifestBytes,
                        signature = cache.signature,
                        persistedMaxSeq = persistedSeq,
                        forceReinstall = false,
                        publicKeys = publicKeys,
                    )
                }.getOrNull()
                if (verified != null) {
                    latestManifest = verified
                    lastCheckedAtMs = cache.checkedAtMs
                }
            }
        } else {
            latestManifest = null
            lastCheckedAtMs = 0L
            lastAttemptAtMs = 0L
        }
        refreshStatuses(builtinSingBoxVersion)
        return latestManifest
    }

    fun dismissHomeReminder() {
        ensureReminderPrefsLoaded()
        val currentUpdatable = _reminderState.value.updatable
        if (currentUpdatable.isEmpty()) return
        val updated = LinkedHashMap(dismissedHomeTargets)
        currentUpdatable.forEach { item ->
            updated[item.kind] = item.targetVersion
        }
        dismissedHomeTargets = updated
        slotStore.writeDismissedHomeTargets(updated)
        refreshStatuses()
    }

    fun refreshStatuses(builtinSingBoxVersion: String = ""): Map<String, CoreManagedStatus> {
        ensureReminderPrefsLoaded()
        if (builtinSingBoxVersion.isNotBlank()) {
            lastKnownBuiltinSingBoxVersion = builtinSingBoxVersion
        }
        val effectiveBuiltinVer = builtinSingBoxVersion.ifBlank { lastKnownBuiltinSingBoxVersion }
        val manifest = latestManifest
        val existing = _statuses.value
        val legacySpecs = runCatching { legacyManifestProvider() }.getOrDefault(emptyMap())
        val next = linkedMapOf<String, CoreManagedStatus>()
        val updatableItems = mutableListOf<CoreUpdateReminderItem>()
        val incompatibleItems = mutableListOf<CoreUpdateReminderItem>()

        for (kind in CoreManifestV2.ALL_KINDS) {
            val slotState = slotStore.readState(kind)
            val installed = resolveInstalledCore(kind, slotState, effectiveBuiltinVer, legacySpecs)
            val remote = manifest?.cores?.get(kind)
            val incompat = remote?.compatibilityError(supportedAbiVersion, appVersionCode).orEmpty()
            val newer = remote != null && isRemoteVersionNewer(remote, installed)
            val notBlocked = remote != null && remote.coreVersion !in slotState.blockedVersions
            val updateAvailable = installed.installed && newer && notBlocked && incompat.isEmpty()

            if (remote != null) {
                if (updateAvailable) {
                    updatableItems.add(
                        CoreUpdateReminderItem(
                            kind = kind,
                            displayName = coreDisplayName(kind),
                            currentVersion = installed.displayVersion,
                            targetVersion = remote.coreVersion,
                        ),
                    )
                } else if (installed.installed && newer && notBlocked && incompat.isNotEmpty()) {
                    incompatibleItems.add(
                        CoreUpdateReminderItem(
                            kind = kind,
                            displayName = coreDisplayName(kind),
                            currentVersion = installed.displayVersion,
                            targetVersion = remote.coreVersion,
                            incompatibleReason = incompat,
                        ),
                    )
                }
            }

            val prev = existing[kind]
            if (prev != null && prev.downloading && activeDownloads.containsKey(kind)) {
                next[kind] = prev
                continue
            }
            next[kind] = CoreManagedStatus(
                kind = kind,
                source = installed.source,
                installedVersion = installed.displayVersion,
                activeSlot = installed.activeSlot,
                previousVersion = slotState.previousVersion,
                canRollbackPrevious = slotState.previousSlot != null,
                remoteVersion = remote?.coreVersion.orEmpty(),
                releaseNotes = remote?.releaseNotes.orEmpty(),
                incompatibleReason = incompat,
                updateAvailable = updateAvailable,
                lastRollbackReason = slotState.lastRollbackReason,
            )
        }
        val dismissed = dismissedHomeTargets
        val homeDismissed = updatableItems.isNotEmpty() && updatableItems.all { item ->
            dismissed[item.kind] == item.targetVersion
        }
        _statuses.value = next
        _reminderState.value = CoreUpdateReminderState(
            updatable = updatableItems,
            incompatibleInstalled = incompatibleItems,
            homeDismissed = homeDismissed,
            lastCheckedAtMs = lastCheckedAtMs,
        )
        return next
    }

    fun isAutoCheckDue(nowMs: Long = clock()): Boolean {
        ensureReminderPrefsLoaded()
        if (lastCheckedAtMs > 0L && nowMs - lastCheckedAtMs < autoCheckIntervalMs) {
            return false
        }
        if (lastAttemptAtMs > lastCheckedAtMs && nowMs - lastAttemptAtMs < autoCheckRetryCooldownMs) {
            return false
        }
        return true
    }

    suspend fun checkForUpdatesIfDue(
        manifestUrls: List<String> = CoreManifestV2.DEFAULT_MANIFEST_URLS,
        proxyPort: Int? = null,
        builtinSingBoxVersion: String = "",
    ): SignedCoreManifestV2? = withContext(Dispatchers.IO) {
        ensureReminderPrefsLoaded()
        val now = clock()
        if (!isAutoCheckDue(now)) {
            refreshStatuses(builtinSingBoxVersion)
            return@withContext latestManifest
        }
        try {
            runDedupedCheck(
                manifestUrls = manifestUrls,
                proxyPort = proxyPort,
                forceReinstall = false,
                builtinSingBoxVersion = builtinSingBoxVersion,
                recordAttemptOnFailure = true,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Silent failure on automatic check; preserve existing valid cache.
            refreshStatuses(builtinSingBoxVersion)
            null
        }
    }

    suspend fun checkForUpdates(
        manifestUrls: List<String> = CoreManifestV2.DEFAULT_MANIFEST_URLS,
        proxyPort: Int? = null,
        forceReinstall: Boolean = false,
        builtinSingBoxVersion: String = "",
    ): SignedCoreManifestV2 = runDedupedCheck(
        manifestUrls = manifestUrls,
        proxyPort = proxyPort,
        forceReinstall = forceReinstall,
        builtinSingBoxVersion = builtinSingBoxVersion,
        recordAttemptOnFailure = false,
    )

    private suspend fun runDedupedCheck(
        manifestUrls: List<String>,
        proxyPort: Int?,
        forceReinstall: Boolean,
        builtinSingBoxVersion: String,
        recordAttemptOnFailure: Boolean,
    ): SignedCoreManifestV2 {
        ensureReminderPrefsLoaded()
        if (builtinSingBoxVersion.isNotBlank()) {
            lastKnownBuiltinSingBoxVersion = builtinSingBoxVersion
        }
        var owner = false
        val deferred = synchronized(checkLock) {
            val existing = inflightCheck
            if (existing != null && !existing.isCompleted) {
                existing
            } else {
                owner = true
                CompletableDeferred<SignedCoreManifestV2>().also { inflightCheck = it }
            }
        }
        if (!owner) {
            return deferred.await()
        }
        return try {
            val result = withContext(Dispatchers.IO) {
                val now = clock()
                val persistedSeq = slotStore.readMaxManifestSeq()
                val bundle = CoreManifestV2.fetchSignedManifestWithRaw(
                    manifestUrls = manifestUrls,
                    proxyPort = proxyPort,
                    persistedMaxSeq = persistedSeq,
                    forceReinstall = forceReinstall,
                    publicKeys = publicKeys,
                    httpClientFactory = httpClientFactory,
                )
                slotStore.recordManifestSeq(bundle.manifest.manifestSeq)
                slotStore.writeManifestCache(bundle.rawManifestBytes, bundle.signature, now)
                latestManifest = bundle.manifest
                lastCheckedAtMs = now
                lastAttemptAtMs = now
                refreshStatuses(builtinSingBoxVersion)
                bundle.manifest
            }
            deferred.complete(result)
            result
        } catch (t: Throwable) {
            if (recordAttemptOnFailure && t !is CancellationException) {
                val now = clock()
                lastAttemptAtMs = now
                runCatching { slotStore.recordAutoCheckAttempt(now) }
            }
            deferred.completeExceptionally(t)
            throw t
        } finally {
            synchronized(checkLock) {
                if (inflightCheck === deferred) {
                    inflightCheck = null
                }
            }
        }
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
        const val AUTO_CHECK_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L
        const val AUTO_CHECK_RETRY_COOLDOWN_MS: Long = 30L * 60L * 1000L
        private val LOCUS_REV_REGEX = Regex("-locus\\.(\\d+)$", RegexOption.IGNORE_CASE)
        private val NUMERIC_PREFIX_REGEX = Regex("^(\\d+(?:\\.\\d+)*)")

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

        private fun parseComparableVersion(raw: String): Pair<List<Long>, Int>? {
            val norm = normalizeVersionToken(raw)
            if (norm.isEmpty()) return null
            val locusRev = LOCUS_REV_REGEX.find(norm)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val numericMatch = NUMERIC_PREFIX_REGEX.find(norm) ?: return null
            val parts = numericMatch.groupValues[1].split('.').mapNotNull { it.toLongOrNull() }
            if (parts.isEmpty()) return null
            return parts to locusRev
        }

        /**
         * Compares [remoteVersion] against [installedVersion].
         * Returns `> 0` only when [remoteVersion] is strictly newer than [installedVersion],
         * `0` when equal or incomparable, and `< 0` when older.
         */
        fun compareCoreVersions(remoteVersion: String, installedVersion: String): Int {
            val normRemote = normalizeVersionToken(remoteVersion)
            val normInstalled = normalizeVersionToken(installedVersion)
            if (normRemote.isEmpty() || normInstalled.isEmpty()) return 0
            if (normRemote.equals(normInstalled, ignoreCase = true)) return 0
            val parsedRemote = parseComparableVersion(normRemote) ?: return 0
            val parsedInstalled = parseComparableVersion(normInstalled) ?: return 0
            val (rParts, rRev) = parsedRemote
            val (iParts, iRev) = parsedInstalled
            val maxLen = maxOf(rParts.size, iParts.size)
            for (idx in 0 until maxLen) {
                val rv = rParts.getOrElse(idx) { 0L }
                val iv = iParts.getOrElse(idx) { 0L }
                if (rv != iv) return rv.compareTo(iv)
            }
            return rRev.compareTo(iRev)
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
