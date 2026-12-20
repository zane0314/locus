package com.zane.zanebox.subscription

import com.zane.zanebox.core.RustCore
import com.zane.zanebox.data.Node
import org.json.JSONObject

/** Legacy SOCKS5 encoded-username repair delegated to Rust `locus_core`. */
fun repairLegacySocksCredentials(node: Node): Node {
    val link = node.shareLink.trimStart()
    if (!link.startsWith("socks://", ignoreCase = true) && !link.startsWith("socks5://", ignoreCase = true)) {
        return node
    }
    // Rust repair_legacy_socks_credentials requires both userinfo ('@') in shareLink and "username" in outbound.
    // Fall back to Rust if outbound contains Unicode escapes (\uXXXX) that could encode "username".
    if (link.indexOf('@') < 0 || (!node.outbound.contains("\"username\"") && !node.outbound.contains("\\u"))) {
        return node
    }
    val req = JSONObject().put(
        "node",
        JSONObject()
            .put("id", node.id)
            .put("groupId", node.groupId)
            .put("name", node.name)
            .put("outbound", node.outbound)
            .put("shareLink", node.shareLink)
            .put("ping", node.ping)
            .put("tx", node.tx)
            .put("rx", node.rx)
            .put("order", node.order)
            .put("status", node.status)
            .put("metadata", node.metadata),
    )
    val res = RustCore.callObject("repairLegacySocksCredentials", req)
    val updated = res.getString("outbound")
    return if (updated == node.outbound) node else node.copy(outbound = updated)
}
