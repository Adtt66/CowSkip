package com.sheepskip.app.engine

/** 规则分类 */
enum class RuleCategory { SPLASH, POPUP, INAPP }

/** 规则来源 */
enum class RuleSource {
    GKD,
    LTT,
    LEARNED,
    USER,

    /**
     * 文字兜底：规则库没适配，但树里读得到「跳过 N」这类文字时临时构造的规则。
     *
     * 不进规则文件、不参与索引，每次会话现造一条，用完即弃 —— 记进记录是为了让用户
     * 长按就能「排除这个应用的文字兜底」，而不是被迫关掉整个应用。
     */
    TEXT
}

/** 动作类型 */
enum class ActionKind {
    CLICK,
    CLICK_CENTER,
    BACK,
    LONG_CLICK,
    LONG_CLICK_CENTER,
    GESTURE,

    /**
     * 手指从右往左滑（翻页）。
     *
     * 专门给「阅读器插页广告」这类场景用：广告页本身就是一页内容，没有可点的 ×，
     * 唯一正确的处理是把它翻过去 —— 夸克、番茄这类阅读器都是这个交互。
     * 之前的动作集只有「点」，对着一整页广告无处下手，只能干看着。
     */
    SWIPE_LEFT,

    /**
     * 按规则自带的 swipeArg 坐标滑动（2026-11-23）。
     *
     * GKD 里 `action: "swipe"` + `swipeArg: {start:{x,y}, end:{x,y}, duration}`
     * 是最通用的滑动：方向、距离都由规则指定。之前一律映射成 SWIPE_LEFT
     * （从右往左），Gmail 那条「从左往右滑露出操作栏」就会被滑反，直接不生效。
     * 坐标是算式（`width * 0.15` / `screenWidth/2`），相对**命中节点**与**屏幕**求值。
     */
    SWIPE_ARG,

    NONE,
    CLICK_NODE,
    LONG_CLICK_NODE;

    val isNodeOnly: Boolean get() = this == CLICK_NODE || this == LONG_CLICK_NODE
}

/** 自学习策略 */
enum class LearnStrategy { AUTO, TEXT, TEXT_CONTAINS, VIEW_ID, REGION, STRUCTURE }

/**
 * 「一次系统索引查询」的锚点类型。
 *
 * 系统侧 `findAccessibilityNodeInfosByViewId` / `ByText` 有现成的索引，
 * 不必遍历整棵控件树。2026-11-14 对照李跳跳 / GKD 后的架构调整：
 * 开屏广告的绝大多数规则只是「找一个 id 或一段文字」，用索引查一次就够了。
 */
enum class IndexKind { VID, TEXT, DESC }

/**
 * 从一条规则的选择器里提取出来的索引键。
 *
 * 只有**单个节点上的属性条件**才允许生成：出现层级符（> < + ~）、
 * `matches` 数组上下文、`excludeMatches`、`position` 等都一律放弃，
 * 退回原来的整树匹配，保证语义完全等价 —— 这是零误触的底线。
 *
 * [constraints] 是查到节点后在本地校验的条件，不需要再读树。
 */
/**
 * 命中节点后如何比对文字（2026-11-23 新增）。
 *
 * 系统的 `findAccessibilityNodeInfosByText` 只能做**子串**查询，所以带 `^=` / `$=`
 * 的选择器以前一律生成不了索引键（正则只认 `=` 和 `*=`）。但子串查询的结果完全
 * 可以在本地二次过滤：查 `跳过` 回来，再要求 `startsWith("跳过")` 即可 ——
 * 命中后本来就要过 anchor + 约束 + 严格 skip 文案三道复核，语义不会松。
 */
enum class IndexMatch { EXACT, CONTAINS, PREFIX, SUFFIX }

data class IndexKey(
    val kind: IndexKind,
    val value: String,
    /** 文字比对方式（原 `exact: Boolean`，2026-11-23 扩展为四种） */
    val match: IndexMatch,
    val constraints: List<IndexConstraint> = emptyList(),
    /** 规则限定的 Activity：快路径里按 currentActivity 本地校验。 */
    val activityIds: List<String>? = null
)

/** 索引命中后，在节点本身就能校验的条件 */
sealed class IndexConstraint {
    object Visible : IndexConstraint()
    object Clickable : IndexConstraint()
    data class MaxWidth(val px: Int) : IndexConstraint()
    data class MaxHeight(val px: Int) : IndexConstraint()
    data class MaxTextLen(val n: Int) : IndexConstraint()
}

private val RX_INDEX_BLOCK = Regex("\\[([^\\]]*)\\]")
private val RX_IDX_VID = Regex("^(?:vid|id)=[\"']([^\"']+)[\"']$")
/*
 * 支持 `=` / `*=`（子串）/ `^=`（前缀）/ `$=`（后缀）四种比较（2026-11-23）。
 *
 * 以前只认前两种，于是 `[text^="跳过"]`（我们自己的微信小程序规则就是这种写法）
 * 和订阅里大量前缀式开屏规则**一个索引键都生成不出来**，索引路径直接 CANNOT，
 * 只能退回整树匹配 —— 而小程序广告的按钮根本不在树里，规则永远不生效。
 * 这就是「GKD 用索引能跳、我们也用索引但规则没用上」的根因。
 */
private val RX_IDX_TEXT = Regex("^text(\\*|\\^|\\$)?=[\"']([^\"']*)[\"']$")
private val RX_IDX_DESC = Regex("^(?:desc|content-desc)(\\*|\\^|\\$)?=[\"']([^\"']*)[\"']$")

/** 把操作符映射成比对方式；缺省（group 为空）是精确相等 */
private fun matchOf(op: String): IndexMatch = when (op) {
    "*" -> IndexMatch.CONTAINS
    "^" -> IndexMatch.PREFIX
    "$" -> IndexMatch.SUFFIX
    else -> IndexMatch.EXACT
}
private val RX_IDX_LEN = Regex("^text\\.length<(\\d+)$")
private val RX_IDX_WIDTH = Regex("^width<(\\d+)$")
private val RX_IDX_HEIGHT = Regex("^height<(\\d+)$")
private val RX_IDX_WH = Regex("^width<(\\d+)\\s*&&\\s*height<(\\d+)$")

/**
 * 把「单节点属性选择器」翻译成索引键；翻译不了就返回 null（调用方走原路径）。
 *
 * 订阅里 94% 的选择器以 vid/text/desc 开头，附加条件多是
 * `visibleToUser=true` / `clickable=true` / `width<500 && height<300` 这类
 * 节点本地属性 —— 都能在这里落地，不必为此抓整棵树。
 *
 * 订阅里的开屏规则常写成 `[text="跳过" || text="跳過"]`。以前整块被当成一个
 * 无法识别的条件 → 返回 null → 这类规则永远进不了索引路径。
 * 现在把 `||` 拆开，每个分支生成一个键（共用同一批约束），逐个查索引，任一命中即可。
 *
 * 安全性：任一分支无法识别就**整体放弃**（返回 null），不做部分降级 —— 否则
 * 可能漏掉分支导致语义与原选择器不等价。
 */
fun extractIndexKeys(selector: String): List<IndexKey>? {
    val s = selector.trim()
    if (s.isEmpty()) return null
    val between = RX_INDEX_BLOCK.replace(s, "")
    // 块之间若还有非空白字符，说明存在层级/连接符，交给选择器引擎
    if (between.any { !it.isWhitespace() }) return null
    val blocks = RX_INDEX_BLOCK.findAll(s).map { it.groupValues[1].trim() }.toList()
    if (blocks.isEmpty()) return null
    var anchors: List<IndexKey>? = null
    val constraints = ArrayList<IndexConstraint>()
    for (b in blocks) {
        if (anchors == null) {
            /*
             * 锚点块：可能是 `text=A || text=B` 这种多分支，逐支解析。
             * 任何一支解析失败就整体放弃（见上面的安全性说明）。
             */
            val parts = b.split("||").map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            val list = ArrayList<IndexKey>(parts.size)
            for (part in parts) {
                val vid = RX_IDX_VID.matchEntire(part)
                val txt = RX_IDX_TEXT.matchEntire(part)
                val dsc = RX_IDX_DESC.matchEntire(part)
                val k = when {
                    vid != null -> IndexKey(IndexKind.VID, vid.groupValues[1], IndexMatch.EXACT)
                    txt != null && txt.groupValues[2].isNotBlank() ->
                        IndexKey(IndexKind.TEXT, txt.groupValues[2], matchOf(txt.groupValues[1]))
                    dsc != null && dsc.groupValues[2].isNotBlank() ->
                        IndexKey(IndexKind.DESC, dsc.groupValues[2], matchOf(dsc.groupValues[1]))
                    else -> null
                }
                if (k == null) return null
                list.add(k)
            }
            anchors = list
            continue
        }
        // 锚点之外的条件，只认能本地校验的；出现一个不认识的就整体放弃
        val len = RX_IDX_LEN.matchEntire(b)
        val wh = RX_IDX_WH.matchEntire(b)
        val w = RX_IDX_WIDTH.matchEntire(b)
        val h = RX_IDX_HEIGHT.matchEntire(b)
        when {
            b == "visibleToUser=true" -> constraints.add(IndexConstraint.Visible)
            b == "clickable=true" -> constraints.add(IndexConstraint.Clickable)
            len != null -> constraints.add(IndexConstraint.MaxTextLen(len.groupValues[1].toInt()))
            wh != null -> {
                constraints.add(IndexConstraint.MaxWidth(wh.groupValues[1].toInt()))
                constraints.add(IndexConstraint.MaxHeight(wh.groupValues[2].toInt()))
            }
            w != null -> constraints.add(IndexConstraint.MaxWidth(w.groupValues[1].toInt()))
            h != null -> constraints.add(IndexConstraint.MaxHeight(h.groupValues[1].toInt()))
            else -> return null
        }
    }
    val a = anchors ?: return null
    return a.map { it.copy(constraints = constraints) }
}

/**
 * GKD 规则内的 `position`（订阅文本，不是记忆落点）。
 *
 * 相对**已命中节点的 rect**，四个方向各一个表达式，例如
 * `position:{left:'width * 0.9055', top:'width * 0.1611'}`。
 * `width` / `height` 指命中节点的宽高，不是屏幕宽高 —— 所以它随屏幕/分辨率自动迁移，
 * 与旧版那种「记住屏幕百分比 / dp 边距」的落点完全不是一回事。
 *
 * 表达式全集实测只有四种形态：`width * k` / `height * k` / `width/2` / `height/2`
 * （k 可为负或大于 1）。求值见 [eval]，不支持的形式返回 null，规则自然降级为点节点中心。
 */
data class RulePosition(
    val left: String? = null,
    val top: String? = null,
    val right: String? = null,
    val bottom: String? = null
) {
    /** 把 `width * 0.9` / `height/2` 之类算式按命中节点宽高求值；不认识返回 null */
    fun eval(expr: String?, w: Int, h: Int): Float? {
        if (expr == null) return null
        val s = expr.replace(" ", "")
        val m = Regex("^(width|height)(?:\\*([-+]?[0-9]*\\.?[0-9]+)|/([0-9]*\\.?[0-9]+))?$")
            .find(s) ?: return null
        val base = if (m.groupValues[1] == "width") w.toFloat() else h.toFloat()
        val mul = m.groupValues[2]
        val div = m.groupValues[3]
        return when {
            mul.isNotEmpty() -> base * (mul.toFloatOrNull() ?: return null)
            div.isNotEmpty() -> {
                val d = div.toFloatOrNull() ?: return null
                if (d == 0f) null else base / d
            }
            else -> base
        }
    }

    /**
     * 算出相对命中节点 rect 的像素落点。
     *
     * left / right 决定 x，top / bottom 决定 y；未指定的方向取 rect 中心。
     * `bottom` 与 `right` 按 GKD 语义是从底边 / 右边往内偏移。
     */
    fun point(rect: android.graphics.Rect): Pair<Float, Float>? {
        val w = rect.width()
        val h = rect.height()
        if (w <= 0 || h <= 0) return null
        val x = when {
            left != null -> rect.left + (eval(left, w, h) ?: return null)
            right != null -> rect.right - (eval(right, w, h) ?: return null)
            else -> rect.centerX().toFloat()
        }
        val y = when {
            top != null -> rect.top + (eval(top, w, h) ?: return null)
            bottom != null -> rect.bottom - (eval(bottom, w, h) ?: return null)
            else -> rect.centerY().toFloat()
        }
        return x to y
    }
}

internal class RuleActionState {
    private class Count(var value: Int = 0, var resetVersion: Long = 0)
    private class Cooldown(var value: Long = 0L)

    private var count = Count()
    private var cooldown = Cooldown()
    var actionCount: Int
        get() = count.value
        set(value) { count.value = value }
    var lastActionAt: Long
        get() = cooldown.value
        set(value) { cooldown.value = value }
    var quotaEpoch = 0L
    var dormant = false
    var wakeAt = 0L
    var lastMatched = false
    var referencesBound = false
        private set

    fun bindReferences(countState: RuleActionState?, cooldownState: RuleActionState?) {
        if (referencesBound) return
        // 与 GKD shareCount/shareCooldown 一致：捕获绑定当时的单元，不递归追踪后续改绑。
        countState?.let { count = it.count }
        cooldownState?.let { cooldown = it.cooldown }
        referencesBound = true
    }

    val countResetVersion: Long get() = count.resetVersion

    fun resetCount() {
        count.value = 0
        count.resetVersion++
        quotaEpoch++
    }

    val countIdentity: Any get() = count
    val cooldownIdentity: Any get() = cooldown
    fun sharesCountWith(other: RuleActionState): Boolean = count === other.count
    fun sharesCooldownWith(other: RuleActionState): Boolean = cooldown === other.cooldown
}

internal data class ActionDelayContext(
    val pkg: String,
    val windowId: Int,
    val wakeAt: Long,
    val userInputAt: Long,
) {
    fun matches(pkg: String, windowId: Int, wakeAt: Long, userInputAt: Long): Boolean =
        this.pkg == pkg && this.windowId == windowId && this.wakeAt == wakeAt && this.userInputAt == userInputAt
}

/**
 * 一条跳过规则。
 * GKD 规则: matchSelector 命中即点击命中节点;
 * 李跳跳规则: matchSelector 是触发条件(弹窗出现), actionSelector 是要点的目标;
 * 自学习/手动规则: matchSelector 即目标。
 */
data class Rule(
    val id: String,
    val source: RuleSource,
    val category: RuleCategory,
    var pkg: String = "",                  // 所属应用 (global 规则为空)
    val matchSelector: String,
    val groupName: String = "",           // GKD 分组名 (用于细分类别开关)
    val groupDesc: String = "",           // GKD 分组的说明 (订阅里每个组带一句 desc)
    /*
     * GKD 分组 key（2026-11-22）。
     * 跳过记录里的 ruleId 形如 `gkd:<pkg>:<groupKey>:<ruleIdx>:<subIdx>`，
     * 详情页要按组统计「最近是否命中」就必须能拿到 groupKey；
     * 之前只能靠解析 id 字符串，容易对不上，索性在模型上直接存一份。
     */
    val groupKey: Int = -1,
    /*
     * 规则适用的应用版本（2026-11-23 版本门控）。
     *
     * GKD 订阅里用 `versionCode: {minimum: 100191030}` 限定「这条规则只对某个版本区间
     * 的 App 有效」——App 改版后旧规则往往点了没反应，甚至点错位置。
     * 之前完全没解析这个字段，等于所有规则对所有版本生效；现在按版本过滤。
     *
     * verCodeMin/Max 默认全区间（不限）。verNameRegex 是 versionName 的正则（空=不限）。
     */
    val verCodeMin: Int = Int.MIN_VALUE,
    val verCodeMax: Int = Int.MAX_VALUE,
    val verNameRegex: String = "",
    /* 通用滑动的坐标算式（见 ActionKind.SWIPE_ARG）。空 = 没有 swipeArg。 */
    val swipeStartX: String = "",
    val swipeStartY: String = "",
    val swipeEndX: String = "",
    val swipeEndY: String = "",
    val swipeDurationMs: Long = 300,
    /**
     * GKD matchDelay：命中后要等这么久才执行（等界面稳定）。
     *
     * 和 actionDelay 的区别：actionDelay 是「已确认目标、等它可点」；
     * matchDelay 是「先别急，过一会儿再看还是不是它」。实现上共用同一套
     * 「会话年龄未到就本轮不动作」的判据，并在跳过时补一次延时重扫，
     * 避免界面静止后引擎再也不扫。
     */
    val matchDelayMs: Long = 0,
    val skipType: String = "",            // 跳过类型: splash/popup/teen/notify/gesture/countdown
    val excludeSelector: String? = null,
    val activityIds: List<String>? = null,
    val preKeys: List<Int> = emptyList(),
    val key: Int? = null,                 // GKD 规则 key (preKeys 引用)
    val matchTimeMs: Long = 0,            // >0 表示规则被唤醒后参与查询 N 毫秒，之后休眠
    val actionMax: Int = 0,               // >0 表示单次唤醒最多点击 N 次，用尽即休眠
    val actionDelayMs: Long = 0,
    val actionCdS: Int = 0,
    /*
     * GKD 的 resetMatch —— 决定「什么时候把规则叫醒、重新给一次配额」。
     * 官方默认 'activity'（Activity 刷新就重置），另有 'app'（重进应用）与
     * 'match'（界面从不匹配变匹配）。以前全库零解析、一律等价于 'app'，
     * 于是同一应用里连续出现几次广告后 actionCount 点满就永不重置 ——
     * 百度地图 / 高德地图「跳几次就没有了、一天一次就不跳了」正是这条。
     */
    val resetMatch: String = "activity",
    /** 同 key 的规则共享 actionMaximum 配额（GKD actionMaximumKey） */
    val actionMaximumKey: Int? = null,
    /** 同 key 的规则共享动作冷却（GKD actionCdKey） */
    val actionCdKey: Int? = null,
    /** 唤醒后 N 毫秒内享有匹配优先级（GKD priorityTime） */
    val priorityTimeMs: Long = 0,
    /** 唤醒后允许主动查询的有限窗口（GKD forcedTime），0 表示用默认窗口 */
    val forcedTimeMs: Long = 0,
    /** 可用系统原生文字 / ID 索引快查（GKD fastQuery） */
    val fastQuery: Boolean = false,
    val actionKind: ActionKind = ActionKind.CLICK,
    val actionSelector: String? = null,
    val gestureBounds: IntArray? = null,
    /**
     * 「专属位置规则」的落点，相对坐标 (0~1)。
     *
     * 与 [gestureBounds] 的区别：那是**绝对像素**，换分辨率或分屏就点歪了；
     * 这里是按窗口宽高归一化记下来的位置，执行时才换算成像素。
     * 用户要的是「记住这个应用上次是从哪个位置跳过广告的」，而按钮会轻微位移，
     * 所以同一个应用允许并存多条位置规则（见 RuleEngine.rememberBrandPosition）。
     * 用相对坐标存，规则跟着应用走，而不是跟着某一台机器走。
     */
    val coordPoint: Pair<Float, Float>? = null,
    /**
     * 坐标锚点 + dp 边距（多机型适配用，优先于 [coordPoint]）。
     *
     * [coordPoint] 存的是屏幕百分比，在长宽比不同的机型上会漂：跳过按钮距顶部
     * 是固定 dp，屏幕越长，百分比越小。实测 1440x3168 上 7.5% 的落点，在
     * 1080x2400 上按比例算会低约 30px，正好压到广告的「跳转详情」热区。
     *
     * 这里改成「距哪个角 + 多少 dp」：edge 取 tr / tl / br / bl，
     * dx 是距左（l）或右（r）边缘的 dp，dy 是距上（t）或下（b）边缘的 dp。
     * dp 与分辨率、密度无关，换机型不用重记。
     */
    val edge: String? = null,
    val dxDp: Float? = null,
    val dyDp: Float? = null,
    val clickTimes: Int = 1,
    val forceClick: Boolean = false,
    val appName: String = "",
    val note: String = "",
    /** 全局规则的官方「该应用禁用」清单 (GKD globalGroups.apps 中 enable=false) */
    val disabledApps: Set<String> = emptySet(),
    /**
     * GKD `excludeActivityIds`（规则级或组级下发）【2026-11-18 F-120 落地】。
     * 当前 Activity 前缀命中任一项时，本规则在该页面不参与（GKD AppRule 同款 startsWith 语义）。
     */
    val excludeActivityIds: List<String> = emptyList(),
    /**
     * GKD `excludeMatches` 和 `excludeAllMatches`：任一选择器命中即整条规则否决。
     * 自定义格式的 `x` 仍走 [excludeSelector]，仅过滤目标节点。
     */
    val excludeAllMatches: List<String> = emptyList(),
    /**
     * 整组动作上限 —— **只有自有品牌格式的 `gn` 字段会给它赋值**。
     *
     * ⚠️ 2026-11-25 纠正：订阅里组上的 `actionMaximum` **不是**整组预算，
     * 它是「组内每条规则的默认值」。跨规则共享配额靠 GKD 的 `actionMaximumKey`
     * （见 [actionMaximumKey]），不是靠这个字段。
     *
     * 之前 `GkdRuleFormat.fromSubscription` 把组上 `actionMaximum` 写进了这里，
     * 结果豆瓣的「点击坐标①②③④」四级链点两次就整组休眠，②③④ 永远轮不到 ——
     * 而 ① 的落点根本不在跳过按钮上。现已改为 0（不设整组预算）。
     *
     * 保留这个字段是为了自有规则的 `gn`，以及历史缓存/备份的往返兼容。
     */
    val groupMax: Int = 0,
    /** 订阅规则内的 `position`：相对已命中节点 rect 的落点（订阅文本，非记忆落点） */
    val position: RulePosition? = null,
    /**
     * GKD 组上的 `disableIfAppGroupMatch`。
     *
     * 语义: 如果这个应用**自己的**同名规则组已经命中过, 本组就不再动作。
     * 「开屏广告-全局」写的是 "开屏广告" —— 应用自己的开屏规则处理完了, 全局组别插嘴。
     * 少一层重复判断, 也少一次重复点击。
     */
    val disableIfAppGroupMatch: String = "",
    /**
     * GKD `matches` 数组中除最后一段以外的前置选择器。
     *
     * 官方语义（gkd.li/api/interfaces/RawRuleProps）：所有选择器都能匹配上节点时，
     * 才点击最后一个选择器的目标节点。前面这些段只是上下文证据，不产生点击。
     * 2026-11-12 之前把每段都拆成独立可点规则，高德首页的「扫一扫」因此被当成
     * 关闭按钮点掉，拷贝漫画的「跳过」也失去了「广告」这层约束。
     */
    val contextSelectors: List<String> = emptyList(),
    /** 与 matches 共存的 anyMatches，任一命中才允许点 matches 的末项。 */
    val anyContextSelectors: List<String> = emptyList(),
    /** Native subscription values are milliseconds; custom format cd remains in seconds. */
    val nativeActionCdMs: Long? = null,
    /** Used only when checking old per-rule disables, never for runtime state. */
    val legacyDisableId: String? = null,
    /** Subscription and raw rule identity; only set for alternatives of one native rule. */
    val nativeAlternativesId: String? = null,
    /** 订阅默认分组开关；null 表示交由类别/用户配置决定，不是禁用。 */
    val defaultEnabled: Boolean? = null,
    /** 保留原生 matcher 的精确名单、排除项、空名单与范围/正则，不展开为区间。 */
    val nativeVersionCode: li.gkd.app.subscription.RawSubscription.IntegerMatcher? = null,
    val nativeVersionName: li.gkd.app.subscription.RawSubscription.StringMatcher? = null,
    /** 全局规则逐包约束：规则 code/name 整项覆盖组值，enable 仅来自组。 */
    val nativeGlobalApps: Map<String, li.gkd.app.subscription.RawSubscription.RawGlobalApp> = emptyMap(),
    /** 原生身份与尚未接入运行时的参数；不能据此宣称已支持跨组引用/排序/根节点匹配。 */
    val nativeSubscriptionId: Long? = null,
    val nativeScopeId: String? = null,
    val nativeGroupIndex: Int? = null,
    val nativeRuleIndex: Int? = null,
    val scopeKeys: List<Int>? = null,
    val order: Int? = null,
    val priorityActionMaximum: Int? = null,
    val matchRoot: Boolean? = null,
    val nativeMatchTimeMs: Long? = null,
    val nativeActionMaximum: Int? = null,
    /** 原生全局规则的应用作用域；缺省只匹配普通应用。 */
    val matchAnyApp: Boolean = true,
    val matchSystemApp: Boolean = false,
    val matchLauncher: Boolean = false,
    val nativeGlobalIncludedApps: Set<String> = emptySet(),
    val nativeGlobalExcludedApps: Set<String> = emptySet(),
    /** Lossless editor/storage payload. Never evaluated by the legacy Rule model. */
    val nativeRuleJson: String? = null,
    val nativeGroupJson: String? = null,
) {
    val isUnifiedGlobalSplash: Boolean
        get() = isGlobal && category == RuleCategory.SPLASH && nativeScopeId != null

    fun matchesGlobalApp(pkg: String, isSystem: Boolean, isLauncher: Boolean, manuallyEnabled: Boolean = false): Boolean {
        if (pkg.isEmpty()) return false
        // 订阅范围是默认值；只有本应用全局开屏的显式开启才覆盖，仍由原生执行器核对页面与版本。
        if (pkg in disabledApps) return false
        val app = nativeGlobalApps[pkg]
        if (app?.enable == false && !(isUnifiedGlobalSplash && manuallyEnabled)) return false
        if (pkg in nativeGlobalExcludedApps && !(isUnifiedGlobalSplash && manuallyEnabled)) return false
        if (pkg in nativeGlobalIncludedApps) return true
        return (manuallyEnabled || matchAnyApp) && (!isSystem || matchSystemApp ||
            (isUnifiedGlobalSplash && manuallyEnabled)) && (!isLauncher || matchLauncher ||
            (isUnifiedGlobalSplash && manuallyEnabled))
    }

    val versionCodes: List<Int>? get() = nativeVersionCode?.include
    val excludeVersionCodes: List<Int>? get() = nativeVersionCode?.exclude
    val versionNames: List<String>? get() = nativeVersionName?.include
    val excludeVersionNames: List<String>? get() = nativeVersionName?.exclude

    /** 纯版本准入：规则级 matcher 整体覆盖组级；自有格式仍兼容旧范围/正则。 */
    fun allowsVersion(versionCode: Int?, versionName: String?): Boolean {
        if (nativeVersionCode != null) {
            if (!nativeVersionCode.match(versionCode)) return false
        } else if (verCodeMin != Int.MIN_VALUE || verCodeMax != Int.MAX_VALUE) {
            if (versionCode == null || versionCode !in verCodeMin..verCodeMax) return false
        }
        if (nativeVersionName != null) return nativeVersionName.match(versionName)
        return verNameRegex.isEmpty() || versionName.isNullOrEmpty() ||
            runCatching { Regex(verNameRegex).containsMatchIn(versionName) }.getOrDefault(true)
    }

    /** 全局逐包约束不改变原有应用匹配范围，只能收窄准入。 */
    fun allowsVersion(pkg: String, versionCode: Int?, versionName: String?): Boolean {
        if (pkg in disabledApps) return false
        val app = nativeGlobalApps[pkg]
        if (app?.enable == false || !allowsVersion(versionCode, versionName)) return false
        return app?.versionCode?.match(versionCode) != false &&
            app?.versionName?.match(versionName) != false
    }

    fun hasVersionRestrictions(pkg: String): Boolean {
        val app = nativeGlobalApps[pkg]
        return nativeVersionCode != null || nativeVersionName != null ||
            verCodeMin != Int.MIN_VALUE || verCodeMax != Int.MAX_VALUE || verNameRegex.isNotEmpty() ||
            app?.versionCode != null || app?.versionName != null
    }

    fun actionCooldownMs(defaultMs: Long): Long =
        nativeActionCdMs?.coerceAtLeast(0L) ?: if (actionCdS > 0) actionCdS * 1000L else defaultMs

    /** 局部树或单个索引节点不足以证明整条规则的附加条件。 */
    val requiresTreeConditions: Boolean get() = contextSelectors.isNotEmpty() ||
        anyContextSelectors.isNotEmpty() || excludeAllMatches.isNotEmpty() || excludeSelector != null

    @Transient var compiled: Selector? = null
    @Transient var compiledAction: Selector? = null
    @Transient var compiledExclude: Selector? = null
    @Transient var compiledContext: List<Selector> = emptyList()
    @Transient var compiledAnyContext: List<Selector> = emptyList()
    @Transient var compiledExcludeAll: List<Selector> = emptyList()
    /** 编译过一次就不再编译（成功或失败都算），供按应用惰性编译使用 */
    @Transient var compileTried: Boolean = false
    // 运行时状态
    @Transient internal var actionState = RuleActionState()
        private set

    internal fun shareActionState(states: MutableMap<String, RuleActionState>) {
        val identity = nativeAlternativesId ?: return
        actionState = states.getOrPut(identity) { actionState }
    }

    var actionCount: Int
        get() = actionState.actionCount
        set(value) { actionState.actionCount = value }
    var lastActionAt: Long
        get() = actionState.lastActionAt
        set(value) { actionState.lastActionAt = value }
    /**
     * 真休眠：达到 actionMaximum / 超过 matchTime 后置 true，collectCandidates
     * 会**直接不把它放进候选**，连选择器匹配都不跑。以前只是每轮重新判断一次
     * 「次数够没够」——规则还在候选里，findAllBatch 照样把它算一遍。
     */
    var dormant: Boolean
        get() = actionState.dormant
        set(value) { actionState.dormant = value }
    /** 本轮被唤醒的时刻（resetMatch 触发时更新），matchTime / priorityTime 都从这里起算 */
    var wakeAt: Long
        get() = actionState.wakeAt
        set(value) { actionState.wakeAt = value }
    /** 上一轮本规则有没有匹配上节点，供 resetMatch='match' 判断「从不匹配变匹配」 */
    var lastMatched: Boolean
        get() = actionState.lastMatched
        set(value) { actionState.lastMatched = value }

    internal fun sharesActionStateWith(other: Rule): Boolean = actionState === other.actionState

    internal fun resetActionQuota() {
        // 共享计数的重置版本随计数单元一起变化，旧回调不能消费其他规则刚重置的配额。
        actionState.resetCount()
    }

    internal fun refundMissedAction(quotaEpoch: Long) {
        if (nativeAlternativesId == null) {
            actionCount--
        } else if (actionState.quotaEpoch == quotaEpoch && actionCount > 0) {
            actionCount--
        }
    }

    internal val matchStateId: String get() = nativeAlternativesId ?: id

    internal fun nativeAlternativeActionAllowed(now: Long, defaultMaximum: Int, defaultCooldownMs: Long): Boolean {
        if (nativeAlternativesId == null) return true
        val maximum = if (actionMax > 0) actionMax else defaultMaximum
        return !dormant && actionCount < maximum && now - lastActionAt >= actionCooldownMs(defaultCooldownMs)
    }
    @Transient var valid: Boolean = true   // 选择器编译失败则置 false
    /** 本会话已被判定为「点了没用」的规则, 不再重复尝试 */
    @Transient var blockedUntil: Long = 0L
    /** 连续点击无效次数 */
    @Transient var failCount: Int = 0
    /** 是否为「全局开屏规则」(对所有应用生效, 需额外校验目标是按钮) */
    @Transient var isGlobalSplash: Boolean = false
    /** 是否来自 global / globalGroups (不绑定具体应用)。加载时标记, 见 RuleRepository.add() */
    @Transient var isGlobal: Boolean = false
    /**
     * 这条规则能不能退化成「一次系统索引查询」。
     *
     * 在 [compile] 里从 [matchSelector] 提取，是纯字符串解析、不依赖运行时标记
     * （加载时 `add()` 还没标 isGlobal，所以判据只看 pkg 是否为空）。
     * 为 null 就照常走整树匹配 —— 语义绝不会因为这条快路径而放宽。
     */
    /**
     * 索引键（2026-11-23 由单个改为列表）。
     *
     * 订阅里的开屏规则常写成 `[text="跳过" || text="跳過"]`，一个选择器对应多个
     * 可查询的字面量；只保留第一个会漏掉另一分支。查询时逐个试，任一命中即可。
     */
    @Transient var indexKeys: List<IndexKey> = emptyList()

    /** 兼容旧调用点：拿第一个索引键 */
    val indexKey: IndexKey? get() = indexKeys.firstOrNull()

    private fun canUseIndex(): Boolean =
        // 不在这里判 pkg：rules_brand.json 是 map 结构，加载时没填 Rule.pkg，
        // 但它确实按应用分在 gkdByApp 里。跨应用规则改由调用方按 isGlobal 过滤
        // （那个标记在加载与缓存重建时都会正确设置）。
        /*
         * 类别闸（2026-11-20 对齐 GKD）：
         * 原来只允许 SPLASH —— 于是「功能类-自动查看原图」这种规则永远进不了索引，
         * 只能整树抓取。GKD 的判据不是类别，而是**规则自己声明的 `fastQuery`**：
         * 作者说「这条能用 text/vid 直接索引定位」，引擎就信任它。
         * 所以这里改成：开屏类一律允许；其它类别只在 fastQuery 显式声明时允许。
         */
        (category == RuleCategory.SPLASH || fastQuery) &&
            actionKind == ActionKind.CLICK &&
            !requiresTreeConditions &&          // 不能用局部节点证明整条规则成立
            position == null &&                 // 落点要按节点 rect 换算，交给选择器路径
            actionSelector == null &&           // 李跳跳式「触发 + 目标」两段式
            !forceClick && clickTimes <= 1 &&
            coordPoint == null && edge == null &&
            matchSelector.isNotBlank()

    fun compile() {
        if (compileTried) return
        compileTried = true
        indexKeys = if (canUseIndex()) {
            extractIndexKeys(matchSelector)?.map { it.copy(activityIds = activityIds) }.orEmpty()
        } else emptyList()
        /*
         * 空选择器必须编译成 null, 不能交给解析器。
         *
         * 解析器对空串会解析出一个「没有任何条件」的复合选择器, 而它的语义是**匹配所有节点** ——
         * 于是「开屏自动固化 · 坐标」这类只有坐标、没有选择器的规则 (solidifySplashRule 生成的)
         * 会走进选择器分支, 在任意界面上随便挑一个可点节点点下去。实测微博: 冷启动 1ms 就
         * 在空白启动页上点了一下, 3 秒后又在首页右上角点了一下 (那里是搜索/消息)。
         * 坐标规则只能走 run() 里那个专门的坐标分支 (有开屏窗口、全屏广告、会话内只点一次三道闸)。
         */
        compiled = if (matchSelector.isBlank()) null else SelectorCache.compile(matchSelector)
        actionSelector?.let { compiledAction = SelectorCache.compile(it) }
        excludeSelector?.let {
            compiledExclude = SelectorCache.compile(it)
            if (compiledExclude == null) valid = false
        }
        compiledContext = compileConditions(contextSelectors)
        compiledAnyContext = compileConditions(anyContextSelectors)
        compiledExcludeAll = compileConditions(excludeAllMatches)
        if (compiled == null && actionKind != ActionKind.GESTURE) valid = false
    }

    private fun compileConditions(raw: List<String>): List<Selector> {
        val conditions = raw.mapNotNull { SelectorCache.compile(it) }
        // 条件不能编译时不执行，不能把无法判定的排除项当成未命中。
        if (conditions.size != raw.size) valid = false
        return conditions
    }

    internal fun matchingTreeTargets(
        targets: List<NodeSnap>,
        hits: (Selector) -> List<NodeSnap>
    ): List<NodeSnap> {
        if (!valid || targets.isEmpty()) return emptyList()
        if (compiledAnyContext.isNotEmpty() && compiledAnyContext.none { hits(it).isNotEmpty() }) return emptyList()
        if (compiledContext.any { hits(it).isEmpty() }) return emptyList()
        if (compiledExcludeAll.any { hits(it).isNotEmpty() }) return emptyList()
        if (nativeScopeId != null) {
            if (compiledExclude?.let { hits(it).isNotEmpty() } == true) return emptyList()
            return targets.take(1)
        }
        val filtered = compiledExclude?.let { hits(it).toHashSet() } ?: return targets
        return targets.filterNot { it in filtered }
    }

    /**
     * 把上一条同 ID 规则的运行时状态接过来。
     *
     * 规则文件在「跳过成功 → 固化 / 重新加载」时会被整个重新读取, 读出来的是全新的对象:
     * actionCount 归零、冷却时间清空。结果是同一条规则在同一个开屏里被反复触发
     * (实测微博 4 秒内点了 6 下, 每一下都重新计数) —— 用户看到的就是"乱点"。
     * 重新加载后不继承这些状态, 计数与冷却就形同虚设。
     */
    fun inheritRuntimeFrom(old: Rule?) {
        if (old == null || old === this) return
        actionCount = old.actionCount
        lastActionAt = old.lastActionAt
        dormant = old.dormant
        wakeAt = old.wakeAt
        lastMatched = old.lastMatched
        blockedUntil = old.blockedUntil
        failCount = old.failCount
    }

    override fun equals(other: Any?): Boolean = other is Rule && other.id == id
    override fun hashCode(): Int = id.hashCode()
}
