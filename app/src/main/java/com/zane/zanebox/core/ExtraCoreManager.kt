package com.zane.zanebox.core

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class ExtraCorePackSpec(
    val kind: String,
    val assetName: String,
    val soName: String,
    val compressedSha256: String,
    val soSha256: String,
    val compressedBytes: Long,
    val soBytes: Long,
    val releaseTag: String,
    val url: String,
    val coreVersion: String = "",
)

enum class ExtraCoreInstallState {
    NOT_INSTALLED,
    DOWNLOADING,
    INSTALLED,
}

data class ExtraCoreStatus(
    val kind: String,
    val state: ExtraCoreInstallState,
    val installedBytes: Long = 0L,
    val compressedBytes: Long = 0L,
    val soBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String = "",
    val errorArg: String = "",
) {
    val isInstalled: Boolean get() = state == ExtraCoreInstallState.INSTALLED
    val isDownloading: Boolean get() = state == ExtraCoreInstallState.DOWNLOADING
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

object ExtraCoreManifest {
    const val ASSET_PATH = "extra-cores-manifest.json"
    private val hex64Regex = Regex("^[0-9a-fA-F]{64}$")

    fun parse(jsonText: String): Map<String, ExtraCorePackSpec> {
        val root = JSONObject(jsonText)
        require(root.optInt("schema", 0) == 1) { "不支持的内核清单版本" }
        val coresObj = root.getJSONObject("cores")
        val out = linkedMapOf<String, ExtraCorePackSpec>()
        val keys = coresObj.keys()
        while (keys.hasNext()) {
            val rawKind = keys.next()
            val kind = rawKind.lowercase(Locale.ROOT)
            if (kind != MultiCorePlanner.CORE_XRAY && kind != MultiCorePlanner.CORE_MIHOMO) continue
            val item = coresObj.getJSONObject(rawKind)
            val assetName = item.getString("assetName").trim()
            val soName = item.getString("soName").trim()
            val compressedSha256 = item.getString("compressedSha256").trim().lowercase(Locale.ROOT)
            val soSha256 = item.getString("soSha256").trim().lowercase(Locale.ROOT)
            val compressedBytes = item.getLong("compressedBytes")
            val soBytes = item.getLong("soBytes")
            val releaseTag = item.optString("releaseTag", root.optString("releaseTag", "")).trim()
            val coreVersion = item.optString("coreVersion", "").trim()
            val url = item.getString("url").trim()
            require(assetName.isNotEmpty() && !assetName.contains('/') && !assetName.contains('\\')) { "清单 assetName 无效" }
            require(soName.isNotEmpty() && !soName.contains('/') && !soName.contains('\\')) { "清单 soName 无效" }
            require(hex64Regex.matches(compressedSha256)) { "清单 compressedSha256 无效" }
            require(hex64Regex.matches(soSha256)) { "清单 soSha256 无效" }
            require(compressedBytes > 0L && soBytes > 0L) { "清单文件大小无效" }
            validateHttpUrl(url)
            out[kind] = ExtraCorePackSpec(
                kind = kind,
                assetName = assetName,
                soName = soName,
                compressedSha256 = compressedSha256,
                soSha256 = soSha256,
                compressedBytes = compressedBytes,
                soBytes = soBytes,
                releaseTag = releaseTag,
                url = url,
                coreVersion = coreVersion,
            )
        }
        return out
    }

    fun load(context: Context): Map<String, ExtraCorePackSpec> =
        context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }

    fun validateMirrorUrl(mirrorUrl: String) {
        val trimmed = mirrorUrl.trim()
        if (trimmed.isEmpty()) return
        val probe = trimmed
            .replace("{url}", "https://example.invalid/pack.so.xz")
            .replace("{asset}", "pack.so.xz")
        validateHttpUrl(probe)
    }

    fun resolveDownloadUrl(spec: ExtraCorePackSpec, mirrorUrl: String): String {
        val trimmed = mirrorUrl.trim()
        if (trimmed.isEmpty()) {
            validateHttpUrl(spec.url)
            return spec.url
        }
        validateMirrorUrl(trimmed)
        val resolved = when {
            trimmed.contains("{url}") -> trimmed.replace("{url}", spec.url)
            trimmed.contains("{asset}") -> trimmed.replace("{asset}", spec.assetName)
            else -> "${trimmed.trimEnd('/')}/${spec.assetName}"
        }
        validateHttpUrl(resolved)
        return resolved
    }

    internal fun validateHttpUrl(raw: String) {
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            throw IllegalArgumentException("请输入有效的 http/https 镜像地址")
        }
        require(uri.scheme in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "仅允许 http/https 地址且不可包含凭据"
        }
    }
}

internal fun sha256FileHex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(64 * 1024)
    FileInputStream(file).use { input ->
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().toHexStringLower()
}

private fun ByteArray.toHexStringLower(): String {
    val chars = CharArray(size * 2)
    val hex = "0123456789abcdef"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = hex[v ushr 4]
        chars[i * 2 + 1] = hex[v and 0x0F]
    }
    return String(chars)
}

internal fun enforceReadOnly0444(file: File) {
    val path = file.toPath()
    val posixApplied = runCatching {
        Files.setPosixFilePermissions(
            path,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.OTHERS_READ,
            ),
        )
    }.isSuccess
    if (!posixApplied) {
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, false)
    } else {
        file.setWritable(false, false)
        file.setReadable(true, false)
    }
    check(ExtraCoreNative.isReadOnly0444(file)) { "无法将内核文件设为只读 (0444)" }
}

private class HttpStatusException(val code: Int) : IOException("下载失败：HTTP %s")

/**
 * Manages on-demand downloading, SHA-256 verification, xz decompression, 0444 read-only installation,
 * cancellation, and removal of independent `xray` and `mihomo` shared libraries.
 */
class ExtraCoreManager(
    private val coresDir: File,
    private val manifestProvider: () -> Map<String, ExtraCorePackSpec>,
    private val unxz: (archivePath: String, outputPath: String) -> Unit = { archive, output ->
        RustCore.unxz(archive, output, MAX_UNCOMPRESSED_BYTES)
    },
    private val httpClientFactory: (proxyPort: Int?) -> OkHttpClient = ::defaultHttpClient,
    private val maxCompressedBytes: Long = MAX_COMPRESSED_BYTES,
    autoRefresh: Boolean = true,
) {
    constructor(context: Context, autoRefresh: Boolean = true) : this(
        coresDir = coresDir(context),
        manifestProvider = { ExtraCoreManifest.load(context.applicationContext) },
        autoRefresh = autoRefresh,
    )

    private class ActiveOp(
        val token: Long,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val call: AtomicReference<Call?> = AtomicReference(null),
    )

    private val opSeq = AtomicLong(0L)
    private val slotStore = CoreSlotStore(coresDir)
    private val kindLocks = ConcurrentHashMap<String, Any>()
    private val activeOps = ConcurrentHashMap<String, ActiveOp>()
    private val _statuses = MutableStateFlow<Map<String, ExtraCoreStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, ExtraCoreStatus>> = _statuses.asStateFlow()

    init {
        if (autoRefresh) refreshStatuses()
    }

    private fun kindLock(kind: String): Any = kindLocks.computeIfAbsent(kind) { Any() }

    fun manifest(): Map<String, ExtraCorePackSpec> = runCatching { manifestProvider() }.getOrDefault(emptyMap())

    fun specFor(kind: String): ExtraCorePackSpec? = manifest()[kind.lowercase(Locale.ROOT)]

    fun coreFile(kind: String): File? {
        val spec = specFor(kind) ?: return null
        return File(coresDir, spec.soName)
    }

    fun isDownloading(kind: String): Boolean {
        val normalized = kind.lowercase(Locale.ROOT)
        return synchronized(kindLock(normalized)) { activeOps.containsKey(normalized) }
    }

    fun isInstalled(kind: String, verifyHash: Boolean = false): Boolean {
        val normalized = kind.lowercase(Locale.ROOT)
        if (slotStore.hasInstalledSlot(normalized, verifyHash)) return true
        val spec = specFor(normalized) ?: return false
        val file = File(coresDir, spec.soName)
        if (!file.isFile || !ExtraCoreNative.isReadOnly0444(file)) return false
        if (spec.soBytes > 0L && file.length() != spec.soBytes) return false
        if (!verifyHash) return true
        return ExtraCoreNative.verifyCoreFile(file, spec) == null
    }

    fun refreshStatuses(): Map<String, ExtraCoreStatus> {
        val specs = manifest()
        val current = _statuses.value
        val next = linkedMapOf<String, ExtraCoreStatus>()
        for (kind in SUPPORTED_KINDS) {
            val existing = current[kind]
            if (existing != null && existing.isDownloading && activeOps.containsKey(kind)) {
                next[kind] = existing
                continue
            }
            val slotFile = slotStore.installedSlotFile(kind)
            val spec = specs[kind]
            if (spec == null && slotFile == null) {
                next[kind] = ExtraCoreStatus(kind = kind, state = ExtraCoreInstallState.NOT_INSTALLED)
                continue
            }
            val legacyFile = spec?.let { File(coresDir, it.soName) }
            val legacyInstalled = legacyFile != null && legacyFile.isFile && ExtraCoreNative.isReadOnly0444(legacyFile) &&
                (spec.soBytes <= 0L || legacyFile.length() == spec.soBytes)
            val activeFile = slotFile ?: legacyFile?.takeIf { legacyInstalled }
            val installed = activeFile != null
            next[kind] = ExtraCoreStatus(
                kind = kind,
                state = if (installed) ExtraCoreInstallState.INSTALLED else ExtraCoreInstallState.NOT_INSTALLED,
                installedBytes = activeFile?.length() ?: 0L,
                compressedBytes = spec?.compressedBytes ?: 0L,
                soBytes = spec?.soBytes ?: (activeFile?.length() ?: 0L),
                downloadedBytes = if (installed) (spec?.compressedBytes ?: 0L) else 0L,
                totalBytes = spec?.compressedBytes ?: 0L,
            )
        }
        _statuses.value = next
        return next
    }

    fun cancelDownload(kind: String) {
        val normalized = kind.lowercase(Locale.ROOT)
        val op = synchronized(kindLock(normalized)) {
            val current = activeOps[normalized] ?: return
            current.cancelled.set(true)
            current
        }
        op.call.get()?.cancel()
    }

    private fun checkCancelled(op: ActiveOp) {
        if (op.cancelled.get() || Thread.currentThread().isInterrupted) {
            throw CancellationException("已取消内核下载")
        }
    }

    suspend fun download(
        kind: String,
        mirrorUrl: String = "",
        proxyPort: Int? = null,
    ): File = withContext(Dispatchers.IO) {
        val normalized = kind.lowercase(Locale.ROOT)
        val spec = specFor(normalized) ?: throw IllegalArgumentException("不支持的附加内核")
        val downloadUrl = ExtraCoreManifest.resolveDownloadUrl(spec, mirrorUrl)

        val lock = kindLock(normalized)
        val op = synchronized(lock) {
            if (activeOps.containsKey(normalized)) {
                throw IllegalStateException("内核正在下载中")
            }
            val created = ActiveOp(token = opSeq.incrementAndGet())
            activeOps[normalized] = created
            updateStatus(
                ExtraCoreStatus(
                    kind = normalized,
                    state = ExtraCoreInstallState.DOWNLOADING,
                    compressedBytes = spec.compressedBytes,
                    soBytes = spec.soBytes,
                    downloadedBytes = 0L,
                    totalBytes = spec.compressedBytes,
                ),
            )
            created
        }

        val nonce = UUID.randomUUID().toString().replace("-", "").take(12)
        val xzTmp = File(coresDir, ".tmp-$normalized-$nonce.so.xz")
        val soTmp = File(coresDir, ".tmp-$normalized-$nonce.so")
        val target = File(coresDir, spec.soName)

        var terminalError: Pair<String, String>? = null
        var succeeded = false
        try {
            ensureCoresDir()
            checkCancelled(op)

            val client = httpClientFactory(proxyPort)
            val request = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "Locus-CoreDownloader/1.0")
                .build()
            val call = client.newCall(request)
            op.call.set(call)
            if (op.cancelled.get()) {
                call.cancel()
                throw CancellationException("已取消内核下载")
            }

            call.execute().use { response ->
                checkCancelled(op)
                if (!response.isSuccessful) {
                    throw HttpStatusException(response.code)
                }
                val body = response.body ?: throw IOException("下载响应为空")
                val declaredLen = body.contentLength()
                if (declaredLen > maxCompressedBytes) {
                    throw IllegalStateException("内核压缩包超过 128 MiB 限制")
                }
                val totalForProgress = if (declaredLen > 0L) declaredLen else spec.compressedBytes
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var written = 0L
                var lastReport = 0L

                body.byteStream().use { input ->
                    FileOutputStream(xzTmp).use { output ->
                        while (true) {
                            checkCancelled(op)
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n == 0) continue
                            written += n
                            if (written > maxCompressedBytes) {
                                throw IllegalStateException("内核压缩包超过 128 MiB 限制")
                            }
                            output.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            if (written - lastReport >= 128 * 1024 || written == totalForProgress) {
                                lastReport = written
                                updateStatus(
                                    ExtraCoreStatus(
                                        kind = normalized,
                                        state = ExtraCoreInstallState.DOWNLOADING,
                                        compressedBytes = spec.compressedBytes,
                                        soBytes = spec.soBytes,
                                        downloadedBytes = written,
                                        totalBytes = maxOf(totalForProgress, written),
                                    ),
                                )
                            }
                        }
                        output.fd.sync()
                    }
                }

                checkCancelled(op)
                val actualCompressedSha = digest.digest().toHexStringLower()
                if (!actualCompressedSha.equals(spec.compressedSha256, ignoreCase = true)) {
                    throw SecurityException("内核压缩包 SHA-256 校验失败，已拒绝安装")
                }
            }

            checkCancelled(op)
            unxz(xzTmp.absolutePath, soTmp.absolutePath)
            checkCancelled(op)

            if (!soTmp.isFile || (spec.soBytes > 0L && soTmp.length() != spec.soBytes)) {
                throw SecurityException("解压后的内核大小与清单不符，已拒绝安装")
            }
            val actualSoSha = sha256FileHex(soTmp)
            if (!actualSoSha.equals(spec.soSha256, ignoreCase = true)) {
                throw SecurityException("解压后的内核 SHA-256 校验失败，已拒绝安装")
            }
            checkCancelled(op)

            // Lock to 0444 BEFORE final atomic commit so the destination is never writable.
            enforceReadOnly0444(soTmp)
            synchronized(lock) {
                checkCancelled(op)
                moveAtomically(soTmp, target)
                enforceReadOnly0444(target)
                ExtraCoreNative.verifyCoreFile(target, spec)?.let { err ->
                    target.delete()
                    throw SecurityException(err)
                }
            }

            succeeded = true
            target
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (op.cancelled.get() || op.call.get()?.isCanceled() == true) {
                throw CancellationException("已取消内核下载")
            }
            terminalError = when (t) {
                is HttpStatusException -> "下载失败：HTTP %s" to t.code.toString()
                else -> (t.message?.takeIf { it.isNotBlank() } ?: "内核下载失败") to ""
            }
            throw t
        } finally {
            runCatching { if (xzTmp.exists()) xzTmp.delete() }
            runCatching { if (soTmp.exists()) soTmp.delete() }
            synchronized(lock) {
                if (activeOps[normalized]?.token == op.token) {
                    activeOps.remove(normalized)
                }
                val installedNow = target.isFile && ExtraCoreNative.isReadOnly0444(target) &&
                    (spec.soBytes <= 0L || target.length() == spec.soBytes)
                when {
                    succeeded -> updateStatus(
                        ExtraCoreStatus(
                            kind = normalized,
                            state = ExtraCoreInstallState.INSTALLED,
                            installedBytes = target.length(),
                            compressedBytes = spec.compressedBytes,
                            soBytes = spec.soBytes,
                            downloadedBytes = spec.compressedBytes,
                            totalBytes = spec.compressedBytes,
                        ),
                    )
                    terminalError != null -> updateStatus(
                        ExtraCoreStatus(
                            kind = normalized,
                            state = if (installedNow) ExtraCoreInstallState.INSTALLED else ExtraCoreInstallState.NOT_INSTALLED,
                            installedBytes = if (installedNow) target.length() else 0L,
                            compressedBytes = spec.compressedBytes,
                            soBytes = spec.soBytes,
                            totalBytes = spec.compressedBytes,
                            error = terminalError.first,
                            errorArg = terminalError.second,
                        ),
                    )
                    else -> updateStatus(
                        ExtraCoreStatus(
                            kind = normalized,
                            state = if (installedNow) ExtraCoreInstallState.INSTALLED else ExtraCoreInstallState.NOT_INSTALLED,
                            installedBytes = if (installedNow) target.length() else 0L,
                            compressedBytes = spec.compressedBytes,
                            soBytes = spec.soBytes,
                            downloadedBytes = if (installedNow) spec.compressedBytes else 0L,
                            totalBytes = spec.compressedBytes,
                        ),
                    )
                }
            }
        }
    }

    fun delete(kind: String): Boolean {
        val normalized = kind.lowercase(Locale.ROOT)
        val lock = kindLock(normalized)
        return synchronized(lock) {
            if (activeOps.containsKey(normalized)) {
                return@synchronized false
            }
            val spec = specFor(normalized) ?: return@synchronized false
            val target = File(coresDir, spec.soName)
            val deleted = if (target.exists()) {
                target.delete() && !target.exists()
            } else {
                false
            }
            coresDir.listFiles()?.forEach { child ->
                if (child.name.startsWith(".tmp-$normalized-")) {
                    runCatching { child.delete() }
                }
            }
            val stillInstalled = target.isFile && ExtraCoreNative.isReadOnly0444(target) &&
                (spec.soBytes <= 0L || target.length() == spec.soBytes)
            updateStatus(
                ExtraCoreStatus(
                    kind = normalized,
                    state = if (stillInstalled) ExtraCoreInstallState.INSTALLED else ExtraCoreInstallState.NOT_INSTALLED,
                    installedBytes = if (stillInstalled) target.length() else 0L,
                    compressedBytes = spec.compressedBytes,
                    soBytes = spec.soBytes,
                    downloadedBytes = if (stillInstalled) spec.compressedBytes else 0L,
                    totalBytes = spec.compressedBytes,
                ),
            )
            deleted
        }
    }

    private fun ensureCoresDir() {
        if (!coresDir.exists()) {
            check(coresDir.mkdirs() || coresDir.isDirectory) { "无法创建内核目录" }
        }
        runCatching {
            Files.setPosixFilePermissions(
                coresDir.toPath(),
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        }
    }

    private fun moveAtomically(src: File, dst: File) {
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun updateStatus(status: ExtraCoreStatus) {
        _statuses.value = _statuses.value + (status.kind to status)
    }

    companion object {
        const val MAX_COMPRESSED_BYTES: Long = 128L * 1024L * 1024L
        const val MAX_UNCOMPRESSED_BYTES: Long = 160L * 1024L * 1024L
        val SUPPORTED_KINDS = listOf(MultiCorePlanner.CORE_XRAY, MultiCorePlanner.CORE_MIHOMO)

        fun coresDir(context: Context): File = File(context.applicationContext.filesDir, "cores")

        fun defaultHttpClient(proxyPort: Int?): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
            if (proxyPort != null && proxyPort in 1..65535) {
                builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort)))
            } else {
                builder.proxy(Proxy.NO_PROXY)
            }
            return builder.build()
        }
    }
}
