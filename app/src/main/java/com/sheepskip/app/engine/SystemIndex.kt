package com.sheepskip.app.engine

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 系统通道定位 —— 用系统自带的**节点索引**找目标，不自己遍历控件树。
 *
 * 为什么换这条路（2026-11-17）：
 *
 * 引擎原来每轮都从 `rootInActiveWindow` 出发自己 `getChild` 一层层爬（TreeSnapshot.capture），
 * 实测 PJD110 上抓一棵 800 节点的树要 **350~1000ms**（每次 getChild 都是一次跨进程调用），
 * 而真正的匹配只花 20~50ms —— 瓶颈从头到尾都是**抓树**，不是匹配。
 *
 * 系统这边本来就有索引：`AccessibilityNodeInfo.findAccessibilityNodeInfosByViewId()` 与
 * `findAccessibilityNodeInfosByText()`，查询在系统侧完成，一次几百微秒，而且**不受
 * 我们的节点数上限截断**（GKD 的 fastQuery、李跳跳的直查走的都是这条）。
 *
 * 做法照 GKD 的 fastQuery：
 *   1. 从规则的选择器里抽出**可以用索引查的条件**（控件 ID / 控件 ID 末段 / 文案）；
 *   2. 用索引把候选节点捞出来（一次几百微秒）；
 *   3. 在候选节点周围展开有界局部树，只在已知的关系上复核选择器；
 *   4. 局部树无法证明命中时，交由窗口树路径处理。
 */
object SystemIndex {

    enum class Kind { VID, ID, TEXT }

    /** 一个可以用系统索引去查的目标条件 */
    data class Target(val kind: Kind, val value: String)

    /** 一轮最多发几次索引查询（每次都是一次跨进程调用） */
    const val MAX_QUERIES = 14

    /** 局部树最多向上带几层祖先 */
    private const val MAX_ANCESTORS = 14

    /** 局部树里每个祖先最多带几个兄弟 */
    private const val MAX_SIBLINGS = 6

    /** 锚点自己最多带几个子 / 孙 */
    private const val MAX_CHILDREN = 12
    private const val MAX_GRANDCHILDREN = 12

    /*
     * 这三条在**属性组内容**（不含方括号）里匹配，所以不能带 `\[` `]`。
     * 用前置断言挡住 `vid=` 里的 `id=`（"vid" 前面有字母，不算独立的 id 属性）。
     */
    private val VID_EQ = Regex("""(?<![A-Za-z0-9_])vid\s*=\s*"([^"]+)"""")
    private val ID_EQ = Regex("""(?<![A-Za-z0-9_])id\s*=\s*"([^"]+)"""")
    private val TEXT_EQ = Regex("""(?<![A-Za-z0-9_])text\s*(?:=|\*=|\^=|\$=)\s*"([^"]+)"""")

    private val GROUPS = Regex("""\[([^\[\]]*)]""")

    /**
     * 从原始选择器里抽出「可以用系统索引查」的条件。
     *
     * 一个选择器里可能有多个候选（GKD 常用 `[vid="a" || vid="b"]`），
     * 这里全部返回，由调用方逐个查索引、合并候选。
     *
     * 抽不出来的（纯关系运算的、复杂表达式的）返回空列表 —— 那条规则走抓树兜底。
     */
    fun anchors(raw: String): List<Target> {
        val s = raw.trim()
        if (s.isEmpty()) return emptyList()
        val out = ArrayList<Target>()
        // 逐个属性组看；组内按 || 分支拆
        for (group in GROUPS.findAll(s)) {
            val body = group.groupValues[1]
            for (branch in body.split("||")) {
                val b = branch.trim()
                val id = ID_EQ.find(b)
                if (id != null) {
                    out.add(Target(Kind.ID, id.groupValues[1]))
                    continue
                }
                val vid = VID_EQ.find(b)
                if (vid != null) {
                    out.add(Target(Kind.VID, vid.groupValues[1]))
                    continue
                }
                val txt = TEXT_EQ.find(b)
                if (txt != null) {
                    out.add(Target(Kind.TEXT, txt.groupValues[1]))
                }
            }
        }
        return out.distinct()
    }

    /**
     * 这个条件是不是「按定义就是要关掉的东西」。
     *
     * 快路径没有整棵树可看，缺了「这一屏确实是广告」的证据 —— 那道证据只能由
     * **目标自身的身份**来补：控件 ID 里带 skip/jump，或者文案就是「跳过」。
     *
     * 刻意**不含** close / cancel / 关闭 / 取消：这些词太泛（设置页的关闭、
     * 订单页的取消都在），拿它们当证据等于放开了误触面。
     */
    fun isDismissalTarget(t: Target): Boolean {
        return when (t.kind) {
            Kind.VID, Kind.ID -> {
                val v = t.value.substringAfterLast('/').lowercase()
                v.contains("skip") || v.contains("jump") || v.contains("dismiss") ||
                    v.contains("pass")
            }
            Kind.TEXT -> {
                val s = t.value.trim()
                s.startsWith("跳过") || s.startsWith("跳過")
            }
        }
    }

    /** 用系统索引查一次。查询在系统侧完成，这里只负责把参数拼对。 */
    fun query(root: AccessibilityNodeInfo, t: Target, pkg: String): List<AccessibilityNodeInfo> {
        return try {
            when (t.kind) {
                Kind.VID -> {
                    // vid 只给最后一段，完整资源 ID 要自己拼
                    val full = if (t.value.contains(":")) t.value else "$pkg:id/${t.value}"
                    root.findAccessibilityNodeInfosByViewId(full) ?: emptyList()
                }
                Kind.ID -> root.findAccessibilityNodeInfosByViewId(t.value) ?: emptyList()
                Kind.TEXT -> root.findAccessibilityNodeInfosByText(t.value) ?: emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 索引里有没有这段文案（用来当「这一屏确实是广告」的证据） */
    fun hasText(root: AccessibilityNodeInfo, text: String): Boolean {
        return try {
            !root.findAccessibilityNodeInfosByText(text).isNullOrEmpty()
        } catch (_: Exception) {
            false
        }
    }

    /** 锚点作为查询起点；附带有界祖先、各层兄弟及锚点两层子树。 */
    fun localTree(
        info: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        windowRoot: AccessibilityNodeInfo? = null
    ): NodeSnap? {
        val chain = arrayListOf(info)
        val seen = hashSetOf(info)
        while (chain.size <= MAX_ANCESTORS && chain.last() != windowRoot) {
            val parent = try { chain.last().parent } catch (_: Exception) { null } ?: break
            if (!seen.add(parent)) break
            chain.add(parent)
        }
        val parentChainComplete = chain.last() == windowRoot
        var snap = snapOf(chain.last(), null, if (parentChainComplete) 0 else -1, screenW, screenH)
        snap.parentChainComplete = parentChainComplete
        for (i in chain.lastIndex - 1 downTo 0) {
            val parent = chain[i + 1]
            val pathNode = chain[i]
            val siblingNodes = ArrayList<Pair<Int, AccessibilityNodeInfo>>(MAX_SIBLINGS + 1)
            var pathIndex = -1
            val siblingsSeen = hashSetOf<AccessibilityNodeInfo>()
            for (index in 0 until minOf(snap.childCount, MAX_SIBLINGS + 1)) {
                val child = readChild(parent, index) ?: continue
                if (child == pathNode) {
                    if (pathIndex == -1) pathIndex = index
                } else if (siblingNodes.size < MAX_SIBLINGS && child !in seen && siblingsSeen.add(child)) {
                    siblingNodes.add(index to child)
                }
            }
            val parentSnap = snap
            snap = snapOf(pathNode, parentSnap, pathIndex, screenW, screenH)
            for ((index, sibling) in siblingNodes) snapOf(sibling, parentSnap, index, screenW, screenH)
            parentSnap.children.sortBy { it.index }
            parentSnap.childrenComplete = pathIndex >= 0 && parentSnap.children.size == parentSnap.childCount
        }
        addChildren(info, snap, MAX_CHILDREN, screenW, screenH, MAX_GRANDCHILDREN)
        return snap
    }

    private fun readChild(info: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? =
        try { info.getChild(index) } catch (_: Exception) { null }

    private fun addChildren(
        info: AccessibilityNodeInfo,
        snap: NodeSnap,
        max: Int,
        screenW: Int,
        screenH: Int,
        maxGrand: Int
    ) {
        val seen = hashSetOf<AccessibilityNodeInfo>()
        for (i in 0 until minOf(snap.childCount, max)) {
            val child = readChild(info, i) ?: continue
            if (child == info || !seen.add(child)) continue
            val childSnap = snapOf(child, snap, i, screenW, screenH)
            if (maxGrand > 0) addChildren(child, childSnap, maxGrand, screenW, screenH, 0)
        }
        snap.childrenComplete = snap.realChildCount >= 0 && snap.children.size == snap.childCount
    }

    /**
     * 单节点包装（2026-11-20）：索引命中后要用规则选择器复核这个节点，
     * 而选择器只认 NodeSnap。这里把私有的 snapOf 暴露一层，不复制逻辑。
     */
    fun snapOfNode(info: AccessibilityNodeInfo): NodeSnap? = try {
        snapOf(info, null, -1, 0, 0).apply {
            isLocalSnapshot = true
            parentChainComplete = false
        }
    } catch (_: Exception) {
        null
    }

    private fun snapOf(
        info: AccessibilityNodeInfo,
        parent: NodeSnap?,
        index: Int,
        screenW: Int,
        screenH: Int
    ): NodeSnap {
        val rect = Rect()
        try { info.getBoundsInScreen(rect) } catch (_: Exception) {}
        val node = NodeSnap(
            parent = parent,
            index = index,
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
        ).apply {
            isLocalSnapshot = true
            parentChainComplete = parent?.parentChainComplete ?: false
            childrenComplete = realChildCount == 0
        }
        if (screenW > 0 && screenH > 0) {
            node.sx = (rect.centerX().toFloat() / screenW).coerceIn(0f, 1f)
            node.sy = (rect.centerY().toFloat() / screenH).coerceIn(0f, 1f)
        }
        parent?.children?.add(node)
        return node
    }
}
