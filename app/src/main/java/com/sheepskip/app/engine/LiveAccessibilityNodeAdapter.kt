package com.sheepskip.app.engine

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import li.gkd.selector.FastQuery
import li.gkd.selector.MatchOptions
import li.gkd.selector.NodeAdapter

/** 后端只在当前查询中使用；属性和关系由适配器按首次读取结果冻结。 */
internal interface LiveNodeBackend<N : Any> {
    fun key(node: N): Any
    fun packageName(node: N): String?
    fun windowId(node: N): Int
    fun parent(node: N): N?
    fun childCount(node: N): Int
    fun child(node: N, index: Int): N?
    fun attribute(node: N, name: String): Any?
    fun bounds(node: N): IntArray = intArrayOf(
        attribute(node, "left") as Int, attribute(node, "top") as Int,
        attribute(node, "right") as Int, attribute(node, "bottom") as Int,
    )
    fun query(node: N, query: FastQuery): List<N>
}

internal class LiveNode<N : Any>(val source: N, val key: Any) {
    val attributes = hashMapOf<String, Any?>()
    val children = hashMapOf<Int, LiveNode<N>>()
    var parent: LiveNode<N>? = null
    var parentKnown = false
    var index: Int? = null
    var childCount: Int? = null
    var owned = false
}

/**
 * 不预抓树的原生查询域。所有候选、关系、排除项共享同一窗口根和身份缓存。
 * 有效子槽返回 null、父链断裂、跨窗口关系或读取异常均为证据不完整。
 */
internal open class OwnedLiveNodeAdapter<N : Any>(
    rootSource: N,
    private val backend: LiveNodeBackend<N>,
    private val expectedPackage: String,
    private val expectedWindowId: Int,
    private val nodeLimit: Int = 4_096,
    private val maxDepth: Int = 128,
) : NodeAdapter<LiveNode<N>>() {
    private val nodes = hashMapOf<Any, LiveNode<N>>()
    private val queryCache = hashMapOf<Pair<Any, FastQuery>, List<N>>()
    val root: LiveNode<N>

    init {
        root = canonical(rootSource)
        if (read { backend.parent(rootSource) } != null) throw SnapshotQueryIncomplete()
        root.parentKnown = true
        root.index = 0
        root.owned = true
    }

    private inline fun <T> read(block: () -> T): T = try {
        block()
    } catch (error: SnapshotQueryIncomplete) {
        throw error
    } catch (error: Exception) {
        throw SnapshotQueryIncomplete(error)
    }

    private fun canonical(source: N): LiveNode<N> = read {
        if (backend.windowId(source) != expectedWindowId || backend.packageName(source) != expectedPackage) {
            throw SnapshotQueryIncomplete()
        }
        val key = backend.key(source)
        nodes[key] ?: LiveNode(source, key).also {
            if (nodes.size >= nodeLimit) throw SnapshotQueryIncomplete()
            nodes[key] = it
        }
    }

    private fun requireOwned(node: LiveNode<N>) {
        if (node.owned) return
        val path = arrayListOf<LiveNode<N>>()
        val seen = hashSetOf<Any>()
        var current = node
        while (!current.owned) {
            if (path.size >= maxDepth || !seen.add(current.key)) throw SnapshotQueryIncomplete()
            path.add(current)
            if (!current.parentKnown) {
                val parentSource = read { backend.parent(current.source) } ?: throw SnapshotQueryIncomplete()
                current.parent = canonical(parentSource)
                current.parentKnown = true
            }
            current = current.parent ?: throw SnapshotQueryIncomplete()
        }
        path.forEach { it.owned = true }
    }

    override fun getNodeKey(node: LiveNode<N>): Any = node.key
    override fun getName(node: LiveNode<N>): String? = getAttr(node, "name") as? String
    override fun getRoot(node: LiveNode<N>): LiveNode<N> {
        requireOwned(node)
        return root
    }

    override fun getParent(node: LiveNode<N>): LiveNode<N>? {
        requireOwned(node)
        return node.parent
    }

    override fun getChildCount(node: LiveNode<N>): Int {
        requireOwned(node)
        return node.childCount ?: read { backend.childCount(node.source) }.also {
            if (it < 0 || it > nodeLimit) throw SnapshotQueryIncomplete()
            node.childCount = it
        }
    }

    override fun getChild(node: LiveNode<N>, index: Int): LiveNode<N>? {
        if (index !in 0 until getChildCount(node)) return null
        node.children[index]?.let { return it }
        val source = read { backend.child(node.source, index) } ?: throw SnapshotQueryIncomplete()
        val child = canonical(source)
        if (child === root || child === node) throw SnapshotQueryIncomplete()
        val parentSource = read { backend.parent(source) } ?: throw SnapshotQueryIncomplete()
        if (canonical(parentSource) !== node) throw SnapshotQueryIncomplete()
        if (child.parentKnown && child.parent !== node || child.index?.let { it != index } == true) {
            throw SnapshotQueryIncomplete()
        }
        // 同一逻辑节点不能占据两个系统子槽。
        if (node.children.any { it.key != index && it.value === child }) throw SnapshotQueryIncomplete()
        child.parent = node
        child.parentKnown = true
        child.index = index
        child.owned = true
        node.children[index] = child
        return child
    }

    /** 只有根仍可信，才把不完整证据局限在此规则；不返回部分匹配。 */
    internal fun <T> captureRuleRead(query: () -> T): Result<T> = try {
        Result.success(query())
    } catch (error: SnapshotQueryIncomplete) {
        if (expectedWindowId < 0) throw error
        ensureConsistent(root)
        Result.failure(error)
    }

    internal fun ensureConsistent() {
        for (node in nodes.values) ensureConsistent(node)
    }

    private fun ensureConsistent(node: LiveNode<N>) {
        if (read { backend.key(node.source) } != node.key ||
            read { backend.windowId(node.source) } != expectedWindowId ||
            read { backend.packageName(node.source) } != expectedPackage
        ) throw SnapshotQueryIncomplete()
        node.childCount?.let { count ->
            if (read { backend.childCount(node.source) } != count) throw SnapshotQueryIncomplete()
        }
        if (node.parentKnown) {
            val currentParent = read { backend.parent(node.source) }
            if (node === root) {
                if (currentParent != null) throw SnapshotQueryIncomplete()
            } else if (currentParent == null || read { backend.key(currentParent) } != node.parent?.key) {
                throw SnapshotQueryIncomplete()
            }
        }
    }

    /** 稀疏动作证据不求值兄弟关系，未知 index 保留 -1，不能为导出遍历正文兄弟。 */
    internal fun evidenceIndex(node: LiveNode<N>, requireExact: Boolean): Int =
        node.index ?: if (requireExact) indexOf(node) else -1

    internal fun indexOf(node: LiveNode<N>): Int {
        node.index?.let { return it }
        val parent = getParent(node) ?: return 0
        for (index in 0 until getChildCount(parent)) {
            if (getChild(parent, index) === node) return index
        }
        throw SnapshotQueryIncomplete()
    }

    private fun depthOf(node: LiveNode<N>): Int {
        var current = node
        var depth = 0
        val seen = hashSetOf<Any>()
        while (seen.add(current.key)) {
            current = getParent(current) ?: return depth
            if (++depth > maxDepth) throw SnapshotQueryIncomplete()
        }
        throw SnapshotQueryIncomplete()
    }

    override fun getDescendants(node: LiveNode<N>): Sequence<LiveNode<N>> = sequence {
        requireOwned(node)
        val seen = hashSetOf(node.key)
        // 只在迭代到该分支时读取孩子；首项查询可以提前结束。
        val stack = arrayListOf(node to 0)
        while (stack.isNotEmpty()) {
            val (parent, index) = stack.removeAt(stack.lastIndex)
            if (index >= getChildCount(parent)) continue
            stack.add(parent to index + 1)
            val child = getChild(parent, index) ?: throw SnapshotQueryIncomplete()
            if (!seen.add(child.key) || stack.size > maxDepth) throw SnapshotQueryIncomplete()
            yield(child)
            stack.add(child to 0)
        }
    }

    override fun getFastQueryDescendants(
        node: LiveNode<N>,
        fastQueryList: List<FastQuery>,
    ): Sequence<LiveNode<N>> = sequence {
        requireOwned(node)
        val seen = hashSetOf<Any>()
        for (query in fastQueryList) {
            val candidates = queryCache.getOrPut(node.key to query) {
                read { backend.query(node.source, query).toList() }
            }
            for (source in candidates) {
                val candidate = canonical(source)
                requireOwned(candidate)
                if (candidate === node || !isDescendant(candidate, node) || candidate.key in seen) continue
                // Android 文本查询也会按 contentDescription 命中，必须用选择器属性复核。
                if (query.acceptValue(getAttr(candidate, query.attributeName))) {
                    seen.add(candidate.key)
                    yield(candidate)
                }
            }
        }
    }

    private fun isDescendant(node: LiveNode<N>, ancestor: LiveNode<N>): Boolean {
        var current = getParent(node)
        var depth = 0
        val seen = hashSetOf<Any>()
        while (current != null) {
            if (current === ancestor) return true
            if (++depth > maxDepth || !seen.add(current.key)) throw SnapshotQueryIncomplete()
            current = getParent(current)
        }
        return false
    }

    override fun getAttr(target: Any, name: String): Any? {
        @Suppress("UNCHECKED_CAST")
        val node = target as? LiveNode<N> ?: return null
        requireOwned(node)
        return when (name) {
            "parent" -> getParent(node)
            "childCount" -> getChildCount(node)
            "index" -> indexOf(node)
            "depth" -> depthOf(node)
            "id", "vid" -> {
                if (!node.attributes.containsKey("id")) {
                    val id = read { backend.attribute(node.source, "id") } as? String
                    node.attributes["id"] = id
                    node.attributes["vid"] = id?.substringAfterLast('/')
                }
                node.attributes[name]
            }
            "left", "top", "right", "bottom", "width", "height" -> {
                if (!node.attributes.containsKey("left")) {
                    val rect = read { backend.bounds(node.source) }
                    if (rect.size != 4) throw SnapshotQueryIncomplete()
                    node.attributes.putAll(mapOf(
                        "left" to rect[0], "top" to rect[1], "right" to rect[2], "bottom" to rect[3],
                        "width" to rect[2] - rect[0], "height" to rect[3] - rect[1],
                    ))
                }
                node.attributes[name]
            }
            else -> {
                if (!node.attributes.containsKey(name)) {
                    node.attributes[name] = read { backend.attribute(node.source, name) }
                }
                node.attributes[name]
            }
        }
    }

    override fun getInvoke(target: Any, name: String, args: List<Any>): Any? {
        @Suppress("UNCHECKED_CAST")
        val node = target as? LiveNode<N> ?: return null
        if (name != "getChild") return null
        val index = args.firstOrNull() as? Int ?: return null
        return getChild(node, if (index < 0) getChildCount(node) + index else index)
    }

    internal fun findFirst(selector: Selector, fastQuery: Boolean): LiveNode<N>? {
        val options = if (fastQuery) MatchOptions(fastQuery = true) else MatchOptions.default
        val self = selector.match(root, this, options)
        return if (self != null || selector.isMatchRoot) self else querySelector(root, selector, options)
    }

    internal fun findAll(selector: Selector, fastQuery: Boolean): List<LiveNode<N>> {
        val options = if (fastQuery) MatchOptions(fastQuery = true) else MatchOptions.default
        if (selector.isMatchRoot) return listOfNotNull(selector.match(root, this, options))
        return (listOfNotNull(selector.match(root, this, options)) + querySelectorAll(root, selector, options))
            .distinctBy(::getNodeKey)
    }
}

internal object AccessibilityLiveNodeBackend : LiveNodeBackend<AccessibilityNodeInfo> {
    override fun key(node: AccessibilityNodeInfo): Any = node
    override fun packageName(node: AccessibilityNodeInfo): String? = node.packageName?.toString()
    override fun windowId(node: AccessibilityNodeInfo): Int = node.windowId
    override fun parent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? = node.parent
    override fun childCount(node: AccessibilityNodeInfo): Int = node.childCount
    override fun child(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? = node.getChild(index)
    override fun bounds(node: AccessibilityNodeInfo): IntArray = Rect().let { rect ->
        node.getBoundsInScreen(rect)
        intArrayOf(rect.left, rect.top, rect.right, rect.bottom)
    }
    override fun query(node: AccessibilityNodeInfo, query: FastQuery): List<AccessibilityNodeInfo> = when (query) {
        is FastQuery.Text -> node.findAccessibilityNodeInfosByText(query.value)
        is FastQuery.Id -> node.findAccessibilityNodeInfosByViewId(query.value)
        is FastQuery.Vid -> node.findAccessibilityNodeInfosByViewId("${node.packageName}:id/${query.value}")
    }

    override fun attribute(node: AccessibilityNodeInfo, name: String): Any? = when (name) {
        "id" -> node.viewIdResourceName
        "vid" -> node.viewIdResourceName?.substringAfterLast('/')
        "name" -> node.className?.toString()
        "text" -> node.text?.toString()
        "desc" -> node.contentDescription?.toString()
        "clickable" -> node.isClickable
        "focusable" -> node.isFocusable
        "checkable" -> node.isCheckable
        "checked" -> node.isChecked
        "editable" -> node.isEditable
        "longClickable" -> node.isLongClickable
        "visibleToUser" -> node.isVisibleToUser
        "enabled" -> node.isEnabled
        "selected" -> node.isSelected
        "focused" -> node.isFocused
        "scrollable" -> node.isScrollable
        else -> null
    }
}

internal class LiveAccessibilityNodeAdapter(
    root: AccessibilityNodeInfo,
    expectedPackage: String,
    expectedWindowId: Int,
    backend: LiveNodeBackend<AccessibilityNodeInfo> = AccessibilityLiveNodeBackend,
) : OwnedLiveNodeAdapter<AccessibilityNodeInfo>(root, backend, expectedPackage, expectedWindowId)

internal data class LiveRuleTargets<N : Any>(
    val matched: List<LiveNode<N>>,
    val targets: List<LiveNode<N>>,
    val actionSelectorResolved: Boolean,
)

/** 完整规则条件始终在活节点域判定，不能在导出的稀疏动作证据上再次求值。 */
internal fun <N : Any> queryLiveRuleTargets(
    rule: Rule,
    adapter: OwnedLiveNodeAdapter<N>,
    preserveLegacyTargets: Boolean = false,
    fastQuery: Boolean = rule.fastQuery,
): LiveRuleTargets<N> {
    rule.compile()
    if (preserveLegacyTargets) return queryLegacyLiveTargets(rule, adapter, fastQuery)
    val noTargets = LiveRuleTargets<N>(emptyList(), emptyList(), rule.actionSelector != null)
    if (!rule.valid) return noTargets
    val primary = rule.compiled ?: return noTargets
    val cache = java.util.IdentityHashMap<Selector, LiveNode<N>?>()
    fun hit(selector: Selector): LiveNode<N>? {
        if (!cache.containsKey(selector)) cache[selector] = adapter.findFirst(selector, fastQuery)
        return cache[selector]
    }
    // 与原生 RuleSelectorMatcher 一致：每段只取首项；matches 最后一段决定目标。
    if (rule.compiledAnyContext.isNotEmpty() && rule.compiledAnyContext.none { hit(it) != null }) return noTargets
    if (rule.compiledContext.any { hit(it) == null }) return noTargets
    val matched = hit(primary) ?: return noTargets
    if (rule.compiledExcludeAll.any { hit(it) != null } || rule.compiledExclude?.let { hit(it) != null } == true) return noTargets
    val target = if (rule.actionSelector != null) {
        val action = rule.compiledAction ?: throw SnapshotQueryIncomplete()
        hit(action) ?: return noTargets
    } else matched
    return LiveRuleTargets(listOf(matched), listOf(target), rule.actionSelector != null)
}

/** 品牌旧格式保留多目标与逐目标 exclude，不能套用原生首项语义。 */
private fun <N : Any> queryLegacyLiveTargets(
    rule: Rule,
    adapter: OwnedLiveNodeAdapter<N>,
    fastQuery: Boolean,
): LiveRuleTargets<N> {
    val empty = LiveRuleTargets<N>(emptyList(), emptyList(), false)
    if (!rule.valid) return empty
    val primary = rule.compiled ?: return empty
    if (rule.actionSelector != null) throw SnapshotQueryIncomplete()
    val cache = java.util.IdentityHashMap<Selector, List<LiveNode<N>>>()
    fun hits(selector: Selector): List<LiveNode<N>> = cache.getOrPut(selector) {
        adapter.findAll(selector, fastQuery)
    }
    val matched = hits(primary)
    if (matched.isEmpty()) return empty
    if (rule.compiledAnyContext.isNotEmpty() && rule.compiledAnyContext.none { hits(it).isNotEmpty() }) return empty
    if (rule.compiledContext.any { hits(it).isEmpty() }) return empty
    if (rule.compiledExcludeAll.any { hits(it).isNotEmpty() }) return empty
    val excluded = rule.compiledExclude?.let { hits(it).map { node -> node.key }.toHashSet() }.orEmpty()
    val filtered = matched.filterNot { it.key in excluded }
    return LiveRuleTargets(filtered, filtered, false)
}

internal enum class LiveRuleReadOutcome(val reason: String) {
    UNAVAILABLE("read_unavailable"), INCOMPLETE("rule_read_incomplete"),
    NO_MATCH("no_match"), MATCHED("matched"),
}

internal fun <T> liveRuleReadOutcome(query: Result<T?>?): LiveRuleReadOutcome = when {
    query == null -> LiveRuleReadOutcome.UNAVAILABLE
    query.isFailure -> LiveRuleReadOutcome.INCOMPLETE
    query.getOrNull() == null -> LiveRuleReadOutcome.NO_MATCH
    else -> LiveRuleReadOutcome.MATCHED
}

internal data class LiveQueryResult(
    /** 仅用于动作尺寸和祖先链安全闸；不是可供再次运行选择器的完整窗口快照。 */
    val root: NodeSnap,
    val targets: List<NodeSnap>,
    val matchTargets: List<NodeSnap>,
    val actionSelectorResolved: Boolean,
)

internal class LiveRuleQuerySession(
    root: AccessibilityNodeInfo,
    private val screenW: Int = 1080,
    private val screenH: Int = 1920,
    expectedPackage: String = root.packageName?.toString() ?: throw SnapshotQueryIncomplete(),
    expectedWindowId: Int = root.windowId,
    backend: LiveNodeBackend<AccessibilityNodeInfo> = AccessibilityLiveNodeBackend,
) {
    private val adapter = LiveAccessibilityNodeAdapter(root, expectedPackage, expectedWindowId, backend)

    fun captureRuleRead(
        rule: Rule,
        preserveLegacyTargets: Boolean = false,
        sparseActionEvidence: Boolean = false,
        fastQuery: Boolean = rule.fastQuery,
    ): Result<LiveQueryResult?> = adapter.captureRuleRead {
        queryRule(rule, preserveLegacyTargets, sparseActionEvidence, fastQuery)
    }

    fun queryRule(
        rule: Rule,
        preserveLegacyTargets: Boolean = false,
        sparseActionEvidence: Boolean = false,
        fastQuery: Boolean = rule.fastQuery,
    ): LiveQueryResult? {
        val result = queryLiveRuleTargets(rule, adapter, preserveLegacyTargets, fastQuery)
        if (result.targets.isEmpty()) {
            adapter.ensureConsistent()
            return null
        }
        val snapshots = hashMapOf<Any, NodeSnap>()
        fun snapshot(node: LiveNode<AccessibilityNodeInfo>): NodeSnap {
            snapshots[node.key]?.let { return it }
            val parent = adapter.getParent(node)?.let(::snapshot)
            fun attribute(name: String): Any? = adapter.getAttr(node, name)
            fun boolean(name: String): Boolean = attribute(name) as? Boolean ?: throw SnapshotQueryIncomplete()
            fun number(name: String): Int = attribute(name) as? Int ?: throw SnapshotQueryIncomplete()
            val rect = Rect(number("left"), number("top"), number("right"), number("bottom"))
            val snap = NodeSnap(
                parent = parent,
                index = adapter.evidenceIndex(node, requireExact = !sparseActionEvidence),
                className = attribute("name") as? String,
                text = attribute("text") as? String,
                viewId = attribute("id") as? String,
                desc = attribute("desc") as? String,
                clickable = boolean("clickable"),
                longClickable = boolean("longClickable"),
                selected = boolean("selected"),
                checked = boolean("checked"),
                enabled = boolean("enabled"),
                focused = boolean("focused"),
                scrollable = boolean("scrollable"),
                visibleToUser = boolean("visibleToUser"),
                bounds = rect,
                info = node.source,
                realChildCount = adapter.getChildCount(node),
            )
            snap.isLocalSnapshot = true
            snap.parentChainComplete = true
            snap.childrenComplete = snap.realChildCount == 0
            if (screenW > 0 && screenH > 0) {
                snap.sx = (rect.centerX().toFloat() / screenW).coerceIn(0f, 1f)
                snap.sy = (rect.centerY().toFloat() / screenH).coerceIn(0f, 1f)
            }
            snapshots[node.key] = snap
            parent?.children?.add(snap)
            return snap
        }
        val targets = result.targets.map(::snapshot)
        val matched = result.matched.map(::snapshot)
        val root = snapshot(adapter.root)
        snapshots.values.forEach { snap ->
            snap.children.sortBy { it.index }
            snap.childrenComplete = snap.children.size == snap.realChildCount &&
                snap.children.withIndex().all { (index, child) -> index == child.index }
        }
        adapter.ensureConsistent()
        return LiveQueryResult(root, targets, matched, result.actionSelectorResolved)
    }
}

internal fun queryLiveRule(
    rule: Rule,
    root: AccessibilityNodeInfo,
    screenW: Int = 1080,
    screenH: Int = 1920,
    expectedPackage: String = root.packageName?.toString() ?: throw SnapshotQueryIncomplete(),
    expectedWindowId: Int = root.windowId,
): LiveQueryResult? = LiveRuleQuerySession(root, screenW, screenH, expectedPackage, expectedWindowId).queryRule(rule)
