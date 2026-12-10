package com.sheepskip.app.engine

import li.gkd.app.matching.diagnostics.NodeReadOperation

/** Per selector query, records only operations already performed; never reads a node itself. */
internal class GkdQueryRoute {
    private var id = false
    private var text = false
    private var tree = false

    fun record(operation: NodeReadOperation) {
        when (operation) {
            NodeReadOperation.FindId -> id = true
            NodeReadOperation.FindText -> text = true
            NodeReadOperation.Child, NodeReadOperation.Parent -> tree = true
            else -> Unit
        }
    }

    val code: String get() = when {
        id && text -> "id_text_index"
        id -> "id_index"
        text -> "text_index"
        tree -> "node_tree"
        else -> "node_match"
    }

    fun description(action: String): String {
        val query = when (code) {
            "id_text_index" -> "ID/文字索引查询"
            "id_index" -> "ID索引查询"
            "text_index" -> "文字索引查询"
            "node_tree" -> "节点树查询"
            else -> "节点匹配"
        }
        val method = when (action) {
            "clickNode" -> "节点点击"
            "clickCenter" -> "坐标点击"
            "longClickNode" -> "节点长按"
            "longClickCenter" -> "坐标长按"
            "back" -> "返回"
            "swipe" -> "滑动"
            else -> "原生动作"
        }
        return "$query · $method"
    }
}
