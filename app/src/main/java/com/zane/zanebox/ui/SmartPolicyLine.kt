package com.zane.zanebox.ui

import com.zane.zanebox.config.builtinSmartRuleFiles
import com.zane.zanebox.config.normalizeSmartTarget
import com.zane.zanebox.config.smartTarget
import com.zane.zanebox.core.RustCore
import com.zane.zanebox.data.AppData
import com.zane.zanebox.data.Node
import org.json.JSONArray
import org.json.JSONObject

internal data class SmartPolicyRowSummary(
    val target: String,
    val lowestNode: String?,
    val latencyLabel: String?,
    val lowestPing: Int = -1,
)

internal data class SmartPanelSummary(
    val policyOrder: List<String>,
    val autoNodeCount: Int,
    val policies: Map<String, SmartPolicyRowSummary>,
)

private val BUILTIN_POLICY_KEYS = listOf(
    "speed", "youtube", "telegram", "netflix", "disney",
    "tiktok", "x", "meta", "spotify", "google", "ai",
)

private fun isCustomOutbound(outbound: String): Boolean {
    if (!outbound.contains("\"custom\"")) return false
    return runCatching { JSONObject(outbound).optString("type") == "custom" }.getOrDefault(false)
}

internal fun computeSmartPolicyKeys(data: AppData): List<String> {
    val customLegacy = if (data.settings.containsKey("smartRules.custom") || data.settings.containsKey("smart.custom.target")) {
        listOf("custom")
    } else emptyList()
    val customNamed = data.settings.keys
        .filter { it.startsWith("smartCustom.") && it.endsWith(".name") }
        .map { it.removePrefix("smartCustom.").removeSuffix(".name") }
        .sorted()
    val all = ArrayList<String>(BUILTIN_POLICY_KEYS.size + customLegacy.size + customNamed.size)
    val seen = HashSet<String>()
    for (k in BUILTIN_POLICY_KEYS) if (seen.add(k)) all.add(k)
    for (k in customLegacy) if (seen.add(k)) all.add(k)
    for (k in customNamed) if (seen.add(k)) all.add(k)

    val savedRaw = data.setting("smartPolicyOrder")
    if (savedRaw.isEmpty()) return all
    val ordered = ArrayList<String>(all.size)
    val emitted = HashSet<String>(all.size * 2)
    // Match Rust str::lines() exactly: split on '\n' only, stripping a single trailing '\r' before '\n'.
    var start = 0
    while (start < savedRaw.length) {
        val nl = savedRaw.indexOf('\n', start)
        val end = if (nl < 0) savedRaw.length else nl
        val lineEnd = if (nl >= 0 && end > start && savedRaw[end - 1] == '\r') end - 1 else end
        val line = savedRaw.substring(start, lineEnd)
        if (line in seen && emitted.add(line)) ordered.add(line)
        start = if (nl < 0) savedRaw.length else nl + 1
    }
    for (k in all) {
        if (emitted.add(k)) ordered.add(k)
    }
    return ordered
}

internal data class MemberSummary(val lowestNode: String?, val latencyLabel: String?, val lowestPing: Int)

internal fun summarizeMembers(members: List<Node>, testing: Set<Long>, includeLowest: Boolean): MemberSummary {
    if (members.isEmpty()) return MemberSummary(null, null, -1)
    if (testing.isNotEmpty()) {
        for (n in members) {
            if (n.id in testing) return MemberSummary(null, "测试中", -1)
        }
    }
    var best: Node? = null
    var anyFailed = false
    for (n in members) {
        if (n.status != 1 && n.ping > 0 && (best == null || n.ping < best.ping)) {
            best = n
        }
        if (n.status == 1 || n.ping == -2) {
            anyFailed = true
        }
    }
    return when {
        best != null -> MemberSummary(if (includeLowest) best.name else null, "${best.ping} ms", best.ping)
        anyFailed -> MemberSummary(null, "失败", -2)
        else -> MemberSummary(null, "未测试", -1)
    }
}

/**
 * Single-pass O(N) summary for the Smart Routing page with zero JSON serialization or JNI round-trip.
 * Exact parity with Rust `smart_panel_summary`.
 */
internal fun smartPanelSummary(data: AppData, testing: Set<Long>): SmartPanelSummary {
    val policyOrder = computeSmartPolicyKeys(data)
    val enabledGroups = HashSet<Long>(data.groups.size * 2)
    val subGroups = HashSet<Long>(data.groups.size * 2)
    for (g in data.groups) {
        if (g.enabled) {
            enabledGroups.add(g.id)
            if (g.subscriptionUrl.trim().isNotEmpty()) subGroups.add(g.id)
        }
    }
    val active = ArrayList<Node>(data.nodes.size)
    val autoMembers = ArrayList<Node>()
    val activeById = HashMap<Long, Node>(data.nodes.size * 4 / 3 + 1)
    val activeByGroup = HashMap<Long, ArrayList<Node>>()
    for (n in data.nodes) {
        if (n.groupId !in enabledGroups || isCustomOutbound(n.outbound)) continue
        active.add(n)
        if (n.groupId in subGroups) autoMembers.add(n)
        activeById[n.id] = n
        activeByGroup.getOrPut(n.groupId) { ArrayList() }.add(n)
    }
    val mergesById = HashMap<Long, com.zane.zanebox.data.MergeGroup>(data.merges.size * 2)
    for (m in data.merges) mergesById[m.id] = m

    val selectedId = data.selectedNodeId
    val proxyMembers = activeById[selectedId]?.let { listOf(it) } ?: active.take(1)

    val targetCache = HashMap<String, MemberSummary>()
    val policies = LinkedHashMap<String, SmartPolicyRowSummary>(policyOrder.size * 2)
    for (key in policyOrder) {
        val target = smartTarget(data, key)
        val computed = targetCache.getOrPut(target) {
            val choice = normalizeSmartTarget(target)
            when {
                choice == "auto" -> summarizeMembers(autoMembers, testing, includeLowest = true)
                choice.startsWith("node:") -> {
                    val node = choice.removePrefix("node:").toLongOrNull()?.let { activeById[it] }
                    if (node != null) summarizeMembers(listOf(node), testing, includeLowest = false)
                    else MemberSummary(null, null, -1)
                }
                choice.startsWith("group:") -> {
                    val members = choice.removePrefix("group:").toLongOrNull()?.let { activeByGroup[it] }
                    if (members != null) summarizeMembers(members, testing, includeLowest = true)
                    else MemberSummary(null, null, -1)
                }
                choice.startsWith("merge:") -> {
                    val merge = choice.removePrefix("merge:").toLongOrNull()?.let { mergesById[it] }
                    if (merge != null) {
                        val nodeIds = merge.nodeIds.toHashSet()
                        val groupIds = merge.groupIds.toHashSet()
                        val members = active.filter { it.id in nodeIds || it.groupId in groupIds }
                        summarizeMembers(members, testing, includeLowest = true)
                    } else MemberSummary(null, null, -1)
                }
                choice == "proxy" -> summarizeMembers(proxyMembers, testing, includeLowest = false)
                else -> MemberSummary(null, null, -1)
            }
        }
        policies[key] = SmartPolicyRowSummary(
            target = target,
            lowestNode = computed.lowestNode,
            latencyLabel = computed.latencyLabel,
            lowestPing = computed.lowestPing,
        )
    }
    return SmartPanelSummary(
        policyOrder = policyOrder,
        autoNodeCount = autoMembers.size,
        policies = policies,
    )
}

internal fun smartLowestNode(data: AppData, value: String, testing: Set<Long>): String? =
    RustCore.callNullableString(
        "smartLowestNode",
        JSONObject()
            .put("data", data.toJson())
            .put("value", value)
            .put("testing", JSONArray(testing.toList())),
    )

/** The bare value: a group's lowest successful latency, or a status word (测试中/未测试/失败); no prefix of any kind. */
internal fun smartLatencyLabel(data: AppData, value: String, testing: Set<Long>): String? =
    targetLatencyLabel(data, value, testing)
