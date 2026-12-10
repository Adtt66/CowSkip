package com.sheepskip.app.engine
import com.sheepskip.app.data.RunLog

/*
 * 选择器求值层已换成 GKD 官方实现（li.gkd.selector）。
 *
 * 2026-11-11 按用户要求「放弃自研、换成 gkd 的」：自研 Selector.kt 是按订阅写法
 * 逐条打补丁的解析器，v631 里的 getPrev(n)、prev.width.times(5)、
 * parent.right.minus(...)、text.substring(3,5).toInt()、`+(1,2)` 元组连接
 * 等写法都跑不动（实机 24 条规则编译失败、且元组连接静默语义不等价）。
 *
 * 这里只保留两个与选择器无关的数据结构（NodeSnap / TreeSnapshot），
 * 对外仍旧暴露 Selector / SelectorCache / SelectorMatcher 三个名字，
 * 内部全部委托给 GKD 官方引擎。零误触闸门留在 RuleEngine，不动。
 */

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import li.gkd.selector.MatchOptions
import li.gkd.selector.SelectorCompileResult
import li.gkd.selector.engine.LogicalSelectorExpression
import li.gkd.selector.engine.NotSelectorExpression
import li.gkd.selector.engine.SelectorExpression
import li.gkd.selector.engine.UnitSelectorExpression
import li.gkd.selector.property.ComparisonExpression
import li.gkd.selector.property.LogicalExpression
import li.gkd.selector.property.NotExpression
import li.gkd.selector.property.PropertyExpression
import li.gkd.selector.property.ValueExpression
import li.gkd.selector.syntax.SelectorParser

/** 对外仍是 `Selector`，实际是 GKD 官方编译产物 */
typealias Selector = li.gkd.selector.Selector

object SelectorCache {
    private val cache = HashMap<String, Selector?>()

    fun compile(raw: String): Selector? {
        val key = raw.trim()
        if (key.isEmpty()) return null
        synchronized(cache) {
            if (cache.containsKey(key)) return cache[key]
            val result = try {
                when (val r = li.gkd.selector.Selector.compile(key)) {
                    is SelectorCompileResult.Success -> r.value
                    is SelectorCompileResult.Failure -> {
                        RunLog.i("PARSE_ERR: ${r.error.message} | $key")
                        null
                    }
                }
            } catch (e: Exception) {
                RunLog.i("PARSE_EX: ${e.message} | $key")
                null
            }
            cache[key] = result
            return result
        }
    }
}

/** 只判断局部求值是否有足够证据；返回 false 不代表局部树等价于窗口整树。 */
object LocalQuerySafety {
    private data class Requirements(
        var rootSensitive: Boolean = false,
        var parentChain: Boolean = false,
        var childDomain: Boolean = false,
        var descendantDomain: Boolean = false,
        var negated: Boolean = false
    )

    private val cache = java.util.WeakHashMap<Selector, Requirements>()

    /** 排除条件或窗口级上下文必须传 requiresCompleteScope，局部 miss 不能证明整域不存在。 */
    fun requiresFullTree(
        selector: Selector,
        matchRoot: Boolean = false,
        node: NodeSnap? = null,
        requiresCompleteScope: Boolean = false
    ): Boolean {
        if (matchRoot || requiresCompleteScope || selector.isMatchRoot) return true
        val requirements = requirements(selector)
        if (requirements.rootSensitive) return true
        if (node == null) return false
        if (requirements.parentChain && !node.parentChainComplete) return true
        if (requirements.childDomain && !node.childrenComplete) return true
        if (requirements.descendantDomain) {
            val stack = arrayListOf(node)
            val seen = hashSetOf<NodeSnap>()
            while (stack.isNotEmpty()) {
                val current = stack.removeAt(stack.lastIndex)
                if (!seen.add(current) || !current.childrenComplete) return true
                stack.addAll(current.children)
            }
        }
        return false
    }

    internal fun hasNegation(selector: Selector): Boolean = requirements(selector).negated

    private fun requirements(selector: Selector): Requirements = synchronized(cache) {
        cache.getOrPut(selector) {
            Requirements().also { result ->
                try {
                    inspect(SelectorParser(selector.toString()).readSelector(), result)
                } catch (_: Exception) {
                    result.rootSensitive = true
                    result.negated = true
                }
            }
        }
    }

    private fun inspect(expression: SelectorExpression, result: Requirements) {
        when (expression) {
            is UnitSelectorExpression -> {
                expression.propertySelectors.forEach { property ->
                    property.filters.forEach { inspect(it, result) }
                }
                expression.relations.forEach { relation ->
                    when (relation.operator) {
                        li.gkd.selector.relation.RelationOperator.Ancestor,
                        li.gkd.selector.relation.RelationOperator.BeforeSibling,
                        li.gkd.selector.relation.RelationOperator.AfterSibling -> result.parentChain = true
                        li.gkd.selector.relation.RelationOperator.Child -> result.childDomain = true
                        li.gkd.selector.relation.RelationOperator.Descendant -> result.descendantDomain = true
                        li.gkd.selector.relation.RelationOperator.Previous -> Unit
                    }
                }
            }
            is LogicalSelectorExpression -> {
                inspect(expression.left, result)
                inspect(expression.right, result)
            }
            is NotSelectorExpression -> {
                result.negated = true
                inspect(expression.expression, result)
            }
        }
    }

    private fun inspect(expression: PropertyExpression, result: Requirements) {
        when (expression) {
            is ComparisonExpression -> {
                inspect(expression.left, result)
                inspect(expression.right, result)
            }
            is LogicalExpression -> {
                inspect(expression.left, result)
                inspect(expression.right, result)
            }
            is NotExpression -> {
                result.negated = true
                inspect(expression.expression, result)
            }
        }
    }

    private fun inspect(expression: ValueExpression, result: Requirements) {
        when (expression) {
            is ValueExpression.Identifier -> inspectMember(expression.name, result)
            is ValueExpression.MemberExpression -> {
                inspect(expression.object0, result)
                inspectMember(expression.property, result)
            }
            is ValueExpression.CallExpression -> {
                inspect(expression.callee, result)
                expression.arguments.forEach { inspect(it, result) }
            }
            is ValueExpression.LiteralExpression -> Unit
        }
    }

    private fun inspectMember(name: String, result: Requirements) {
        when (name) {
            "parent", "depth", "index" -> result.rootSensitive = true
            "getChild" -> result.childDomain = true
        }
    }
}

object GkdMatcher {
    private fun options(fastQuery: Boolean) = if (fastQuery) MatchOptions(fastQuery = true) else MatchOptions.default

    /**
     * 列出一棵树上所有命中节点。
     *
     * GKD 的 querySelectorAll 从 root 的**后代**里找，不含 root 自己；
     * 自研 findAll 是含 root 的。这里补一次 root 自身的 match，保持原语义。
     */
    fun findAll(
        sel: Selector,
        root: NodeSnap,
        fastQuery: Boolean = false,
        requiresCompleteScope: Boolean = false
    ): List<NodeSnap> = findAll(sel, root, GkdNodeAdapter(), options(fastQuery), requiresCompleteScope)

    private fun findAll(
        sel: Selector,
        root: NodeSnap,
        adapter: GkdNodeAdapter,
        options: MatchOptions,
        requiresCompleteScope: Boolean
    ): List<NodeSnap> {
        if (root.isLocalSnapshot && LocalQuerySafety.requiresFullTree(
                sel, node = root, requiresCompleteScope = requiresCompleteScope
            )) throw SnapshotQueryIncomplete()
        if (requiresCompleteScope || LocalQuerySafety.hasNegation(sel)) {
            adapter.requireCompleteSubtree(root)
        }
        fun evaluate(queryOptions: MatchOptions): List<NodeSnap> {
            val out = ArrayList<NodeSnap>()
            sel.match(root, adapter, queryOptions)?.let(out::add)
            out.addAll(adapter.querySelectorAll(root, sel, queryOptions))
            return out.distinct()
        }
        return try {
            try {
                evaluate(options)
            } catch (error: SnapshotQueryIncomplete) {
                if (!options.fastQuery) throw error
                // 系统结果超出冻结快照或快索引不可用时，重用同快照恢复普通查询。
                evaluate(MatchOptions.default)
            }
        } catch (error: SnapshotQueryIncomplete) {
            throw error
        } catch (error: Exception) {
            throw SnapshotQueryIncomplete(error)
        }
    }

    fun findFirst(
        sel: Selector,
        root: NodeSnap,
        fastQuery: Boolean = false,
        requiresCompleteScope: Boolean = false
    ): NodeSnap? {
        if (root.isLocalSnapshot && LocalQuerySafety.requiresFullTree(
                sel, node = root, requiresCompleteScope = requiresCompleteScope
            )) throw SnapshotQueryIncomplete()
        val adapter = GkdNodeAdapter()
        if (requiresCompleteScope || LocalQuerySafety.hasNegation(sel)) adapter.requireCompleteSubtree(root)
        fun evaluate(queryOptions: MatchOptions): NodeSnap? {
            val self = sel.match(root, adapter, queryOptions)
            return if (self != null || sel.isMatchRoot) self else adapter.querySelector(root, sel, queryOptions)
        }
        return try {
            try { evaluate(options(fastQuery)) }
            catch (error: SnapshotQueryIncomplete) {
                if (!fastQuery) throw error
                evaluate(MatchOptions.default)
            }
        } catch (error: SnapshotQueryIncomplete) {
            throw error
        } catch (error: Exception) {
            throw SnapshotQueryIncomplete(error)
        }
    }

    /**
     * 只判一个节点本身是否满足选择器（不遍历子树）。
     *
     * 系统通道快路径用：索引查出来的活节点先在这里复核一遍 —— 索引给的是「文案/ID 相同」，
     * 选择器里其余条件（clickable / visibleToUser / 尺寸…）仍要逐条判。
     */
    fun matchSelf(sel: Selector, node: NodeSnap, fastQuery: Boolean = false): NodeSnap? {
        if (node.isLocalSnapshot && LocalQuerySafety.requiresFullTree(sel, node = node)) {
            throw SnapshotQueryIncomplete()
        }
        val adapter = GkdNodeAdapter()
        if (LocalQuerySafety.hasNegation(sel)) adapter.requireCompleteSubtree(node)
        return try {
            try {
                sel.match(node, adapter, options(fastQuery))
            } catch (error: SnapshotQueryIncomplete) {
                if (!fastQuery) throw error
                sel.match(node, adapter, MatchOptions.default)
            }
        } catch (error: SnapshotQueryIncomplete) {
            throw error
        } catch (error: Exception) {
            throw SnapshotQueryIncomplete(error)
        }
    }

    /**
     * 批量匹配：一次拿全部选择器的命中结果。
     * 正确性优先，GKD 引擎内部自带 fastQuery / 结果缓存；这里按对象身份建表，
     * 与引擎里 `matchHits[rule.compiled]` 的查表方式一致。
     */
    fun findAllBatch(
        sels: List<Selector>,
        root: NodeSnap,
        fastQuery: Boolean = false,
        requiresCompleteScope: Boolean = false
    ): Map<Selector, List<NodeSnap>> {
        val out = java.util.IdentityHashMap<Selector, List<NodeSnap>>(sels.size * 2)
        if (sels.isEmpty()) return out
        val adapter = GkdNodeAdapter()
        val options = options(fastQuery)
        for (sel in sels.distinct()) {
            out[sel] = findAll(sel, root, adapter, options, requiresCompleteScope)
        }
        return out
    }
}


class NodeSnap(
    val parent: NodeSnap?,
    val index: Int,
    val className: String?,
    val text: String?,
    val viewId: String?,
    val desc: String?,
    val clickable: Boolean,
    val longClickable: Boolean,
    val selected: Boolean,
    val checked: Boolean,
    val enabled: Boolean,
    val focused: Boolean,
    val scrollable: Boolean,
    val visibleToUser: Boolean,
    val bounds: Rect,
    val info: AccessibilityNodeInfo?,
    /** 真实子节点数 (快照为了省电会裁剪宽节点, children.size 可能是被裁过的) */
    val realChildCount: Int = 0
) {
    val children = ArrayList<NodeSnap>()
    val vid: String? = viewId?.substringAfterLast('/')
    val childCount: Int get() = realChildCount

    /** 中心点相对屏幕宽高的比例 (0~1), 用于"右上角"这类相对位置判断 */
    var sx: Float = 0f
    var sy: Float = 0f

    /** 局部快照不是窗口整树；缺失关系不能当作不存在。 */
    var isLocalSnapshot: Boolean = parent?.isLocalSnapshot ?: false
    var parentChainComplete: Boolean = parent?.parentChainComplete ?: true
    var childrenComplete: Boolean = true

    fun childAt(index: Int): NodeSnap? = children.firstOrNull { it.index == index }

    fun prevSibling(): NodeSnap? = if (index > 0) parent?.childAt(index - 1) else null
    fun nextSibling(): NodeSnap? = if (index >= 0) parent?.childAt(index + 1) else null

    /** 自身或祖先中第一个可点击的节点 */
    fun selfOrClickableAncestor(maxUp: Int = 6): NodeSnap? {
        var n: NodeSnap? = this
        var up = 0
        while (n != null) {
            if (n.clickable && n.enabled) return n
            if (n.info != null && n.info.isClickable) return n
            n = n.parent
            if (++up > maxUp) break
        }
        return null
    }
}


/** 兼容旧调用点：把自研的 SelectorMatcher 名字映射到 GKD 求值 */
object SelectorMatcher {
    fun findAll(
        sel: Selector, root: NodeSnap, fastQuery: Boolean = false, requiresCompleteScope: Boolean = false
    ): List<NodeSnap> = GkdMatcher.findAll(sel, root, fastQuery, requiresCompleteScope)

    fun findFirst(
        sel: Selector, root: NodeSnap, fastQuery: Boolean = false, requiresCompleteScope: Boolean = false
    ): NodeSnap? = GkdMatcher.findFirst(sel, root, fastQuery, requiresCompleteScope)

    fun findAllBatch(
        sels: List<Selector>, root: NodeSnap, fastQuery: Boolean = false, requiresCompleteScope: Boolean = false
    ): Map<Selector, List<NodeSnap>> = GkdMatcher.findAllBatch(sels, root, fastQuery, requiresCompleteScope)
}

object TreeSnapshot {
    /*
     * 深度与节点上限 —— 这两个数字直接决定抓一次树要跨进程读多少节点。
     *
     * 实测 PJD110 上抓 800 个节点的整棵树要 350ms 以上 (每次 getChild 都是一次 binder 调用),
     * 而开屏广告的控件树很浅: 整屏一张图 + 一个「跳过」按钮, 通常 10 层以内就到底了。
     * 原来 45 层 / 1200 节点是照信息流的深度设的, 抓的却主要是信息流界面 ——
     * 一秒钟抓一次就是秒级卡顿加满格耗电。
     *
     * 现在 20 层 / 500 节点: 覆盖所有见过的开屏广告 (含 WebView 渲染的),
     * 遇到特别深的界面宁可截断 —— 漏跳一次广告, 也好过让整机卡一整天。
     */
    private const val MAX_DEPTH = 40
    private const val MAX_NODES = 800

    fun capture(
        root: AccessibilityNodeInfo?,
        nodeLimit: Int = MAX_NODES,
        screenW: Int = 1080,
        screenH: Int = 1920,
        maxDepth: Int = MAX_DEPTH
    ): NodeSnap? {
        if (root == null) return null
        val counter = IntArray(1)
        return build(
            root, null, 0, counter,
            nodeLimit.coerceIn(60, MAX_NODES),
            screenW, screenH,
            maxDepth.coerceIn(4, MAX_DEPTH)
        )
    }

    private fun build(
        info: AccessibilityNodeInfo,
        parent: NodeSnap?,
        depth: Int,
        counter: IntArray,
        limit: Int,
        screenW: Int,
        screenH: Int,
        maxDepth: Int,
        childIndex: Int = 0
    ): NodeSnap? {
        if (counter[0] >= limit || depth > maxDepth) return null
        counter[0]++
        val node = snapshotNode(info, parent, childIndex, screenW, screenH)
        val cnt = node.realChildCount
        // 只裁真实列表容器，保留 WebView 与普通布局的兄弟节点。
        val cls = node.className ?: ""
        val isList = cls.contains("RecyclerView") || cls.contains("ListView") ||
            cls.contains("ViewPager") || cls.contains("GridView")
        val scan = if (isList && cnt > 8 && depth >= 4) minOf(cnt, 4) else cnt
        for (i in 0 until scan) {
            val child = try { info.getChild(i) } catch (_: Exception) { null } ?: continue
            build(child, node, depth + 1, counter, limit, screenW, screenH, maxDepth, i)
        }
        node.childrenComplete = node.children.size == cnt
        return node
    }

    /** 只读根及其直接子项，最多再读一层明确广告容器。缺槽或超预算不返回部分证据。 */
    internal fun captureSplashScope(root: AccessibilityNodeInfo, pkg: String, windowId: Int,
        screenW: Int, screenH: Int, adScope: (NodeSnap) -> NodeSnap?): NodeSnap? {
        if (windowId < 0 || root.windowId != windowId || root.packageName?.toString() != pkg) return null
        val snap = snapshotNode(root, null, 0, screenW, screenH)
        var remaining = GlobalSplashPolicy.MAX_READ_NODES - 1
        fun readChildren(parent: NodeSnap): Boolean {
            val info = parent.info ?: return false
            val count = parent.realChildCount
            if (count !in 0..remaining) return false
            remaining -= count
            for (index in 0 until count) {
                val child = info.getChild(index) ?: return false
                if (child.windowId != windowId || child.packageName?.toString() != pkg) return false
                val node = snapshotNode(child, parent, index, screenW, screenH)
                if (node.realChildCount < 0) return false
                node.childrenComplete = node.realChildCount == 0
            }
            if (info.childCount != count) return false
            parent.childrenComplete = true
            return true
        }
        if (!readChildren(snap)) return null
        val scope = adScope(snap)
        if (scope != null && scope !== snap && !readChildren(scope)) return null
        return snap
    }

    /** Brand fallback only: a bounded visible domain, never a truncated tree treated as complete. */
    internal fun captureBrandSplashScope(root: AccessibilityNodeInfo, pkg: String, windowId: Int,
        screenW: Int, screenH: Int, adScope: ((NodeSnap) -> NodeSnap?)? = null,
        shallowAccepted: ((NodeSnap, NodeSnap) -> Boolean)? = null): NodeSnap? {
        var remaining = GlobalSplashPolicy.MAX_READ_NODES
        val seen = HashSet<AccessibilityNodeInfo>()
        fun read(info: AccessibilityNodeInfo, parent: NodeSnap?, index: Int): NodeSnap? {
            if (remaining-- <= 0 || !seen.add(info) || info.windowId != windowId ||
                info.packageName?.toString() != pkg) return null
            return snapshotNode(info, parent, index, screenW, screenH).also {
                it.childrenComplete = it.realChildCount == 0
            }
        }
        fun children(node: NodeSnap): Boolean {
            if (node.childrenComplete) return true
            val info = node.info ?: return false
            if (node.realChildCount !in 0..remaining) return false
            for (i in 0 until node.realChildCount) {
                if (read(info.getChild(i) ?: return false, node, i) == null) return false
            }
            if (info.childCount != node.realChildCount) return false
            node.childrenComplete = true
            return true
        }
        fun complete(node: NodeSnap, depth: Int): Boolean {
            if (!node.visibleToUser) return true
            if (depth > 12 || node.info?.isEditable == true || node.scrollable || !children(node)) return false
            return node.children.all { complete(it, depth + 1) }
        }
        if (windowId < 0) return null
        val snap = read(root, null, 0) ?: return null
        if (!children(snap)) return null
        // Complete only the selected advertising domain; an obscured homepage must not add reads or veto it.
        val scope = adScope?.invoke(snap)
        if (scope != null) {
            if (!children(scope)) return null
            if (shallowAccepted?.invoke(snap, scope) == true) return snap
            return snap.takeIf { complete(scope, 0) }
        }
        return snap.takeIf { complete(it, 0) }
    }

    internal fun captureSplashIndexLeaf(info: AccessibilityNodeInfo, screenW: Int, screenH: Int): NodeSnap =
        snapshotNode(info, null, 0, screenW, screenH).also {
            it.isLocalSnapshot = true
            it.parentChainComplete = false
            it.childrenComplete = it.realChildCount == 0
        }

    private fun snapshotNode(info: AccessibilityNodeInfo, parent: NodeSnap?, childIndex: Int,
        screenW: Int, screenH: Int): NodeSnap {
        val rect = Rect()
        try { info.getBoundsInScreen(rect) } catch (_: Exception) {}
        val node = NodeSnap(
            parent = parent,
            index = childIndex,
            className = try { info.className?.toString() } catch (_: Exception) { null },
            text = try { info.text?.toString() } catch (_: Exception) { null },
            viewId = try { info.viewIdResourceName } catch (_: Exception) { null },
            desc = try { info.contentDescription?.toString() } catch (_: Exception) { null },
            clickable = try { info.isClickable } catch (_: Exception) { false },
            longClickable = try { info.isLongClickable } catch (_: Exception) { false },
            selected = try { info.isSelected } catch (_: Exception) { false },
            checked = try { info.isChecked } catch (_: Exception) { false },
            enabled = try { info.isEnabled } catch (_: Exception) { false },
            focused = try { info.isFocused } catch (_: Exception) { false },
            scrollable = try { info.isScrollable } catch (_: Exception) { false },
            visibleToUser = try { info.isVisibleToUser } catch (_: Exception) { true },
            bounds = rect,
            info = info,
            realChildCount = try { info.childCount } catch (_: Exception) { -1 }
        )
        if (screenW > 0 && screenH > 0) {
            node.sx = (rect.centerX().toFloat() / screenW).coerceIn(0f, 1f)
            node.sy = (rect.centerY().toFloat() / screenH).coerceIn(0f, 1f)
        }
        parent?.children?.add(node)
        return node
    }
}
