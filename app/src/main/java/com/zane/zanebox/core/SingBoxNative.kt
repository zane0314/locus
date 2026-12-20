package com.zane.zanebox.core

import android.content.Context
import android.util.Log
import androidx.annotation.Keep
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

@Keep
interface SingBoxPlatformBridge {
    @Keep fun protectFd(fd: Int)
    @Keep fun openTun(tunOptionsUtf8: ByteArray, platformOptionsUtf8: ByteArray): Int
    @Keep fun useProcFS(): Boolean
    @Keep fun findConnectionOwner(ipProtocol: Int, sourceAddressUtf8: ByteArray, sourcePort: Int, destinationAddressUtf8: ByteArray, destinationPort: Int): Int
    @Keep fun packageNameByUid(uid: Int): ByteArray
    @Keep fun uidByPackageName(packageNameUtf8: ByteArray): Int
    @Keep fun wifiState(): ByteArray
    @Keep fun useOfficialAssets(): Boolean
    @Keep fun onProxySelected(selectorTagUtf8: ByteArray, tagUtf8: ByteArray)
    @Keep fun startDefaultInterfaceMonitor(monitorId: Long): Long
    @Keep fun closeDefaultInterfaceMonitor(token: Long)
    @Keep fun getInterfacesJson(): ByteArray
    @Keep fun localDnsRaw(): Boolean
    @Keep fun localDnsNetworkHandle(): Long
    @Keep fun localDnsLookup(networkUtf8: ByteArray, domainUtf8: ByteArray): ByteArray
    @Keep fun subDnsProtect(queryId: Long, fd: Int)
}

data class UrlTestDetailResult(
    val latency: Int,
    val fallback: Boolean,
    val link: String,
)

data class SpeedTestSnapshot(
    val stage: String,
    val downloadBitsPerSecond: Long,
    val uploadBitsPerSecond: Long,
    val latencyMs: Long,
    val error: String,
    val done: Boolean,
)

data class StunTestResult(
    val success: Boolean,
    val text: String,
)

data class LoadedSingBoxInfo(
    val version: String,
    val source: CoreSourceKind,
    val slot: String?,
    val abiVersion: Int,
)

/**
 * Versioned C-ABI/JNI facade for `liblocus_singbox.so` (replaces gomobile `libcore.aar`).
 *
 * Hard invariant: NEVER loaded in the main UI process (`ZaneApplication.mainProcess == true`)
 * to avoid ~40 MiB Go runtime overhead in UI and guarantee zero `SIGBUS` across A/B slot swaps.
 */
object SingBoxNative {
    private const val TAG = "LinksSingBoxNative"
    const val INTERFACE_TYPE_WIFI = 0
    const val INTERFACE_TYPE_CELLULAR = 1
    const val INTERFACE_TYPE_ETHERNET = 2
    const val INTERFACE_TYPE_OTHER = 3

    @Volatile private var loaded = false
    @Volatile private var probeFailedFatal = false
    @Volatile private var activeSource: CoreSourceKind = CoreSourceKind.BUILTIN
    @Volatile private var activeSlot: String? = null
    @Volatile private var loadedVersionText: String = ""
    @Volatile private var pendingCandidate: ResolvedCoreLoadCandidate? = null

    private val subDnsProtectors = ConcurrentHashMap<Long, (Int) -> Unit>()

    internal fun registerSubDnsProtector(queryId: Long, protect: (Int) -> Unit) {
        subDnsProtectors[queryId] = protect
    }

    internal fun unregisterSubDnsProtector(queryId: Long) {
        subDnsProtectors.remove(queryId)
    }

    internal fun dispatchSubDnsProtect(queryId: Long, fd: Int) {
        subDnsProtectors[queryId]?.invoke(fd)
    }

    @Synchronized
    fun ensureLoaded(context: Context): LoadedSingBoxInfo {
        check(!com.zane.zanebox.ZaneApplication.mainProcess) {
            "主 UI 进程禁止加载 liblocus_singbox.so"
        }
        check(!probeFailedFatal) {
            "当前后台进程已因新内核健康探针失败被标记回收，禁止继续使用失败内核"
        }
        if (loaded) {
            return LoadedSingBoxInfo(
                version = loadedVersionText,
                source = activeSource,
                slot = activeSlot,
                abiVersion = CoreManifestV2.APP_SUPPORTED_ABI_VERSION,
            )
        }
        val slotStore = CoreSlotStore(ExtraCoreManager.coresDir(context))
        val candidate = slotStore.prepareLoadCandidate(MultiCorePlanner.CORE_SING_BOX, requireElf16k = true)
        if (candidate != null) {
            try {
                System.load(candidate.file.absolutePath)
                val abi = nativeAbiVersion()
                if (abi != CoreManifestV2.APP_SUPPORTED_ABI_VERSION) {
                    throw IllegalStateException("ABI 版本不匹配 (so=$abi, app=${CoreManifestV2.APP_SUPPORTED_ABI_VERSION})")
                }
                val ver = nativeVersion().toString(Charsets.UTF_8).trim()
                if (ver.isEmpty()) {
                    throw IllegalStateException("sing-box nativeVersion 返回空")
                }
                loaded = true
                activeSource = CoreSourceKind.EXTERNAL_SLOT
                activeSlot = candidate.slot
                loadedVersionText = ver
                pendingCandidate = if (candidate.isPending) candidate else null
                Log.i(TAG, "loaded external sing-box slot=${candidate.slot} pending=${candidate.isPending} version=${ver.lineSequence().firstOrNull()}")
                return LoadedSingBoxInfo(ver, activeSource, activeSlot, abi)
            } catch (t: Throwable) {
                Log.e(TAG, "failed loading external sing-box slot=${candidate.slot} pending=${candidate.isPending}", t)
                if (candidate.isPending) {
                    slotStore.rejectPendingSlot(
                        MultiCorePlanner.CORE_SING_BOX,
                        "sing-box ${candidate.version} 加载失败（${t.message ?: t.javaClass.simpleName}），已自动回退",
                    )
                } else {
                    slotStore.resetToBuiltin(MultiCorePlanner.CORE_SING_BOX)
                }
                // Try fallback to active slot or built-in library in the same boot if System.load didn't bind symbols.
                val fallback = slotStore.prepareLoadCandidate(MultiCorePlanner.CORE_SING_BOX, requireElf16k = true)
                if (fallback != null && !fallback.isPending) {
                    System.load(fallback.file.absolutePath)
                    val abi = nativeAbiVersion()
                    check(abi == CoreManifestV2.APP_SUPPORTED_ABI_VERSION) { "回退槽位 ABI 不匹配" }
                    val ver = nativeVersion().toString(Charsets.UTF_8).trim()
                    loaded = true
                    activeSource = CoreSourceKind.EXTERNAL_SLOT
                    activeSlot = fallback.slot
                    loadedVersionText = ver
                    pendingCandidate = null
                    return LoadedSingBoxInfo(ver, activeSource, activeSlot, abi)
                }
            }
        }
        System.loadLibrary("locus_singbox")
        val abi = nativeAbiVersion()
        check(abi == CoreManifestV2.APP_SUPPORTED_ABI_VERSION) { "内置 sing-box ABI 不匹配 ($abi)" }
        val ver = nativeVersion().toString(Charsets.UTF_8).trim()
        loaded = true
        activeSource = CoreSourceKind.BUILTIN
        activeSlot = null
        loadedVersionText = ver
        pendingCandidate = null
        Log.i(TAG, "loaded builtin sing-box version=${ver.lineSequence().firstOrNull()}")
        return LoadedSingBoxInfo(ver, activeSource, activeSlot, abi)
    }

    class HealthProbeFailedException(message: String, cause: Throwable? = null) :
        IllegalStateException(message, cause)

    /**
     * Runs a minimal configuration health probe when a `pending` external `sing-box` slot is
     * being trial-booted. Commits the slot to `active` on success; on failure, blocklists and
     * rejects the pending slot AND marks this process fatally tainted so the caller recycles `:bg`
     * instead of continuing to execute the failed `.so` in memory.
     */
    @Synchronized
    fun verifyPendingSlotHealth(context: Context, validateProbe: () -> Unit) {
        val pending = pendingCandidate ?: return
        val slotStore = CoreSlotStore(ExtraCoreManager.coresDir(context))
        try {
            if (com.zane.zanebox.BuildConfig.DEBUG) {
                val faultMarker = java.io.File(
                    ExtraCoreManager.coresDir(context),
                    "${MultiCorePlanner.CORE_SING_BOX}/force_probe_fail_once",
                )
                if (faultMarker.isFile) {
                    faultMarker.delete()
                    throw IllegalStateException("debug-injected sing-box health probe failure")
                }
            }
            validateProbe()
            slotStore.commitPendingSlot(MultiCorePlanner.CORE_SING_BOX)
            pendingCandidate = null
            Log.i(TAG, "committed pending sing-box slot=${pending.slot} version=${pending.version}")
        } catch (t: Throwable) {
            slotStore.rejectPendingSlot(
                MultiCorePlanner.CORE_SING_BOX,
                "sing-box ${pending.version} 健康探针失败（${t.message ?: t.javaClass.simpleName}），已自动回退",
            )
            pendingCandidate = null
            probeFailedFatal = true
            throw HealthProbeFailedException("新内核健康探针失败，已标记回滚：${t.message}", t)
        }
    }

    fun loadedInfo(): LoadedSingBoxInfo = LoadedSingBoxInfo(
        version = loadedVersionText,
        source = activeSource,
        slot = activeSlot,
        abiVersion = CoreManifestV2.APP_SUPPORTED_ABI_VERSION,
    )

    private fun utf8(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)
    private fun str(b: ByteArray): String = b.toString(Charsets.UTF_8)

    private fun unwrapJson(rawBytes: ByteArray): Any? {
        val root = JSONObject(str(rawBytes))
        if (root.has("err")) {
            throw IllegalStateException(root.getString("err"))
        }
        val v = root.opt("ok")
        return if (v === JSONObject.NULL) null else v
    }

    fun abiVersion(): Int = nativeAbiVersion()
    fun version(): String = str(nativeVersion())

    fun initPlatform(
        process: String,
        cachePath: String,
        internalAssets: String,
        externalAssets: String,
        maxLogSizeKb: Int,
        logEnable: Boolean,
        bridge: SingBoxPlatformBridge,
    ) {
        val err = str(
            nativeInitPlatform(
                utf8(process),
                utf8(cachePath),
                utf8(internalAssets),
                utf8(externalAssets),
                maxLogSizeKb,
                logEnable,
                bridge,
            ),
        )
        if (err.isNotEmpty()) throw IllegalStateException(err)
    }

    fun setNetworkChangeResetConnections(enable: Boolean) = nativeSetNetworkChangeResetConnections(enable)
    fun resetAllConnections(system: Boolean) = nativeResetAllConnections(system)
    fun updateDefaultInterface(monitorId: Long, name: String, index: Int) =
        nativeUpdateDefaultInterface(monitorId, utf8(name), index)

    fun boxCreate(config: String, isTest: Boolean): Long =
        (unwrapJson(nativeBoxCreate(utf8(config), isTest)) as Number).toLong()

    fun boxSetV2rayStats(handle: Long, tags: String) = nativeBoxSetV2rayStats(handle, utf8(tags))
    fun boxSetAsMain(handle: Long) = nativeBoxSetAsMain(handle)

    fun boxStart(handle: Long) {
        val err = str(nativeBoxStart(handle))
        if (err.isNotEmpty()) throw IllegalStateException(err)
    }

    fun boxClose(handle: Long) {
        val err = str(nativeBoxClose(handle))
        if (err.isNotEmpty()) throw IllegalStateException(err)
    }

    fun boxRelease(handle: Long) = nativeBoxRelease(handle)
    fun boxQueryStats(handle: Long, tag: String, direction: String): Long =
        nativeBoxQueryStats(handle, utf8(tag), utf8(direction))

    fun boxSelectOutbound(handle: Long, tag: String): Boolean = nativeBoxSelectOutbound(handle, utf8(tag))
    fun boxSelectGroupOutbound(handle: Long, groupTag: String, tag: String): Boolean =
        nativeBoxSelectGroupOutbound(handle, utf8(groupTag), utf8(tag))

    fun boxApplyUrlTestResults(handle: Long, groupTag: String, resultsTsv: String, isAuto: Boolean): String =
        str(nativeBoxApplyUrlTestResults(handle, utf8(groupTag), utf8(resultsTsv), isAuto))

    fun boxUrlTestTouch(handle: Long, groupTag: String) = nativeBoxUrlTestTouch(handle, utf8(groupTag))
    fun boxUrlTestDueIn(handle: Long, groupTag: String): Long = nativeBoxUrlTestDueIn(handle, utf8(groupTag))
    fun boxUrlTestInFlight(handle: Long, groupTag: String): Boolean = nativeBoxUrlTestInFlight(handle, utf8(groupTag))
    fun boxUrlTestIfDue(handle: Long, groupTag: String, idleLimitMs: Long): Boolean =
        nativeBoxUrlTestIfDue(handle, utf8(groupTag), idleLimitMs)

    fun boxUrlTestRoundInfo(handle: Long, groupTag: String): String =
        str(nativeBoxUrlTestRoundInfo(handle, utf8(groupTag)))

    fun boxSleep(handle: Long) = nativeBoxSleep(handle)
    fun boxWake(handle: Long) = nativeBoxWake(handle)

    fun urlTestSingle(handle: Long, url: String, timeoutMs: Int): Int =
        (unwrapJson(nativeUrlTestSingle(handle, utf8(url), timeoutMs)) as Number).toInt()

    fun urlTestDetail(handle: Long, url: String, timeoutMs: Int): UrlTestDetailResult {
        val obj = unwrapJson(nativeUrlTestDetail(handle, utf8(url), timeoutMs)) as JSONObject
        return UrlTestDetailResult(
            latency = obj.getInt("latency"),
            fallback = obj.optBoolean("fallback", false),
            link = obj.optString("link", ""),
        )
    }

    fun speedTestCreate(
        profileKey: String,
        config: String,
        mode: String,
        timeoutMs: Int,
        serverList: String,
        fallbackList: String,
        downloadUrl: String,
    ): Long = (unwrapJson(
        nativeSpeedTestCreate(
            utf8(profileKey),
            utf8(config),
            utf8(mode),
            timeoutMs,
            utf8(serverList),
            utf8(fallbackList),
            utf8(downloadUrl),
        ),
    ) as Number).toLong()

    fun speedTestStart(handle: Long) {
        val err = str(nativeSpeedTestStart(handle))
        if (err.isNotEmpty()) throw IllegalStateException(err)
    }

    fun speedTestResult(handle: Long): SpeedTestSnapshot {
        val obj = unwrapJson(nativeSpeedTestResult(handle)) as JSONObject
        return SpeedTestSnapshot(
            stage = obj.optString("stage", ""),
            downloadBitsPerSecond = obj.optLong("downloadBitsPerSecond", 0L),
            uploadBitsPerSecond = obj.optLong("uploadBitsPerSecond", 0L),
            latencyMs = obj.optLong("latencyMs", 0L),
            error = obj.optString("error", ""),
            done = obj.optBoolean("done", false),
        )
    }

    fun speedTestCancel(handle: Long) = nativeSpeedTestCancel(handle)
    fun speedTestClose(handle: Long) = nativeSpeedTestClose(handle)

    fun stunTest(server: String): StunTestResult {
        val obj = unwrapJson(nativeStunTest(utf8(server))) as JSONObject
        return StunTestResult(
            success = obj.optBoolean("success", false),
            text = obj.optString("text", ""),
        )
    }

    fun httpGetViaBox(url: String, timeoutMs: Int = 8000): String =
        unwrapJson(nativeHttpGetViaBox(utf8(url), timeoutMs)) as String

    fun subDnsCreate(protectPath: String): Long = nativeSubDnsCreate(utf8(protectPath))

    fun subDnsLookup(handle: Long, serverJson: String, domain: String, strategy: String): String =
        unwrapJson(nativeSubDnsLookup(handle, utf8(serverJson), utf8(domain), utf8(strategy))) as String

    fun subDnsCancel(handle: Long) = nativeSubDnsCancel(handle)

    @JvmStatic private external fun nativeAbiVersion(): Int
    @JvmStatic private external fun nativeVersion(): ByteArray
    @JvmStatic private external fun nativeInitPlatform(
        process: ByteArray,
        cachePath: ByteArray,
        internalAssets: ByteArray,
        externalAssets: ByteArray,
        maxLogSizeKb: Int,
        logEnable: Boolean,
        bridge: SingBoxPlatformBridge,
    ): ByteArray
    @JvmStatic private external fun nativeSetNetworkChangeResetConnections(enable: Boolean)
    @JvmStatic private external fun nativeResetAllConnections(system: Boolean)
    @JvmStatic private external fun nativeUpdateDefaultInterface(monitorId: Long, name: ByteArray, index: Int)
    @JvmStatic private external fun nativeBoxCreate(config: ByteArray, isTest: Boolean): ByteArray
    @JvmStatic private external fun nativeBoxSetV2rayStats(handle: Long, tags: ByteArray)
    @JvmStatic private external fun nativeBoxSetAsMain(handle: Long)
    @JvmStatic private external fun nativeBoxStart(handle: Long): ByteArray
    @JvmStatic private external fun nativeBoxClose(handle: Long): ByteArray
    @JvmStatic private external fun nativeBoxRelease(handle: Long)
    @JvmStatic private external fun nativeBoxQueryStats(handle: Long, tag: ByteArray, direction: ByteArray): Long
    @JvmStatic private external fun nativeBoxSelectOutbound(handle: Long, tag: ByteArray): Boolean
    @JvmStatic private external fun nativeBoxSelectGroupOutbound(handle: Long, groupTag: ByteArray, tag: ByteArray): Boolean
    @JvmStatic private external fun nativeBoxApplyUrlTestResults(handle: Long, groupTag: ByteArray, resultsTsv: ByteArray, isAuto: Boolean): ByteArray
    @JvmStatic private external fun nativeBoxUrlTestTouch(handle: Long, groupTag: ByteArray)
    @JvmStatic private external fun nativeBoxUrlTestDueIn(handle: Long, groupTag: ByteArray): Long
    @JvmStatic private external fun nativeBoxUrlTestInFlight(handle: Long, groupTag: ByteArray): Boolean
    @JvmStatic private external fun nativeBoxUrlTestIfDue(handle: Long, groupTag: ByteArray, idleLimitMs: Long): Boolean
    @JvmStatic private external fun nativeBoxUrlTestRoundInfo(handle: Long, groupTag: ByteArray): ByteArray
    @JvmStatic private external fun nativeBoxSleep(handle: Long)
    @JvmStatic private external fun nativeBoxWake(handle: Long)
    @JvmStatic private external fun nativeUrlTestSingle(handle: Long, url: ByteArray, timeoutMs: Int): ByteArray
    @JvmStatic private external fun nativeUrlTestDetail(handle: Long, url: ByteArray, timeoutMs: Int): ByteArray
    @JvmStatic private external fun nativeSpeedTestCreate(
        profileKey: ByteArray,
        config: ByteArray,
        mode: ByteArray,
        timeoutMs: Int,
        serverList: ByteArray,
        fallbackList: ByteArray,
        downloadUrl: ByteArray,
    ): ByteArray
    @JvmStatic private external fun nativeSpeedTestStart(handle: Long): ByteArray
    @JvmStatic private external fun nativeSpeedTestResult(handle: Long): ByteArray
    @JvmStatic private external fun nativeSpeedTestCancel(handle: Long)
    @JvmStatic private external fun nativeSpeedTestClose(handle: Long)
    @JvmStatic private external fun nativeStunTest(server: ByteArray): ByteArray
    @JvmStatic private external fun nativeHttpGetViaBox(url: ByteArray, timeoutMs: Int): ByteArray
    @JvmStatic private external fun nativeSubDnsCreate(protectPath: ByteArray): Long
    @JvmStatic private external fun nativeSubDnsLookup(handle: Long, serverJson: ByteArray, domain: ByteArray, strategy: ByteArray): ByteArray
    @JvmStatic private external fun nativeSubDnsCancel(handle: Long)
}
