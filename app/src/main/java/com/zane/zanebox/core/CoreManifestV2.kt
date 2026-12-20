package com.zane.zanebox.core

import com.zane.zanebox.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

data class CoreReleaseSpec(
    val kind: String,
    val coreVersion: String,
    val upstreamVersion: String,
    val abiVersion: Int,
    val minAppVersionCode: Int,
    val soName: String,
    val assetName: String,
    val compressedSha256: String,
    val compressedBytes: Long,
    val soSha256: String,
    val soBytes: Long,
    val releaseNotes: String,
    val urls: List<String>,
) {
    fun compatibilityError(
        supportedAbiVersion: Int = CoreManifestV2.APP_SUPPORTED_ABI_VERSION,
        appVersionCode: Int = BuildConfig.VERSION_CODE,
    ): String? {
        if (abiVersion != supportedAbiVersion) {
            return "该内核版本需要更新 Locus 主程序 (ABI=$abiVersion, 当前支持=$supportedAbiVersion)"
        }
        if (appVersionCode < minAppVersionCode) {
            return "该内核版本需要更新 Locus 主程序 (最低版本码=$minAppVersionCode, 当前=$appVersionCode)"
        }
        return null
    }

    fun isCompatible(
        supportedAbiVersion: Int = CoreManifestV2.APP_SUPPORTED_ABI_VERSION,
        appVersionCode: Int = BuildConfig.VERSION_CODE,
    ): Boolean = compatibilityError(supportedAbiVersion, appVersionCode) == null
}

data class SignedCoreManifestV2(
    val schema: Int,
    val manifestSeq: Long,
    val publishedAt: String,
    val abi: String,
    val keyId: String,
    val cores: Map<String, CoreReleaseSpec>,
)

data class VerifiedManifestBundle(
    val manifest: SignedCoreManifestV2,
    val rawManifestBytes: ByteArray,
    val signature: String,
)

object CoreManifestV2 {
    const val SCHEMA_VERSION = 2
    const val APP_SUPPORTED_ABI_VERSION = 1
    const val EXPECTED_ABI = "arm64-v8a"
    const val DEFAULT_KEY_ID = "v1"
    const val MAX_MANIFEST_BYTES = 1024 * 1024L

    val ALL_KINDS = listOf(
        MultiCorePlanner.CORE_SING_BOX,
        MultiCorePlanner.CORE_XRAY,
        MultiCorePlanner.CORE_MIHOMO,
    )

    private val hex64Regex = Regex("^[0-9a-fA-F]{64}$")

    /**
     * Built-in Ed25519 verifying keys indexed by `keyId` for zero-downtime key rotation.
     * Injected at build time via `BuildConfig.CORE_MANIFEST_PUBKEY_V1` and guarded by
     * `verifyReleaseCoreManifestKey` so test keys can never enter a Release APK.
     * Private keys never enter the repository.
     */
    val BUILTIN_PUBLIC_KEYS: Map<String, String> = buildMap {
        val v1 = BuildConfig.CORE_MANIFEST_PUBKEY_V1.trim().lowercase(Locale.ROOT)
        if (hex64Regex.matches(v1)) {
            put("v1", v1)
        }
    }

    val DEFAULT_MANIFEST_URLS: List<String> = listOf(
        "https://github.com/zane0314/locus/releases/latest/download/cores-manifest.json",
    )

    /**
     * Verifies Ed25519 signature, schema v2 structure, `manifestSeq` anti-replay/anti-downgrade,
     * and per-core metadata. Does NOT throw on incompatible `abiVersion` or `minAppVersionCode`
     * so callers can still display a clear upgrade hint in UI while blocking download/load.
     */
    fun verifyAndParse(
        rawManifestBytes: ByteArray,
        signature: String,
        persistedMaxSeq: Long = 0L,
        forceReinstall: Boolean = false,
        publicKeys: Map<String, String> = BUILTIN_PUBLIC_KEYS,
    ): SignedCoreManifestV2 {
        require(rawManifestBytes.isNotEmpty() && rawManifestBytes.size <= MAX_MANIFEST_BYTES) {
            "内核清单大小无效"
        }
        val sigTrimmed = signature.trim()
        if (sigTrimmed.isEmpty()) {
            throw SecurityException("缺少内核清单 Ed25519 签名")
        }

        val jsonText = rawManifestBytes.toString(Charsets.UTF_8)
        val root = try {
            JSONObject(jsonText)
        } catch (e: Exception) {
            throw IllegalArgumentException("内核清单 JSON 解析失败", e)
        }

        val keyId = root.optString("keyId", DEFAULT_KEY_ID).trim().ifEmpty { DEFAULT_KEY_ID }
        val publicKey = publicKeys[keyId]
            ?: throw SecurityException("未知的内核清单签名公钥 keyId=$keyId")

        val validSig = try {
            RustCore.verifyEd25519(publicKey, rawManifestBytes, sigTrimmed)
        } catch (e: Exception) {
            throw SecurityException("内核清单签名校验异常：${e.message}", e)
        }
        if (!validSig) {
            throw SecurityException("内核清单 Ed25519 签名校验失败，已拒绝应用")
        }

        val schema = root.optInt("schema", 0)
        require(schema == SCHEMA_VERSION) { "不支持的内核清单版本：schema=$schema" }

        val abi = root.optString("abi", "").trim()
        require(abi == EXPECTED_ABI) { "内核清单架构不匹配：$abi" }

        val manifestSeq = root.optLong("manifestSeq", 0L)
        require(manifestSeq > 0L) { "内核清单 manifestSeq 无效" }
        if (!forceReinstall && persistedMaxSeq > 0L && manifestSeq < persistedMaxSeq) {
            throw SecurityException("检测到内核清单降级/回放 (seq=$manifestSeq < $persistedMaxSeq)，已拒绝")
        }

        val publishedAt = root.optString("publishedAt", "").trim()
        val coresObj = root.getJSONObject("cores")
        val out = linkedMapOf<String, CoreReleaseSpec>()
        val keys = coresObj.keys()
        while (keys.hasNext()) {
            val rawKind = keys.next()
            val kind = rawKind.lowercase(Locale.ROOT)
            if (kind !in ALL_KINDS) continue
            val item = coresObj.getJSONObject(rawKind)
            val coreVersion = item.getString("coreVersion").trim()
            val upstreamVersion = item.optString("upstreamVersion", coreVersion).trim()
            val abiVersion = item.getInt("abiVersion")
            val minAppVersionCode = item.optInt("minAppVersionCode", 1)
            val soName = item.getString("soName").trim()
            val assetName = item.getString("assetName").trim()
            val compressedSha256 = item.getString("compressedSha256").trim().lowercase(Locale.ROOT)
            val compressedBytes = item.getLong("compressedBytes")
            val soSha256 = item.getString("soSha256").trim().lowercase(Locale.ROOT)
            val soBytes = item.getLong("soBytes")
            val releaseNotes = item.optString("releaseNotes", "").trim()
            val urlsArr: JSONArray = item.getJSONArray("urls")
            val urls = ArrayList<String>(urlsArr.length())
            for (i in 0 until urlsArr.length()) {
                val u = urlsArr.getString(i).trim()
                if (u.isNotEmpty()) {
                    ExtraCoreManifest.validateHttpUrl(u)
                    urls.add(u)
                }
            }
            require(coreVersion.isNotEmpty()) { "清单 $kind 缺少 coreVersion" }
            require(abiVersion > 0) { "清单 $kind abiVersion 无效" }
            require(minAppVersionCode > 0) { "清单 $kind minAppVersionCode 无效" }
            require(soName.isNotEmpty() && !soName.contains('/') && !soName.contains('\\')) { "清单 $kind soName 无效" }
            require(assetName.isNotEmpty() && !assetName.contains('/') && !assetName.contains('\\')) { "清单 $kind assetName 无效" }
            require(hex64Regex.matches(compressedSha256)) { "清单 $kind compressedSha256 无效" }
            require(hex64Regex.matches(soSha256)) { "清单 $kind soSha256 无效" }
            require(compressedBytes > 0L && soBytes > 0L) { "清单 $kind 文件大小无效" }
            require(urls.isNotEmpty()) { "清单 $kind 缺少下载地址 urls[]" }

            out[kind] = CoreReleaseSpec(
                kind = kind,
                coreVersion = coreVersion,
                upstreamVersion = upstreamVersion,
                abiVersion = abiVersion,
                minAppVersionCode = minAppVersionCode,
                soName = soName,
                assetName = assetName,
                compressedSha256 = compressedSha256,
                compressedBytes = compressedBytes,
                soSha256 = soSha256,
                soBytes = soBytes,
                releaseNotes = releaseNotes,
                urls = urls,
            )
        }
        require(out.isNotEmpty()) { "内核清单未包含有效内核条目" }
        return SignedCoreManifestV2(
            schema = schema,
            manifestSeq = manifestSeq,
            publishedAt = publishedAt,
            abi = abi,
            keyId = keyId,
            cores = out,
        )
    }

    /**
     * Resolves ordered candidate download URLs for a [CoreReleaseSpec].
     * If [mirrorUrl] is configured, puts the mirrored URL first followed by the manifest's `urls[]`.
     */
    fun resolveCandidateUrls(spec: CoreReleaseSpec, mirrorUrl: String = ""): List<String> {
        val out = LinkedHashSet<String>()
        val trimmed = mirrorUrl.trim()
        if (trimmed.isNotEmpty()) {
            ExtraCoreManifest.validateMirrorUrl(trimmed)
            val primary = spec.urls.first()
            val mirrored = when {
                trimmed.contains("{url}") -> trimmed.replace("{url}", primary)
                trimmed.contains("{asset}") -> trimmed.replace("{asset}", spec.assetName)
                else -> "${trimmed.trimEnd('/')}/${spec.assetName}"
            }
            ExtraCoreManifest.validateHttpUrl(mirrored)
            out.add(mirrored)
        }
        spec.urls.forEach { url ->
            ExtraCoreManifest.validateHttpUrl(url)
            out.add(url)
        }
        return out.toList()
    }

    /**
     * Fetches `cores-manifest.json` + `.sig` from ordered [manifestUrls] using dual-channel
     * strategy: tries local mixed proxy first when [proxyPort] is non-null, and automatically
     * falls back to direct connection on proxy failure.
     */
    fun fetchSignedManifest(
        manifestUrls: List<String>,
        proxyPort: Int? = null,
        persistedMaxSeq: Long = 0L,
        forceReinstall: Boolean = false,
        publicKeys: Map<String, String> = BUILTIN_PUBLIC_KEYS,
        httpClientFactory: (Int?) -> OkHttpClient = ExtraCoreManager::defaultHttpClient,
    ): SignedCoreManifestV2 = fetchSignedManifestWithRaw(
        manifestUrls = manifestUrls,
        proxyPort = proxyPort,
        persistedMaxSeq = persistedMaxSeq,
        forceReinstall = forceReinstall,
        publicKeys = publicKeys,
        httpClientFactory = httpClientFactory,
    ).manifest

    fun fetchSignedManifestWithRaw(
        manifestUrls: List<String>,
        proxyPort: Int? = null,
        persistedMaxSeq: Long = 0L,
        forceReinstall: Boolean = false,
        publicKeys: Map<String, String> = BUILTIN_PUBLIC_KEYS,
        httpClientFactory: (Int?) -> OkHttpClient = ExtraCoreManager::defaultHttpClient,
    ): VerifiedManifestBundle {
        require(manifestUrls.isNotEmpty()) { "未配置内核清单地址" }
        val channels = if (proxyPort != null && proxyPort in 1..65535) listOf(proxyPort, null) else listOf(null)
        var lastError: Throwable? = null

        for (manifestUrl in manifestUrls) {
            val trimmed = manifestUrl.trim()
            if (trimmed.isEmpty()) continue
            ExtraCoreManifest.validateHttpUrl(trimmed)
            val sigUrl = "$trimmed.sig"
            for (channelPort in channels) {
                try {
                    val client = httpClientFactory(channelPort)
                    val manifestBytes = fetchSmallBytes(client, trimmed, MAX_MANIFEST_BYTES)
                    val sigText = fetchSmallBytes(client, sigUrl, 4096L).toString(Charsets.UTF_8).trim()
                    val verified = verifyAndParse(
                        rawManifestBytes = manifestBytes,
                        signature = sigText,
                        persistedMaxSeq = persistedMaxSeq,
                        forceReinstall = forceReinstall,
                        publicKeys = publicKeys,
                    )
                    return VerifiedManifestBundle(
                        manifest = verified,
                        rawManifestBytes = manifestBytes,
                        signature = sigText,
                    )
                } catch (sec: SecurityException) {
                    // Cryptographic/anti-downgrade failures are terminal for this source; do not mask as IO.
                    lastError = sec
                    break
                } catch (t: Throwable) {
                    lastError = t
                }
            }
        }
        throw lastError ?: IOException("无法获取有效的签名内核清单")
    }

    private fun fetchSmallBytes(client: OkHttpClient, url: String, maxBytes: Long): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Locus-CoreUpdater/2.0")
            .header("Cache-Control", "no-cache")
            .header("Pragma", "no-cache")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("获取清单失败：HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("响应体为空")
            val declared = body.contentLength()
            if (declared > maxBytes) {
                throw IOException("清单响应超过限制")
            }
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size().toLong() + n > maxBytes) {
                        throw IOException("清单响应超过限制")
                    }
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }
    }
}
