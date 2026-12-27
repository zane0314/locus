package com.zane.zanebox.runtime

import com.zane.zanebox.core.RustCore
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/** The native tracker counts the route's chosen tag, including service/group targets, once. */
internal object SamplingPolicy {
    // WireGuard endpoints now handle EventDevicePaused/EventDeviceWake cleanly via device.Down()/Up(),
    // so an active WireGuard node no longer blocks global screen-off DevicePause.
    fun pauseCore(deviceIdle: Boolean, subscriptionBusy: Boolean, wireGuard: Boolean) =
        deviceIdle && !subscriptionBusy

    fun pauseCore(deviceIdle: Boolean, interactive: Boolean, subscriptionBusy: Boolean, activeWireGuard: Boolean) =
        (deviceIdle || !interactive) && !subscriptionBusy

    fun allowBackgroundAutoTest(interactive: Boolean, deviceIdle: Boolean) =
        interactive && !deviceIdle

    fun shouldMeasureSubscriptionImmediately(interactive: Boolean, deviceIdle: Boolean) =
        allowBackgroundAutoTest(interactive, deviceIdle)

    /** Manual user-triggered node tests keep running on screen-off; automatic subscription batches stop and defer. */
    fun shouldContinueTestBatch(pauseOnScreenOff: Boolean, interactive: Boolean, deviceIdle: Boolean) =
        !pauseOnScreenOff || allowBackgroundAutoTest(interactive, deviceIdle)

    fun subscriptionApplyWakeLockTimeoutMs(interactive: Boolean, deviceIdle: Boolean) =
        if (allowBackgroundAutoTest(interactive, deviceIdle)) 8 * 60_000L else 60_000L

    fun interval(interactive: Boolean, observed: Boolean) = when {
        interactive && observed -> 1000L
        interactive || observed -> 10000L
        else -> 300_000L
    }

    fun controllerPollInterval(interactive: Boolean, observed: Boolean) = when {
        interactive && observed -> 5000L
        interactive || observed -> 30000L
        else -> 600_000L
    }

    fun persistInterval(interactive: Boolean, observed: Boolean) =
        if (!interactive && !observed) 900_000L else 60000L

    fun shouldPollControllers(interactive: Boolean, observed: Boolean, deviceIdle: Boolean, hasRecentTraffic: Boolean) =
        when {
            interactive || observed -> true
            deviceIdle -> false
            else -> hasRecentTraffic
        }

    /**
     * Checks whether any currently active route/selection chain actually traverses a WireGuard endpoint,
     * instead of matching the raw `"wireguard"` substring anywhere in the config.
     */
    fun hasActiveWireGuard(config: String?, selections: JSONObject? = null): Boolean {
        if (config.isNullOrBlank() || !config.contains("\"wireguard\"")) return false
        return runCatching {
            val root = JSONObject(config)
            val items = HashMap<String, JSONObject>()
            val wgTags = HashSet<String>()
            fun collect(arr: JSONArray?) {
                if (arr == null) return
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val tag = obj.optString("tag")
                    if (tag.isBlank()) continue
                    items[tag] = obj
                    if (obj.optString("type") == "wireguard") wgTags.add(tag)
                }
            }
            collect(root.optJSONArray("outbounds"))
            collect(root.optJSONArray("endpoints"))
            if (wgTags.isEmpty()) return false

            val queue = ArrayDeque<String>()
            fun collectRules(rules: JSONArray?) {
                if (rules == null) return
                for (i in 0 until rules.length()) {
                    val rule = rules.optJSONObject(i) ?: continue
                    rule.optString("outbound").takeIf { it.isNotBlank() }?.let { queue.add(it) }
                    collectRules(rule.optJSONArray("rules"))
                }
            }
            val route = root.optJSONObject("route")
            route?.optString("final")?.takeIf { it.isNotBlank() }?.let { queue.add(it) }
            collectRules(route?.optJSONArray("rules"))
            val ruleSets = route?.optJSONArray("rule_set")
            if (ruleSets != null) {
                for (i in 0 until ruleSets.length()) {
                    ruleSets.optJSONObject(i)?.optString("download_detour")?.takeIf { it.isNotBlank() }?.let { queue.add(it) }
                }
            }
            val servers = root.optJSONObject("dns")?.optJSONArray("servers")
            if (servers != null) {
                for (i in 0 until servers.length()) {
                    servers.optJSONObject(i)?.optString("detour")?.takeIf { it.isNotBlank() }?.let { queue.add(it) }
                }
            }
            root.optJSONObject("ntp")?.optString("detour")?.takeIf { it.isNotBlank() }?.let { queue.add(it) }
            root.optJSONObject("experimental")?.optJSONObject("clash_api")
                ?.optString("external_ui_download_detour")?.takeIf { it.isNotBlank() }?.let { queue.add(it) }
            val services = root.optJSONArray("services")
            if (services != null) {
                for (i in 0 until services.length()) {
                    services.optJSONObject(i)?.optString("detour")?.takeIf { it.isNotBlank() }?.let { queue.add(it) }
                }
            }

            val seen = HashSet<String>()
            while (queue.isNotEmpty()) {
                val tag = queue.removeFirst()
                if (!seen.add(tag)) continue
                if (tag in wgTags) return true
                val item = items[tag] ?: continue
                item.optString("detour").takeIf { it.isNotBlank() }?.let { queue.add(it) }
                val membersArr = item.optJSONArray("outbounds") ?: continue
                val members = (0 until membersArr.length()).mapNotNull { membersArr.optString(it).takeIf(String::isNotBlank) }
                if (members.isEmpty()) continue
                when (item.optString("type")) {
                    "selector" -> {
                        val live = selections?.optJSONObject(tag)?.optString("now").orEmpty()
                        val chosen = when {
                            live.isNotBlank() && live in members -> live
                            item.optString("default").let { it.isNotBlank() && it in members } -> item.optString("default")
                            else -> members.first()
                        }
                        queue.add(chosen)
                    }
                    "urltest" -> {
                        val live = selections?.optJSONObject(tag)?.optString("now").orEmpty()
                        if (live.isNotBlank() && live in members) {
                            queue.add(live)
                        } else {
                            members.forEach { queue.add(it) }
                        }
                    }
                    else -> members.forEach { queue.add(it) }
                }
            }
            false
        }.getOrDefault(false)
    }

    /** Coalesces staggered URLTest groups due within one window into a single wakeup. */
    fun coalescedAutoTestDelay(dueMs: Collection<Long>, intervalMs: Long): Long? {
        val valid = dueMs.filter { it >= 0L }
        val minDue = valid.minOrNull() ?: return null
        val window = minOf(15_000L, (intervalMs / 4L).coerceAtLeast(0L))
        return valid.filter { it <= minDue + window }.maxOrNull() ?: minDue
    }

    fun trackedTags(root: JSONObject): List<String> {
        val arr = RustCore.callArray("samplingTrackedTags", JSONObject().put("config", root.toString()))
        return (0 until arr.length()).map { arr.getString(it) }
    }

    fun activeUrlTestGroups(config: String): Set<String> {
        val arr = RustCore.callArray("activeUrlTestGroups", JSONObject().put("config", config))
        return (0 until arr.length()).mapTo(LinkedHashSet()) { arr.getString(it) }
    }
}
