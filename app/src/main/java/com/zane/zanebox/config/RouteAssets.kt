package com.zane.zanebox.config

import com.zane.zanebox.core.RustCore
import com.zane.zanebox.data.AppData
import com.zane.zanebox.subscription.SubscriptionClient
import org.json.JSONArray
import org.json.JSONObject

/** Commit only while the source and cached rules still belong to this request. */
internal fun applySmartRuleUpdate(
    current: AppData,
    key: String,
    baseline: AppData,
    content: String,
    sourceUrl: String = baseline.setting("smartUrl.$key"),
    now: Long = System.currentTimeMillis(),
): AppData {
    val fields = listOf("smartUrl.$key", "smartRules.$key", "smartUpdated.$key", "smartCustom.$key.name")
    require(fields.all { current.settings[it] == baseline.settings[it] }) { "规则来源或内容已变更，已保留当前规则，请重新更新" }
    return current.copy(settings = current.settings + mapOf("smartUrl.$key" to sourceUrl, "smartRules.$key" to content, "smartUpdated.$key" to now.toString()))
}

internal suspend fun routeAssetUrl(kind: String, data: AppData, proxy: java.net.Proxy? = null): String {
    require(kind in listOf("geoip", "geosite"))
    val provider = data.setting("rulesProvider")
    if (provider == "4") return data.setting(if (kind == "geoip") "rulesGeoipUrl" else "rulesGeositeUrl").also { require(it.isNotBlank()) { "请配置资源 URL" } }
    val repo = when (provider) {
        "0" -> "SagerNet/sing-$kind"
        "1" -> "soffchen/sing-$kind"
        "2" -> { require(kind == "geoip") { "此更新源只提供 GeoIP" }; "Chocolate4U/Iran-sing-box" }
        "3" -> { require(kind == "geoip") { "此更新源只提供 GeoIP" }; "L11R/antizapret-sing-box-geo" }
        else -> error("未知资源更新源")
    }
    val release = JSONObject(SubscriptionClient.fetch("https://api.github.com/repos/$repo/releases/latest", settings = data.settings, proxy = proxy).body)
    val assets = release.getJSONArray("assets")
    return (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.optString("name") == "$kind.db" }?.getString("browser_download_url") ?: error("更新源没有 $kind.db")
}

/** Header/format verification delegated to Rust `locus_core`. */
internal fun geoAssetCode(kind: String, bytes: ByteArray): String =
    RustCore.geoAssetCode(kind, bytes)

/** Streaming file-backed GeoIP/Geosite verification (reads <=128 KiB tail for geoip or <=1 KiB head for geosite). */
internal fun geoAssetCode(kind: String, file: java.io.File): String {
    val len = file.length()
    require(len in 16L..(64L * 1024 * 1024)) { "资源为空或超过 64 MiB" }
    val slice = java.io.RandomAccessFile(file, "r").use { raf ->
        when (kind) {
            "geoip" -> {
                val readLen = minOf(len, 131_072L).toInt()
                raf.seek(len - readLen)
                ByteArray(readLen).also { raf.readFully(it) }
            }
            "geosite" -> {
                val readLen = minOf(len, 1024L).toInt()
                raf.seek(0L)
                ByteArray(readLen).also { raf.readFully(it) }
            }
            else -> throw IllegalArgumentException("不支持的资源类型：$kind")
        }
    }
    return RustCore.geoAssetCode(kind, slice)
}

internal val builtinSmartRuleFiles = mapOf(
    "speed" to listOf("Speed"),
    "youtube" to listOf("YouTube"),
    "telegram" to listOf("Telegram"),
    "netflix" to listOf("Netflix"),
    "disney" to listOf("Disney"),
    "tiktok" to listOf("TikTok"),
    "x" to listOf("Twitter"),
    "meta" to listOf("Instagram", "Facebook"),
    "spotify" to listOf("Spotify"),
    "google" to listOf("Google"),
    "ai" to listOf("OpenAI"),
)

private fun isRustWhitespace(ch: Char): Boolean = when (ch) {
    '\u0009', '\u000A', '\u000B', '\u000C', '\u000D', ' ',
    '\u0085', '\u00A0', '\u1680',
    in '\u2000'..'\u200A',
    '\u2028', '\u2029', '\u202F', '\u205F', '\u3000' -> true
    else -> false
}

internal fun normalizeSmartTarget(value: String): String {
    val trimmed = value.trim(::isRustWhitespace)
    return if (trimmed.isEmpty() || value.startsWith("region:")) "proxy" else value
}
internal fun smartTarget(data: AppData, key: String): String =
    normalizeSmartTarget(data.setting("smart.$key.target", "proxy"))

internal val unsupportedSmartRuleTypes = setOf("USER-AGENT", "IP-ASN", "OR")
internal fun builtinSmartRuleText(key: String, read: (String) -> String): String = builtinSmartRuleFiles[key].orEmpty().joinToString("\n") { read("anybox-rules/$it.list") }
internal fun supportedBuiltinSmartRules(raw: String): String = raw.lines().filter { it.substringBefore(',').trim().uppercase() !in unsupportedSmartRuleTypes }.joinToString("\n")
private val legacyBuiltinSmartRuleHashes = mapOf(
    "google" to setOf(
        "11142b76e2b6ece8cb2bade513a9bb1f27773709f171aae3b1dca3ec710553a7", // 1.0.7 Google.list raw
        "b129b6520ed412a562bed1cb9ecba1095dfbeee9faa40007b7641d6c86f01de4", // 1.0.7 Google.list filtered
        "af7f410ddf654a4954771037eac5a2505a0d51a5ccda29d73fe6cf925a229339", // 1.0.8 Google.list raw
        "e8ba6d51ffafb0676ea50a3783c7540af5572c9583c506330a615f2ffd5dfa37", // 1.0.8 Google.list filtered
    ),
    "speed" to setOf(
        "e4fd9a09eab1fa195667544d17b6907fcee604d0f16dc88a9d7b255cfbda5464", // 1.0.8 Speed.list
    ),
    "ai" to setOf(
        "93bbd7b0057adfad79f4a4807e240bfb78c346f8e09ffe08413ff59ec824327f", // 1.0.8 OpenAI.list raw
        "607838dc21a157555dff78600cbb58f71b909235ac3eb43b2d648553369b4a8d", // 1.0.8 OpenAI.list filtered
    ),
)
private fun sha256Hex(text: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun isBuiltinSmartRuleText(value: String, bundled: String, serviceKey: String = ""): Boolean {
    fun normalized(text: String) = text.replace("\r\n", "\n").trim()
    fun sortedNonBlankLines(text: String) = text.replace("\r\n", "\n").lines().map { it.trim() }.filter { it.isNotEmpty() }.sorted()
    val norm = normalized(value)
    val supported = supportedBuiltinSmartRules(bundled)
    if (norm == normalized(bundled) || norm == normalized(supported)) return true
    val sorted = sortedNonBlankLines(norm)
    if (sorted == sortedNonBlankLines(bundled) || sorted == sortedNonBlankLines(supported)) return true
    return serviceKey.isNotEmpty() && sha256Hex(norm) in legacyBuiltinSmartRuleHashes[serviceKey].orEmpty()
}

/** Missing defaults use bundled rules; an explicitly saved empty rule list stays empty. */
internal fun withBuiltinSmartRules(data: AppData, read: (String) -> String): AppData {
    val defaults = builtinSmartRuleFiles.keys.filter { key -> data.setting("smartUrl.$key").isBlank() }
        .mapNotNull { key ->
            val stored = data.settings["smartRules.$key"]
            if (stored != null && stored.isBlank()) return@mapNotNull null
            val bundled = builtinSmartRuleText(key, read)
            if (stored != null && !isBuiltinSmartRuleText(stored, bundled, key)) null
            else supportedBuiltinSmartRules(bundled).let { compatible -> if (stored == compatible) null else "smartRules.$key" to compatible }
        }.toMap()
    return if (defaults.isEmpty()) data else data.copy(settings = data.settings + defaults)
}

internal fun smartPolicyKeys(data: AppData): List<String> {
    val arr = RustCore.callArray("smartPolicyKeys", JSONObject().put("data", data.toJson()))
    return (0 until arr.length()).map { arr.getString(it) }
}

internal fun AppData.reorderSmartPolicies(requested: List<String>): AppData {
    val raw = RustCore.callString(
        "reorderSmartPolicies",
        JSONObject().put("data", toRustJson()).put("requested", JSONArray(requested)),
    )
    return AppData.fromRustJson(raw)
}
