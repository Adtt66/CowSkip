package com.sheepskip.app.engine

import android.view.accessibility.AccessibilityNodeInfo
import li.gkd.selector.FastQuery
import li.gkd.selector.NodeAdapter
import li.gkd.selector.TraversalCandidate
import li.gkd.selector.relation.RelationExpression

/** 局部快照缺少证据时中断求值，交回窗口树路径，不能把未知当作 null。 */
internal class SnapshotQueryIncomplete(cause: Throwable? = null) : RuntimeException(cause)

/** 保留系统子索引；缺失的有效子槽不代表节点不存在。 */
class GkdNodeAdapter internal constructor(
    private val systemQuery: (AccessibilityNodeInfo, FastQuery) -> List<AccessibilityNodeInfo> = { info, query ->
        when (query) {
            is FastQuery.Text -> info.findAccessibilityNodeInfosByText(query.value)
            is FastQuery.Id -> info.findAccessibilityNodeInfosByViewId(query.value)
            is FastQuery.Vid -> info.findAccessibilityNodeInfosByViewId("${info.packageName}:id/${query.value}")
        }
    }
) : NodeAdapter<NodeSnap>() {
    private class SnapshotIndex(val descendants: List<NodeSnap>) {
        val ids = descendants.filter { it.viewId != null }.groupBy { it.viewId!! }
        val vids = descendants.filter { it.vid != null }.groupBy { it.vid!! }
        val texts = descendants.filter { it.text != null }.groupBy { it.text!! }

        fun matching(query: FastQuery): List<NodeSnap> = when (query) {
            is FastQuery.Id -> ids[query.value].orEmpty()
            is FastQuery.Vid -> vids[query.value].orEmpty()
            is FastQuery.Text -> texts.asSequence().filter { query.accepts(it.key) }
                .flatMap { it.value.asSequence() }.toList()
        }
    }

    // 适配器只在一次 matcher 调用内复用，快照改变后不能沿用旧索引。
    private val indexes = java.util.IdentityHashMap<NodeSnap, SnapshotIndex>()
    private val systemResults = java.util.IdentityHashMap<NodeSnap, MutableMap<FastQuery, List<AccessibilityNodeInfo>>>()

    override fun getFastQueryDescendants(node: NodeSnap, fastQueryList: List<FastQuery>): Sequence<NodeSnap> = sequence {
        if (fastQueryList.isEmpty()) return@sequence
        val index = indexes.getOrPut(node) {
            requireCompleteSubtree(node)
            SnapshotIndex(getDescendants(node).toList())
        }
        val knownInfos = java.util.IdentityHashMap<AccessibilityNodeInfo, NodeSnap>()
        node.info?.let { knownInfos[it] = node }
        index.descendants.forEach { child -> child.info?.let { knownInfos[it] = child } }
        val matches = hashSetOf<NodeSnap>()
        for (query in fastQueryList) {
            node.info?.let { source ->
                val systemNodes = try {
                    systemResults.getOrPut(node) { hashMapOf() }.getOrPut(query) {
                        systemQuery(source, query).toList()
                    }
                } catch (error: Exception) {
                    throw SnapshotQueryIncomplete(error)
                }
                for (systemNode in systemNodes) {
                    val mapped = knownInfos[systemNode] ?: try {
                        knownInfos.entries.firstOrNull { it.key == systemNode }?.value
                    } catch (error: Exception) {
                        throw SnapshotQueryIncomplete(error)
                    } ?: throw SnapshotQueryIncomplete()
                    if (mapped !== node) matches.add(mapped)
                }
            }
            // 系统索引可能按 desc 命中或漏报；冻结快照索引补齐候选，选择器仍逐项复核。
            matches.addAll(index.matching(query))
        }
        // NodeSnap 无法安全补出系统新节点的父链/索引，未知命中必须交回整树路径。
        // 这里仍依赖完整快照，并保持 DFS 顺序；不能据此声称已实现免抓树的活节点查询。
        for (candidate in index.descendants) {
            if (candidate in matches && fastQueryList.any { query ->
                    val value = when (query) {
                        is FastQuery.Id -> candidate.viewId
                        is FastQuery.Vid -> candidate.vid
                        is FastQuery.Text -> candidate.text
                    }
                    value != null && query.accepts(value)
                }) yield(candidate)
        }
    }
    override fun getNodeKey(node: NodeSnap): Any = node
    override fun getName(node: NodeSnap): String? = node.className

    override fun getChildCount(node: NodeSnap): Int {
        if (node.realChildCount < 0) throw SnapshotQueryIncomplete()
        return node.childCount
    }

    override fun getChild(node: NodeSnap, index: Int): NodeSnap? {
        if (index !in 0 until getChildCount(node)) return null
        return node.childAt(index) ?: throw SnapshotQueryIncomplete()
    }

    internal fun requireCompleteSubtree(node: NodeSnap) {
        val stack = arrayListOf(node)
        val seen = hashSetOf<NodeSnap>()
        while (stack.isNotEmpty()) {
            val current = stack.removeAt(stack.lastIndex)
            if (!seen.add(current)) throw SnapshotQueryIncomplete()
            requireCompleteChildren(current)
            stack.addAll(current.children)
        }
    }

    private fun requireCompleteChildren(node: NodeSnap) {
        if (!node.childrenComplete || node.children.size != getChildCount(node)) {
            throw SnapshotQueryIncomplete()
        }
        for ((index, child) in node.children.withIndex()) {
            if (child.index != index || child.parent !== node) throw SnapshotQueryIncomplete()
        }
    }

    override fun getChildren(node: NodeSnap): Sequence<NodeSnap> = sequence {
        // 窗口快照的正向搜索保留既有裁剪行为，严格域与关系遍历单独核验证据。
        if (node.isLocalSnapshot) requireCompleteChildren(node)
        yieldAll(node.children)
    }

    override fun traverseDescendants(
        node: NodeSnap,
        relationExpression: RelationExpression
    ): Sequence<TraversalCandidate<NodeSnap>> = sequence {
        requireCompleteSubtree(node)
        yieldAll(super.traverseDescendants(node, relationExpression))
    }

    override fun getParent(node: NodeSnap): NodeSnap? {
        if (node.isLocalSnapshot && node.parent == null && !node.parentChainComplete) {
            throw SnapshotQueryIncomplete()
        }
        return node.parent
    }

    /** 根和深度都只能来自已确认到顶的父链，不能使用截断处的伪根。 */
    override fun getRoot(node: NodeSnap): NodeSnap? {
        if (node.isLocalSnapshot && !node.parentChainComplete) throw SnapshotQueryIncomplete()
        return super.getRoot(node)
    }

    override fun traversePreviousSiblings(
        node: NodeSnap,
        relationExpression: RelationExpression
    ): Sequence<TraversalCandidate<NodeSnap>> = siblings(node, relationExpression, -1)

    override fun traverseFollowingSiblings(
        node: NodeSnap,
        relationExpression: RelationExpression
    ): Sequence<TraversalCandidate<NodeSnap>> = siblings(node, relationExpression, 1)

    private fun siblings(
        node: NodeSnap,
        relationExpression: RelationExpression,
        direction: Int
    ): Sequence<TraversalCandidate<NodeSnap>> = sequence {
        val parent = getParent(node) ?: return@sequence
        if (node.index < 0) {
            if (node.isLocalSnapshot) throw SnapshotQueryIncomplete()
            return@sequence
        }
        val count = getChildCount(parent)
        var index = node.index + direction
        var offset = 0
        while (index in 0 until count) {
            if (relationExpression.maxOffset?.let { offset > it } == true) break
            if (relationExpression.checkOffset(offset)) {
                getChild(parent, index)?.let { yield(TraversalCandidate(it, offset)) }
            }
            index += direction
            offset++
        }
    }

    private fun depthOf(node: NodeSnap): Int? {
        val seen = hashSetOf<NodeSnap>()
        var current = node
        var depth = 0
        while (seen.add(current)) {
            current = getParent(current) ?: return depth
            depth++
        }
        return null
    }

    override fun getAttr(target: Any, name: String): Any? {
        val n = target as? NodeSnap ?: return null
        return when (name) {
            "id" -> n.viewId
            "vid" -> n.vid
            "name" -> n.className
            "text" -> n.text
            "desc" -> n.desc
            "clickable" -> n.clickable
            "focusable" -> try { n.info?.isFocusable } catch (_: Exception) { null } ?: false
            "checkable" -> try { n.info?.isCheckable } catch (_: Exception) { null } ?: false
            "checked" -> n.checked
            "editable" -> try { n.info?.isEditable } catch (_: Exception) { null } ?: false
            "longClickable" -> n.longClickable
            "visibleToUser" -> n.visibleToUser
            "left" -> n.bounds.left
            "top" -> n.bounds.top
            "right" -> n.bounds.right
            "bottom" -> n.bounds.bottom
            "width" -> n.bounds.width()
            "height" -> n.bounds.height()
            "childCount" -> getChildCount(n)
            "index" -> n.index.also {
                if (n.isLocalSnapshot && it < 0) throw SnapshotQueryIncomplete()
            }
            "depth" -> depthOf(n)
            "parent" -> getParent(n)
            else -> null
        }
    }

    override fun getInvoke(target: Any, name: String, args: List<Any>): Any? {
        val n = target as? NodeSnap ?: return null
        return when (name) {
            "getChild" -> {
                val i = args.firstOrNull() as? Int ?: return null
                getChild(n, if (i < 0) getChildCount(n) + i else i)
            }
            else -> null
        }
    }
}
