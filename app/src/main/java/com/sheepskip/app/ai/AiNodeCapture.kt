package com.sheepskip.app.ai

import kotlinx.serialization.json.*

/** Bounded one-shot traversal; platform handles never escape this call. */
internal interface AiCaptureNode {
    val childCount: Int
    val sensitive: Boolean
    fun attributes(index: Int, depth: Int): JsonObject
    fun child(index: Int): AiCaptureNode?
    fun release()
}

internal fun captureAiNodes(appId: String, activity: String?, root: AiCaptureNode,
    current: () -> Boolean, clock: () -> Long = System::nanoTime): AiSnapshot {
    val started = clock()
    val rows = arrayListOf<AiSnapshotNode>()
    var complete = true
    fun checkCurrent() {
        check(current()) { "采集已取消或页面已变化" }
        check(clock() - started <= 2_000_000_000L) { "节点采集超时" }
    }
    fun visit(node: AiCaptureNode, parent: Int, index: Int, depth: Int) {
        checkCurrent()
        require(!node.sensitive) { "页面包含密码或可编辑控件，未保存节点" }
        val id = rows.size
        val count = node.childCount
        require(count >= 0)
        rows.add(AiSnapshotNode(id, parent, JsonObject(node.attributes(index, depth) + buildJsonObject {
            put("childCount", count); put("index", index); put("depth", depth)
        })))
        if (depth >= 30 || rows.size >= 600) { if (count > 0) complete = false; return }
        for (i in 0 until count) {
            checkCurrent()
            if (rows.size >= 600) { complete = false; break }
            val child = node.child(i)
            if (child == null) { complete = false; continue }
            try { visit(child, id, i, depth + 1) } finally { child.release() }
        }
    }
    try {
        visit(root, -1, 0, 0)
        checkCurrent()
        return AiSnapshot(appId, activity, rows.toList(), complete).also {
            it.validate()
            require(Json.encodeToString(AiSnapshot.serializer(), it).encodeToByteArray().size <= 2 * 1024 * 1024) { "快照超过2MiB" }
        }
    } finally { root.release() }
}
